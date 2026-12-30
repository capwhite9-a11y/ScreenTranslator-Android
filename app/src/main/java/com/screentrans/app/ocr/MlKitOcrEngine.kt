package com.screentrans.app.ocr

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Point
import android.graphics.Rect
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.screentrans.app.inpaint.BubbleMaskDetector
import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.OcrBlockInfo
import com.screentrans.app.model.OcrElementInfo
import com.screentrans.app.model.OcrLineInfo
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.OcrTextBlock
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.Point2i
import com.screentrans.app.model.RegionDiagnostics
import com.screentrans.app.model.RegionRole
import com.screentrans.app.model.TextRegion
import com.screentrans.app.model.boxToPolygon
import java.lang.Character.UnicodeScript
import java.util.EnumMap
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

class MlKitOcrEngine : OcrEngine {
    /**
     * 最近一帧的原始识别器统计快照（在任何过滤、去重、分组之前采集），
     * 便于区分「识别器本身未输出」与「下游过滤/去重丢弃」。
     */
    data class LastOcrFrameStats(
        val frameId: Long,
        val script: OcrScript,
        val rawBlockCount: Int,
        val rawLineCount: Int,
        val rawPreview: String,
        val koreanSfxCandidates: Int = 0,
        val koreanSfxRecovered: Int = 0,
        val note: String = ""
    )

    @Volatile
    var lastFrameStats: LastOcrFrameStats? = null
        private set

    companion object {
        private const val MAX_REOCR_REGIONS = 5
        private const val REOCR_PADDING_PX = 10
        private const val REOCR_SCALE = 2
        private const val REOCR_SMALL_SCALE = 3
        private const val REOCR_SMALL_EDGE_PX = 28
        private const val REOCR_LOW_CONFIDENCE = 0.78f
        private const val REOCR_MIN_AREA_PX = 36L
        private const val REOCR_MAX_AREA_PX = 220_000L
        private const val REOCR_MAX_SIDE_PX = 1020
        private const val REOCR_MAX_SCALED_SIDE_PX = 1440
        private const val REOCR_BORDER_PAD_PX = 16

        /**
         * 判断英语/日文结尾是否存在疑似装饰符号（如 ♡）被误识为孤立 9/6 的信号，
         * 供有界局部复识优先选中；不会匹配 "Room 9"、"at 9"、"3.9"、"02" 等正常数字。
         */
        internal fun hasTrailingAsciiPunctConfusion(text: String): Boolean {
            if (text.length < 2) return false
            val hasJapaneseKana = text.codePoints().anyMatch {
                val s = UnicodeScript.of(it)
                s == UnicodeScript.HIRAGANA || s == UnicodeScript.KATAKANA
            }
            if (hasJapaneseKana) {
                val tail = text.takeLast(2)
                return (tail.last() in '0'..'9') ||
                    (tail.last() == '.' && tail.first() in '0'..'9') ||
                    (tail.last() == '!' || tail.last() == '?' || tail.last() == '9')
            }
            val last = text.last()
            if (last == '9' || last == '6') {
                val before = text.dropLast(1)
                val followsEllipsis = before.endsWith("…") || before.endsWith("..")
                if (followsEllipsis) {
                    val prefix = before.trimEnd('.', '…')
                    if (prefix.isNotEmpty() && !prefix.last().isDigit() && !prefix.last().isWhitespace()) {
                        return true
                    }
                }
            }
            return false
        }

        internal fun computeSafeClusterCrop(
            region: TextRegion,
            neighbors: List<PixelBox>,
            frameWidth: Int,
            frameHeight: Int,
            bubbleBounds: PixelBox? = null
        ): PixelBox? {
            val b = region.sourceBoundsInFrame
            val avgColW = region.columnBoxesInOrder.map { it.width }.average().takeIf { !it.isNaN() }
                ?: b.width.toDouble()
            val isVertical = region.orientation == TextOrientation.VERTICAL
            // 竖排上下留出 1+ 字高安全边距以补全被截断的首字与尾标点，同时严格裁切避免带入相邻气泡
            val padX = if (isVertical) {
                (avgColW * 0.55).toInt().coerceIn(18, 48)
            } else {
                (avgColW * 0.35).toInt().coerceIn(14, 40)
            }
            val padY = if (isVertical) {
                (avgColW * 1.15).toInt().coerceIn(28, 64)
            } else {
                (avgColW * 0.45).toInt().coerceIn(14, 36)
            }
            var left = (b.left - padX).coerceAtLeast(0)
            var top = (b.top - padY).coerceAtLeast(0)
            var right = (b.right + padX).coerceAtMost(frameWidth)
            var bottom = (b.bottom + padY).coerceAtMost(frameHeight)

            if (bubbleBounds != null && !bubbleBounds.isEmpty) {
                left = minOf(left, bubbleBounds.left - 4).coerceAtLeast(0)
                top = minOf(top, bubbleBounds.top - 4).coerceAtLeast(0)
                right = maxOf(right, bubbleBounds.right + 4).coerceAtMost(frameWidth)
                bottom = maxOf(bottom, bubbleBounds.bottom + 4).coerceAtMost(frameHeight)
            }

            // 防止扩框带入相邻气泡文字
            for (nb in neighbors) {
                if (nb.isEmpty) continue
                // No rectangular crop can retain the source and exclude an overlapping neighbor.
                if (nb.left < b.right && nb.right > b.left && nb.top < b.bottom && nb.bottom > b.top) return null
                val vOverlap = minOf(bottom, nb.bottom) - maxOf(top, nb.top)
                if (vOverlap > 0) {
                    if (nb.right <= b.left && nb.right > left) {
                        left = maxOf(left, (nb.right + 2).coerceAtMost(b.left))
                    }
                    if (nb.left >= b.right && nb.left < right) {
                        right = minOf(right, (nb.left - 2).coerceAtLeast(b.right))
                    }
                }
                val hOverlap = minOf(right, nb.right) - maxOf(left, nb.left)
                if (hOverlap > 0) {
                    if (nb.bottom <= b.top && nb.bottom > top) {
                        top = maxOf(top, (nb.bottom + 2).coerceAtMost(b.top))
                    }
                    if (nb.top >= b.bottom && nb.top < bottom) {
                        bottom = minOf(bottom, (nb.top - 2).coerceAtLeast(b.bottom))
                    }
                }
            }
            return if (right - left >= 8 && bottom - top >= 8) PixelBox(left, top, right, bottom) else null
        }
    }

    private val recognizers = EnumMap<OcrScript, TextRecognizer>(OcrScript::class.java)
    private val directExecutor = Executor { it.run() }
    private var closed = false

    override suspend fun recognize(bitmap: Bitmap, script: OcrScript): List<OcrTextBlock> =
        withContext(Dispatchers.Default) {
            require(!bitmap.isRecycled) { "无法识别已回收的位图" }
            bitmap.withReadablePixels { image ->
                val visionText = process(image, script).awaitText()
                ensureActive()
                val blocks = mutableListOf<OcrTextBlock>()
                for (block in visionText.textBlocks) {
                    val lines = block.lines
                    // ML Kit 有时已按从左到右拼接竖排块，保留各列坐标供合并器重排。
                    val split = script == OcrScript.JAPANESE && lines.size > 1 && lines.count { line ->
                        val box = line.boundingBox ?: return@count false
                        TextBlockMerger.hasVerticalAspect(box.width(), box.height())
                    } > lines.size / 2
                    if (split && lines.all { it.boundingBox != null || it.text.isBlank() }) {
                        for (line in lines) {
                            val box = line.boundingBox ?: continue
                            blocks.add(OcrTextBlock(blocks.size, line.text, box))
                        }
                    } else {
                        // 缺少有效行的坐标时保留原块，避免无声丢字。
                        val box = block.boundingBox ?: continue
                        blocks.add(OcrTextBlock(blocks.size, block.text, box, lines.size.coerceAtLeast(1)))
                    }
                }

                TextBlockMerger.merge(blocks, image.width, image.height, script).map { block ->
                    ensureActive()
                    val (background, foreground) = BackgroundColorSampler.sampleColors(image, block.boundingBox)
                    block.copy(backgroundColor = background, textColor = foreground)
                }
            }
        }

    /**
     * 结构化 OCR 识别：保留 TextBlock → Line → Element 层级、四角多边形与置信度，
     * 对少量小字/低置信度局部执行 2× 放大复识，再通过像素级气泡边框防串译分组输出 [TextRegion]。
     */
    suspend fun recognizeStructured(
        bitmap: Bitmap,
        meta: FrameCaptureMetadata,
        script: OcrScript
    ): List<TextRegion> = withContext(Dispatchers.Default) {
        require(!bitmap.isRecycled) { "无法识别已回收的位图" }
        bitmap.withReadablePixels { image ->
            val visionText = process(image, script).awaitText()
            ensureActive()

            // 在任何过滤、去重、分组之前采集原始识别器输出统计
            val rawBlockCount = visionText.textBlocks.size
            val rawLineCount = visionText.textBlocks.sumOf { it.lines.size.coerceAtLeast(1) }
            val rawPreview = visionText.textBlocks.take(6).joinToString(" | ") {
                it.text.replace('\n', ' ').trim().take(40)
            }

            val argbImage = ArgbImage.fromAndroidBitmap(image)
            val extractedBlocks = extractStructuredBlocks(visionText, script).toMutableList()
            val lineReOcrCount = if (extractedBlocks.isNotEmpty()) {
                refineSmallOrLowConfidenceLines(image, extractedBlocks, script)
            } else {
                0
            }
            ensureActive()

            val initialGrouped = if (extractedBlocks.isNotEmpty()) {
                TextBlockMerger.groupStructuredBlocks(
                    blocks = extractedBlocks,
                    frameId = meta.frameId,
                    screenWidth = image.width,
                    screenHeight = image.height,
                    script = script,
                    image = argbImage,
                    rawRecognizerLineCount = rawLineCount
                )
            } else {
                emptyList()
            }

            val remainingBudget = (MAX_REOCR_REGIONS - lineReOcrCount).coerceAtLeast(0)
            val refinedGrouped = if (initialGrouped.isNotEmpty()) {
                refineSuspectClusters(
                    image = image,
                    argbImage = argbImage,
                    regions = initialGrouped,
                    meta = meta,
                    script = script,
                    budget = remainingBudget,
                    rawLineCount = rawLineCount
                )
            } else {
                initialGrouped
            }

            // 韩语（含英文）模式下，仅对少量未被覆盖的「高饱和彩色前景 + 白描边」疑似效果字候选做局部色度分离与倾斜校正复识
            var koreanSfxCandidates = 0
            var koreanSfxRecovered = 0
            val combined = if (script == OcrScript.KOREAN) {
                val (sfxRegions, candCount) = recoverKoreanSfxRegions(
                    argbImage = argbImage,
                    existingRegions = refinedGrouped,
                    meta = meta,
                    rawLineCount = rawLineCount
                )
                koreanSfxCandidates = candCount
                koreanSfxRecovered = sfxRegions.size
                if (sfxRegions.isEmpty()) refinedGrouped else refinedGrouped + sfxRegions
            } else {
                refinedGrouped
            }

            lastFrameStats = LastOcrFrameStats(
                frameId = meta.frameId,
                script = script,
                rawBlockCount = rawBlockCount,
                rawLineCount = rawLineCount,
                rawPreview = rawPreview,
                koreanSfxCandidates = koreanSfxCandidates,
                koreanSfxRecovered = koreanSfxRecovered,
                note = "blocks=$rawBlockCount,lines=$rawLineCount,grouped=${refinedGrouped.size},koSfxCand=$koreanSfxCandidates,koSfxRec=$koreanSfxRecovered"
            )

            if (combined.isEmpty()) return@withReadablePixels emptyList()

            combined.map { region ->
                ensureActive()
                val (background, foreground) = BackgroundColorSampler.sampleColors(
                    image,
                    region.sourceBoundsInFrame.toAndroidRect()
                )
                val existingDiag = region.diagnostics ?: RegionDiagnostics(rawRecognizerLineCount = rawLineCount)
                val updatedDiag = if (existingDiag.rawRecognizerLineCount == 0 && rawLineCount > 0) {
                    existingDiag.copy(rawRecognizerLineCount = rawLineCount)
                } else {
                    existingDiag
                }
                region.copy(
                    estimatedBgColor = background,
                    estimatedTextColor = foreground,
                    diagnostics = updatedDiag
                )
            }
        }
    }

    private fun extractStructuredBlocks(visionText: Text, script: OcrScript): List<OcrBlockInfo> {
        val result = mutableListOf<OcrBlockInfo>()
        for (block in visionText.textBlocks) {
            val mlLines = block.lines
            val lineInfos = mlLines.mapNotNull { line ->
                val rect = line.boundingBox ?: return@mapNotNull null
                val box = PixelBox.fromAndroidRect(rect)
                if (box.isEmpty) return@mapNotNull null
                val elements = line.elements.mapNotNull { elem ->
                    val elemRect = elem.boundingBox ?: return@mapNotNull null
                    val elemBox = PixelBox.fromAndroidRect(elemRect)
                    if (elemBox.isEmpty) return@mapNotNull null
                    OcrElementInfo(
                        text = elem.text,
                        box = elemBox,
                        polygon = cornerPointsToPolygon(elem.cornerPoints, elemBox),
                        confidence = normalizeConfidence(elem.confidence)
                    )
                }
                val lineConfidence = normalizeConfidence(line.confidence)
                    ?: averageConfidence(elements.mapNotNull { it.confidence })
                OcrLineInfo(
                    text = line.text,
                    box = box,
                    polygon = cornerPointsToPolygon(line.cornerPoints, box),
                    confidence = lineConfidence,
                    elements = elements
                )
            }

            // 日语竖排多列 TextBlock 保持按 Line 粒度提取，保留各列独立几何与顺序供分组器处理；
            // 若仅两列且其中一列较短导致高宽比不足 1.35，只要左右不重叠同样按列拆分。
            val vertLineCount = mlLines.count { line ->
                val box = line.boundingBox ?: return@count false
                TextBlockMerger.hasVerticalAspect(box.width(), box.height())
            }
            val sideBySideVertical = script == OcrScript.JAPANESE && mlLines.size >= 2 && vertLineCount >= 1 &&
                mlLines.zipWithNext().all { (a, b) ->
                    val ba = a.boundingBox ?: return@all false
                    val bb = b.boundingBox ?: return@all false
                    val hOverlap = minOf(ba.right, bb.right) - maxOf(ba.left, bb.left)
                    hOverlap < 0.30 * minOf(ba.width(), bb.width())
                }
            val splitVertical = (script == OcrScript.JAPANESE && mlLines.size > 1 && vertLineCount > mlLines.size / 2) ||
                sideBySideVertical

            if (splitVertical && mlLines.all { it.boundingBox != null || it.text.isBlank() } && lineInfos.isNotEmpty()) {
                for (lineInfo in lineInfos) {
                    result.add(
                        OcrBlockInfo(
                            id = result.size,
                            text = lineInfo.text,
                            box = lineInfo.box,
                            polygon = lineInfo.polygon,
                            lines = listOf(lineInfo),
                            confidence = lineInfo.confidence
                        )
                    )
                }
            } else {
                val rect = block.boundingBox ?: continue
                val box = PixelBox.fromAndroidRect(rect)
                if (box.isEmpty) continue
                val blockConfidence = averageConfidence(lineInfos.mapNotNull { it.confidence })
                result.add(
                    OcrBlockInfo(
                        id = result.size,
                        text = block.text,
                        box = box,
                        polygon = cornerPointsToPolygon(block.cornerPoints, box),
                        lines = lineInfos,
                        confidence = blockConfidence
                    )
                )
            }
        }
        return result
    }

    private data class ReOcrCandidate(
        val blockIndex: Int,
        val lineIndex: Int,
        val box: PixelBox,
        val text: String,
        val confidence: Float?
    )

    /**
     * 受控局部 2× 放大复识：最多对 3 个面积适中且过小（最小边 < 20px）或低置信度（< 0.65f）的行
     * 裁剪留 6px 边距并 2× 放大复跑 ML Kit；仅当复识文本更完整且非空时更新，并在 finally 回收临时位图。
     */
    private suspend fun refineSmallOrLowConfidenceLines(
        image: Bitmap,
        blocks: MutableList<OcrBlockInfo>,
        script: OcrScript
    ): Int {
        val candidates = mutableListOf<ReOcrCandidate>()
        for (blockIndex in blocks.indices) {
            val block = blocks[blockIndex]
            if (block.lines.isNotEmpty()) {
                for (lineIndex in block.lines.indices) {
                    val line = block.lines[lineIndex]
                    if (qualifiesForReOcr(line.box, line.confidence, line.text)) {
                        candidates.add(ReOcrCandidate(blockIndex, lineIndex, line.box, line.text, line.confidence))
                    }
                }
            } else if (qualifiesForReOcr(block.box, block.confidence, block.text)) {
                candidates.add(ReOcrCandidate(blockIndex, -1, block.box, block.text, block.confidence))
            }
        }
        if (candidates.isEmpty()) return 0

        val selected = candidates.sortedWith(
            compareBy<ReOcrCandidate> { it.confidence ?: 1f }
                .thenBy { minOf(it.box.width, it.box.height) }
        ).take(MAX_REOCR_REGIONS)

        var executed = 0
        for (candidate in selected) {
            currentCoroutineContext().ensureActive()
            executed++
            val cropLeft = (candidate.box.left - REOCR_PADDING_PX).coerceAtLeast(0)
            val cropTop = (candidate.box.top - REOCR_PADDING_PX).coerceAtLeast(0)
            val cropRight = (candidate.box.right + REOCR_PADDING_PX).coerceAtMost(image.width)
            val cropBottom = (candidate.box.bottom + REOCR_PADDING_PX).coerceAtMost(image.height)
            val cropWidth = cropRight - cropLeft
            val cropHeight = cropBottom - cropTop
            if (cropWidth < 4 || cropHeight < 4) continue

            var cropped: Bitmap? = null
            var scaled: Bitmap? = null
            try {
                cropped = Bitmap.createBitmap(image, cropLeft, cropTop, cropWidth, cropHeight)
                scaled = Bitmap.createScaledBitmap(
                    cropped,
                    cropWidth * REOCR_SCALE,
                    cropHeight * REOCR_SCALE,
                    true
                )
                val reOcrText = process(scaled, script).awaitText()
                currentCoroutineContext().ensureActive()

                val targetInScaled = PixelBox(
                    left = ((candidate.box.left - cropLeft) * REOCR_SCALE - 4).coerceAtLeast(0),
                    top = ((candidate.box.top - cropTop) * REOCR_SCALE - 4).coerceAtLeast(0),
                    right = ((candidate.box.right - cropLeft) * REOCR_SCALE + 4).coerceAtMost(scaled.width),
                    bottom = ((candidate.box.bottom - cropTop) * REOCR_SCALE + 4).coerceAtMost(scaled.height)
                )
                val (refinedText, refinedConf) = extractBestCropText(
                    visionText = reOcrText,
                    targetInScaled = targetInScaled,
                    verticalTarget = TextBlockMerger.hasVerticalAspect(candidate.box.width, candidate.box.height),
                    script = script
                )

                if (isBetterReOcrResult(candidate.text, candidate.confidence, refinedText, refinedConf)) {
                    applyRefinedLineText(blocks, candidate, refinedText, refinedConf)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // 单次局部复识失败时保持原识别结果，不影响整帧输出。
            } finally {
                if (scaled != null && scaled !== cropped && !scaled.isRecycled) {
                    scaled.recycle()
                }
                if (cropped != null && !cropped.isRecycled) {
                    cropped.recycle()
                }
            }
        }
        return executed
    }

    /**
     * 可疑文字簇（低置信度、窄列、稀疏残字或边缘截断）局部扩框 2× 放大复识：
     * - 扩框严格裁切避免侵入相邻气泡；
     * - 添加中性底色留白边界减少边缘首尾假名漏字；
     * - 受总预算限制并响应协程取消，绝不阻塞 P0-A 快速清层路径。
     */
    private suspend fun refineSuspectClusters(
        image: Bitmap,
        argbImage: ArgbImage,
        regions: List<TextRegion>,
        meta: FrameCaptureMetadata,
        script: OcrScript,
        budget: Int,
        rawLineCount: Int
    ): List<TextRegion> {
        val candidates = regions.indices.filter { idx ->
            withinClusterLimits(regions[idx].sourceBoundsInFrame)
        }.sortedWith(
            compareByDescending<Int> { isSuspectCluster(regions[it]) }
                .thenBy { regions[it].confidence ?: 0.85f }
                .thenBy { regions[it].mergedSourceText.count { ch -> !ch.isWhitespace() } }
        ).take(MAX_REOCR_REGIONS)

        val mutable = regions.toMutableList()
        var remaining = budget
        for (idx in candidates) {
            currentCoroutineContext().ensureActive()
            val original = mutable[idx]
            val box = original.sourceBoundsInFrame
            val neighbors = mutable.filterIndexed { i, _ -> i != idx }.map { it.sourceBoundsInFrame }
            val (bgColor, _) = BackgroundColorSampler.sampleColors(image, box.toAndroidRect())
            val bubble = BubbleMaskDetector.detect(argbImage, original, null, neighbors)
                .takeIf { it.kind.name in setOf("SOLID_BUBBLE", "LIGHT_GRADIENT") }
            val bounds = bubble?.bubbleBounds
            val mask = bubble?.erodedMask
            val dark = 299 * ((bgColor shr 16) and 255) + 587 * ((bgColor shr 8) and 255) +
                114 * (bgColor and 255) < 128000
            fun inkRatio(lines: List<PixelBox>): Float {
                if (mask == null || bounds == null) return original.unrecognizedInkRatio
                return BubbleMaskDetector.computeUnrecognizedInkRatio(argbImage, mask, lines, bgColor, dark)
            }
            val region = original.copy(unrecognizedInkRatio = inkRatio(original.sourceLineBoxesInFrame))
            mutable[idx] = region
            val avgColW = region.columnBoxesInOrder.map { it.width }.average().takeIf { !it.isNaN() }
                ?: box.width.toDouble()
            val edgeGapRight = if (bounds != null) bounds.right - box.right else 0
            val edgeGapLeft = if (bounds != null) box.left - bounds.left else 0
            val extendsBeyondText = bounds != null && maxOf(
                edgeGapLeft, box.top - bounds.top,
                edgeGapRight, bounds.bottom - box.bottom
            ) >= 8
            val possibleMissingEdgeColumn = region.orientation == TextOrientation.VERTICAL &&
                bounds != null &&
                maxOf(edgeGapRight, edgeGapLeft) >= (avgColW * 0.75).toInt().coerceAtLeast(16)
            val missingInk = extendsBeyondText && mask != null &&
                (region.unrecognizedInkRatio >= 0.01f || (possibleMissingEdgeColumn && region.unrecognizedInkRatio >= 0.004f))
            if (remaining <= 0 || (!missingInk && !isSuspectCluster(region))) continue
            val cropBox = computeSafeClusterCrop(region, neighbors, image.width, image.height, bounds) ?: continue
            currentCoroutineContext().ensureActive()
            remaining--

            var cropped: Bitmap? = null
            var scaled: Bitmap? = null
            var padded: Bitmap? = null
            try {
                cropped = Bitmap.createBitmap(image, cropBox.left, cropBox.top, cropBox.width, cropBox.height)
                val minColDim = region.columnBoxesInOrder.minOfOrNull { minOf(it.width, it.height) }
                    ?: minOf(region.sourceBoundsInFrame.width, region.sourceBoundsInFrame.height)
                val upscale = if (minColDim < REOCR_SMALL_EDGE_PX) REOCR_SMALL_SCALE else REOCR_SCALE
                val targetW = (cropBox.width * upscale).coerceAtMost(REOCR_MAX_SCALED_SIDE_PX)
                val targetH = (cropBox.height * upscale).coerceAtMost(REOCR_MAX_SCALED_SIDE_PX)
                val scaleX = targetW.toFloat() / cropBox.width.toFloat()
                val scaleY = targetH.toFloat() / cropBox.height.toFloat()
                scaled = Bitmap.createScaledBitmap(cropped, targetW, targetH, true)

                val pad = REOCR_BORDER_PAD_PX
                padded = Bitmap.createBitmap(targetW + pad * 2, targetH + pad * 2, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(padded)
                canvas.drawColor(bgColor or 0xFF000000.toInt())
                canvas.drawBitmap(scaled, null, Rect(pad, pad, pad + targetW, pad + targetH), null)

                val reOcrVision = process(padded, script).awaitText()
                currentCoroutineContext().ensureActive()
                val mappedBlocks = mapCropBlocksToFrame(
                    blocks = extractStructuredBlocks(reOcrVision, script),
                    cropBox = cropBox,
                    padPx = pad,
                    scaleX = scaleX,
                    scaleY = scaleY,
                    frameWidth = image.width,
                    frameHeight = image.height
                )
                if (mappedBlocks.isEmpty()) {
                    mutable[idx] = region.copy(reOcrAttempted = true, reOcrImproved = false)
                    continue
                }
                val reGrouped = TextBlockMerger.groupStructuredBlocks(
                    blocks = mappedBlocks,
                    frameId = meta.frameId,
                    screenWidth = image.width,
                    screenHeight = image.height,
                    script = script,
                    image = argbImage,
                    rawRecognizerLineCount = rawLineCount
                )
                val best = selectBestReGroupedCluster(region, reGrouped, script)
                val baseDiag = region.diagnostics ?: RegionDiagnostics(rawRecognizerLineCount = rawLineCount)
                if (best != null && isBetterCluster(region, best)) {
                    val noteSuffix = "reOcr=improved(cols=${best.columnBoxesInOrder.size},edgeGapR=$edgeGapRight,edgeGapL=$edgeGapLeft)"
                    val mergedNote = listOf(baseDiag.mergeDecisionNote, noteSuffix)
                        .filter { it.isNotBlank() }.joinToString("; ")
                    mutable[idx] = region.copy(
                        rawOcrText = best.rawOcrText,
                        mergedSourceText = best.mergedSourceText,
                        sourceBoundsInFrame = best.sourceBoundsInFrame,
                        sourcePolygonInFrame = best.sourcePolygonInFrame,
                        orientation = best.orientation,
                        confidence = best.confidence ?: region.confidence,
                        sourceLineBoxesInFrame = best.sourceLineBoxesInFrame,
                        columnBoxesInOrder = best.columnBoxesInOrder,
                        columnTextsInOrder = best.columnTextsInOrder,
                        unrecognizedInkRatio = inkRatio(best.sourceLineBoxesInFrame),
                        reOcrAttempted = true,
                        reOcrImproved = true,
                        diagnostics = baseDiag.copy(
                            rawRecognizerLineCount = rawLineCount,
                            mergeDecisionNote = mergedNote
                        )
                    )
                } else {
                    val mergedNote = listOf(baseDiag.mergeDecisionNote, "reOcr=kept_original")
                        .filter { it.isNotBlank() }.joinToString("; ")
                    mutable[idx] = region.copy(
                        reOcrAttempted = true,
                        reOcrImproved = false,
                        diagnostics = baseDiag.copy(
                            rawRecognizerLineCount = rawLineCount,
                            mergeDecisionNote = mergedNote
                        )
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                mutable[idx] = region.copy(reOcrAttempted = true, reOcrImproved = false)
            } finally {
                if (padded != null && !padded.isRecycled) padded.recycle()
                if (scaled != null && scaled !== cropped && !scaled.isRecycled) scaled.recycle()
                if (cropped != null && cropped !== image && !cropped.isRecycled) cropped.recycle()
            }
        }
        return mutable
    }

    /**
     * 当气泡级安全裁图复识把同气泡中漏掉的最右/最左竖列单独识别为另一个分组时，
     * 在保持「从右到左、列内从上到下」严格顺序的前提下合并回该气泡。
     */
    private fun selectBestReGroupedCluster(
        original: TextRegion,
        reGrouped: List<TextRegion>,
        script: OcrScript
    ): TextRegion? {
        if (reGrouped.isEmpty()) return null
        if (reGrouped.size == 1) return reGrouped.single()
        if (original.orientation == TextOrientation.VERTICAL &&
            (script == OcrScript.JAPANESE || script == OcrScript.CHINESE)
        ) {
            val vertGroups = reGrouped.filter { it.orientation == TextOrientation.VERTICAL }
            if (vertGroups.size >= 2) {
                val orderedCols = vertGroups.flatMap { group ->
                    group.columnBoxesInOrder.mapIndexed { i, colBox ->
                        colBox to (group.columnTextsInOrder.getOrNull(i) ?: "")
                    }
                }.sortedWith(
                    compareByDescending<Pair<PixelBox, String>> { it.first.centerX }
                        .thenBy { it.first.top }
                )
                val unionBox = orderedCols.map { it.first }.reduce { acc, b -> acc.union(b) }
                val mergedText = orderedCols.joinToString("") { it.second }
                val rawText = orderedCols.joinToString("\n") { it.second }
                val avgConf = averageConfidence(vertGroups.mapNotNull { it.confidence })
                return vertGroups.first().copy(
                    rawOcrText = rawText,
                    mergedSourceText = mergedText,
                    sourceBoundsInFrame = unionBox,
                    sourcePolygonInFrame = boxToPolygon(unionBox),
                    orientation = TextOrientation.VERTICAL,
                    confidence = avgConf,
                    sourceLineBoxesInFrame = orderedCols.map { it.first },
                    columnBoxesInOrder = orderedCols.map { it.first },
                    columnTextsInOrder = orderedCols.map { it.second }
                )
            }
        }
        return reGrouped.maxByOrNull { clusterQualityScore(it) }
    }

    /**
     * 针对韩语（含英文）模式下的彩色描边、倾斜韩文效果字做受控候选复识：
     * - 最多检测 [KoreanSfxPreprocessor.MAX_CANDIDATES] 个未被现有 OCR 框覆盖的高饱和+白描边候选；
     * - 绝不重复运行整页 OCR；
     * - 每个候选按「2× 色度分离（黑字白底）→ 倾斜校正」顺序探测，命中韩文立即早停；
     * - 即使无法安全擦除原画，也以 [RegionRole.SFX_OR_DISPLAY] 返回以便全文视图显示译文与保留原因。
     */
    private suspend fun recoverKoreanSfxRegions(
        argbImage: ArgbImage,
        existingRegions: List<TextRegion>,
        meta: FrameCaptureMetadata,
        rawLineCount: Int
    ): Pair<List<TextRegion>, Int> {
        val existingBoxes = existingRegions.map { it.sourceBoundsInFrame }
        val candidates = KoreanSfxPreprocessor.detectCandidates(
            image = argbImage,
            existingBoxes = existingBoxes,
            maxCandidates = KoreanSfxPreprocessor.MAX_CANDIDATES,
            excludeUiMargins = true
        )
        if (candidates.isEmpty()) return emptyList<TextRegion>() to 0

        val recovered = mutableListOf<TextRegion>()
        var nextIndex = existingRegions.size

        for (candidate in candidates) {
            currentCoroutineContext().ensureActive()
            val variants = KoreanSfxPreprocessor.buildPreprocessedVariants(
                image = argbImage,
                candidate = candidate,
                includeFallbackTilts = true
            )
            var bestText = ""
            var bestConf: Float? = null
            var bestVariantLabel = ""
            var bestAngleDeg = 0.0

            for (variant in variants) {
                currentCoroutineContext().ensureActive()
                var variantBitmap: Bitmap? = null
                try {
                    variantBitmap = variant.image.toAndroidBitmap()
                    val visionText = process(variantBitmap, OcrScript.KOREAN).awaitText()
                    currentCoroutineContext().ensureActive()
                    val lines = visionText.textBlocks.flatMap { it.lines }
                    val candidateText = joinSmartText(
                        if (lines.isNotEmpty()) lines.map { it.text } else listOf(visionText.text)
                    ).trim()
                    if (candidateText.isEmpty()) continue
                    val candidateConf = averageConfidence(lines.mapNotNull { normalizeConfidence(it.confidence) })
                    val hasHangul = KoreanSfxPreprocessor.containsHangul(candidateText)
                    val bestHasHangul = KoreanSfxPreprocessor.containsHangul(bestText)
                    val better = when {
                        bestText.isEmpty() -> hasHangul || (candidateText.length >= 2 && (candidateConf ?: 0f) >= 0.55f)
                        hasHangul && !bestHasHangul -> true
                        hasHangul == bestHasHangul ->
                            candidateText.count { !it.isWhitespace() } > bestText.count { !it.isWhitespace() } ||
                                (candidateText.length == bestText.length && (candidateConf ?: 0f) > (bestConf ?: 0f) + 0.08f)
                        else -> false
                    }
                    if (better) {
                        bestText = candidateText
                        bestConf = candidateConf
                        bestVariantLabel = variant.label
                        bestAngleDeg = variant.angleDeg
                        if (hasHangul && (candidateConf ?: 0f) >= 0.72f) break
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    // 单个候选变体失败时继续下一变体，不中断整帧识别
                } finally {
                    if (variantBitmap != null && !variantBitmap.isRecycled) {
                        variantBitmap.recycle()
                    }
                }
            }

            if (bestText.isBlank()) continue
            if (!KoreanSfxPreprocessor.containsHangul(bestText) && bestText.count { it.isLetter() } < 2) continue

            val scriptInfo = KoreanSfxPreprocessor.classifyRegionScript(bestText)
            val note = buildString {
                append("korean_sfx_recovered; variant=").append(bestVariantLabel)
                append("; angle=").append(bestAngleDeg.toInt()).append('d')
                append("; halo=").append("%.2f".format(candidate.whiteHaloContactRatio))
                append("; hue=").append(candidate.dominantHueDeg.toInt()).append('d')
                append("; ").append(scriptInfo.note)
                append("; role=SFX_OR_DISPLAY")
            }

            recovered.add(
                TextRegion(
                    regionId = "f${meta.frameId}_r${nextIndex++}",
                    frameId = meta.frameId,
                    rawOcrText = bestText,
                    mergedSourceText = bestText,
                    sourceBoundsInFrame = candidate.box,
                    sourcePolygonInFrame = boxToPolygon(candidate.box),
                    orientation = TextOrientation.HORIZONTAL,
                    role = RegionRole.SFX_OR_DISPLAY,
                    confidence = bestConf,
                    sourceLineBoxesInFrame = listOf(candidate.box),
                    columnBoxesInOrder = listOf(candidate.box),
                    columnTextsInOrder = listOf(bestText),
                    reOcrAttempted = true,
                    reOcrImproved = true,
                    diagnostics = RegionDiagnostics(
                        rawRecognizerLineCount = rawLineCount,
                        mergeDecisionNote = note
                    )
                )
            )
        }
        return recovered to candidates.size
    }

    private fun withinClusterLimits(box: PixelBox): Boolean {
        if (box.isEmpty) return false
        val area = box.width.toLong() * box.height.toLong()
        if (area !in REOCR_MIN_AREA_PX..REOCR_MAX_AREA_PX) return false
        return maxOf(box.width, box.height) <= REOCR_MAX_SIDE_PX
    }

    private fun isSuspectCluster(region: TextRegion): Boolean {
        val box = region.sourceBoundsInFrame
        if (region.confidence != null && region.confidence < REOCR_LOW_CONFIDENCE) return true
        val minColDim = region.columnBoxesInOrder.minOfOrNull { minOf(it.width, it.height) }
            ?: minOf(box.width, box.height)
        if (minColDim < REOCR_SMALL_EDGE_PX) return true
        val trimmed = region.mergedSourceText.trim()
        val textLen = trimmed.count { !it.isWhitespace() }
        // 竖排过短残字或高框低字密（常见于首尾字漏识）
        if (region.orientation == TextOrientation.VERTICAL && (textLen <= 3 || (textLen <= 5 && box.height >= 120))) {
            return true
        }
        // 通用文字体系异常信号：日文假名/英文省略号结尾紧跟孤立 ASCII 数字（常见于 ？/！/♡ 被误识为 9./1./9）
        if (hasTrailingAsciiPunctConfusion(trimmed)) return true
        return false
    }

    private fun mapCropBlocksToFrame(
        blocks: List<OcrBlockInfo>,
        cropBox: PixelBox,
        padPx: Int,
        scaleX: Float,
        scaleY: Float,
        frameWidth: Int,
        frameHeight: Int
    ): List<OcrBlockInfo> {
        fun mapX(x: Int): Int = (cropBox.left + ((x - padPx) / scaleX)).toInt().coerceIn(0, frameWidth)
        fun mapY(y: Int): Int = (cropBox.top + ((y - padPx) / scaleY)).toInt().coerceIn(0, frameHeight)
        fun mapBox(box: PixelBox): PixelBox? {
            val l = mapX(box.left)
            val t = mapY(box.top)
            val r = mapX(box.right)
            val b = mapY(box.bottom)
            return if (r > l && b > t) PixelBox(l, t, r, b) else null
        }
        fun mapPoly(poly: List<Point2i>, fallback: PixelBox): List<Point2i> =
            if (poly.size < 3) boxToPolygon(fallback) else poly.map { Point2i(mapX(it.x), mapY(it.y)) }

        return blocks.mapNotNull { block ->
            val mappedBox = mapBox(block.box) ?: return@mapNotNull null
            val mappedLines = block.lines.mapNotNull { line ->
                val lBox = mapBox(line.box) ?: return@mapNotNull null
                val lElems = line.elements.mapNotNull { elem ->
                    val eBox = mapBox(elem.box) ?: return@mapNotNull null
                    elem.copy(box = eBox, polygon = mapPoly(elem.polygon, eBox))
                }
                line.copy(box = lBox, polygon = mapPoly(line.polygon, lBox), elements = lElems)
            }
            block.copy(
                box = mappedBox,
                polygon = mapPoly(block.polygon, mappedBox),
                lines = mappedLines
            )
        }
    }

    private fun clusterQualityScore(region: TextRegion): Double {
        val text = region.mergedSourceText.trim()
        val cjkCount = text.codePoints().filter { isCjkChar(it) }.count().toDouble()
        val nonWsCount = text.count { !it.isWhitespace() }.toDouble()
        val conf = (region.confidence ?: 0.7f).toDouble()
        return cjkCount * 1.4 + nonWsCount * 0.6 + conf * 4.0
    }

    private fun isBetterCluster(original: TextRegion, candidate: TextRegion): Boolean {
        val origText = original.mergedSourceText.trim()
        val candText = candidate.mergedSourceText.trim()
        if (candText.isEmpty() || candText == origText) return false
        val origLen = origText.count { !it.isWhitespace() }
        val candLen = candText.count { !it.isWhitespace() }
        if (candLen == 0) return false
        if (origLen > 0 && candLen > maxOf(origLen * 3, origLen + 14)) return false
        val steepDrop = original.confidence != null && candidate.confidence != null &&
            candidate.confidence + 0.18f < original.confidence
        if (steepDrop) return false
        return clusterQualityScore(candidate) > clusterQualityScore(original) + 0.5
    }

    private fun qualifiesForReOcr(box: PixelBox, confidence: Float?, text: String): Boolean {
        if (text.isBlank() || box.isEmpty) return false
        val minEdge = minOf(box.width, box.height)
        val maxEdge = maxOf(box.width, box.height)
        if (maxEdge > REOCR_MAX_SIDE_PX) return false
        val area = box.width.toLong() * box.height.toLong()
        if (area !in REOCR_MIN_AREA_PX..REOCR_MAX_AREA_PX) return false
        return minEdge < REOCR_SMALL_EDGE_PX || (confidence != null && confidence < REOCR_LOW_CONFIDENCE)
    }

    private fun extractBestCropText(
        visionText: Text,
        targetInScaled: PixelBox,
        verticalTarget: Boolean,
        script: OcrScript
    ): Pair<String, Float?> {
        val allLines = visionText.textBlocks.flatMap { it.lines }
        if (allLines.isEmpty()) {
            return visionText.text.trim() to null
        }
        val overlapping = allLines.filter { line ->
            val rect = line.boundingBox ?: return@filter true
            val lineBox = PixelBox.fromAndroidRect(rect)
            val area = lineBox.width.toLong() * lineBox.height.toLong()
            if (area <= 0L) return@filter false
            val inter = lineBox.intersect(targetInScaled) ?: return@filter false
            val interArea = inter.width.toLong() * inter.height.toLong()
            interArea * 100L >= area * 35L
        }
        val chosen = if (overlapping.isNotEmpty()) overlapping else allLines
        val ordered = if (verticalTarget && (script == OcrScript.JAPANESE || script == OcrScript.CHINESE)) {
            chosen.sortedWith(
                compareByDescending<Text.Line> { it.boundingBox?.centerX() ?: 0 }
                    .thenBy { it.boundingBox?.top ?: 0 }
            )
        } else {
            chosen.sortedWith(
                compareBy<Text.Line> { it.boundingBox?.top ?: 0 }
                    .thenBy { it.boundingBox?.left ?: 0 }
            )
        }
        val joined = joinSmartText(ordered.map { it.text })
        val conf = averageConfidence(ordered.mapNotNull { normalizeConfidence(it.confidence) })
        return joined to conf
    }

    private fun isBetterReOcrResult(
        originalText: String,
        originalConf: Float?,
        candidateText: String,
        candidateConf: Float?
    ): Boolean {
        val orig = originalText.trim()
        val cand = candidateText.trim()
        if (cand.isEmpty() || cand == orig) return false
        val origLen = orig.count { !it.isWhitespace() }
        val candLen = cand.count { !it.isWhitespace() }
        if (candLen == 0) return false
        // 防止 6px 边距意外带入相邻大段文本
        if (origLen > 0 && candLen > maxOf(origLen * 3, origLen + 12)) return false
        if (candLen > origLen) {
            val steepDrop = originalConf != null && candidateConf != null && candidateConf + 0.20f < originalConf
            return !steepDrop
        }
        if (candLen == origLen && candidateConf != null && (originalConf == null || candidateConf >= originalConf + 0.08f)) {
            return true
        }
        return false
    }

    private fun applyRefinedLineText(
        blocks: MutableList<OcrBlockInfo>,
        candidate: ReOcrCandidate,
        refinedText: String,
        refinedConf: Float?
    ) {
        val block = blocks[candidate.blockIndex]
        val upgradedConf = when {
            refinedConf == null -> candidate.confidence
            candidate.confidence == null -> refinedConf
            else -> maxOf(candidate.confidence, refinedConf)
        }
        if (candidate.lineIndex >= 0 && candidate.lineIndex < block.lines.size) {
            val updatedLines = block.lines.toMutableList()
            val oldLine = updatedLines[candidate.lineIndex]
            updatedLines[candidate.lineIndex] = oldLine.copy(
                text = refinedText,
                confidence = upgradedConf
            )
            val updatedBlockText = if (updatedLines.size == 1) {
                refinedText
            } else {
                updatedLines.joinToString("\n") { it.text }
            }
            blocks[candidate.blockIndex] = block.copy(
                text = updatedBlockText,
                lines = updatedLines,
                confidence = averageConfidence(updatedLines.mapNotNull { it.confidence }) ?: block.confidence
            )
        } else {
            blocks[candidate.blockIndex] = block.copy(
                text = refinedText,
                confidence = upgradedConf
            )
        }
    }

    private fun cornerPointsToPolygon(points: Array<Point>?, fallbackBox: PixelBox): List<Point2i> {
        if (points == null || points.size < 3) return boxToPolygon(fallbackBox)
        return points.map { Point2i(it.x, it.y) }
    }

    private fun normalizeConfidence(raw: Float): Float? =
        if (raw.isFinite() && raw > 0f) raw.coerceIn(0f, 1f) else null

    private fun averageConfidence(values: List<Float>): Float? =
        if (values.isEmpty()) null else values.average().toFloat().coerceIn(0f, 1f)

    private fun joinSmartText(parts: List<String>): String = buildString {
        for (part in parts) {
            for (raw in part.lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty()) continue
                if (isNotEmpty() && !isCjkChar(codePointBefore(length)) && !isCjkChar(line.codePointAt(0))) {
                    append(' ')
                }
                append(line)
            }
        }
    }

    private fun isCjkChar(codePoint: Int): Boolean = when (UnicodeScript.of(codePoint)) {
        UnicodeScript.HAN, UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA, UnicodeScript.HANGUL -> true
        else -> codePoint in 0x3001..0x303F || codePoint == 0x30FC || codePoint == 0xFF70 ||
            codePoint in 0xFE10..0xFE19 || codePoint in 0xFE30..0xFE4F ||
            codePoint in 0xFF01..0xFF0F || codePoint in 0xFF1A..0xFF20 ||
            codePoint in 0xFF3B..0xFF40 || codePoint in 0xFF5B..0xFF65
    }

    // 提交任务与关闭识别器互斥，等待识别结果时不持有锁。
    @Synchronized
    private fun process(bitmap: Bitmap, script: OcrScript): Task<Text> {
        check(!closed) { "OCR 引擎已关闭" }
        val recognizer = recognizers.getOrPut(script) {
            val options = when (script) {
                OcrScript.LATIN -> TextRecognizerOptions.DEFAULT_OPTIONS
                OcrScript.CHINESE -> ChineseTextRecognizerOptions.Builder().build()
                OcrScript.JAPANESE -> JapaneseTextRecognizerOptions.Builder().build()
                OcrScript.KOREAN -> KoreanTextRecognizerOptions.Builder().build()
            }
            TextRecognition.getClient(options)
        }
        return recognizer.process(InputImage.fromBitmap(bitmap, 0))
    }

    private suspend fun Task<Text>.awaitText(): Text {
        try {
            return suspendCancellableCoroutine { continuation ->
                addOnCompleteListener(directExecutor) { task ->
                    if (!continuation.isActive) return@addOnCompleteListener
                    when {
                        task.isCanceled -> continuation.cancel()
                        task.isSuccessful -> continuation.resume(task.result)
                        else -> continuation.resumeWithException(
                            task.exception ?: IllegalStateException("ML Kit 文字识别失败")
                        )
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            // 取消协程不会停止 ML Kit 读取图片，等任务结束后调用方才能安全回收截图。
            if (!isComplete) {
                suspendCoroutine<Unit> { done ->
                    addOnCompleteListener(directExecutor) { done.resume(Unit) }
                }
            }
            throw cancelled
        }
    }

    @Synchronized
    override fun close() {
        closed = true
        recognizers.values.forEach { it.close() }
        recognizers.clear()
    }
}
