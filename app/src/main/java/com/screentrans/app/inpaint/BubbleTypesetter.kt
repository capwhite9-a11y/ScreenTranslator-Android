package com.screentrans.app.inpaint

import com.screentrans.app.model.BackgroundKind
import com.screentrans.app.model.Mask2D
import com.screentrans.app.model.PixelBox
import java.lang.Character.UnicodeScript
import java.text.BreakIterator
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * 帧坐标系下的一行或一列。x 为左边缘，竖排基线指首字，宽度以屏幕像素计。
 */
data class FrameTypesetLine(
    val text: String,
    val xInFrame: Float,
    val topInFrame: Float,
    val bottomInFrame: Float,
    val baselineYInFrame: Float,
    val widthPx: Float,
    val availableWidthPx: Float,
    val isVertical: Boolean = false,
    val charStepInFrame: Float = 0f
)

/**
 * 气泡不规则轮廓内中文排版结果。
 * 若 [fit] == false，表示在该气泡的可读字号范围内无法完整放下，
 * 调用方必须降级保留原文，绝不无限缩字、静默截断或移出气泡。
 */
data class BubbleTypesetResult(
    val fit: Boolean,
    val fontSizePx: Float,
    val lineSpacingFactor: Float,
    val textColor: Int,
    val typesetBoundsInFrame: PixelBox?,
    val lines: List<FrameTypesetLine>,
    val reason: String,
    val perLineAvailableWidthsPx: List<Int> = emptyList(),
    val minFontSizePx: Float = 0f,
    // 横排检查末行，竖排检查所有自动换出的单字列。
    val hasTrailingOrphan: Boolean = false
)

/**
 * 不规则气泡内部中文排版器：
 * 1. 每行（列）覆盖的全部扫描线求交集，绝不以矩形外框代替椭圆/不规则气泡内区；
 * 2. 先在舒适字号范围内比较横竖排，仅当均放不下时才为小气泡尝试紧凑字号；
 * 3. 强制遵守中文标点避头尾（行首禁 `，。！？、；：）》」』】…—,.!?;:`，行尾禁 `（《「『【([`）、
 *    英文单词不断词以及每行测量宽度 <= 该行气泡轮廓内可用宽度；
 * 4. 按 W3C 相对亮度自动选取高对比度深灰或纯白字色。
 */
object BubbleTypesetter {
    const val MAX_FONT_DP = 20f
    const val MIN_READABLE_DP = 11.5f
    const val MIN_COMPACT_READABLE_DP = 6.5f
    private const val VERTICAL_ASPECT = 1.35f
    private const val VERTICAL_CHAR_STEP = 1.08f
    private const val VERTICAL_BASELINE_FRACTION = 0.80f
    private const val COMFORTABLE_COLUMN_STEP = 1.24f
    private const val COMPACT_COLUMN_STEP = 1.15f
    private const val NARROW_COLUMN_STEP = 1.10f
    private const val FONT_ADVANTAGE = 1.08f
    const val COMFORTABLE_LINE_SPACING = 1.22f
    const val COMPACT_LINE_SPACING = 1.12f

    const val DARK_TEXT_COLOR: Int = 0xFF1A1A1A.toInt()
    const val LIGHT_TEXT_COLOR: Int = 0xFFFFFFFF.toInt()

    private const val NO_LINE_START_CHARS = "，。！？、；：）》」』】〉〕…—·,.!?:;)]}”’"
    private const val NO_LINE_END_CHARS = "（《「『【〈〔([“‘{"
    private const val MAX_CANDIDATE_LINES = 24
    private const val ORPHAN_PENALTY = 16.0
    private const val SINGLE_GLYPH_COLUMN_PENALTY = 128.0
    private const val COLUMN_VARIANCE_WEIGHT = 0.08
    private const val WORD_SPLIT_PENALTY = 32.0
    private const val ORPHAN_MERGE_WIDTH_TOLERANCE = 1.08f

    /**
     * 竖排标点映射表（借鉴 DeepTranslate xS/wS，供竖排排版路径复用）。
     */
    val VERTICAL_PUNCTUATION_MAP: Map<Char, Char> = mapOf(
        '「' to '﹁', '」' to '﹂',
        '『' to '﹃', '』' to '﹄',
        '（' to '︵', '）' to '︶',
        '《' to '︽', '》' to '︾',
        '〈' to '︿', '〉' to '﹀',
        '【' to '︻', '】' to '︼',
        '〔' to '︹', '〕' to '︺',
        '…' to '︙', '—' to '︱',
        'ー' to '丨', '～' to '︴', '〜' to '︴',
        '(' to '︵', ')' to '︶',
        '[' to '﹇', ']' to '﹈',
        '{' to '︷', '}' to '︸'
    )

    fun mapVerticalPunctuation(text: String): String = buildString(text.length) {
        for (ch in text) append(VERTICAL_PUNCTUATION_MAP[ch] ?: ch)
    }

    /**
     * 反色文本描边兜底（借鉴 DeepTranslate cp）：
     * - 纯净均匀纯色气泡（SOLID_BUBBLE）不描边，保持原生漫画嵌字质感；
     * - 轻/彩色渐变且方差偏高或对比度偏弱时，返回高对比度反色描边色与宽度（>= 2px）。
     */
    fun selectInverseStroke(
        textColor: Int,
        bgColor: Int,
        backgroundKind: BackgroundKind,
        bgVariance: Float,
        fontSizePx: Float
    ): Pair<Int?, Float> {
        if (backgroundKind != BackgroundKind.LIGHT_GRADIENT) return null to 0f
        val textLum = relativeLuminance(argbRed(textColor), argbGreen(textColor), argbBlue(textColor))
        val bgLum = relativeLuminance(argbRed(bgColor), argbGreen(bgColor), argbBlue(bgColor))
        val hi = maxOf(textLum, bgLum)
        val lo = minOf(textLum, bgLum)
        val contrast = (hi + 0.05) / (lo + 0.05)
        if (bgVariance < 90f && contrast >= 7.0) return null to 0f
        val strokeColor = if (textLum < 0.35) 0xE6FFFFFF.toInt() else 0xE6141414.toInt()
        val strokeWidth = inverseStrokeWidth(fontSizePx)
        return strokeColor to strokeWidth
    }

    private fun inverseStrokeWidth(font: Float) = maxOf(2f, font * 0.14f)

    /** 屏幕像素，相对横排左基线或竖排字格中心，含绘制字体的加粗和悬垂。 */
    data class InkBounds(val left: Float, val top: Float, val right: Float, val bottom: Float)

    fun selectHighContrastTextColor(bgColor: Int): Int {
        val bgLum = relativeLuminance(argbRed(bgColor), argbGreen(bgColor), argbBlue(bgColor))
        val darkLum = relativeLuminance(argbRed(DARK_TEXT_COLOR), argbGreen(DARK_TEXT_COLOR), argbBlue(DARK_TEXT_COLOR))
        val whiteContrast = (1.0 + 0.05) / (bgLum + 0.05)
        val darkContrast = (bgLum + 0.05) / (darkLum + 0.05)
        return if (darkContrast >= whiteContrast) DARK_TEXT_COLOR else LIGHT_TEXT_COLOR
    }

    /**
     * 在 [erodedMask] 内部为 [translatedText] 排版。[sourceGlyphSizePx] 为原字的屏幕像素估计。
     * [scaleX] / [scaleY] 为帧像素到屏幕像素的缩放因子（默认 1f），确保 [measureWidth] / [lineHeight]
     * 的屏幕像素度量与气泡内部实际屏幕跨度严格一致。
     */
    fun typeset(
        translatedText: String,
        erodedMask: Mask2D,
        bgColor: Int,
        density: Float,
        measureWidth: (String, Float) -> Float,
        lineHeight: (Float) -> Float = { it * COMFORTABLE_LINE_SPACING },
        scaleX: Float = 1f,
        scaleY: Float = 1f,
        sourceGlyphSizePx: Float = 0f,
        preferVertical: Boolean = false,
        allowCompactAdaptiveMin: Boolean = true,
        reserveStroke: Boolean = false,
        typesetLimits: PixelBox? = null,
        occupiedText: List<PixelBox> = emptyList(),
        measureInk: ((String, Float, Boolean) -> InkBounds)? = null,
        preferInset: Boolean = false
    ): BubbleTypesetResult {
        val textColor = selectHighContrastTextColor(bgColor)
        val normalized = translatedText.trim()
        if (normalized.isEmpty()) {
            return BubbleTypesetResult(
                fit = false,
                fontSizePx = 0f,
                lineSpacingFactor = COMFORTABLE_LINE_SPACING,
                textColor = textColor,
                typesetBoundsInFrame = null,
                lines = emptyList(),
                reason = "empty_text"
            )
        }

        val safeScaleX = scaleX.coerceAtLeast(0.01f)
        val safeScaleY = scaleY.coerceAtLeast(0.01f)
        val safeDensity = density.coerceAtLeast(0.5f)
        val standardMin = maxOf(MIN_READABLE_DP * safeDensity, MIN_READABLE_DP)
        val fullMax = maxOf(MAX_FONT_DP * safeDensity, standardMin)
        val rows = scanBands(erodedMask.originY, erodedMask.height) { erodedMask.widestHorizontalSpanAt(it) }
            ?: return BubbleTypesetResult(
                false, standardMin, COMPACT_LINE_SPACING, textColor, null, emptyList(),
                reason = "empty_mask_spans", minFontSizePx = standardMin
            )

        // 以有效扫描线计算屏幕尺寸，忽略遮罩周围的透明 ROI 留白。
        val screenWidth = rows.spanExtent * safeScaleX
        val screenHeight = (rows.last - rows.first + 1) * safeScaleY
        val shortSide = minOf(screenWidth, screenHeight)
        val tall = screenHeight >= screenWidth * VERTICAL_ASPECT
        val smallOrSlim = shortSide <= 5f * standardMin || maxOf(screenWidth, screenHeight) >= 1.8f * shortSide
        val narrow = shortSide < 4f * standardMin
        val sourcePx = sourceGlyphSizePx.takeIf { it.isFinite() && it > 0f }
        // 宽裕气泡可达 20dp。小气泡限制原字的放大倍数，但始终允许尝试标准字号。
        val adaptiveMax = if (sourcePx == null) fullMax else {
            maxOf(sourcePx * 1.55f, shortSide * 0.25f).coerceIn(standardMin, fullMax)
        }

        val paragraphs = buildKinsokuParagraphs(normalized)
        val split by lazy(LazyThreadSafetyMode.NONE) { splitHanWords(paragraphs) }
        // 竖排的扫描线从右往左。沿列方向使用实际 y 坐标，跨列方向以右边缘为原点。
        val right = erodedMask.originX + erodedMask.width
        val columns = if ((tall || preferVertical) && isCjkDominant(normalized)) {
            scanBands(0, erodedMask.width) { erodedMask.widestVerticalSpanAt(right - 1 - it) }
        } else null
        val verticalGlyphs = if (columns == null) emptyList() else {
            graphemes(mapVerticalPunctuation(normalized)).filterNot { it.isBlank() }.distinct()
        }
        val glyphCounts = HashMap<String, Int>()
        fun countGlyphs(s: String) = glyphCounts.getOrPut(s) { graphemes(s).size }

        // 检查最终绘制坐标。只缓存当前字号，避免二分搜索与多种分列重复测量同一字形。
        val inkCache = HashMap<String, InkBounds>()
        var cachedFont = 0f
        var cachedVertical = false
        fun validate(layout: BubbleTypesetResult): BubbleTypesetResult? {
            val font = layout.fontSizePx
            val vertical = layout.lines.first().isVertical
            if (font != cachedFont || vertical != cachedVertical) {
                inkCache.clear()
                cachedFont = font
                cachedVertical = vertical
            }
            // ROUND 描边向外扩半个线宽，再留一屏幕像素给抗锯齿和亚像素定位。
            val pad = 1f + if (reserveStroke) inverseStrokeWidth(font) * 0.5f else 0f
            var bounds = layout.typesetBoundsInFrame ?: return null
            for (line in layout.lines) {
                if (line.text.isBlank()) continue
                val x = line.xInFrame + if (vertical) line.widthPx * 0.5f / safeScaleX else 0f
                val glyphs = if (vertical) graphemes(line.text) else listOf(line.text)
                var lineBox: PixelBox? = null
                for ((i, glyph) in glyphs.withIndex()) {
                    val y = if (vertical) line.topInFrame + (i + 0.5f) * line.charStepInFrame else line.baselineYInFrame
                    val ink = inkCache.getOrPut(glyph) {
                        measureInk?.invoke(glyph, font, vertical) ?: run {
                            // 纯 JVM 调用方没有 Paint 时保守计入上升/下降区及标点所在的完整字格。
                            val h = maxOf(font * 1.2f, lineHeight(font))
                            if (vertical) InkBounds(-line.widthPx / 2, -h / 2, line.widthPx / 2, h / 2)
                            else InkBounds(0f, -h * 0.78f, line.widthPx, h * 0.22f)
                        }
                    }
                    val box = PixelBox(
                        floor(x + (ink.left - pad) / safeScaleX).toInt(),
                        floor(y + (ink.top - pad) / safeScaleY).toInt(),
                        ceil(x + (ink.right + pad) / safeScaleX).toInt(),
                        ceil(y + (ink.bottom + pad) / safeScaleY).toInt()
                    )
                    lineBox = lineBox?.union(box) ?: box
                }
                val drawn = lineBox ?: return null
                if (drawn.intersect(erodedMask.bounds) != drawn) return null
                for (y in drawn.top until drawn.bottom) {
                    val span = rows.spans[y - rows.origin]
                    if (span != null && drawn.left >= span.first && drawn.right <= span.last + 1) continue
                    // 同一行可能有多个互不相连的分镜，最长段之外仍须逐点核对。
                    for (px in drawn.left until drawn.right) if (!erodedMask.isInside(px, y)) return null
                }
                bounds = bounds.union(drawn)
            }
            if (typesetLimits != null && bounds.intersect(typesetLimits) != bounds) return null
            // Use the same frame coordinates for all bubbles, including actual ink and stroke padding.
            if (occupiedText.any { it.intersect(bounds) != null }) return null
            return layout.copy(typesetBoundsInFrame = bounds)
        }

        fun search(minPx: Float, maxPx: Float): BubbleTypesetResult? {
            val narrowPadding = minPx < standardMin || narrow
            val columnSteps = if (screenWidth < 4f * minPx) {
                floatArrayOf(COMFORTABLE_COLUMN_STEP, COMPACT_COLUMN_STEP, NARROW_COLUMN_STEP)
            } else floatArrayOf(COMFORTABLE_COLUMN_STEP, COMPACT_COLUMN_STEP)
            val rowSteps = floatArrayOf(COMFORTABLE_LINE_SPACING, COMPACT_LINE_SPACING)
            fun layout(vertical: Boolean, units: List<List<AtomicUnit>>): BubbleTypesetResult? =
                findFit(minPx, maxPx, if (vertical) columnSteps else rowSteps) { font, spacing ->
                    if (vertical) {
                        tryVerticalLayoutAtFont(
                            units, font, spacing, requireNotNull(columns), right, verticalGlyphs,
                            ::countGlyphs, measureWidth, safeDensity, safeScaleX, safeScaleY, textColor, ::validate
                        )
                    } else {
                        val lineStep = maxOf(font * spacing, lineHeight(font) * (spacing / 1.25f))
                        tryLayoutAtFont(
                            units, font, spacing, lineStep, measureWidth, rows, safeDensity,
                            safeScaleX, safeScaleY, textColor, narrowPadding, ::validate
                        )
                    }
                }

            // 两个方向都优先完整词。拆汉字时继续保留标点黏合、英文词和显式分段。
            fun direction(vertical: Boolean): BubbleTypesetResult? {
                val whole = layout(vertical, paragraphs)
                // 开放气泡锁定列端后，长短悬殊的整词列可能被迫缩到最小字号。再试均衡分列。
                val rebalance = vertical && preferVertical && typesetLimits != null && whole != null &&
                    whole.lines.maxOf { countGlyphs(it.text) } - whole.lines.minOf { countGlyphs(it.text) } >= 2
                if (whole != null && (!vertical || (!whole.hasTrailingOrphan && !rebalance))) return whole
                if (split == paragraphs) return whole
                // 保词只能排出孤列时，允许在汉字之间重选断点，标点黏合和显式换行不变。
                val alternative = layout(vertical, split)
                return if (whole == null || (alternative?.hasTrailingOrphan == false &&
                        (whole.hasTrailingOrphan || alternative.fontSizePx > whole.fontSizePx))) alternative else whole
            }

            val horizontal = direction(false)
            val vertical = if (columns != null) direction(true) else null
            val best = when {
                horizontal == null -> vertical
                vertical == null -> horizontal
                horizontal.fontSizePx > vertical.fontSizePx * FONT_ADVANTAGE -> horizontal
                vertical.fontSizePx > horizontal.fontSizePx * FONT_ADVANTAGE -> vertical
                horizontal.hasTrailingOrphan != vertical.hasTrailingOrphan ->
                    if (horizontal.hasTrailingOrphan) vertical else horizontal
                (tall || (preferVertical && screenHeight > screenWidth)) && !vertical.hasTrailingOrphan -> vertical
                else -> horizontal
            }
            return best?.copy(minFontSizePx = minPx)
        }

        // Keep a little breathing room for dialogue. Re-run wrapping and ink checks
        // at the smaller size instead of scaling already positioned baselines.
        val firstFit = search(standardMin, adaptiveMax)
        if (firstFit != null) {
            if (!preferInset || firstFit.fontSizePx <= standardMin * 1.08f) return firstFit
            val cap = maxOf(standardMin, firstFit.fontSizePx * .90f)
            return search(cap, cap)?.copy(minFontSizePx = firstFit.minFontSizePx) ?: firstFit
        }

        // 兼顾原字的 85% 和短边可容纳约五个字的尺度。限制合并框高估带来的影响，
        // 同时保留原有低密度屏幕的绝对像素保护，避免极窄缝隙被当成可用气泡。
        val compactFloor = maxOf(MIN_COMPACT_READABLE_DP * safeDensity, MIN_READABLE_DP)
        val byBubble = shortSide * 0.20f
        val bySource = sourcePx?.times(0.85f) ?: byBubble
        val adaptiveMin = if (allowCompactAdaptiveMin && smallOrSlim) {
            ((bySource + byBubble) / 2f).coerceIn(shortSide * 0.14f, shortSide * 0.23f)
                .coerceIn(compactFloor, standardMin)
        } else standardMin
        if (adaptiveMin < standardMin) search(adaptiveMin, standardMin)?.let { return it }

        // OCR 的合并框可能把原字估得过大。常规、按原字自适应两次尝试均失败后，
        // 用现有可读下限再试完整排版。仍须通过同一遮罩、墨迹和描边校验。
        val lastMin = if (allowCompactAdaptiveMin) compactFloor else standardMin
        if (lastMin < adaptiveMin) search(lastMin, adaptiveMin)?.let { return it }

        val diagWidths = sampleRepresentativeWidths(
            rows, lastMin, lineHeight, safeDensity, safeScaleX, safeScaleY, lastMin < standardMin || narrow
        )
        val fullTextWidth = measureWidth(normalized, lastMin)
        val reason = "overflow_at_min_readable_font(minFont=${"%.1f".format(lastMin)}px," +
            "reqW=${fullTextWidth.roundToInt()}px,usableH=${screenHeight.roundToInt()}px,lineWidths=$diagWidths)"
        return BubbleTypesetResult(
            false, lastMin, COMPACT_LINE_SPACING, textColor, null, emptyList(),
            reason, perLineAvailableWidthsPx = diagWidths, minFontSizePx = lastMin
        )
    }

    private fun isCjkDominant(text: String): Boolean {
        var cjk = 0
        var other = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            when (UnicodeScript.of(cp)) {
                UnicodeScript.HAN, UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA, UnicodeScript.HANGUL -> cjk++
                else -> if (Character.isLetterOrDigit(cp)) other++
            }
            i += Character.charCount(cp)
        }
        return cjk > other
    }

    private data class Bands(
        val origin: Int,
        val spans: Array<IntRange?>,
        val first: Int,
        val last: Int,
        val centroid: Float,
        val spanExtent: Int
    )

    private inline fun scanBands(origin: Int, count: Int, spanAt: (Int) -> IntRange?): Bands? {
        val spans = arrayOfNulls<IntRange>(count)
        var first = Int.MAX_VALUE
        var last = Int.MIN_VALUE
        var minStart = Int.MAX_VALUE
        var maxEnd = Int.MIN_VALUE
        var weightedSum = 0.0
        var weight = 0.0
        for (index in spans.indices) {
            val coord = origin + index
            val span = spanAt(coord) ?: continue
            spans[index] = span
            first = minOf(first, coord)
            last = coord
            minStart = minOf(minStart, span.first)
            maxEnd = maxOf(maxEnd, span.last)
            val length = (span.last - span.first + 1).toDouble()
            weightedSum += coord * length
            weight += length
        }
        if (weight == 0.0) return null
        return Bands(origin, spans, first, last, (weightedSum / weight).toFloat(), maxEnd - minStart + 1)
    }

    private fun findFit(
        minFontPx: Float,
        maxFontPx: Float,
        spacings: FloatArray,
        tryFit: (Float, Float) -> BubbleTypesetResult?
    ): BubbleTypesetResult? {
        var orphanFit: BubbleTypesetResult? = null
        for (spacing in spacings) {
            if (spacing == NARROW_COLUMN_STEP && orphanFit != null) break
            val floorFit = tryFit(minFontPx, spacing) ?: continue
            if (minFontPx == maxFontPx) {
                if (!floorFit.hasTrailingOrphan) return floorFit
                orphanFit = floorFit
                continue
            }
            var best = floorFit
            var low = minFontPx
            var high = maxFontPx
            val largest = tryFit(high, spacing)
            if (largest != null && !largest.hasTrailingOrphan) return largest
            if (orphanFit == null) orphanFit = largest ?: floorFit
            repeat(7) {
                val mid = (low + high) / 2f
                val fit = tryFit(mid, spacing)
                if (fit != null && (!fit.hasTrailingOrphan || best.hasTrailingOrphan)) {
                    best = fit
                    low = mid
                } else {
                    high = mid
                }
            }
            if (!best.hasTrailingOrphan) return best
            if (best.fontSizePx > orphanFit.fontSizePx) orphanFit = best
        }
        return orphanFit
    }

    private fun sampleRepresentativeWidths(
        bands: Bands,
        minFontPx: Float,
        lineHeightFn: (Float) -> Float,
        density: Float,
        scaleX: Float,
        scaleY: Float,
        narrowPadding: Boolean
    ): List<Int> {
        val (maskOriginY, rowSpans, minValidY, maxValidY, centroidY) = bands
        val stepFrame = (maxOf(minFontPx * COMPACT_LINE_SPACING, lineHeightFn(minFontPx) * (COMPACT_LINE_SPACING / 1.25f))) / scaleY
        val boxHFrame = (minFontPx * 1.08f) / scaleY
        val out = ArrayList<Int>()
        val maxRows = minOf(8, maxOf(1, floor(((maxValidY - minValidY + 1) - boxHFrame) / stepFrame.coerceAtLeast(1f)).toInt() + 1))
        val blockH = (maxRows - 1) * stepFrame + boxHFrame
        val startTop = (centroidY - blockH / 2f).coerceIn(minValidY.toFloat(), maxOf(minValidY.toFloat(), maxValidY + 1 - blockH))
        for (i in 0 until maxRows) {
            val t = startTop + i * stepFrame
            val b = t + boxHFrame
            val span = safeSpanForBand(t, b, rowSpans, maskOriginY, density, scaleX, minFontPx, narrowPadding)
            out.add(span?.availWidthScreen?.roundToInt() ?: 0)
        }
        return out
    }

    internal fun wrapIntoWidths(
        text: String,
        widths: FloatArray,
        measure: (String) -> Float
    ): List<String>? {
        val paragraphs = buildKinsokuParagraphs(text.trim())
        return (wrapParagraphsIntoWidths(paragraphs, widths, measure)
            ?: wrapParagraphsIntoWidths(splitHanWords(paragraphs), widths, measure))?.lines
    }

    private data class SafeSpan(val leftF: Int, val rightF: Int, val availWidthScreen: Float, val hPadFrame: Float)

    /** 从排版时的首字估计基线还原字格中心，再以绘制字体的实际度量居中。 */
    internal fun centeredVerticalBaseline(
        firstBaseline: Float, charStep: Float, ascent: Float, descent: Float
    ): Float {
        val centerY = firstBaseline + (0.5f - VERTICAL_BASELINE_FRACTION) * charStep
        return centerY - (ascent + descent) * 0.5f
    }

    /**
     * 在 (y, right - x) 坐标系内复用横排的跨度求交与动态断行。
     * 先用原标点进行避头尾分词，绘制前再换成等字数的竖排标点。
     */
    private fun tryVerticalLayoutAtFont(
        paragraphs: List<List<AtomicUnit>>,
        fontSizePx: Float,
        spacingFactor: Float,
        columns: Bands,
        right: Int,
        glyphs: List<String>,
        countGlyphs: (String) -> Int,
        measureWidth: (String, Float) -> Float,
        density: Float,
        scaleX: Float,
        scaleY: Float,
        textColor: Int,
        validate: (BubbleTypesetResult) -> BubbleTypesetResult?
    ): BubbleTypesetResult? {
        val widest = glyphs.maxOfOrNull { measureWidth(it, fontSizePx) } ?: return null
        val columnWidth = maxOf(fontSizePx, widest)
        val colStep = columnWidth * spacingFactor
        val stepPx = fontSizePx * VERTICAL_CHAR_STEP
        return tryLayoutAtFont(
            paragraphs, fontSizePx, spacingFactor, colStep,
            measureWidth = { s, _ -> countGlyphs(s) * stepPx },
            bands = columns, density = density, scaleX = scaleY, scaleY = scaleX,
            textColor = textColor, narrowPadding = true, columnWidthPx = columnWidth,
            columnGlyphCount = countGlyphs,
            validate = { layout -> validate(toVertical(layout, right, columnWidth, stepPx, scaleY)) }
        )
    }

    private fun toVertical(
        layout: BubbleTypesetResult, right: Int, columnWidth: Float, stepPx: Float, scaleY: Float
    ): BubbleTypesetResult {
        val bounds = requireNotNull(layout.typesetBoundsInFrame)
        val stepFrame = stepPx / scaleY
        return layout.copy(
            typesetBoundsInFrame = PixelBox(right - bounds.bottom, bounds.left, right - bounds.top, bounds.right),
            lines = layout.lines.map { line ->
                FrameTypesetLine(
                    text = mapVerticalPunctuation(line.text),
                    xInFrame = right - line.bottomInFrame,
                    topInFrame = line.xInFrame,
                    bottomInFrame = line.xInFrame + line.widthPx / scaleY,
                    baselineYInFrame = if (line.text.isEmpty()) line.xInFrame
                        else line.xInFrame + stepFrame * VERTICAL_BASELINE_FRACTION,
                    widthPx = columnWidth,
                    availableWidthPx = columnWidth,
                    isVertical = true,
                    charStepInFrame = stepFrame
                )
            }
        )
    }

    private fun tryLayoutAtFont(
        paragraphs: List<List<AtomicUnit>>,
        fontSizePx: Float,
        spacingFactor: Float,
        lineStepScreen: Float,
        measureWidth: (String, Float) -> Float,
        bands: Bands,
        density: Float,
        scaleX: Float,
        scaleY: Float,
        textColor: Int,
        narrowPadding: Boolean,
        validate: (BubbleTypesetResult) -> BubbleTypesetResult?,
        columnWidthPx: Float? = null,
        columnGlyphCount: ((String) -> Int)? = null
    ): BubbleTypesetResult? {
        val (maskOriginY, rowSpans, minValidY, maxValidY, centroid) = bands
        // 反向扫描列时坐标为像素索引，换回列边界坐标时需对齐像素中心。
        val vertical = columnWidthPx != null
        val centroidY = if (vertical) centroid + 0.5f else centroid
        val widthCache = HashMap<String, Float>(64)
        fun measure(s: String): Float = widthCache.getOrPut(s) { measureWidth(s, fontSizePx) }

        val glyphBoxHScreen = columnWidthPx
            ?: maxOf(fontSizePx * 1.08f, lineStepScreen * 0.88f).coerceAtMost(lineStepScreen)
        val lineStepFrame = lineStepScreen / scaleY
        val glyphBoxHFrame = glyphBoxHScreen / scaleY

        val vPadScreen = if (narrowPadding) maxOf(1f, fontSizePx * 0.10f)
            else maxOf(1.5f, 2f * density).coerceAtMost(lineStepScreen * 0.25f)
        val vPadFrame = vPadScreen / scaleY
        val usableTopF = minValidY + vPadFrame
        val usableBottomF = (maxValidY + 1) - vPadFrame
        val usableHeightF = usableBottomF - usableTopF
        if (usableHeightF < glyphBoxHFrame) return null

        val maxPossibleLines = minOf(
            MAX_CANDIDATE_LINES,
            paragraphs.sumOf { paragraph -> paragraph.count { !it.isSpace }.coerceAtLeast(1) },
            floor((usableHeightF - glyphBoxHFrame) / lineStepFrame).toInt() + 1
        )
        val minRequiredLines = paragraphs.size.coerceAtLeast(1)
        if (maxPossibleLines < minRequiredLines) return null

        val shiftFractions = floatArrayOf(0f, -0.15f, 0.15f, -0.25f, 0.25f, -0.36f, 0.36f, -0.50f, 0.50f)

        var bestResult: BubbleTypesetResult? = null
        var bestScore = Double.POSITIVE_INFINITY

        // One font and direction per call. Bound temporary storage for ordinary bubbles.
        val prefixes = if (paragraphs.size == 1 &&
            paragraphs[0].size in 12..128 && paragraphs[0].sumOf { it.text.length } <= 160
        ) arrayOfNulls<Array<MeasuredPrefix?>>(paragraphs[0].size) else null

        var firstBalanced = Int.MAX_VALUE
        for (targetLines in minRequiredLines..maxPossibleLines) {
            val blockHeightF = (targetLines - 1) * lineStepFrame + glyphBoxHFrame
            if (blockHeightF > usableHeightF + 0.01f) break

            val minStartTop = usableTopF
            val maxStartTop = (usableBottomF - blockHeightF).coerceAtLeast(minStartTop)
            val idealStartTop = (centroidY - blockHeightF / 2f).coerceIn(minStartTop, maxStartTop)
            val slack = (maxStartTop - minStartTop).coerceAtLeast(0f)

            val triedTops = ArrayList<Float>(shiftFractions.size)
            // For a fixed font, direction and row count only the per-row width vector
            // affects wrapping. Both success and failure can be reused across shifts.
            // All positions, ink bounds and collisions are still checked separately.
            var lastWidths: FloatArray? = null
            var lastWrap: WrapResult? = null
            for (frac in shiftFractions) {
                val candidateTop = (idealStartTop + slack * frac).coerceIn(minStartTop, maxStartTop)
                if (triedTops.any { abs(it - candidateTop) < 0.75f }) continue
                triedTops.add(candidateTop)

                val spans = arrayOfNulls<SafeSpan>(targetLines)
                val widths = FloatArray(targetLines)
                var spansOk = true
                for (i in 0 until targetLines) {
                    val lineTopF = candidateTop + i * lineStepFrame
                    val lineBottomF = lineTopF + glyphBoxHFrame
                    val span = safeSpanForBand(
                        lineTopF = lineTopF,
                        lineBottomF = lineBottomF,
                        rowSpans = rowSpans,
                        maskOriginY = maskOriginY,
                        density = density,
                        scaleX = scaleX,
                        fontSizePx = fontSizePx,
                        narrowPadding = narrowPadding,
                        vertical = vertical
                    )
                    if (span == null || span.availWidthScreen <= 1f) {
                        spansOk = false
                        break
                    }
                    spans[i] = span
                    widths[i] = span.availWidthScreen
                }
                if (!spansOk) continue

                if (!widths.contentEquals(lastWidths)) {
                    lastWidths = widths
                    lastWrap = wrapParagraphsIntoWidths(
                        paragraphs, widths, ::measure, useAllRows = true, columnGlyphCount = columnGlyphCount,
                        prefixes = prefixes
                    )
                }
                val wrap = lastWrap ?: continue
                var wrapped = wrap.lines
                var usedLines = wrapped.size
                if (usedLines == 0 || usedLines > targetLines) continue

                // 防孤字合并（DeepTranslate 启发）：若末行仅含 <= 2 个汉字，
                // 且并入上一行后不超过 1.08 倍可用宽度并严格处于安全气泡轮廓内（rawWidth - 2px），则合并消除孤字行。
                // 显式换行开始新段。只有末段自身自动折行时，才可尝试合并末行。
                val mergedOrphan = if (wrap.lastParagraphRows > 1 && columnWidthPx == null) {
                    tryMergeTrailingOrphan(wrapped, spans, ::measure, scaleX)
                } else null
                if (mergedOrphan != null) {
                    wrapped = mergedOrphan
                    usedLines = wrapped.size
                }

                // 二次严格校验每行测量宽度 <= 该行在气泡轮廓内的实际可用宽度（合并孤字行允许使用安全内边距容差但不越出轮廓）
                var allWithinWidth = true
                val measuredWidths = FloatArray(usedLines)
                val effectiveAvail = FloatArray(usedLines)
                for (i in 0 until usedLines) {
                    val w = measure(wrapped[i])
                    val maxAllowed = if (mergedOrphan != null && i == usedLines - 1) {
                        val sp = spans[i]!!
                        minOf(sp.availWidthScreen * ORPHAN_MERGE_WIDTH_TOLERANCE, (sp.rightF - sp.leftF) * scaleX - 2f)
                    } else {
                        widths[i]
                    }
                    if (w > maxAllowed) {
                        allWithinWidth = false
                        break
                    }
                    measuredWidths[i] = w
                    effectiveAvail[i] = maxOf(widths[i], maxAllowed)
                }
                if (!allWithinWidth) continue

                // 评分：优先贴近气泡竖直重心、无空闲尾部槽位，其次行宽分布更均衡
                val actualBlockHeightF = (usedLines - 1) * lineStepFrame + glyphBoxHFrame
                val blockCenterY = candidateTop + actualBlockHeightF / 2f
                val centerPenalty = abs(blockCenterY - centroidY) / maxOf(1f, usableHeightF)
                var fillSum = 0.0
                for (i in 0 until usedLines) {
                    fillSum += (measuredWidths[i] / widths[i]).coerceIn(0f, 1f)
                }
                val meanFill = fillSum / usedLines
                var fillVar = 0.0
                for (i in 0 until usedLines) {
                    val d = (measuredWidths[i] / widths[i]).coerceIn(0f, 1f) - meanFill
                    fillVar += d * d
                }
                val balancePenalty = fillVar / usedLines
                val lastParagraphRows = wrap.lastParagraphRows - (wrap.lines.size - usedLines)
                val orphan = if (vertical) wrap.singleGlyphColumns > 0
                    else lastParagraphRows > 1 && isOrphan(wrapped.last())
                val columnPenalty = if (columnGlyphCount != null && usedLines > 1) {
                    val mean = wrapped.sumOf(columnGlyphCount).toDouble() / usedLines
                    val variance = wrapped.sumOf {
                        val delta = columnGlyphCount(it) - mean
                        delta * delta
                    } / usedLines
                    variance * COLUMN_VARIANCE_WEIGHT + wrap.singleGlyphColumns * SINGLE_GLYPH_COLUMN_PENALTY
                } else 0.0
                val score = centerPenalty * 2.0 + balancePenalty * 2.0 + (1 - meanFill) * 0.35 +
                    usedLines * 0.10 + wrap.wordSplits * WORD_SPLIT_PENALTY + columnPenalty +
                    (if (!vertical && orphan) ORPHAN_PENALTY else 0.0)

                if (score < bestScore) {
                    val candidate = buildResult(
                        linesText = wrapped,
                        measuredWidths = measuredWidths,
                        effectiveAvail = effectiveAvail,
                        spans = spans,
                        startTopF = candidateTop,
                        lineStepFrame = lineStepFrame,
                        glyphBoxHFrame = glyphBoxHFrame,
                        fontSizePx = fontSizePx,
                        spacingFactor = spacingFactor,
                        scaleX = scaleX,
                        textColor = textColor,
                        hasTrailingOrphan = orphan
                    )
                    bestResult = validate(candidate) ?: continue
                    bestScore = score
                    if (!orphan && wrap.wordSplits == 0) firstBalanced = minOf(firstBalanced, targetLines)
                }
            }
            // 找到当前字号下最紧凑且居中良好的行数后，允许再多试 1 行以获得更宽中部跨度或更均衡换行
            if (targetLines > firstBalanced) break
        }

        return bestResult
    }

    private fun buildResult(
        linesText: List<String>,
        measuredWidths: FloatArray,
        effectiveAvail: FloatArray,
        spans: Array<SafeSpan?>,
        startTopF: Float,
        lineStepFrame: Float,
        glyphBoxHFrame: Float,
        fontSizePx: Float,
        spacingFactor: Float,
        scaleX: Float,
        textColor: Int,
        hasTrailingOrphan: Boolean
    ): BubbleTypesetResult {
        val outLines = ArrayList<FrameTypesetLine>(linesText.size)
        val availList = ArrayList<Int>(linesText.size)
        var minL = Int.MAX_VALUE
        var minT = Int.MAX_VALUE
        var maxR = Int.MIN_VALUE
        var maxB = Int.MIN_VALUE

        for (i in linesText.indices) {
            val span = spans[i]!!
            val lineTopF = startTopF + i * lineStepFrame
            val lineBottomF = lineTopF + glyphBoxHFrame
            val availScreen = effectiveAvail[i]
            val lineWidthFrame = measuredWidths[i] / scaleX
            val totalSpanFrame = (span.rightF - span.leftF).toFloat()
            val padFrame = if (availScreen > span.availWidthScreen) {
                ((totalSpanFrame - lineWidthFrame) / 2f).coerceAtLeast(1f / scaleX)
            } else {
                span.hPadFrame
            }
            val usableLeftF = span.leftF + padFrame
            val usableRightF = span.rightF - padFrame
            val xF = (usableLeftF + ((usableRightF - usableLeftF) - lineWidthFrame).coerceAtLeast(0f) / 2f)
                .coerceIn(usableLeftF, maxOf(usableLeftF, usableRightF - lineWidthFrame))
            val baselineYF = lineTopF + glyphBoxHFrame * 0.80f

            outLines.add(
                FrameTypesetLine(
                    text = linesText[i],
                    xInFrame = xF,
                    topInFrame = lineTopF,
                    bottomInFrame = lineBottomF,
                    baselineYInFrame = baselineYF,
                    widthPx = measuredWidths[i],
                    availableWidthPx = availScreen
                )
            )
            availList.add(availScreen.roundToInt())
            minL = minOf(minL, floor(xF).toInt())
            minT = minOf(minT, floor(lineTopF).toInt())
            maxR = maxOf(maxR, ceil(xF + lineWidthFrame).toInt())
            maxB = maxOf(maxB, ceil(lineBottomF).toInt())
        }

        val bounds = if (minL < maxR && minT < maxB) PixelBox(minL, minT, maxR, maxB) else null
        return BubbleTypesetResult(
            fit = true,
            fontSizePx = fontSizePx,
            lineSpacingFactor = spacingFactor,
            textColor = textColor,
            typesetBoundsInFrame = bounds,
            lines = outLines,
            reason = "ok",
            perLineAvailableWidthsPx = availList,
            hasTrailingOrphan = hasTrailingOrphan
        )
    }

    private fun tryMergeTrailingOrphan(
        lines: List<String>,
        spans: Array<SafeSpan?>,
        measure: (String) -> Float,
        scaleX: Float
    ): List<String>? {
        if (lines.size < 2) return null
        val last = lines.last()
        if (!isOrphan(last, maxHan = 2)) return null
        val prevIdx = lines.lastIndex - 1
        val prev = lines[prevIdx]
        val lastContentLen = last.count { !it.isWhitespace() && it !in NO_LINE_START_CHARS && it !in NO_LINE_END_CHARS }
        val prevContentLen = prev.count { !it.isWhitespace() && it !in NO_LINE_START_CHARS && it !in NO_LINE_END_CHARS }
        // 平衡的 2×2 短气泡（如 ["想喝", "咖啡"]）不是孤字行，仅对 1 字孤字或前一行明显更长时的 2 字尾行执行回并
        if (lastContentLen >= 2 && lines.size == 2 && prevContentLen <= 3) return null
        val prevSpan = spans[prevIdx] ?: return null
        val merged = prev + last
        val mergedWidth = measure(merged)
        val rawInnerLimit = (prevSpan.rightF - prevSpan.leftF) * scaleX - 2f
        val toleranceLimit = minOf(prevSpan.availWidthScreen * ORPHAN_MERGE_WIDTH_TOLERANCE, rawInnerLimit)
        if (mergedWidth > toleranceLimit) return null
        return lines.subList(0, prevIdx) + merged
    }

    /**
     * 对整条字带覆盖的全部扫描线求连续跨度交集，再减去两端的安全内边距。
     */
    private fun safeSpanForBand(
        lineTopF: Float,
        lineBottomF: Float,
        rowSpans: Array<IntRange?>,
        maskOriginY: Int,
        density: Float,
        scaleX: Float,
        fontSizePx: Float,
        narrowPadding: Boolean,
        vertical: Boolean = false
    ): SafeSpan? {
        val topRow = floor(lineTopF).toInt()
        val bottomRow = (ceil(lineBottomF).toInt() - 1).coerceAtLeast(topRow)
        val startLy = topRow - maskOriginY
        val endLy = bottomRow - maskOriginY
        if (startLy < 0 || endLy >= rowSpans.size) return null

        var safeLeft = Int.MIN_VALUE
        var safeRight = Int.MAX_VALUE
        for (ly in startLy..endLy) {
            val span = rowSpans[ly] ?: return null
            if (span.first > safeLeft) safeLeft = span.first
            val exclusiveRight = span.last + 1
            if (exclusiveRight < safeRight) safeRight = exclusiveRight
            if (safeLeft >= safeRight) return null
        }

        val rawWidthScreen = (safeRight - safeLeft) * scaleX
        // 竖排复用转置后的跨度，沿跨度两端扣除的才是每列真正的上下留白。
        val hPadScreen = when {
            vertical -> maxOf(2f, fontSizePx * 0.16f)
            narrowPadding -> maxOf(1f, fontSizePx * 0.10f)
            else -> minOf(maxOf(2f, 3f * density), rawWidthScreen * 0.08f).coerceAtLeast(2f)
        }
        val availWidthScreen = rawWidthScreen - 2f * hPadScreen
        if (availWidthScreen <= 0f) return null
        return SafeSpan(
            leftF = safeLeft,
            rightF = safeRight,
            availWidthScreen = availWidthScreen,
            hPadFrame = hPadScreen / scaleX
        )
    }

    private data class RawToken(
        val text: String,
        val isSpace: Boolean,
        val isHanWord: Boolean,
        val isNoLineStart: Boolean,
        val isNoLineEnd: Boolean
    )

    private data class AtomicUnit(
        val text: String,
        val isSpace: Boolean = false,
        val hanWord: String? = null,
        val splitBefore: Boolean = false
    )

    private fun buildKinsokuParagraphs(text: String): List<List<AtomicUnit>> =
        text.lineSequence().map { rawLine ->
            val rawTokens = tokenizeRaw(rawLine.trim())
            combineKinsokuUnits(rawTokens)
        }.toList()

    // Some JVM word iterators return the entire Han run. Use short common compounds and
    // standalone particles as anchors only when dictionary segmentation is unavailable.
    private val commonCompounds = setOf(
        "我们", "你们", "他们", "自己", "什么", "怎么", "这样", "这个", "那个", "可以", "没有",
        "已经", "还是", "不是", "如果", "不过", "因为", "所以", "但是", "今天", "明天", "现在",
        "老师", "同学", "学生", "朋友", "喜欢", "知道", "觉得", "咖啡", "牛奶", "味道", "口味",
        "不错", "好吃", "好喝", "谢谢", "再见", "你好", "世界"
    )

    private fun undividedHanRun(run: List<String>): List<String> {
        fun compoundAt(i: Int) = i + 1 < run.size && run[i] + run[i + 1] in commonCompounds
        fun particleAt(i: Int) = run[i].length == 1 && run[i][0] in "的了是我你他她它在和与就都很吗呢吧啊着过"
        return buildList {
            var i = 0
            while (i < run.size) {
                val pair = compoundAt(i) || (i + 1 < run.size && !particleAt(i) &&
                    !particleAt(i + 1) && !compoundAt(i + 1))
                add(if (pair) run[i] + run[i + 1] else run[i])
                i += if (pair) 2 else 1
            }
        }
    }

    private fun tokenizeRaw(line: String): List<RawToken> {
        if (line.isEmpty()) return emptyList()
        val clusters = graphemes(line)
        val tokens = ArrayList<RawToken>(clusters.size)

        val chineseWords = BreakIterator.getWordInstance(Locale.SIMPLIFIED_CHINESE)
        var i = 0
        while (i < clusters.size) {
            val cl = clusters[i]
            val cp = cl.codePointAt(0)
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
                val sb = StringBuilder(cl)
                i++
                while (i < clusters.size) {
                    val ncp = clusters[i].codePointAt(0)
                    if (Character.isWhitespace(ncp) || Character.isSpaceChar(ncp)) {
                        sb.append(clusters[i])
                        i++
                    } else {
                        break
                    }
                }
                tokens.add(RawToken(" ", isSpace = true, isHanWord = false, isNoLineStart = false, isNoLineEnd = false))
                continue
            }

            if (UnicodeScript.of(cp) == UnicodeScript.HAN) {
                val runStart = i
                val run = StringBuilder()
                while (i < clusters.size && UnicodeScript.of(clusters[i].codePointAt(0)) == UnicodeScript.HAN) {
                    run.append(clusters[i++])
                }
                val text = run.toString()
                chineseWords.setText(text)
                var start = chineseWords.first()
                var end = chineseWords.next()
                if (end == text.length && i - runStart > 2) {
                    for (word in undividedHanRun(clusters.subList(runStart, i))) {
                        tokens.add(RawToken(word, false, true, false, false))
                    }
                    continue
                }
                while (end != BreakIterator.DONE) {
                    tokens.add(RawToken(text.substring(start, end), false, true, false, false))
                    start = end
                    end = chineseWords.next()
                }
                continue
            }

            if (isWordCoreCluster(cl)) {
                val sb = StringBuilder(cl)
                i++
                while (i < clusters.size) {
                    val next = clusters[i]
                    if (isWordCoreCluster(next)) {
                        sb.append(next)
                        i++
                    } else if (i + 1 < clusters.size && isWordCoreCluster(clusters[i + 1]) &&
                        (isWordConnectorCluster(next) ||
                            (next in listOf(".", ",", "．", "，", ":", "/") &&
                                Character.isDigit(clusters[i - 1].codePointAt(0)) &&
                                Character.isDigit(clusters[i + 1].codePointAt(0))))
                    ) {
                        sb.append(next)
                        i++
                    } else {
                        break
                    }
                }
                tokens.add(
                    RawToken(
                        text = sb.toString(),
                        isSpace = false,
                        isHanWord = false,
                        isNoLineStart = false,
                        isNoLineEnd = false
                    )
                )
                continue
            }

            val ch = if (cl.length == 1) cl[0] else '\u0000'
            tokens.add(
                RawToken(
                    text = cl,
                    isSpace = false,
                    isHanWord = false,
                    isNoLineStart = ch != '\u0000' && ch in NO_LINE_START_CHARS,
                    isNoLineEnd = ch != '\u0000' && ch in NO_LINE_END_CHARS
                )
            )
            i++
        }
        return tokens
    }

    /**
     * 将避头尾标点与相邻不可断开单元黏合为原子块：
     * - 行尾禁断标点（如 `（《「『【([`）向前黏合至后续首个非空白单元；
     * - 行首禁断标点（如 `，。！？、；：）》」』】…—,.!?;:`）向后黏合至前一个非空白单元；
     * 由此在任意合法断行位置均 100% 满足避头尾与英文不断词。
     */
    private fun combineKinsokuUnits(tokens: List<RawToken>): List<AtomicUnit> {
        if (tokens.isEmpty()) return emptyList()
        val units = ArrayList<AtomicUnit>(tokens.size)
        val pendingPrefix = StringBuilder()

        for (token in tokens) {
            if (token.isSpace) {
                // 若当前正挂载行尾禁断前缀，则忽略前缀后的空格，避免开括号孤立
                if (pendingPrefix.isEmpty() && units.isNotEmpty() && !units.last().isSpace) {
                    units.add(AtomicUnit(" ", isSpace = true))
                }
                continue
            }

            if (token.isNoLineEnd) {
                pendingPrefix.append(token.text)
                continue
            }

            if (token.isNoLineStart) {
                if (pendingPrefix.isNotEmpty()) {
                    // 罕见情况：开括号后紧跟闭标点
                    pendingPrefix.append(token.text)
                    units.add(AtomicUnit(pendingPrefix.toString(), isSpace = false))
                    pendingPrefix.clear()
                } else {
                    // 若前面是空格，回退空格并黏合到前一个非空白单元
                    if (units.isNotEmpty() && units.last().isSpace) {
                        units.removeAt(units.lastIndex)
                    }
                    if (units.isNotEmpty()) {
                        val prev = units.removeAt(units.lastIndex)
                        units.add(prev.copy(text = prev.text + token.text))
                    } else {
                        // 整段文本本身即以省略号/标点开头（如 "……什么？"），放于段首
                        units.add(AtomicUnit(token.text, isSpace = false))
                    }
                }
                continue
            }

            val combined = pendingPrefix.toString() + token.text
            pendingPrefix.clear()
            units.add(AtomicUnit(combined, hanWord = token.text.takeIf { token.isHanWord }))
        }

        if (pendingPrefix.isNotEmpty()) {
            if (units.isNotEmpty() && units.last().isSpace) {
                units.removeAt(units.lastIndex)
            }
            units.add(AtomicUnit(pendingPrefix.toString(), isSpace = false))
            pendingPrefix.clear()
        }
        return units
    }

    private fun splitHanWords(paragraphs: List<List<AtomicUnit>>): List<List<AtomicUnit>> =
        paragraphs.map { paragraph ->
            paragraph.flatMap { unit ->
                val word = unit.hanWord ?: return@flatMap listOf(unit)
                val parts = graphemes(word)
                if (parts.size < 2) return@flatMap listOf(unit)
                val start = unit.text.indexOf(word)
                parts.mapIndexed { index, part ->
                    val prefix = if (index == 0) unit.text.substring(0, start) else ""
                    val suffix = if (index == parts.lastIndex) unit.text.substring(start + word.length) else ""
                    AtomicUnit(prefix + part + suffix, splitBefore = index > 0)
                }
            }
        }

    private data class WrapResult(
        val lines: List<String>,
        val cost: Double,
        val wordSplits: Int = 0,
        val lastParagraphRows: Int = 0,
        val singleGlyphColumns: Int = 0
    )
    private data class WrapPosition(val paragraph: Int, val offset: Int, val row: Int)

    private class MeasuredPrefix(val text: String, val width: Float)

    private fun wrapParagraphsIntoWidths(
        paragraphs: List<List<AtomicUnit>>,
        widths: FloatArray,
        measure: (String) -> Float,
        useAllRows: Boolean = false,
        columnGlyphCount: ((String) -> Int)? = null,
        prefixes: Array<Array<MeasuredPrefix?>?>? = null
    ): WrapResult? {
        val memo = HashMap<WrapPosition, WrapResult?>()

        // Explore earlier row endings as well as the fullest row. This allows a whole token to
        // move to the final row when the penultimate and final rows can both accommodate the change.
        fun solve(paragraphIndex: Int, offset: Int, row: Int): WrapResult? {
            if (paragraphIndex == paragraphs.size) {
                return if (!useAllRows || row == widths.size) WrapResult(emptyList(), 0.0) else null
            }
            if (widths.size - row < paragraphs.size - paragraphIndex) return null
            val position = WrapPosition(paragraphIndex, offset, row)
            if (memo.containsKey(position)) return memo[position]
            val units = paragraphs[paragraphIndex]
            if (units.isEmpty()) {
                val tail = solve(paragraphIndex + 1, 0, row + 1)
                return tail?.copy(lines = listOf("") + tail.lines).also { memo[position] = it }
            }

            var best: WrapResult? = null
            val cached = prefixes?.let { rows ->
                rows[offset] ?: arrayOfNulls<MeasuredPrefix>(units.size - offset).also { rows[offset] = it }
            }
            val line = if (cached == null) StringBuilder() else null
            for (index in offset until units.size) {
                val unit = units[index]
                line?.append(unit.text)
                if (unit.isSpace) continue
                val text: String
                val measured: Float
                if (cached != null) {
                    val prefix = cached[index - offset] ?: run {
                        val value = buildString {
                            for (i in offset..index) append(units[i].text)
                        }
                        MeasuredPrefix(value, measure(value)).also { cached[index - offset] = it }
                    }
                    text = prefix.text
                    measured = prefix.width
                } else {
                    text = requireNotNull(line).toString()
                    measured = measure(text)
                }
                val limit = widths[row]
                if (measured > limit) break

                var next = index + 1
                while (next < units.size && units[next].isSpace) next++
                val tail = if (next == units.size) {
                    solve(paragraphIndex + 1, 0, row + 1)
                } else {
                    solve(paragraphIndex, next, row + 1)
                } ?: continue

                val split = next < units.size && units[next].splitBefore
                val orphan = columnGlyphCount == null && offset > 0 && tail.lines.isEmpty() && isOrphan(text)
                val cells = columnGlyphCount?.invoke(text) ?: 0
                // 段首、段中、段尾一视同仁，单独占一整段的字由作者显式换行决定。
                val singleGlyphColumn = cells == 1 && (offset > 0 || next < units.size)
                val unused = 1.0 - (measured / limit.coerceAtLeast(1f)).coerceIn(0f, 1f)
                // 固定列数和总字数时，最小化各列字数平方和等价于最小化方差。
                val cost = tail.cost + unused * unused + 0.2 +
                    cells.toDouble() * cells * COLUMN_VARIANCE_WEIGHT +
                    (if (singleGlyphColumn) SINGLE_GLYPH_COLUMN_PENALTY else 0.0) +
                    (if (split) WORD_SPLIT_PENALTY else 0.0) +
                    (if (orphan) ORPHAN_PENALTY else 0.0)
                if (best == null || cost < best.cost) {
                    best = WrapResult(
                        listOf(text) + tail.lines,
                        cost,
                        tail.wordSplits + if (split) 1 else 0,
                        tail.lastParagraphRows + if (paragraphIndex == paragraphs.lastIndex) 1 else 0,
                        tail.singleGlyphColumns + if (singleGlyphColumn) 1 else 0
                    )
                }
            }
            memo[position] = best
            return best
        }
        return solve(0, 0, 0)
    }

    private fun isOrphan(text: String, maxHan: Int = 1): Boolean {
        var hanCount = 0
        var offset = 0
        while (offset < text.length) {
            val cp = text.codePointAt(offset)
            if (UnicodeScript.of(cp) == UnicodeScript.HAN) {
                if (++hanCount > maxHan) return false
            } else if (!Character.isWhitespace(cp) && !Character.isSpaceChar(cp) &&
                Character.getType(cp) !in Character.DASH_PUNCTUATION.toInt()..Character.OTHER_PUNCTUATION.toInt() &&
                Character.getType(cp) != Character.INITIAL_QUOTE_PUNCTUATION.toInt() &&
                Character.getType(cp) != Character.FINAL_QUOTE_PUNCTUATION.toInt()
            ) {
                return false
            }
            offset += Character.charCount(cp)
        }
        return hanCount in 1..maxHan
    }

    private fun isWordCoreCluster(cluster: String): Boolean {
        val cp = cluster.codePointAt(0)
        return Character.isDigit(cp) ||
            (UnicodeScript.of(cp) == UnicodeScript.LATIN && Character.isLetter(cp))
    }

    private fun isWordConnectorCluster(cluster: String): Boolean {
        if (cluster.length != 1) return false
        return when (cluster[0]) {
            '-', '‐', '‑', '\'', '’', 'ʼ' -> true
            else -> false
        }
    }

    internal fun graphemes(text: String): List<String> {
        val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
        iterator.setText(text)
        val out = ArrayList<String>(text.length)
        var start = iterator.first()
        var end = iterator.next()
        while (end != BreakIterator.DONE) {
            out.add(text.substring(start, end))
            start = end
            end = iterator.next()
        }
        return out
    }
}
