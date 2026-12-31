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
        val windows = planDetectionWindows(page, targetInputSize = fixedSize, topLeftPad = topLeftPad)
        val bubbleThreshold = minOf(config.scoreThreshold, config.ctdBlockScoreThreshold)
        val bubbleCandidates = mutableListOf<Candidate>()
        val lineCandidates = mutableListOf<Candidate>()
        for (window in windows) {
            checkOcrFrame(isStillValid)
            val input = fillLetterboxNchw(
                image, window, workspace,
                normalizationMode = config.detectorNormalization,
                channelOrder = config.detectorChannelOrder
            )
            checkOcrFrame(isStillValid)
            val output = runner.run(input, window.inputSize, tier.threadCount, lease)
            checkOcrFrame(isStillValid)
            for (i in 0 until output.count) {
                val score = output.scores[i]
                val threshold = if (output.classIds[i] == 1) bubbleThreshold else config.scoreThreshold
                if (!score.isFinite() || score < threshold) continue
                val box = mapInputBoxToFrame(
                    output.lefts[i], output.tops[i], output.rights[i], output.bottoms[i],
                    window, page
                ) ?: continue
                when (output.classIds[i]) {
                    0 -> lineCandidates += Candidate(box, score, output.extractMask(box, window))
                    1 -> bubbleCandidates += Candidate(box, score)
                }
            }
        }
        checkOcrFrame(isStillValid)
        val bubbles = bubbleCandidates.suppress(config.nmsIouThreshold).mapIndexed { id, item ->
            DetectorBubbleHint(id, item.box, item.score)
        }
        val rawLines = lineCandidates.suppress(config.nmsIouThreshold).map {
            DetectorLineHint(it.box, confidence = it.score, glyphMask = it.mask)
        }
        checkOcrFrame(isStillValid)
        val lines = if (script == OcrScript.KOREAN && config.detectorOutputMode == "dbnet" &&
            config.maxEdgeReOcrPerFrame > 0 && tier == ThermalTier.NORMAL) {
            GlowLettering.refine(image, page, rawLines, isStillValid)
        } else rawLines
        checkOcrFrame(isStillValid)
        lastTelemetry = B2DetectorTelemetry(
            windows.size, bubbles.size, lines.size, tier, (System.nanoTime() - start) / 1_000_000
        )
        ComicDetectorHints(bubbles, lines)
    }

    private data class Candidate(val box: PixelBox, val score: Float, val mask: Mask2D? = null)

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
        fun cell(offset: Int, pad: Float, size: Int) =
            (((offset + 0.5f) * window.scale + pad) * size / window.inputSize).toInt().coerceIn(0, size - 1)

        val xs = IntArray(box.width) { cell(box.left + it - window.cropBox.left, window.padX, maskWidth) }
        val alpha = ByteArray(box.width * box.height)
        var dest = 0
        for (y in box.top until box.bottom) {
            val row = cell(y - window.cropBox.top, window.padY, maskHeight) * maskWidth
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
