package com.screentrans.app.inpaint

import android.graphics.Bitmap
import com.screentrans.app.capture.FrameCoordinateMapper
import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.BackgroundKind
import com.screentrans.app.model.DisplayMode
import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.InPlaceRenderFrame
import com.screentrans.app.model.InPlaceRenderItem
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.Point2i
import com.screentrans.app.model.RegionStatus
import com.screentrans.app.model.TextRegion
import com.screentrans.app.model.TranslatedOverlayBlock
import com.screentrans.app.model.TypesetLine
import com.screentrans.app.model.boxToPolygon

/**
 * 漫画原位嵌字核心引擎：
 *
 * 严格执行四段式流水线与铁律顺序：
 * `BubbleMaskDetector → GlyphMaskExtractor → BubbleTypesetter → (仅在确认完全容纳后) LocalBackgroundInpainter`
 *
 * - 绝不使用白色矩形盖白或独立卡片冒充原位嵌字；
 * - 只有确认中文在最小可读字号（11.5dp）以上能完整排进气泡不规则轮廓内，才生成透明底字形擦除补丁并标记 [RegionStatus.TYPESET_READY]；
 * - 背景复杂、网点/线稿区域、边界不可靠或空间不足时，一律保持 `patchArgb = null`，完整保留原日文与原画，译文同步写入 `compatBlocks` 供「横排全文」查看；
 * - 所有输出屏幕坐标均经由 [FrameCoordinateMapper] 统一映射。
 */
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
        val image = if (frameBitmap.config == Bitmap.Config.HARDWARE) {
            val software = checkNotNull(frameBitmap.copy(Bitmap.Config.ARGB_8888, false)) {
                "无法复制硬件位图用于像素分析"
            }
            try {
                ArgbImage.fromAndroidBitmap(software)
            } finally {
                software.recycle()
            }
        } else {
            ArgbImage.fromAndroidBitmap(frameBitmap)
        }
        return buildRenderFrameFromArgb(
            image = image,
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
            val result = processRegion(
                image = image,
                region = region,
                contentBounds = contentBounds,
                mapper = mapper,
                density = density,
                measureWidth = measureWidth,
                lineHeight = lineHeight,
                scaleX = frameToScreenScaleX,
                scaleY = frameToScreenScaleY
            )
            val columns = region.columnBoxesInOrder.map { mapper.rawFrameBoxToScreen(it) }
            val item = if (debugEnabled) {
                val roi = (result.region.bubbleBoundsInFrame ?: region.sourceBoundsInFrame)
                    .expand(4, 4).intersect(imageBounds)
                result.copy(
                    screenColumnBoxesInOrder = columns,
                    debugOriginalRoiScreenBox = roi?.let(mapper::rawFrameBoxToScreen),
                    debugOriginalRoiArgb = roi?.let { crop(image, it) },
                    debugGlyphMaskArgb = result.region.glyphMask?.let { mask ->
                        ArgbImage(mask.width, mask.height, IntArray(mask.alpha.size) { i ->
                            if (mask.alpha[i].toInt() != 0) 0xD8FF00CC.toInt() else 0
                        })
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

    private fun processRegion(
        image: ArgbImage,
        region: TextRegion,
        contentBounds: PixelBox,
        mapper: FrameCoordinateMapper,
        density: Float,
        measureWidth: (String, Float) -> Float,
        lineHeight: (Float) -> Float,
        scaleX: Float,
        scaleY: Float
    ): InPlaceRenderItem {
        val sourcePolygon = region.sourcePolygonInFrame.ifEmpty { boxToPolygon(region.sourceBoundsInFrame) }
        val screenSourceBox = mapper.rawFrameBoxToScreen(region.sourceBoundsInFrame)
        val screenSourcePolygon = mapper.rawFramePolygonToScreen(sourcePolygon)

        // 0. 翻译失败或译文为空：绝不擦除原文
        if (region.status == RegionStatus.FALLBACK_TRANSLATION_FAILED || region.translatedText.isBlank()) {
            val updated = region.copy(
                bubbleBoundsInFrame = null,
                bubbleMask = null,
                glyphMask = null,
                typesetBoundsInFrame = null,
                status = RegionStatus.FALLBACK_TRANSLATION_FAILED,
                fallbackReason = region.fallbackReason ?: "translation_empty_or_failed"
            )
            return fallbackItem(
                region = updated,
                screenSourceBox = screenSourceBox,
                screenSourcePolygon = screenSourcePolygon,
                screenBubbleBounds = null,
                debugGlyphMaskBoundsInScreen = null
            )
        }

        // 1. 气泡遮罩与局部背景安全性检测
        val bubble = BubbleMaskDetector.detect(image, region, contentBounds)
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
                    "气泡边界不可靠"
                } else "复杂背景/线稿保护"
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

        // 2. 精细字形遮罩提取（严格与 erodedMask 求交）
        val glyphMask = GlyphMaskExtractor.extract(image, region, bubble, density)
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
                fallbackReason = "气泡边界不可靠"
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

        // 3. 关键铁律：先在不规则气泡内部尝试排布中文，确认完全容纳前绝不生成擦除补丁！
        val typeset = BubbleTypesetter.typeset(
            translatedText = region.translatedText,
            erodedMask = bubble.erodedMask,
            bgColor = bubble.bgColor,
            density = density,
            measureWidth = measureWidth,
            lineHeight = lineHeight,
            scaleX = scaleX,
            scaleY = scaleY
        )
        if (typeset == null || !typeset.fit || typeset.lines.none { it.text.isNotBlank() }) {
            val updated = region.copy(
                bubbleBoundsInFrame = bubble.bubbleBounds,
                bubbleMask = bubble.erodedMask,
                glyphMask = glyphMask,
                typesetBoundsInFrame = null,
                backgroundKind = bubble.kind,
                estimatedBgColor = bubble.bgColor,
                estimatedTextColor = initialTextColor,
                status = RegionStatus.FALLBACK_TEXT_OVERFLOW,
                fallbackReason = "气泡空间不足，见全文"
            )
            return fallbackItem(
                region = updated,
                screenSourceBox = screenSourceBox,
                screenSourcePolygon = screenSourcePolygon,
                screenBubbleBounds = screenBubbleBounds,
                debugGlyphMaskBoundsInScreen = debugGlyphScreenBox
            )
        }

        // 4. 仅在确认中文完全放得进气泡内部后，才调用 LocalBackgroundInpainter 生成局部擦除补丁
        val patchResult = LocalBackgroundInpainter.inpaint(image, bubble, glyphMask)
        if (patchResult == null) {
            val updated = region.copy(
                bubbleBoundsInFrame = bubble.bubbleBounds,
                bubbleMask = bubble.erodedMask,
                glyphMask = glyphMask,
                typesetBoundsInFrame = null,
                backgroundKind = BackgroundKind.COMPLEX_OR_UNSAFE,
                estimatedBgColor = bubble.bgColor,
                estimatedTextColor = typeset.textColor,
                status = RegionStatus.FALLBACK_COMPLEX_BG,
                fallbackReason = "复杂背景/线稿保护"
            )
            return fallbackItem(
                region = updated,
                screenSourceBox = screenSourceBox,
                screenSourcePolygon = screenSourcePolygon,
                screenBubbleBounds = screenBubbleBounds,
                debugGlyphMaskBoundsInScreen = debugGlyphScreenBox
            )
        }

        val finalTextColor = BubbleTypesetter.selectHighContrastTextColor(patchResult.restoredBgColor)
        val screenTypesetBox = typeset.typesetBoundsInFrame?.let(mapper::rawFrameBoxToScreen)
        val patchScreenBox = mapper.rawFrameBoxToScreen(patchResult.patchBoundsInFrame)
        val screenLines = typeset.lines.map { line ->
            val (sx, sy) = mapper.rawFramePointToScreen(line.xInFrame, line.baselineYInFrame)
            TypesetLine(
                text = line.text,
                xInScreen = sx,
                baselineYInScreen = sy,
                widthPx = line.widthPx
            )
        }

        val readyRegion = region.copy(
            bubbleBoundsInFrame = bubble.bubbleBounds,
            bubbleMask = bubble.erodedMask,
            glyphMask = glyphMask,
            typesetBoundsInFrame = typeset.typesetBoundsInFrame,
            backgroundKind = bubble.kind,
            estimatedBgColor = patchResult.restoredBgColor,
            estimatedTextColor = finalTextColor,
            status = RegionStatus.TYPESET_READY,
            fallbackReason = null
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
            debugGlyphMaskBoundsInScreen = debugGlyphScreenBox
        )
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