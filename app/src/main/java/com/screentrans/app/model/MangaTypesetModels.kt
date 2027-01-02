package com.screentrans.app.model

import android.graphics.Bitmap
import com.screentrans.app.ocr.TextOrientation

/**
 * 覆盖层显示模式：
 * - [MANGA_INPLACE]：默认漫画原位嵌字模式（擦除字形、恢复局部底色、气泡内排中文，不绘卡片）
 * - [COMPAT_CARD]：兼容悬浮卡片模式（用户主动切换）
 */
enum class DisplayMode(val id: String, val displayName: String) {
    MANGA_INPLACE("manga_inplace", "漫画原位嵌字"),
    COMPAT_CARD("compat_card", "兼容悬浮卡片");

    companion object {
        fun fromId(id: String?): DisplayMode =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: MANGA_INPLACE
    }
}

/**
 * 局部背景类型分级
 */
enum class BackgroundKind {
    /** 白底、灰底、黑底等纯色对白气泡或纯色旁白框 */
    SOLID_BUBBLE,

    /** 轻微渐变或平滑低方差底色 */
    LIGHT_GRADIENT,

    /** 网点、复杂纹理、人物线稿/人脸附近或边界不可靠区域：默认保留原文不破坏原画 */
    COMPLEX_OR_UNSAFE
}

/**
 * 文本区域角色（用于分组约束与安全降级判断，绝不无脑删除英文/人名/片假名/拟声词）
 */
enum class RegionRole {
    DIALOGUE,
    NARRATION,
    SMALL_NOTE,
    SFX_OR_DISPLAY
}

/**
 * 单个文本区域的嵌字处理状态
 */
enum class RegionStatus(val label: String) {
    /** 已提交补丁与中文绘制（不代表擦除质量已外部目视验净） */
    TYPESET_READY("已提交原位嵌字"),
    SFX_CAPTION("效果字旁注（保留原画）"),
    BODY_CAPTION("正文旁注（保留原画）"),
    OUTLINED_TRANSLATION("原位描边（未擦原字）"),
    FALLBACK_UNRELIABLE_BUBBLE("保留原文（气泡边界不可靠）"),
    FALLBACK_COMPLEX_BG("保留原文（复杂背景/线稿保护）"),
    FALLBACK_TEXT_OVERFLOW("保留原文（气泡空间不足，见全文）"),
    FALLBACK_UNRELIABLE_TEXT("保留原文（文本/译文质量不可靠）"),
    FALLBACK_TRANSLATION_FAILED("保留原文（翻译失败）"),
    FILTERED_NON_BODY("已过滤非正文（未送译）");

    val isCaption: Boolean get() = this == SFX_CAPTION || this == BODY_CAPTION

    val isTextOnly: Boolean get() = isCaption || this == OUTLINED_TRANSLATION

    // 兼容模式下正文走卡片，保留既有的效果字旁注。
    fun drawsTextIn(mode: DisplayMode): Boolean =
        this == SFX_CAPTION || (mode == DisplayMode.MANGA_INPLACE && (this == TYPESET_READY || isTextOnly))
}

/**
 * 调试构建同帧分层预览阶段：
 * 原图 ROI -> 字形遮罩 -> 仅擦字（不画中文）-> 最终嵌字。
 */
enum class DebugPreviewStage(val displayName: String) {
    FINAL_TYPESET("最终嵌字"),
    ORIGINAL_ROI("原图ROI"),
    GLYPH_MASK("字形遮罩"),
    ERASE_ONLY("仅擦字");

    fun next(): DebugPreviewStage = when (this) {
        FINAL_TYPESET -> ORIGINAL_ROI
        ORIGINAL_ROI -> GLYPH_MASK
        GLYPH_MASK -> ERASE_ONLY
        ERASE_ONLY -> FINAL_TYPESET
    }
}

/**
 * 纯 Kotlin 二维整数坐标点（供多边形顶点与遮罩原点复用）
 */
data class Point2i(val x: Int, val y: Int)

/**
 * 同一帧的全链路坐标与捕获元数据。
 * 截图、OCR、气泡检测、背景修复、排版与渲染均引用同一份元数据，杜绝魔法偏移。
 */
data class FrameCaptureMetadata(
    val frameId: Long,
    val timestampMs: Long,
    val captureWidth: Int,
    val captureHeight: Int,
    /** 截图中除去 MediaProjection 留黑后的有效画面区（在 capture 像素坐标系内） */
    val contentBoundsInFrame: PixelBox,
    val ocrInputWidth: Int = captureWidth,
    val ocrInputHeight: Int = captureHeight,
    val cropLeft: Int = 0,
    val cropTop: Int = 0,
    val scaleX: Float = 1f,
    val scaleY: Float = 1f,
    val rotationDegrees: Int = 0,
    val screenWidth: Int = captureWidth,
    val screenHeight: Int = captureHeight,
    /** 物理屏幕坐标系下排除状态栏、导航栏与刘海后的安全显示区 */
    val safeScreenBounds: PixelBox = PixelBox(0, 0, screenWidth, screenHeight)
)

/**
 * 纯 Kotlin 局部/整帧 ARGB 像素缓冲（零 Android 依赖，真机 Bitmap 与 JVM 单测共用）
 */
class ArgbImage(
    val width: Int,
    val height: Int,
    val pixels: IntArray
) {
    init {
        require(width > 0 && height > 0) { "图像尺寸必须大于 0" }
        require(pixels.size == width * height) { "像素数组长度与宽高不匹配" }
    }

    fun getPixel(x: Int, y: Int): Int = pixels[y * width + x]

    fun setPixel(x: Int, y: Int, argb: Int) {
        pixels[y * width + x] = argb
    }

    fun crop(box: PixelBox): ArgbImage {
        val clipped = box.intersect(PixelBox(0, 0, width, height))
            ?: throw IllegalArgumentException("裁剪区域为空或越界")
        val out = IntArray(clipped.width * clipped.height)
        for (row in 0 until clipped.height) {
            System.arraycopy(
                pixels,
                (clipped.top + row) * width + clipped.left,
                out,
                row * clipped.width,
                clipped.width
            )
        }
        return ArgbImage(clipped.width, clipped.height, out)
    }

    fun toAndroidBitmap(): Bitmap =
        Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)

    companion object {
        fun fromAndroidBitmap(bitmap: Bitmap, roi: PixelBox? = null): ArgbImage {
            val full = PixelBox(0, 0, bitmap.width, bitmap.height)
            val region = roi?.intersect(full) ?: full
            require(!region.isEmpty) { "位图提取区域为空" }
            val pixels = IntArray(region.width * region.height)
            bitmap.getPixels(pixels, 0, region.width, region.left, region.top, region.width, region.height)
            return ArgbImage(region.width, region.height, pixels)
        }
    }
}

/**
 * 局部 ROI 2D 遮罩（0 表示遮罩外，1..255 表示遮罩内/抗锯齿权重）
 */
class Mask2D(
    val originX: Int,
    val originY: Int,
    val width: Int,
    val height: Int,
    val alpha: ByteArray
) {
    init {
        require(width >= 0 && height >= 0) { "遮罩宽高不能为负" }
        require(alpha.size == width * height) { "遮罩字节数与宽高不匹配" }
    }

    val bounds: PixelBox get() = PixelBox(originX, originY, originX + width, originY + height)

    fun alphaAt(globalX: Int, globalY: Int): Int {
        val lx = globalX - originX
        val ly = globalY - originY
        if (lx !in 0 until width || ly !in 0 until height) return 0
        return alpha[ly * width + lx].toInt() and 0xFF
    }

    fun isInside(globalX: Int, globalY: Int, threshold: Int = 128): Boolean =
        alphaAt(globalX, globalY) >= threshold

    fun activePixelCount(threshold: Int = 1): Int {
        var count = 0
        for (b in alpha) {
            if ((b.toInt() and 0xFF) >= threshold) count++
        }
        return count
    }

    /**
     * 查询指定全局纵坐标 y 处遮罩内部最宽的连续水平区间 [left, right]（用于不规则气泡逐行排中文）。
     */
    fun widestHorizontalSpanAt(globalY: Int, threshold: Int = 128): IntRange? {
        val ly = globalY - originY
        if (ly !in 0 until height) return null
        return widestSpan(ly * width, 1, width, originX, threshold)
    }

    /** 指定全局横坐标处最长的连续垂直区间，返回包含两端的全局 y 坐标。 */
    fun widestVerticalSpanAt(globalX: Int, threshold: Int = 128): IntRange? {
        val lx = globalX - originX
        if (lx !in 0 until width) return null
        return widestSpan(lx, width, height, originY, threshold)
    }

    private fun widestSpan(offset: Int, stride: Int, length: Int, origin: Int, threshold: Int): IntRange? {
        var bestStart = -1
        var bestLen = 0
        var runStart = -1
        for (i in 0 until length) {
            val inside = (alpha[offset + i * stride].toInt() and 0xFF) >= threshold
            if (inside) {
                if (runStart < 0) runStart = i
            } else if (runStart >= 0) {
                val len = i - runStart
                if (len > bestLen) {
                    bestLen = len
                    bestStart = runStart
                }
                runStart = -1
            }
        }
        if (runStart >= 0) {
            val len = length - runStart
            if (len > bestLen) {
                bestLen = len
                bestStart = runStart
            }
        }
        return if (bestLen > 0) (origin + bestStart) until (origin + bestStart + bestLen) else null
    }
}

/**
 * OCR 层级元素（Element）
 */
data class OcrElementInfo(
    val text: String,
    val box: PixelBox,
    val polygon: List<Point2i> = boxToPolygon(box),
    val confidence: Float? = null
)

/**
 * OCR 层级行/列（Line）
 */
data class OcrLineInfo(
    val text: String,
    val box: PixelBox,
    val polygon: List<Point2i> = boxToPolygon(box),
    val confidence: Float? = null,
    val elements: List<OcrElementInfo> = emptyList()
)

/**
 * OCR 层级块（TextBlock）
 */
data class OcrBlockInfo(
    val id: Int,
    val text: String,
    val box: PixelBox,
    val polygon: List<Point2i> = boxToPolygon(box),
    val lines: List<OcrLineInfo> = emptyList(),
    val confidence: Float? = null
)

/**
 * 单个文本区域的完整诊断统计（供真机诊断面板核查背景复杂度、字形遮罩、排版字号与降级原因）。
 */
data class RegionDiagnostics(
    val validBgSampleCount: Int = 0,
    val dominantColorRatio: Float = 0f,
    val bgLuminance: Float = 0f,
    val bgVariance: Float = 0f,
    val protectionReason: String = "",
    val glyphMaskBounds: PixelBox? = null,
    val glyphMaskPixelCount: Int = 0,
    val typesetAreaBounds: PixelBox? = null,
    val minFontSizePx: Float = 0f,
    val finalFontSizePx: Float = 0f,
    val outcomeDetail: String = "",
    val unrecognizedInkRatio: Float = 0f,
    val tracePipelineSummary: String = "",
    val filterCategory: String = "",
    val boundaryEvidence: String = "",
    val cropReason: String = "",
    val perLineAvailableWidthsPx: List<Int> = emptyList(),
    val rawRecognizerLineCount: Int = 0,
    val mergeDecisionNote: String = ""
)

/**
 * 统一的文本区域模型：贯穿 OCR → 气泡分组 → 翻译 → 遮罩/修复 → 排版 → 渲染 → 横排全文对照。
 */
data class TextRegion(
    val regionId: String,
    val frameId: Long,
    val rawOcrText: String,
    val mergedSourceText: String,
    val translatedText: String = "",
    /** 端到端对照链：实际送译输入、引擎原始返回与缓存命中（仅本地调试/全文视图可见，严禁写入普通日志） */
    val sentToTranslatorText: String = "",
    val rawTranslatedText: String = "",
    val translationFromCache: Boolean = false,
    val unrecognizedInkRatio: Float = 0f,
    val sourceBoundsInFrame: PixelBox,
    val sourcePolygonInFrame: List<Point2i> = boxToPolygon(sourceBoundsInFrame),
    val orientation: TextOrientation = TextOrientation.HORIZONTAL,
    val role: RegionRole = RegionRole.DIALOGUE,
    val confidence: Float? = null,
    val sourceLineBoxesInFrame: List<PixelBox> = listOf(sourceBoundsInFrame),
    /** 气泡内按最终阅读顺序排列的逐列/逐行外接框（竖排从右到左，横排从上到下） */
    val columnBoxesInOrder: List<PixelBox> = sourceLineBoxesInFrame,
    /** 与 [columnBoxesInOrder] 一一对应的逐列/逐行原始 OCR 文本（仅供调试页与诊断核对） */
    val columnTextsInOrder: List<String> = emptyList(),
    val reOcrAttempted: Boolean = false,
    val reOcrImproved: Boolean = false,
    val bubbleBoundsInFrame: PixelBox? = null,
    val bubbleMask: Mask2D? = null,
    val glyphMask: Mask2D? = null,
    val typesetBoundsInFrame: PixelBox? = null,
    val backgroundKind: BackgroundKind = BackgroundKind.COMPLEX_OR_UNSAFE,
    val estimatedBgColor: Int = 0xFFFFFFFF.toInt(),
    val estimatedTextColor: Int = 0xFF181818.toInt(),
    val status: RegionStatus = RegionStatus.FALLBACK_UNRELIABLE_BUBBLE,
    val fallbackReason: String? = null,
    val diagnostics: RegionDiagnostics? = null,
    /** 产生本区域译文的引擎，使用路由后的实际 ID，不能从界面文字推断。 */
    val translationEngineId: String? = null,
    /** 检测器的帧坐标字形概率图，与最终擦除遮罩分开保存。 */
    val detectorGlyphMask: Mask2D? = null
)

/**
 * 屏幕坐标系下的一行或一列。x 始终为左边缘，竖排时基线属于首字，widthPx 为列宽。
 */
data class TypesetLine(
    val text: String,
    val xInScreen: Float,
    val baselineYInScreen: Float,
    val widthPx: Float,
    val isVertical: Boolean = false,
    val charStepPx: Float = 0f
)

/**
 * 单个区域的原位嵌字渲染项（所有坐标均已通过 FrameCoordinateMapper 映射到物理屏幕坐标系）
 */
data class InPlaceRenderItem(
    val region: TextRegion,
    val screenSourceBox: PixelBox,
    val screenSourcePolygon: List<Point2i>,
    val screenBubbleBounds: PixelBox?,
    val screenTypesetBox: PixelBox?,
    /** 仅覆盖字形遮罩区域的局部修复补丁（透明底），FALLBACK 状态时为 null */
    val patchScreenBox: PixelBox?,
    val patchArgb: ArgbImage?,
    val fontSizePx: Float,
    val textColor: Int,
    val lines: List<TypesetLine>,
    /** 调试模式绘制实际字形遮罩轮廓用 */
    val debugGlyphMaskBoundsInScreen: PixelBox? = null,
    /** 按最终阅读顺序映射至物理屏幕坐标系的逐列/逐行外接框（调试绘制列编号与排序箭头用） */
    val screenColumnBoxesInOrder: List<PixelBox> = emptyList(),
    /** 调试模式同帧分层预览：原图 ROI 屏幕框与像素（仅 debugEnabled=true 时填充） */
    val debugOriginalRoiScreenBox: PixelBox? = null,
    val debugOriginalRoiArgb: ArgbImage? = null,
    /** 调试模式同帧分层预览：字形遮罩可视像素图（与 patchScreenBox 或 debugGlyphMaskBoundsInScreen 对齐，仅 debugEnabled=true 时填充） */
    val debugGlyphMaskArgb: ArgbImage? = null,
    /** 高方差/过渡底色时的反色描边兜底（借鉴 DeepTranslate 轻量渲染策略），null 表示不描边 */
    val textStrokeColor: Int? = null,
    val textStrokeWidthPx: Float = 0f
)

/**
 * 同一帧原子提交的完整渲染数据（底图补丁 + 译文字形 + 兼容卡片 + 横排原文对照 + 调试信息）
 */
data class InPlaceRenderFrame(
    val frameId: Long,
    val meta: FrameCaptureMetadata,
    val engineLabel: String,
    val displayMode: DisplayMode,
    val debugEnabled: Boolean,
    val items: List<InPlaceRenderItem>,
    val compatBlocks: List<TranslatedOverlayBlock>,
    val debugPreviewStage: DebugPreviewStage = DebugPreviewStage.FINAL_TYPESET
)

fun boxToPolygon(box: PixelBox): List<Point2i> = listOf(
    Point2i(box.left, box.top),
    Point2i(box.right, box.top),
    Point2i(box.right, box.bottom),
    Point2i(box.left, box.bottom)
)

data class DetectorBubbleHint(
    val bubbleId: Int,
    val bounds: PixelBox,
    val confidence: Float = 1f
)

data class DetectorLineHint(
    val bounds: PixelBox,
    val bubbleId: Int? = null,
    val confidence: Float = 1f,
    val glyphMask: Mask2D? = null,
    /** Optional Korean recognition input only. Never project this into a repair mask. */
    val glowInput: ArgbImage? = null,
    val glowBounds: PixelBox? = null,
    val doubleVowelArm: Boolean = false,
    val joinedFragments: Boolean = false,
    /** No detector evidence. Only the Korean recognizer may accept this prepared input. */
    val supplementalGlow: Boolean = false
)

data class ComicDetectorHints(
    val bubbles: List<DetectorBubbleHint> = emptyList(),
    val lines: List<DetectorLineHint> = emptyList()
)

internal const val DETECTOR_STRONG_ALPHA = 153
internal const val DETECTOR_WEAK_ALPHA = 64
