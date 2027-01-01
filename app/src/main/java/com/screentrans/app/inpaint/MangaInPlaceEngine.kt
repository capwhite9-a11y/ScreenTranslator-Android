package com.screentrans.app.inpaint

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import com.screentrans.app.capture.FrameCoordinateMapper
import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.BackgroundKind
import com.screentrans.app.model.DisplayMode
import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.InPlaceRenderFrame
import com.screentrans.app.model.InPlaceRenderItem
import com.screentrans.app.model.Mask2D
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.Point2i
import com.screentrans.app.model.RegionDiagnostics
import com.screentrans.app.model.RegionStatus
import com.screentrans.app.model.RegionRole
import com.screentrans.app.model.TextRegion
import com.screentrans.app.model.TranslatedOverlayBlock
import com.screentrans.app.model.TypesetLine
import com.screentrans.app.model.boxToPolygon
import com.screentrans.app.ocr.TextOrientation
import com.screentrans.app.translator.TranslationContentFilter
import java.lang.Character.UnicodeScript
import java.text.Normalizer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** 帧内只读快照。候选补丁通过译文、排版和覆盖检查后才能提交给渲染层。 */
data class PreparedInPlaceRegion internal constructor(
    val regionId: String,
    val frameId: Long,
    val sourceBoundsInFrame: PixelBox,
    val sourceLineBoxesInFrame: List<PixelBox>,
    val sourcePolygonInFrame: List<Point2i>,
    val skipped: Boolean = false,
    val deferred: Boolean = false,
    val bubble: BubbleAnalysis? = null,
    val measuredUnrecognizedInk: Float = 0f,
    val glyphMask: Mask2D? = null,
    val glyphPixelCount: Int = 0,
    val patchResult: InpaintPatchResult? = null,
    val patchScreenBox: PixelBox? = null,
    val patchIssue: String? = null,
    val debugRoiBounds: PixelBox? = null,
    val debugOriginalRoiArgb: ArgbImage? = null,
    val debugGlyphMaskArgb: ArgbImage? = null
) {
    internal fun retainedBytes(): Long {
        fun Mask2D?.bytes() = this?.alpha?.size?.toLong() ?: 0L
        fun ArgbImage?.bytes() = (this?.pixels?.size ?: 0) * 4L
        fun BubbleAnalysis.maskBytes(): Long =
            interiorMask.bytes() + erodedMask.bytes() + panels.sumOf { it.maskBytes() }
        return (bubble?.maskBytes() ?: 0L) + glyphMask.bytes() + patchResult?.expandedGlyphMask.bytes() +
            patchResult?.patchImage.bytes() + debugOriginalRoiArgb.bytes() + debugGlyphMaskArgb.bytes()
    }
}

/** 图像分析与译文排版可分开执行。所有保护分支保持原画，旁注在整帧排版后统一避让。 */
object MangaInPlaceEngine {

    fun buildRenderFrame(
        frameBitmap: Bitmap,
        meta: FrameCaptureMetadata,
        regions: List<TextRegion>,
        engineLabel: String,
        displayMode: DisplayMode,
        debugEnabled: Boolean,
        density: Float,
        measureWidth: (String, Float) -> Float,
        lineHeight: (Float) -> Float
    ): InPlaceRenderFrame {
        if (regions.isEmpty() || frameBitmap.isRecycled || frameBitmap.width <= 0 || frameBitmap.height <= 0) {
            return InPlaceRenderFrame(
                frameId = meta.frameId,
                meta = meta,
                engineLabel = engineLabel,
                displayMode = displayMode,
                debugEnabled = debugEnabled,
                items = emptyList(),
                compatBlocks = emptyList()
            )
        }
        return buildRenderFrameFromArgb(
            image = readFramePixels(frameBitmap),
            meta = meta,
            regions = regions,
            engineLabel = engineLabel,
            displayMode = displayMode,
            debugEnabled = debugEnabled,
            density = density,
            measureWidth = measureWidth,
            lineHeight = lineHeight
        )
    }

    internal fun readFramePixels(frameBitmap: Bitmap): ArgbImage {
        if (frameBitmap.config != Bitmap.Config.HARDWARE) return ArgbImage.fromAndroidBitmap(frameBitmap)
        val software = checkNotNull(frameBitmap.copy(Bitmap.Config.ARGB_8888, false)) {
            "无法复制硬件位图用于像素分析"
        }
        return try {
            ArgbImage.fromAndroidBitmap(software)
        } finally {
            software.recycle()
        }
    }

    fun buildRenderFrameFromArgb(
        image: ArgbImage,
        meta: FrameCaptureMetadata,
        regions: List<TextRegion>,
        engineLabel: String,
        displayMode: DisplayMode,
        debugEnabled: Boolean,
        density: Float,
        measureWidth: (String, Float) -> Float,
        lineHeight: (Float) -> Float
    ): InPlaceRenderFrame {
        return finalizeRenderFrameFromPrepared(
            image, meta, regions, emptyMap(), engineLabel, displayMode, debugEnabled, density, measureWidth, lineHeight
        )
    }

    private fun marker(region: TextRegion, deferred: Boolean = false) = PreparedInPlaceRegion(
        region.regionId, region.frameId, region.sourceBoundsInFrame,
        region.sourceLineBoxesInFrame, region.sourcePolygonInFrame,
        skipped = !TranslationContentFilter.shouldEraseRegion(region), deferred = deferred
    )

    private fun debugMask(mask: Mask2D) = ArgbImage(mask.width, mask.height, IntArray(mask.alpha.size) { i ->
        if (mask.alpha[i].toInt() != 0) 0xD8FF00CC.toInt() else 0
    })

    fun prepareRegion(
        image: ArgbImage,
        meta: FrameCaptureMetadata,
        region: TextRegion,
        otherRegionBoxes: List<PixelBox>,
        debugEnabled: Boolean,
        density: Float,
        screenMeta: FrameCaptureMetadata = meta,
        checkActive: () -> Unit = {}
    ): PreparedInPlaceRegion {
        if (!TranslationContentFilter.shouldEraseRegion(region)) return marker(region)
        val imageBounds = PixelBox(0, 0, image.width, image.height)
        val contentBounds = meta.contentBoundsInFrame.intersect(imageBounds) ?: imageBounds
        val bubble = BubbleMaskDetector.detect(image, region, contentBounds, otherRegionBoxes)
        checkActive()
        val safe = bubble.kind != BackgroundKind.COMPLEX_OR_UNSAFE &&
            bubble.erodedMask != null && bubble.interiorMask != null
        val recognizedBoxes = region.sourceLineBoxesInFrame.ifEmpty { listOf(region.sourceBoundsInFrame) }
        val measuredInk = if (!safe) 0f else bubble.panels.ifEmpty { listOf(bubble) }.maxOf { panel ->
            BubbleMaskDetector.computeUnrecognizedInkRatio(
                image, requireNotNull(panel.erodedMask), recognizedBoxes, panel.bgColor, panel.isDarkBackground
            )
        }
        checkActive()
        val glyphMask = if (safe) GlyphMaskExtractor.extract(image, region, bubble, density) else null
        checkActive()
        val patch = glyphMask?.let { LocalBackgroundInpainter.inpaint(image, bubble, it) }
        checkActive()
        val issue = when {
            glyphMask == null -> null
            patch == null -> "inpaint_returned_null"
            !patch.coversGlyphs(glyphMask) -> "inpaint_incomplete"
            !patch.coversSourceLines(image, bubble, region) -> "inpaint_uncovered_source_ink"
            else -> null
        }
        checkActive()
        val validPatch = patch?.takeIf { issue == null }
        val roi = if (debugEnabled) {
            (bubble.bubbleBounds?.takeIf { safe } ?: region.sourceBoundsInFrame).expand(4, 4).intersect(imageBounds)
        } else null
        return PreparedInPlaceRegion(
            region.regionId, region.frameId, region.sourceBoundsInFrame,
            region.sourceLineBoxesInFrame, region.sourcePolygonInFrame,
            bubble = bubble,
            measuredUnrecognizedInk = measuredInk,
            glyphMask = glyphMask,
            glyphPixelCount = glyphMask?.activePixelCount() ?: 0,
            patchResult = validPatch,
            patchScreenBox = validPatch?.let { FrameCoordinateMapper(screenMeta).rawFrameBoxToScreen(it.patchBoundsInFrame) },
            patchIssue = issue,
            debugRoiBounds = roi,
            debugOriginalRoiArgb = roi?.let { crop(image, it) },
            debugGlyphMaskArgb = if (debugEnabled) (validPatch?.expandedGlyphMask ?: glyphMask)?.let(::debugMask) else null
        )
    }

    private fun otherBoxes(regions: List<TextRegion>, index: Int) =
        regions.mapIndexedNotNull { i, other -> if (i == index) null else other.sourceBoundsInFrame }

    /** 限制预计算持有的像素和遮罩。超过预算后仅保留标记，在排版循环逐个准备剩余区域。 */
    suspend fun prepareRegionsParallel(
        image: ArgbImage,
        meta: FrameCaptureMetadata,
        regions: List<TextRegion>,
        debugEnabled: Boolean,
        density: Float,
        concurrency: Int = 2,
        maxPreparedBytes: Long = 24L * 1024 * 1024,
        screenMeta: FrameCaptureMetadata = meta,
        isStillValid: () -> Boolean = { true }
    ): Map<String, PreparedInPlaceRegion> = coroutineScope {
        fun checkVersion() {
            if (!isStillValid()) throw CancellationException("Stale preparation")
        }
        val limit = concurrency.coerceIn(1, 3)
        val permits = Semaphore(limit)
        val results = LinkedHashMap<String, PreparedInPlaceRegion>(regions.size)
        var remaining = maxPreparedBytes
        // 有界窗口按输入顺序扣减预算，不让已完成的 Deferred 持有整页的临时图。
        for (start in regions.indices step limit) {
            currentCoroutineContext().ensureActive()
            checkVersion()
            val end = minOf(start + limit, regions.size)
            if (remaining <= 0L) {
                for (i in start until end) {
                    val region = regions[i]
                    results[region.regionId] = marker(region, deferred = TranslationContentFilter.shouldEraseRegion(region))
                }
                continue
            }
            val window = (start until end).map { i ->
                async(Dispatchers.Default) {
                    permits.withPermit {
                        val context = currentCoroutineContext()
                        context.ensureActive()
                        val region = regions[i]
                        checkVersion()
                        val prepared = if (!TranslationContentFilter.shouldEraseRegion(region)) {
                            marker(region)
                        } else {
                            prepareRegion(image, meta, region, otherBoxes(regions, i), debugEnabled, density, screenMeta) {
                                context.ensureActive()
                                checkVersion()
                            }
                        }
                        currentCoroutineContext().ensureActive()
                        prepared
                    }
                }
            }.awaitAll()
            for ((offset, prepared) in window.withIndex()) {
                val bytes = prepared.retainedBytes()
                results[prepared.regionId] = if (bytes > remaining) {
                    remaining = 0L
                    marker(regions[start + offset], deferred = true)
                } else {
                    remaining -= bytes
                    prepared
                }
            }
        }
        results
    }

    fun finalizeRenderFrameFromPrepared(
        image: ArgbImage,
        meta: FrameCaptureMetadata,
        regions: List<TextRegion>,
        preparedRegions: Map<String, PreparedInPlaceRegion>,
        engineLabel: String,
        displayMode: DisplayMode,
        debugEnabled: Boolean,
        density: Float,
        measureWidth: (String, Float) -> Float,
        lineHeight: (Float) -> Float,
        preparationMeta: FrameCaptureMetadata = meta
    ): InPlaceRenderFrame {
        val mapper = FrameCoordinateMapper(meta)
        val (originSx, originSy) = mapper.rawFramePointToScreen(0f, 0f)
        val (refSx, refSy) = mapper.rawFramePointToScreen(1000f, 1000f)
        val frameToScreenScaleX = ((refSx - originSx) / 1000f).coerceAtLeast(0.01f)
        val frameToScreenScaleY = ((refSy - originSy) / 1000f).coerceAtLeast(0.01f)

        val imageBounds = PixelBox(0, 0, image.width, image.height)
        val contentBounds = meta.contentBoundsInFrame.intersect(imageBounds) ?: imageBounds

        val renderItems = ArrayList<InPlaceRenderItem>(regions.size)
        val compatBlocks = ArrayList<TranslatedOverlayBlock>(regions.size)

        for ((index, region) in regions.withIndex()) {
            val candidate = preparedRegions[region.regionId]
            val prepared = when {
                candidate?.bubble != null && candidate.frameId == region.frameId &&
                    candidate.sourceBoundsInFrame == region.sourceBoundsInFrame &&
                    candidate.sourceLineBoxesInFrame == region.sourceLineBoxesInFrame &&
                    candidate.sourcePolygonInFrame == region.sourcePolygonInFrame -> candidate
                !TranslationContentFilter.shouldEraseRegion(region) ||
                    region.status == RegionStatus.FALLBACK_TRANSLATION_FAILED ||
                    region.translatedText.isBlank() || isUnchangedShortFragment(region) -> marker(region)
                else -> prepareRegion(image, preparationMeta, region, otherBoxes(regions, index), debugEnabled, density, meta)
            }
            val result = finalizeRegion(
                prepared, region, mapper, density, measureWidth, lineHeight, frameToScreenScaleX, frameToScreenScaleY
            )
            val columns = region.columnBoxesInOrder.map { mapper.rawFrameBoxToScreen(it) }
            val item = if (debugEnabled) {
                val roi = (result.region.bubbleBoundsInFrame ?: region.sourceBoundsInFrame)
                    .expand(4, 4).intersect(imageBounds)
                result.copy(
                    screenColumnBoxesInOrder = columns,
                    debugOriginalRoiScreenBox = roi?.let(mapper::rawFrameBoxToScreen),
                    debugOriginalRoiArgb = roi?.let {
                        prepared.debugOriginalRoiArgb?.takeIf { prepared.debugRoiBounds == roi } ?: crop(image, roi)
                    },
                    debugGlyphMaskArgb = result.region.glyphMask?.let { mask ->
                        prepared.debugGlyphMaskArgb?.takeIf {
                            mask === (prepared.patchResult?.expandedGlyphMask ?: prepared.glyphMask)
                        } ?: debugMask(mask)
                    }
                )
            } else {
                result.copy(screenColumnBoxesInOrder = columns)
            }
            renderItems.add(item)

            if (item.region.translatedText.isNotBlank()) {
                val compatBg = if (item.region.backgroundKind == BackgroundKind.COMPLEX_OR_UNSAFE) {
                    packArgb(230, 24, 24, 28)
                } else {
                    packArgb(
                        230,
                        argbRed(item.region.estimatedBgColor),
                        argbGreen(item.region.estimatedBgColor),
                        argbBlue(item.region.estimatedBgColor)
                    )
                }
                val compatFg = BubbleTypesetter.selectHighContrastTextColor(compatBg)
                compatBlocks.add(
                    TranslatedOverlayBlock(
                        id = index + 1,
                        originalText = item.region.mergedSourceText.ifBlank { item.region.rawOcrText },
                        translatedText = item.region.translatedText,
                        boundingBox = item.screenSourceBox.toAndroidRect(),
                        backgroundColor = compatBg,
                        textColor = compatFg
                    )
                )
            }
        }

        // Place captions last so later bubble repairs can never cover them.
        // Mode changes reuse this frame, so prepare the same protected captions in either mode.
        val occupied = renderItems.flatMap {
            listOfNotNull(it.screenSourceBox, it.screenTypesetBox, it.patchScreenBox, it.screenBubbleBounds)
        }.toMutableList()
        for ((index, item) in renderItems.withIndex()) {
            val r = item.region
            if (r.role != RegionRole.SFX_OR_DISPLAY ||
                (r.status != RegionStatus.FALLBACK_COMPLEX_BG && r.status != RegionStatus.FALLBACK_UNRELIABLE_BUBBLE) ||
                evaluateTextQualityGuard(r, r.backgroundKind, r.unrecognizedInkRatio) != null) continue
            val caption = SfxCaption.place(item, image, contentBounds, meta, occupied, density, measureWidth, lineHeight)
                ?: continue
            renderItems[index] = caption
            occupied.add(requireNotNull(caption.screenTypesetBox))
        }

        return InPlaceRenderFrame(
            frameId = meta.frameId,
            meta = meta,
            engineLabel = engineLabel,
            displayMode = displayMode,
            debugEnabled = debugEnabled,
            items = renderItems,
            compatBlocks = compatBlocks
        )
    }

    private fun crop(image: ArgbImage, box: PixelBox): ArgbImage {
        val pixels = IntArray(box.width * box.height)
        for (row in 0 until box.height) {
            val start = (box.top + row) * image.width + box.left
            image.pixels.copyInto(pixels, row * box.width, start, start + box.width)
        }
        return ArgbImage(box.width, box.height, pixels)
    }

    /** 取原文行高或列宽的中位数，避免单个标点小框或整段合并框拉偏字号。 */
    internal fun estimateSourceGlyphPx(region: TextRegion, scaleX: Float, scaleY: Float): Float {
        val vertical = region.orientation == TextOrientation.VERTICAL
        val lines = region.sourceLineBoxesInFrame.filterNot { it.isEmpty }
        val columns = region.columnBoxesInOrder.filterNot { it.isEmpty }
        val boxes = when {
            columns.size > lines.size -> columns
            lines.isEmpty() -> listOf(region.sourceBoundsInFrame)
            lines.singleOrNull() == region.sourceBoundsInFrame && columns.isNotEmpty() -> columns
            else -> lines
        }
        val sizes = boxes.map { if (vertical) it.width * scaleX else it.height * scaleY }.sorted()
        return (sizes[(sizes.size - 1) / 2] + sizes[sizes.size / 2]) * 0.5f
    }

    /** 对齐 TranslationOverlayView 的伪粗体、竖排居中基线及按字形居中绘制。 */
    private fun inkMeasurer(): ((String, Float, Boolean) -> BubbleTypesetter.InkBounds)? {
        if (Build.VERSION.SDK_INT == 0) return null // 本地 JVM 的 android.jar 无字体栅格器
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply { isFakeBoldText = true }
        val rect = Rect()
        return { text, size, vertical ->
            paint.textSize = size
            paint.getTextBounds(text, 0, text.length, rect)
            val dx = if (vertical) -paint.measureText(text) * 0.5f else 0f
            val dy = if (vertical) -(paint.ascent() + paint.descent()) * 0.5f else 0f
            BubbleTypesetter.InkBounds(rect.left + dx, rect.top + dy, rect.right + dx, rect.bottom + dy)
        }
    }

    internal fun finalizeRegion(
        prepared: PreparedInPlaceRegion,
        translatedRegion: TextRegion,
        mapper: FrameCoordinateMapper,
        density: Float,
        measureWidth: (String, Float) -> Float,
        lineHeight: (Float) -> Float,
        scaleX: Float,
        scaleY: Float
    ): InPlaceRenderItem {
        val region = translatedRegion
        val sourcePolygon = region.sourcePolygonInFrame.ifEmpty { boxToPolygon(region.sourceBoundsInFrame) }
        val screenSourceBox = mapper.rawFrameBoxToScreen(region.sourceBoundsInFrame)
        val screenSourcePolygon = mapper.rawFramePolygonToScreen(sourcePolygon)
        val minFontPx = BubbleTypesetter.MIN_READABLE_DP * density

        // -1. 已过滤非正文（网址/系统栏/独立门牌/页码/水印）：绝不擦除原画、绝不改写为翻译失败
        if (!TranslationContentFilter.shouldEraseRegion(region)) {
            return fallbackItem(
                region = region.copy(
                    bubbleBoundsInFrame = null,
                    bubbleMask = null,
                    glyphMask = null,
                    typesetBoundsInFrame = null
                ),
                screenSourceBox = screenSourceBox,
                screenSourcePolygon = screenSourcePolygon,
                screenBubbleBounds = null,
                debugGlyphMaskBoundsInScreen = null
            )
        }

        // 0. 在气泡检测和旁注之前保留未译出的短碎片，避免把水印或关闭图标重画为大字。
        val failed = region.status == RegionStatus.FALLBACK_TRANSLATION_FAILED || region.translatedText.isBlank()
        if (failed || isUnchangedShortFragment(region)) {
            val detail = if (failed) region.fallbackReason ?: "translation_empty_or_failed" else "译文与短原文一致，保留原画"
            val updated = region.copy(
                bubbleBoundsInFrame = null,
                bubbleMask = null,
                glyphMask = null,
                typesetBoundsInFrame = null,
                status = if (failed) RegionStatus.FALLBACK_TRANSLATION_FAILED else RegionStatus.FALLBACK_UNRELIABLE_TEXT,
                fallbackReason = detail,
                diagnostics = RegionDiagnostics(
                    protectionReason = if (failed) "translation_failed" else "unchanged_short_fragment",
                    minFontSizePx = minFontPx,
                    finalFontSizePx = 0f,
                    outcomeDetail = if (failed) "保留原文（翻译失败：$detail）" else detail
                )
            )
            return fallbackItem(
                region = updated,
                screenSourceBox = screenSourceBox,
                screenSourcePolygon = screenSourcePolygon,
                screenBubbleBounds = null,
                debugGlyphMaskBoundsInScreen = null
            )
        }

        val bubble = requireNotNull(prepared.bubble)
        val initialTextColor = BubbleTypesetter.selectHighContrastTextColor(bubble.bgColor)
        if (bubble.kind == BackgroundKind.COMPLEX_OR_UNSAFE ||
            bubble.erodedMask == null ||
            bubble.interiorMask == null
        ) {
            val fallbackStatus = if (bubble.reason.startsWith("unreliable_bubble:")) {
                RegionStatus.FALLBACK_UNRELIABLE_BUBBLE
            } else {
                RegionStatus.FALLBACK_COMPLEX_BG
            }
            val readableDetail = describeBubbleReason(bubble.reason)
            val updated = region.copy(
                bubbleBoundsInFrame = null,
                bubbleMask = null,
                glyphMask = null,
                typesetBoundsInFrame = null,
                backgroundKind = BackgroundKind.COMPLEX_OR_UNSAFE,
                estimatedBgColor = bubble.bgColor,
                estimatedTextColor = initialTextColor,
                status = fallbackStatus,
                fallbackReason = if (fallbackStatus == RegionStatus.FALLBACK_UNRELIABLE_BUBBLE) {
                    "气泡边界不可靠（$readableDetail）"
                } else {
                    "复杂背景/线稿保护（$readableDetail）"
                },
                diagnostics = RegionDiagnostics(
                    validBgSampleCount = bubble.validBgSampleCount,
                    dominantColorRatio = bubble.dominantColorRatio,
                    bgLuminance = bubble.bgLuminance,
                    bgVariance = bubble.bgVariance,
                    protectionReason = "${bubble.reason}（$readableDetail）",
                    minFontSizePx = minFontPx,
                    finalFontSizePx = 0f,
                    outcomeDetail = if (fallbackStatus == RegionStatus.FALLBACK_UNRELIABLE_BUBBLE) {
                        "跳过：气泡边界不可靠（$readableDetail）"
                    } else {
                        "跳过：复杂背景/线稿保护（$readableDetail）"
                    },
                    unrecognizedInkRatio = region.unrecognizedInkRatio,
                    tracePipelineSummary = "候选[${region.sourceBoundsInFrame.width}x${region.sourceBoundsInFrame.height}]→安全区无→背景采样${bubble.validBgSampleCount}px→拦截:${bubble.reason}",
                    boundaryEvidence = bubble.boundaryEvidence,
                    cropReason = bubble.cropReason
                )
            )
            return fallbackItem(
                region = updated,
                screenSourceBox = screenSourceBox,
                screenSourcePolygon = screenSourcePolygon,
                screenBubbleBounds = null,
                debugGlyphMaskBoundsInScreen = null
            )
        }

        val screenBubbleBounds = bubble.bubbleBounds?.let(mapper::rawFrameBoxToScreen)
        val measuredUnrecognizedInk = prepared.measuredUnrecognizedInk
        val effectiveUnrecognizedInk = maxOf(region.unrecognizedInkRatio, measuredUnrecognizedInk)

        // 单色气泡的框外墨迹可能来自漏框列或装饰线，仅凭几何占比无法判定译文缺失。
        // 保留实测值用于诊断，仍尊重 OCR 明确报告的漏识和跨分镜逐区检查。
        val guardInkRatio = if (bubble.kind == BackgroundKind.SOLID_BUBBLE && !bubble.crossPanelGrouped) {
            region.unrecognizedInkRatio
        } else effectiveUnrecognizedInk
        val textQualityIssue = evaluateTextQualityGuard(region, bubble.kind, guardInkRatio)
        if (textQualityIssue != null) {
            val updated = region.copy(
                bubbleBoundsInFrame = bubble.bubbleBounds,
                bubbleMask = bubble.erodedMask,
                glyphMask = null,
                typesetBoundsInFrame = null,
                backgroundKind = bubble.kind,
                estimatedBgColor = bubble.bgColor,
                estimatedTextColor = initialTextColor,
                status = RegionStatus.FALLBACK_UNRELIABLE_TEXT,
                fallbackReason = "文本/译文质量不可靠（$textQualityIssue）",
                unrecognizedInkRatio = effectiveUnrecognizedInk,
                diagnostics = RegionDiagnostics(
                    validBgSampleCount = bubble.validBgSampleCount,
                    dominantColorRatio = bubble.dominantColorRatio,
                    bgLuminance = bubble.bgLuminance,
                    bgVariance = bubble.bgVariance,
                    protectionReason = "text_quality_guard:$textQualityIssue",
                    typesetAreaBounds = bubble.erodedMask.bounds,
                    minFontSizePx = minFontPx,
                    finalFontSizePx = 0f,
                    outcomeDetail = "保留原文：$textQualityIssue（全文仍可查看候选译文）",
                    unrecognizedInkRatio = effectiveUnrecognizedInk,
                    tracePipelineSummary = "候选[${region.sourceBoundsInFrame.width}x${region.sourceBoundsInFrame.height}]→安全区[${bubble.erodedMask.width}x${bubble.erodedMask.height}]→质量拦截:$textQualityIssue",
                    boundaryEvidence = bubble.boundaryEvidence,
                    cropReason = bubble.cropReason
                )
            )
            return fallbackItem(
                region = updated,
                screenSourceBox = screenSourceBox,
                screenSourcePolygon = screenSourcePolygon,
                screenBubbleBounds = screenBubbleBounds,
                debugGlyphMaskBoundsInScreen = null
            )
        }

        val glyphMask = prepared.glyphMask
        if (glyphMask == null) {
            val updated = region.copy(
                bubbleBoundsInFrame = bubble.bubbleBounds,
                bubbleMask = bubble.erodedMask,
                glyphMask = null,
                typesetBoundsInFrame = null,
                backgroundKind = bubble.kind,
                estimatedBgColor = bubble.bgColor,
                estimatedTextColor = initialTextColor,
                status = RegionStatus.FALLBACK_UNRELIABLE_BUBBLE,
                fallbackReason = "气泡边界不可靠（未能为每行提取有效字形）",
                diagnostics = RegionDiagnostics(
                    validBgSampleCount = bubble.validBgSampleCount,
                    dominantColorRatio = bubble.dominantColorRatio,
                    bgLuminance = bubble.bgLuminance,
                    bgVariance = bubble.bgVariance,
                    protectionReason = "glyph_mask_incomplete",
                    typesetAreaBounds = bubble.erodedMask.bounds,
                    minFontSizePx = minFontPx,
                    finalFontSizePx = 0f,
                    outcomeDetail = "跳过：安全区内至少一行没有有效字形",
                    boundaryEvidence = bubble.boundaryEvidence,
                    cropReason = bubble.cropReason
                )
            )
            return fallbackItem(
                region = updated,
                screenSourceBox = screenSourceBox,
                screenSourcePolygon = screenSourcePolygon,
                screenBubbleBounds = screenBubbleBounds,
                debugGlyphMaskBoundsInScreen = null
            )
        }
        val debugGlyphScreenBox = mapper.rawFrameBoxToScreen(glyphMask.bounds)
        val glyphPixelCount = prepared.glyphPixelCount

        // 保留原来的判定优先级：即使候选补丁不完整，也先报告文字溢出。
        val typeset = BubbleTypesetter.typeset(
            translatedText = region.translatedText,
            erodedMask = bubble.erodedMask,
            bgColor = bubble.bgColor,
            density = density,
            measureWidth = measureWidth,
            lineHeight = lineHeight,
            scaleX = scaleX,
            scaleY = scaleY,
            sourceGlyphSizePx = estimateSourceGlyphPx(region, scaleX, scaleY),
            preferVertical = region.orientation == TextOrientation.VERTICAL,
            // 修复后底色可能改变对比度，所有可能触发描边的路径都预留实际字号对应的线宽。
            reserveStroke = bubble.crossPanelGrouped || bubble.kind == BackgroundKind.LIGHT_GRADIENT,
            typesetLimits = bubble.typesetLimits,
            measureInk = inkMeasurer()
        )
        val layoutMinPx = typeset.minFontSizePx.takeIf { it > 0f } ?: minFontPx
        if (!typeset.fit || typeset.lines.none { it.text.isNotBlank() }) {
            val diagWidths = typeset.perLineAvailableWidthsPx
            val detailReason = typeset.reason
            val srcBottom = region.sourceBoundsInFrame.bottom
            val maskBottom = bubble.erodedMask.bounds.bottom
            val bottomDiffNote = if (maskBottom != srcBottom) {
                "；原框底=${srcBottom}/遮罩底=${maskBottom}(差=${maskBottom - srcBottom}px)"
            } else ""
            val updated = region.copy(
                bubbleBoundsInFrame = bubble.bubbleBounds,
                bubbleMask = bubble.erodedMask,
                glyphMask = glyphMask,
                typesetBoundsInFrame = null,
                backgroundKind = bubble.kind,
                estimatedBgColor = bubble.bgColor,
                estimatedTextColor = initialTextColor,
                status = RegionStatus.FALLBACK_TEXT_OVERFLOW,
                fallbackReason = "气泡空间不足，见全文",
                diagnostics = RegionDiagnostics(
                    validBgSampleCount = bubble.validBgSampleCount,
                    dominantColorRatio = bubble.dominantColorRatio,
                    bgLuminance = bubble.bgLuminance,
                    bgVariance = bubble.bgVariance,
                    protectionReason = "${bubble.reason}|$detailReason",
                    glyphMaskBounds = glyphMask.bounds,
                    glyphMaskPixelCount = glyphPixelCount,
                    typesetAreaBounds = bubble.erodedMask.bounds,
                    minFontSizePx = layoutMinPx,
                    finalFontSizePx = 0f,
                    outcomeDetail = "保留原文：排版放不下（安全区 ${bubble.erodedMask.width}x${bubble.erodedMask.height}px，最小字号=${"%.1f".format(layoutMinPx)}px，逐行可用宽=${diagWidths}px$bottomDiffNote）",
                    boundaryEvidence = bubble.boundaryEvidence,
                    cropReason = bubble.cropReason,
                    perLineAvailableWidthsPx = diagWidths
                )
            )
            return fallbackItem(
                region = updated,
                screenSourceBox = screenSourceBox,
                screenSourcePolygon = screenSourcePolygon,
                screenBubbleBounds = screenBubbleBounds,
                debugGlyphMaskBoundsInScreen = debugGlyphScreenBox
            )
        }

        val patchResult = prepared.patchResult
        val patchIssue = prepared.patchIssue
        if (patchResult == null || patchIssue != null) {
            val updated = region.copy(
                bubbleBoundsInFrame = bubble.bubbleBounds,
                bubbleMask = bubble.erodedMask,
                glyphMask = glyphMask,
                typesetBoundsInFrame = null,
                backgroundKind = BackgroundKind.COMPLEX_OR_UNSAFE,
                estimatedBgColor = bubble.bgColor,
                estimatedTextColor = typeset.textColor,
                status = RegionStatus.FALLBACK_COMPLEX_BG,
                fallbackReason = "复杂背景/线稿保护（补丁生成失败）",
                diagnostics = RegionDiagnostics(
                    validBgSampleCount = bubble.validBgSampleCount,
                    dominantColorRatio = bubble.dominantColorRatio,
                    bgLuminance = bubble.bgLuminance,
                    bgVariance = bubble.bgVariance,
                    protectionReason = requireNotNull(patchIssue),
                    glyphMaskBounds = glyphMask.bounds,
                    glyphMaskPixelCount = glyphPixelCount,
                    typesetAreaBounds = bubble.erodedMask.bounds,
                    minFontSizePx = layoutMinPx,
                    finalFontSizePx = typeset.fontSizePx,
                    outcomeDetail = if (patchIssue == "inpaint_uncovered_source_ink") "保留原文：至少一行原字未被完整擦除"
                        else "跳过：局部背景修复未生成安全补丁",
                    boundaryEvidence = bubble.boundaryEvidence,
                    cropReason = bubble.cropReason
                )
            )
            return fallbackItem(
                region = updated,
                screenSourceBox = screenSourceBox,
                screenSourcePolygon = screenSourcePolygon,
                screenBubbleBounds = screenBubbleBounds,
                debugGlyphMaskBoundsInScreen = debugGlyphScreenBox
            )
        }

        val finalMask = patchResult.expandedGlyphMask ?: glyphMask
        val finalGlyphPixelCount = if (finalMask === glyphMask) glyphPixelCount else finalMask.activePixelCount()
        val finalTextColor = BubbleTypesetter.selectHighContrastTextColor(patchResult.restoredBgColor)
        val (strokeColor, strokeWidthPx) = if (bubble.crossPanelGrouped && bubble.panels.isNotEmpty()) {
            var worstStroke: Pair<Int?, Float> = null to 0f
            for (panel in bubble.panels) {
                val candidate = BubbleTypesetter.selectInverseStroke(
                    textColor = finalTextColor,
                    bgColor = panel.bgColor,
                    backgroundKind = if (panel.kind == BackgroundKind.SOLID_BUBBLE) {
                        // 跨分镜中即使单个子区为纯色，若其底色与全局字色对比度偏低仍应启用描边保护
                        BackgroundKind.LIGHT_GRADIENT
                    } else {
                        panel.kind
                    },
                    bgVariance = maxOf(bubble.bgVariance, panel.bgVariance),
                    fontSizePx = typeset.fontSizePx
                )
                if (candidate.first != null && candidate.second > worstStroke.second) {
                    worstStroke = candidate
                }
            }
            worstStroke
        } else {
            BubbleTypesetter.selectInverseStroke(
                textColor = finalTextColor,
                bgColor = patchResult.restoredBgColor,
                backgroundKind = bubble.kind,
                bgVariance = bubble.bgVariance,
                fontSizePx = typeset.fontSizePx
            )
        }
        val screenTypesetBox = typeset.typesetBoundsInFrame?.let(mapper::rawFrameBoxToScreen)
        val patchScreenBox = requireNotNull(prepared.patchScreenBox)
        val screenLines = typeset.lines.map { line ->
            val (sx, sy) = mapper.rawFramePointToScreen(line.xInFrame, line.baselineYInFrame)
            TypesetLine(
                text = line.text,
                xInScreen = sx,
                baselineYInScreen = sy,
                widthPx = line.widthPx,
                isVertical = line.isVertical,
                charStepPx = line.charStepInFrame * scaleY
            )
        }
        val lineCount = "${screenLines.size} " + if (screenLines.first().isVertical) "列" else "行"

        val readyRegion = region.copy(
            bubbleBoundsInFrame = bubble.bubbleBounds,
            bubbleMask = bubble.erodedMask,
            glyphMask = finalMask,
            typesetBoundsInFrame = typeset.typesetBoundsInFrame,
            backgroundKind = bubble.kind,
            estimatedBgColor = patchResult.restoredBgColor,
            estimatedTextColor = finalTextColor,
            status = RegionStatus.TYPESET_READY,
            fallbackReason = null,
            diagnostics = RegionDiagnostics(
                validBgSampleCount = bubble.validBgSampleCount,
                dominantColorRatio = bubble.dominantColorRatio,
                bgLuminance = bubble.bgLuminance,
                bgVariance = bubble.bgVariance,
                protectionReason = bubble.reason,
                glyphMaskBounds = finalMask.bounds,
                glyphMaskPixelCount = finalGlyphPixelCount,
                typesetAreaBounds = typeset.typesetBoundsInFrame ?: bubble.erodedMask.bounds,
                minFontSizePx = layoutMinPx,
                finalFontSizePx = typeset.fontSizePx,
                outcomeDetail = when {
                    bubble.crossPanelGrouped ->
                        "已提交原位嵌字（跨分镜逐行安全恢复，保留分镜边线，共 $lineCount）"
                    bubble.kind == BackgroundKind.SOLID_BUBBLE ->
                        "已提交原位嵌字（纯色快速不透明擦除，共 $lineCount）"
                    else ->
                        "已提交原位嵌字（轻渐变四边双线性平滑恢复，共 $lineCount${if (strokeColor != null) "，含反色描边兜底" else ""}）"
                },
                unrecognizedInkRatio = effectiveUnrecognizedInk,
                tracePipelineSummary = "候选[${region.sourceBoundsInFrame.width}x${region.sourceBoundsInFrame.height}]→安全区[${bubble.erodedMask.width}x${bubble.erodedMask.height}]→字形${finalGlyphPixelCount}px→背景${bubble.validBgSampleCount}px(${(bubble.dominantColorRatio * 100f).toInt()}%)→通过:${bubble.reason}→排版$lineCount",
                boundaryEvidence = bubble.boundaryEvidence,
                cropReason = bubble.cropReason,
                perLineAvailableWidthsPx = typeset.perLineAvailableWidthsPx
            )
        )

        return InPlaceRenderItem(
            region = readyRegion,
            screenSourceBox = screenSourceBox,
            screenSourcePolygon = screenSourcePolygon,
            screenBubbleBounds = screenBubbleBounds,
            screenTypesetBox = screenTypesetBox,
            patchScreenBox = patchScreenBox,
            patchArgb = patchResult.patchImage,
            fontSizePx = typeset.fontSizePx,
            textColor = finalTextColor,
            lines = screenLines,
            debugGlyphMaskBoundsInScreen = patchScreenBox,
            textStrokeColor = strokeColor,
            textStrokeWidthPx = strokeWidthPx
        )
    }

    private fun isUnchangedShortFragment(region: TextRegion): Boolean {
        fun normalize(text: String): String {
            val trimmed = Normalizer.normalize(text, Normalizer.Form.NFKC).trim()
            // 纯符号仍需逐字相同，不能把两个不同的符号都归为空串。
            return trimmed.trim { it.isWhitespace() || it in ".,!?:;。、" }.ifEmpty { trimmed }
        }
        val source = normalize(region.mergedSourceText.ifBlank { region.rawOcrText })
        if (source.codePointCount(0, source.length) !in 1..3 ||
            !source.equals(normalize(region.translatedText), ignoreCase = true)
        ) return false
        var i = 0
        while (i < source.length) {
            val cp = source.codePointAt(i)
            when (UnicodeScript.of(cp)) {
                UnicodeScript.HAN, UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA,
                UnicodeScript.HANGUL, UnicodeScript.BOPOMOFO -> return false
                else -> i += Character.charCount(cp)
            }
        }
        return true
    }

    private fun evaluateTextQualityGuard(
        region: TextRegion,
        backgroundKind: BackgroundKind,
        unrecognizedInkRatio: Float
    ): String? {
        val source = region.mergedSourceText.ifBlank { region.rawOcrText }.trim()
        val translated = region.translatedText.trim()
        if (source.isEmpty() || translated.isEmpty()) return null

        // 1. 极低 OCR 置信度且极短残碎文本
        val confidence = region.confidence
        if (confidence != null && confidence < 0.42f && source.count { !it.isWhitespace() } <= 3) {
            return "低置信残缺 OCR（conf=${"%.2f".format(confidence)}）"
        }

        // 2. 纯色气泡内仍有大面积未识别墨迹（典型为整列漏检），避免用半句译文盖掉完整气泡
        if (backgroundKind == BackgroundKind.SOLID_BUBBLE &&
            unrecognizedInkRatio >= 0.42f &&
            !region.reOcrImproved
        ) {
            return "气泡内存在显著未识别墨迹（${(unrecognizedInkRatio * 100f).toInt()}%，疑似漏列）"
        }

        // 3. 长句日文假名直出未翻译（目标中文却保留大量平/片假名）
        val sourceNonWs = source.filterNot(Char::isWhitespace)
        val translatedNonWs = translated.filterNot(Char::isWhitespace)
        if (sourceNonWs.length >= 6 && translatedNonWs.length >= 6) {
            val srcKanaRatio = kanaRatio(sourceNonWs)
            val dstKanaRatio = kanaRatio(translatedNonWs)
            if (srcKanaRatio >= 0.50f && dstKanaRatio >= 0.55f) {
                return "引擎疑似未完成翻译（译文仍含大量日文假名）"
            }
        }

        // 4. 异常失控重复幻觉（连续 4 次以上短语死循环，或极端暴涨）
        if (hasRunawayRepetition(translatedNonWs) ||
            (sourceNonWs.length >= 6 && translatedNonWs.length >= 80 && translatedNonWs.length > sourceNonWs.length * 8)
        ) {
            return "译文出现异常重复或极端膨胀（疑似幻觉输出）"
        }
        return null
    }

    private fun hasRunawayRepetition(text: String): Boolean {
        if (text.length < 12) return false
        val maxUnit = minOf(12, text.length / 4)
        for (unitLen in 2..maxUnit) {
            val limit = text.length - unitLen * 4
            for (start in 0..limit) {
                var allMatch = true
                for (rep in 1 until 4) {
                    if (!text.regionMatches(start, text, start + rep * unitLen, unitLen)) {
                        allMatch = false
                        break
                    }
                }
                if (allMatch) return true
            }
        }
        return false
    }

    private fun kanaRatio(text: String): Float {
        if (text.isEmpty()) return 0f
        var kana = 0
        var total = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val script = UnicodeScript.of(cp)
            if (script == UnicodeScript.HIRAGANA || script == UnicodeScript.KATAKANA) kana++
            total++
            i += Character.charCount(cp)
        }
        return if (total == 0) 0f else kana.toFloat() / total.toFloat()
    }

    private fun describeBubbleReason(code: String): String = when (code) {
        "complex_bg:no_stable_background_seed" -> "复杂背景：无稳定底色种子"
        "complex_bg:high_frequency_text_region" -> "复杂背景：高频网点/棋盘格纹理"
        "complex_bg:high_bg_jump_rate" -> "复杂背景：底色像素高频跳变"
        "complex_bg:screentone_or_artwork_holes" -> "复杂背景：非文本内区含网点或线稿空洞"
        "complex_bg:high_outer_jump_rate" -> "复杂背景：非文本内区亮度跃变过高"
        "complex_bg:high_edge_density" -> "复杂背景：非文本内区线稿边缘密度过高"
        "complex_bg:high_local_variance" -> "复杂背景：局部纹理方差/拉普拉斯过高"
        "complex_bg:unframed_boundary_leak" -> "边界不可靠：开口区域局部背景既非均匀纯色也非平滑渐变"
        "complex_bg:partial_leak_textured" -> "复杂背景：部分开口且背景含纹理"
        "complex_bg:dark_open_high_variance" -> "复杂背景：极暗开放区亮度方差过高"
        "complex_bg:open_neutral_gray_panel" -> "复杂背景：开放暗灰面板，裁剪后底色仍不可靠"
        "complex_bg:sfx_boundary_leak",
        "complex_bg:sfx_partial_leak",
        "complex_bg:sfx_requires_closed_solid_bubble" -> "复杂背景：拟声词/艺术字背景保护"
        "complex_bg:non_uniform_background" -> "复杂背景：非均匀渐变或复杂底图"
        "unreliable_bubble:coverage_too_low" -> "边界不可靠：气泡连通域覆盖文本不足"
        "unreliable_bubble:source_mask_truncated" -> "边界不可靠：安全遮罩严重截断原字框"
        "unreliable_bubble:incomplete_line_coverage" -> "边界不可靠：未能为每行确定安全擦字区域"
        "unreliable_bubble:eroded_mask_too_small" -> "边界不可靠：保护边线腐蚀后安全内区过小"
        "unreliable_bubble:too_few_background_pixels" -> "采样不足：有效背景采样像素不足"
        "unreliable_bubble:no_bfs_seed" -> "采样不足：文本框内无可用低梯度底色种子"
        else -> code
    }

    private fun fallbackItem(
        region: TextRegion,
        screenSourceBox: PixelBox,
        screenSourcePolygon: List<Point2i>,
        screenBubbleBounds: PixelBox?,
        debugGlyphMaskBoundsInScreen: PixelBox?
    ): InPlaceRenderItem = InPlaceRenderItem(
        region = region,
        screenSourceBox = screenSourceBox,
        screenSourcePolygon = screenSourcePolygon,
        screenBubbleBounds = screenBubbleBounds,
        screenTypesetBox = null,
        patchScreenBox = null,
        patchArgb = null,
        fontSizePx = 0f,
        textColor = region.estimatedTextColor,
        lines = emptyList(),
        debugGlyphMaskBoundsInScreen = debugGlyphMaskBoundsInScreen
    )
}
