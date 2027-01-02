package com.screentrans.app.ocr.comic

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.ComicDetectorHints
import com.screentrans.app.model.DetectorBubbleHint
import com.screentrans.app.model.DetectorLineHint
import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.Mask2D
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.PixelBox
import com.screentrans.app.ocr.checkOcrFrame
import com.screentrans.app.ocr.model.ModelLease
import kotlin.math.roundToInt
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class SlidingWindowComicDetector(
    private val runner: DetectorTensorRunner,
    private val configProvider: (ModelLease) -> ComicPackConfig,
    private val thermalProvider: ThermalTierProvider = ThermalTierProvider { ThermalTier.NORMAL },
    private val workspace: DetectorWorkspace = DetectorWorkspace(1280)
) : ComicDetectorSession {
    @Volatile
    var lastTelemetry: B2DetectorTelemetry? = null
        private set

    private val workspaceLock = Mutex()

    override suspend fun detect(
        image: ArgbImage, contentBounds: PixelBox, script: OcrScript,
        lease: ModelLease, isStillValid: () -> Boolean
    ): ComicDetectorHints = workspaceLock.withLock {
        checkOcrFrame(isStillValid)
        val start = System.nanoTime()
        val tier = thermalProvider.currentTier()
        if (tier.threadCount == 0) throw ComicModelNotReadyException("thermal_critical")
        val config = configProvider(lease)
        val fixedSize = if (config.detectorFixedInputSize || config.detectorOutputMode == "ctd") {
            config.detectorInputSize
        } else null
        val topLeftPad = config.detectorLetterboxMode == "top_left"
        val page = if (config.detectorOutputMode == "dbnet") GlowLettering.pageBounds(image, contentBounds)
            else contentBounds
        // Keep toolbar pixels out of detector inputs, even on centred pages:
        // clipping its predictions afterwards cannot recover missed text.
        val planned = planDetectionWindows(page, targetInputSize = fixedSize, topLeftPad = topLeftPad)
        val bubbleThreshold = minOf(config.scoreThreshold, config.ctdBlockScoreThreshold)
        val bubbleCandidates = mutableListOf<Candidate>()
        val lineCandidates = mutableListOf<Candidate>()
        val retry = coroutineContext[ComicRetryFrame]
        val allowDetail = retry?.allowSmallPrint == true && tier == ThermalTier.NORMAL &&
            script == OcrScript.JAPANESE && config.detectorOutputMode == "dbnet" &&
            config.recognizerOutputIsProbabilities && fixedSize == null &&
            planned.singleOrNull()?.inputSize == 640 && page.height >= SmallPrint.SIZE && page.width >= 640
        val rectangular = runner as? RectangularDetectorRunner
        val dense = allowDetail && lease.source == com.screentrans.app.ocr.model.ModelSource.BUNDLED &&
            rectangular != null && config.detectorNormalization == "imagenet" &&
            config.detectorInputSize == 640 && workspace.x.low.size >= DETAIL_SIDE &&
            page.height >= DETAIL_SIDE && page.width < page.height
        val windows = if (dense) {
            listOf(planDetectionWindows(page, DETAIL_SIDE, topLeftPad).single().compact())
        } else planned
        val canRefine = allowDetail && !dense && workspace.x.low.size >= SmallPrint.SIZE
        var refine = false
        for (window in windows) {
            checkOcrFrame(isStillValid)
            val input = fillLetterboxNchw(
                image, window, workspace,
                normalizationMode = config.detectorNormalization,
                channelOrder = config.detectorChannelOrder
            )
            checkOcrFrame(isStillValid)
            val output = if (dense) {
                requireNotNull(rectangular).runRect(input, window.inputWidth, window.inputHeight, tier.threadCount, lease)
            } else runner.run(input, window.inputSize, tier.threadCount, lease)
            checkOcrFrame(isStillValid)
            if (canRefine) refine = SmallPrint.needsDetail(output, window.inputSize)
            for (i in 0 until output.count) {
                val score = output.scores[i]
                val threshold = if (output.classIds[i] == 1) bubbleThreshold else config.scoreThreshold
                if (!score.isFinite() || score < threshold) continue
                val box = mapInputBoxToFrame(
                    output.lefts[i], output.tops[i], output.rights[i], output.bottoms[i],
                    window, page
                ) ?: continue
                when (output.classIds[i]) {
                    0 -> lineCandidates += Candidate(box, score, output.extractMask(box, window), window.cropBox)
                    1 -> bubbleCandidates += Candidate(box, score)
                }
            }
        }
        checkOcrFrame(isStillValid)
        val bubbles = bubbleCandidates.suppress(config.nmsIouThreshold).mapIndexed { id, item ->
            DetectorBubbleHint(id, item.box, item.score)
        }
        // A tail cut off at an internal tile edge can have a higher score but
        // very low IoU with its complete counterpart. Remove it before NMS/OCR.
        val wholeLines = if (windows.size < 2) lineCandidates else lineCandidates.filterNot { part ->
            val crop = requireNotNull(part.crop)
            lineCandidates.any { other ->
                other.crop != crop && other.score >= part.score - .12f &&
                    isClippedTileFragment(part.box, crop, other.box, requireNotNull(other.crop))
            }
        }
        val rawLines = wholeLines.suppress(config.nmsIouThreshold).map {
            DetectorLineHint(it.box, confidence = it.score, glyphMask = it.mask)
        }
        checkOcrFrame(isStillValid)
        val lines = if (script == OcrScript.KOREAN && config.detectorOutputMode == "dbnet" &&
            config.maxEdgeReOcrPerFrame > 0 && tier == ThermalTier.NORMAL) {
            GlowLettering.refine(image, page, rawLines, isStillValid)
        } else if (dense) {
            rawLines.map { hint ->
                val b = hint.bounds
                val span = maxOf(b.width, b.height)
                if (span !in 8..16 || minOf(b.width, b.height) * 2 < span ||
                    (hint.confidence ?: 0f) < 0.73f) return@map hint
                // Preserve a small isolated glyph cut through by downsampling.
                val pad = (span * .55f).roundToInt()
                val search = b.expand(pad, pad).intersect(page) ?: return@map hint
                if (rawLines.any { it !== hint && it.bounds.intersect(search) != null }) return@map hint
                var n = 0
                var left = b.left
                var top = b.top
                var right = b.right
                var bottom = b.bottom
                for (y in search.top until search.bottom) for (x in search.left until search.right) {
                    val color = image.pixels[y * image.width + x]
                    val tone = ((color shr 8) and 255)
                    if (tone >= 150) continue
                    if (x == search.left || x == search.right - 1 ||
                        y == search.top || y == search.bottom - 1) return@map hint
                    if (x >= b.left && x < b.right && y >= b.top && y < b.bottom) continue
                    n++
                    left = minOf(left, x)
                    right = maxOf(right, x + 1)
                    top = minOf(top, y)
                    bottom = maxOf(bottom, y + 1)
                }
                if (n < 4) hint else {
                    val expanded = PixelBox(left - 1, top - 1, right + 1, bottom + 1).intersect(page) ?: b
                    // Preserve the original geometry for masking. An expanded
                    // recognition crop is not evidence for extra erasure.
                    hint.copy(bounds = expanded)
                }
            }
        } else rawLines
        checkOcrFrame(isStillValid)
        // Keep this outside the primary detector result. A second scale must
        // not change NMS, column joins, language probes or the primary crop.
        if (refine && thermalProvider.currentTier() == ThermalTier.NORMAL) {
            val detail = planDetectionWindows(page, SmallPrint.SIZE, topLeftPad).single()
            val input = fillLetterboxNchw(image, detail, workspace, config.detectorNormalization, config.detectorChannelOrder)
            checkOcrFrame(isStillValid)
            val out = runner.run(input, detail.inputSize, tier.threadCount, lease)
            checkOcrFrame(isStillValid)
            val extra = mutableListOf<DetectorLineHint>()
            for (i in (0 until out.count).sortedByDescending { out.scores[it] }) {
                val score = out.scores[i]
                if (out.classIds[i] != 0 || !score.isFinite() || score < maxOf(.90f, config.scoreThreshold)) continue
                val box = mapInputBoxToFrame(out.lefts[i], out.tops[i], out.rights[i], out.bottoms[i], detail, page)
                    ?: continue
                if (!SmallPrint.plausible(box, detail, lines) || !SmallPrint.plausible(box, detail, extra)) continue
                extra.add(DetectorLineHint(box, confidence = score, glyphMask = out.extractMask(box, detail)))
                if (extra.size == SmallPrint.MAX_LINES) break
            }
            checkOcrFrame(isStillValid)
            retry!!.smallPrint = extra
        } else refine = false
        lastTelemetry = B2DetectorTelemetry(
            windows.size + (if (refine) 1 else 0), bubbles.size, lines.size, tier, (System.nanoTime() - start) / 1_000_000
        )
        ComicDetectorHints(bubbles, lines)
    }

    private companion object { const val DETAIL_SIDE = 1024 }

    private data class Candidate(
        val box: PixelBox, val score: Float, val mask: Mask2D? = null, val crop: PixelBox? = null
    )

    private fun List<Candidate>.suppress(threshold: Float): List<Candidate> {
        val kept = nmsFlat(
            FloatArray(size) { this[it].box.left.toFloat() },
            FloatArray(size) { this[it].box.top.toFloat() },
            FloatArray(size) { this[it].box.right.toFloat() },
            FloatArray(size) { this[it].box.bottom.toFloat() },
            FloatArray(size) { this[it].score }, size, threshold
        )
        return kept.map { this[it] }
    }

    private fun DetectorTensorOutput.extractMask(box: PixelBox, window: DetectionWindow): Mask2D? {
        val prob = textMaskProb ?: return null
        if (maskWidth <= 0 || maskHeight <= 0 || maskWidth.toLong() * maskHeight > prob.size) return null
        // Project frame pixel centers into the probability grid before selecting the nearest cell.
        fun cell(offset: Int, pad: Float, size: Int, extent: Int) =
            (((offset + 0.5f) * window.scale + pad) * size / extent).toInt().coerceIn(0, size - 1)

        val xs = IntArray(box.width) { cell(box.left + it - window.cropBox.left, window.padX, maskWidth, window.inputWidth) }
        val alpha = ByteArray(box.width * box.height)
        var dest = 0
        for (y in box.top until box.bottom) {
            val row = cell(y - window.cropBox.top, window.padY, maskHeight, window.inputHeight) * maskWidth
            for (x in xs) {
                val p = prob[row + x]
                alpha[dest++] = if (p > 0f) (p.coerceAtMost(1f) * 255).roundToInt().toByte() else 0
            }
        }
        return Mask2D(box.left, box.top, box.width, box.height, alpha)
    }

    internal fun releaseBuffers() = workspace.clear()

    override fun close() {
        releaseBuffers()
        runner.close()
    }
}

/**
 * Screen insets include hidden bars on immersive readers. Do not trim the page
 * solely because an inset exists. Require a screen-wide edge and a stable bar
 * background, or controls within the physical inset, before touching the crop.
 */
internal object ReaderViewport {
    fun autoBounds(image: ArgbImage, meta: FrameCaptureMetadata): PixelBox? {
        val frame = PixelBox(0, 0, image.width, image.height)
        val content = meta.contentBoundsInFrame.intersect(frame) ?: return null
        // A manual selection is already in frame pixels. Never rescale system insets into it.
        if (content != frame || meta.screenHeight <= 0) return content
        fun inset(size: Int) = (size.coerceAtLeast(0) * frame.height.toFloat() / meta.screenHeight).roundToInt()
        return contentBounds(image, content, inset(meta.safeScreenBounds.top),
            inset(meta.screenHeight - meta.safeScreenBounds.bottom))
    }

    fun contentBounds(image: ArgbImage, bounds: PixelBox, topInset: Int = 0, bottomInset: Int = 0): PixelBox {
        val short = minOf(bounds.width, bounds.height)
        if (short < 160) return bounds
        val limit = minOf(bounds.height / 6, short / 5)
        val minBar = maxOf(2, short / 50)
        fun luminance(x: Int, y: Int): Int {
            val p = image.pixels[y * image.width + x]
            return (((p ushr 16) and 255) + ((p ushr 7) and 510) + (p and 255)) ushr 2
        }
        fun trim(start: Int, direction: Int, inset: Int): Int {
            // Compare adjacent scanlines. A panel edge confined to the centre
            // cannot masquerade as a toolbar across the display and both gutters.
            var best = 0
            for (i in minBar..limit) {
                val row = start + i * direction
                var seam = 0
                var flat = 0
                val ref = luminance(bounds.left + bounds.width / 8, row - direction)
                for (j in 0 until 40) {
                    val x = bounds.left + (2 * j + 1) * bounds.width / 80
                    val bar = luminance(x, row - direction)
                    val delta = luminance(x, row) - bar
                    // A toolbar can be darker than the page yet lighter than both gutters.
                    if (kotlin.math.abs(delta) >= 8) seam++
                    if (kotlin.math.abs(bar - ref) <= 10) flat++
                }
                if (seam < 30 || flat < 20) continue
                var controls = 0
                var background = 0
                // Sample several heights, avoiding the seam itself. A plain
                // black border without icons or text is not a control strip.
                for (dy in 1..7) {
                    var foreground = 0
                    for (j in 0 until 40) {
                        val x = bounds.left + (2 * j + 1) * bounds.width / 80
                        val v = luminance(x, start + direction * (dy * i / 8))
                        if (kotlin.math.abs(v - ref) >= 42) foreground++
                        if (kotlin.math.abs(v - ref) <= 12) background++
                    }
                    // A full-width stripe is a panel rule, not a row of icons.
                    if (foreground in 1..24) controls += foreground
                }
                val matchesInset = inset > 0 && kotlin.math.abs(i - inset) <= minBar / 3
                // A very shallow strip needs stronger evidence of a solid bar
                // background to avoid treating a textured panel border as UI.
                val minBackground = if (i < short / 25 && !matchesInset) 240 else 110
                if (background >= minBackground && (controls >= 3 || matchesInset)) best = i
            }
            return best
        }
        val top = trim(bounds.top, 1, topInset)
        val bottom = trim(bounds.bottom - 1, -1, bottomInset)
        val visible = bounds.copy(top = bounds.top + top, bottom = bounds.bottom - bottom)
        return GlowLettering.pageBounds(image, visible)
    }
}

/** Compare only across overlapping crops, never across adjacent lines of the same crop. */
internal fun isClippedTileFragment(part: PixelBox, tile: PixelBox, full: PixelBox, other: PixelBox): Boolean {
    val overlap = part.intersect(full) ?: return false
    if (overlap.width < .90f * part.width || overlap.height < .90f * part.height) return false
    val vertical = tile.top != other.top
    if (!vertical && tile.left == other.left) return false
    val thickness = if (vertical) full.width else full.height
    val narrow = if (vertical) part.width else part.height
    val length = if (vertical) full.height else full.width
    val clipped = if (vertical) part.height else part.width
    if (thickness <= 0 || narrow.toFloat() !in (.6f * thickness)..(1.25f * thickness) ||
        length < thickness * 1.6f || clipped >= length * .9f
    ) return false
    val tolerance = maxOf(2, (thickness * .2f).roundToInt())
    val extension = maxOf(3, (thickness * .45f).roundToInt())
    // The opposite crop must span the cut and show the same far end.
    fun crosses(start: Int, end: Int, from: Int, to: Int, edge: Int, otherEdge: Int): Boolean =
        edge > otherEdge && start in (edge - tolerance)..(edge + tolerance) &&
            from <= edge - extension && kotlin.math.abs(to - end) <= tolerance
    return if (vertical) {
        crosses(part.top, part.bottom, full.top, full.bottom, tile.top, other.top) ||
            crosses(-part.bottom, -part.top, -full.bottom, -full.top, -tile.bottom, -other.bottom)
    } else {
        crosses(part.left, part.right, full.left, full.right, tile.left, other.left) ||
            crosses(-part.right, -part.left, -full.right, -full.left, -tile.right, -other.right)
    }
}
