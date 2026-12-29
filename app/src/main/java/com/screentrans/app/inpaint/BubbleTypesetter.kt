package com.screentrans.app.inpaint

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
 * 帧坐标系下的单行排版几何结果（供引擎通过 FrameCoordinateMapper 统一映射至物理屏幕坐标系）。
 */
data class FrameTypesetLine(
    val text: String,
    val xInFrame: Float,
    val topInFrame: Float,
    val bottomInFrame: Float,
    val baselineYInFrame: Float,
    val widthPx: Float,
    val availableWidthPx: Float
)

/**
 * 气泡不规则轮廓内中文排版结果。
 * 若 [fit] == false，表示在最小可读字号（11.5dp）下仍无法在气泡内部完整放下，
 * 调用方必须降级保留原文，绝不无限缩字、静默截断或移出气泡。
 */
data class BubbleTypesetResult(
    val fit: Boolean,
    val fontSizePx: Float,
    val lineSpacingFactor: Float,
    val textColor: Int,
    val typesetBoundsInFrame: PixelBox?,
    val lines: List<FrameTypesetLine>,
    val reason: String
)

/**
 * 不规则气泡内部中文横排排版器：
 * 1. 严格以 `erodedMask.widestHorizontalSpanAt(y)` 逐行求顶部到底部的交集安全水平跨度，
 *    绝不以矩形外框代替椭圆/不规则气泡内区；
 * 2. 字号从 20dp 搜索至 11.5dp，优先舒适行距 1.22，其次紧凑行距 1.12，并在气泡竖直空间内居中及上下小幅微调；
 * 3. 强制遵守中文标点避头尾（行首禁 `，。！？、；：）》」』】…—,.!?;:`，行尾禁 `（《「『【([`）、
 *    英文单词不断词以及每行测量宽度 <= 该行气泡轮廓内可用宽度；
 * 4. 按 W3C 相对亮度自动选取高对比度深灰或纯白字色。
 */
object BubbleTypesetter {
    const val MAX_FONT_DP = 20f
    const val MIN_READABLE_DP = 11.5f
    const val COMFORTABLE_LINE_SPACING = 1.22f
    const val COMPACT_LINE_SPACING = 1.12f

    const val DARK_TEXT_COLOR: Int = 0xFF1A1A1A.toInt()
    const val LIGHT_TEXT_COLOR: Int = 0xFFFFFFFF.toInt()

    private const val NO_LINE_START_CHARS = "，。！？、；：）》」』】…—,.!?;:)]}”’"
    private const val NO_LINE_END_CHARS = "（《「『【([“‘"
    private const val MAX_CANDIDATE_LINES = 24

    fun selectHighContrastTextColor(bgColor: Int): Int {
        val bgLum = relativeLuminance(argbRed(bgColor), argbGreen(bgColor), argbBlue(bgColor))
        val darkLum = relativeLuminance(argbRed(DARK_TEXT_COLOR), argbGreen(DARK_TEXT_COLOR), argbBlue(DARK_TEXT_COLOR))
        val whiteContrast = (1.0 + 0.05) / (bgLum + 0.05)
        val darkContrast = (bgLum + 0.05) / (darkLum + 0.05)
        return if (darkContrast >= whiteContrast) DARK_TEXT_COLOR else LIGHT_TEXT_COLOR
    }

    /**
     * 在 [erodedMask] 内部为 [translatedText] 排布中文横排。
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
        scaleY: Float = 1f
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
        val minFontPx = maxOf(MIN_READABLE_DP * safeDensity, MIN_READABLE_DP)
        val maxFontPx = maxOf(MAX_FONT_DP * safeDensity, minFontPx)

        // 预计算每行纵坐标对应的最宽连续水平跨度（O(height * width) 一次完成）
        val maskOriginY = erodedMask.originY
        val maskH = erodedMask.height
        val rowSpans = arrayOfNulls<IntRange>(maskH)
        var minValidY = Int.MAX_VALUE
        var maxValidY = Int.MIN_VALUE
        var weightedYSum = 0.0
        var weightSum = 0.0

        for (ly in 0 until maskH) {
            val gy = maskOriginY + ly
            val span = erodedMask.widestHorizontalSpanAt(gy)
            rowSpans[ly] = span
            if (span != null) {
                if (gy < minValidY) minValidY = gy
                if (gy > maxValidY) maxValidY = gy
                val w = (span.last - span.first + 1).toDouble()
                weightedYSum += gy * w
                weightSum += w
            }
        }

        if (minValidY > maxValidY || weightSum <= 0.0) {
            return BubbleTypesetResult(
                fit = false,
                fontSizePx = minFontPx,
                lineSpacingFactor = COMPACT_LINE_SPACING,
                textColor = textColor,
                typesetBoundsInFrame = null,
                lines = emptyList(),
                reason = "empty_mask_spans"
            )
        }

        val centroidY = (weightedYSum / weightSum).toFloat()
        val paragraphs = buildKinsokuParagraphs(normalized)

        fun tryFit(fontSizePx: Float, spacingFactor: Float): BubbleTypesetResult? {
            return tryLayoutAtFont(
                paragraphs = paragraphs,
                fontSizePx = fontSizePx,
                spacingFactor = spacingFactor,
                lineHeightFn = lineHeight,
                measureWidth = measureWidth,
                rowSpans = rowSpans,
                maskOriginY = maskOriginY,
                minValidY = minValidY,
                maxValidY = maxValidY,
                centroidY = centroidY,
                density = safeDensity,
                scaleX = safeScaleX,
                scaleY = safeScaleY,
                textColor = textColor
            )
        }

        // 快速失败：若最小可读字号 + 紧凑行距仍放不下，直接返回 FALLBACK_TEXT_OVERFLOW
        val compactMinFit = tryFit(minFontPx, COMPACT_LINE_SPACING)
            ?: return BubbleTypesetResult(
                fit = false,
                fontSizePx = minFontPx,
                lineSpacingFactor = COMPACT_LINE_SPACING,
                textColor = textColor,
                typesetBoundsInFrame = null,
                lines = emptyList(),
                reason = "overflow_at_min_readable_font"
            )

        // 先试舒适行距 1.22，从 maxFontPx 向下步进 + 细搜找最大可容纳字号
        val comfortableFit = searchLargestFittingFont(
            minFontPx = minFontPx,
            maxFontPx = maxFontPx,
            stepPx = maxOf(0.5f * safeDensity, 0.5f),
            tryAtSize = { size -> tryFit(size, COMFORTABLE_LINE_SPACING) }
        )
        if (comfortableFit != null) return comfortableFit

        // 再试紧凑行距 1.12，同样取最大可容纳字号
        return searchLargestFittingFont(
            minFontPx = minFontPx,
            maxFontPx = maxFontPx,
            stepPx = maxOf(0.5f * safeDensity, 0.5f),
            tryAtSize = { size -> tryFit(size, COMPACT_LINE_SPACING) }
        ) ?: compactMinFit
    }

    /**
     * 对给定宽度序列执行强制避头尾与英文不断词换行，供单元测试直接检验换行约束。
     */
    internal fun wrapIntoWidths(
        text: String,
        widths: FloatArray,
        measure: (String) -> Float
    ): List<String>? = wrapParagraphsIntoWidths(buildKinsokuParagraphs(text.trim()), widths, measure)

    private fun searchLargestFittingFont(
        minFontPx: Float,
        maxFontPx: Float,
        stepPx: Float,
        tryAtSize: (Float) -> BubbleTypesetResult?
    ): BubbleTypesetResult? {
        tryAtSize(maxFontPx)?.let { return it }

        // 先用二分定位大致上界，再在附近做细步进防止不规则轮廓离散换行抖动
        var low = minFontPx
        var best = tryAtSize(minFontPx) ?: return null
        var high = maxFontPx
        repeat(7) {
            val mid = (low + high) / 2f
            val res = tryAtSize(mid)
            if (res != null) {
                best = res
                low = mid
            } else {
                high = mid
            }
        }
        // 在 [low, min(maxFontPx, high)] 内按细步进向上探测，尽量不漏掉稍大可用字号
        var candidate = low + stepPx
        while (candidate <= high && candidate <= maxFontPx) {
            val res = tryAtSize(candidate)
            if (res != null) {
                best = res
            }
            candidate += stepPx
        }
        return best
    }

    private data class SafeSpan(val leftF: Int, val rightF: Int, val availWidthScreen: Float, val hPadFrame: Float)

    private fun tryLayoutAtFont(
        paragraphs: List<List<AtomicUnit>>,
        fontSizePx: Float,
        spacingFactor: Float,
        lineHeightFn: (Float) -> Float,
        measureWidth: (String, Float) -> Float,
        rowSpans: Array<IntRange?>,
        maskOriginY: Int,
        minValidY: Int,
        maxValidY: Int,
        centroidY: Float,
        density: Float,
        scaleX: Float,
        scaleY: Float,
        textColor: Int
    ): BubbleTypesetResult? {
        val widthCache = HashMap<String, Float>(64)
        fun measure(s: String): Float = widthCache.getOrPut(s) { measureWidth(s, fontSizePx) }

        val injectedH = lineHeightFn(fontSizePx)
        val lineStepScreen = maxOf(fontSizePx * spacingFactor, injectedH * (spacingFactor / 1.25f))
        val glyphBoxHScreen = maxOf(fontSizePx * 1.08f, lineStepScreen * 0.88f).coerceAtMost(lineStepScreen)
        val lineStepFrame = lineStepScreen / scaleY
        val glyphBoxHFrame = glyphBoxHScreen / scaleY

        val vPadScreen = maxOf(1.5f, 2f * density).coerceAtMost(lineStepScreen * 0.25f)
        val vPadFrame = vPadScreen / scaleY
        val usableTopF = minValidY + vPadFrame
        val usableBottomF = (maxValidY + 1) - vPadFrame
        val usableHeightF = usableBottomF - usableTopF
        if (usableHeightF < glyphBoxHFrame) return null

        val maxPossibleLines = minOf(
            MAX_CANDIDATE_LINES,
            floor((usableHeightF - glyphBoxHFrame) / lineStepFrame).toInt() + 1
        )
        val minRequiredLines = paragraphs.size.coerceAtLeast(1)
        if (maxPossibleLines < minRequiredLines) return null

        val shiftFractions = floatArrayOf(0f, -0.15f, 0.15f, -0.32f, 0.32f, -0.50f, 0.50f)

        var bestResult: BubbleTypesetResult? = null
        var bestScore = Double.POSITIVE_INFINITY

        for (targetLines in minRequiredLines..maxPossibleLines) {
            val blockHeightF = (targetLines - 1) * lineStepFrame + glyphBoxHFrame
            if (blockHeightF > usableHeightF + 0.01f) break

            val minStartTop = usableTopF
            val maxStartTop = (usableBottomF - blockHeightF).coerceAtLeast(minStartTop)
            val idealStartTop = (centroidY - blockHeightF / 2f).coerceIn(minStartTop, maxStartTop)
            val slack = (maxStartTop - minStartTop).coerceAtLeast(0f)

            val triedTops = ArrayList<Float>(shiftFractions.size)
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
                        scaleX = scaleX
                    )
                    if (span == null || span.availWidthScreen <= 1f) {
                        spansOk = false
                        break
                    }
                    spans[i] = span
                    widths[i] = span.availWidthScreen
                }
                if (!spansOk) continue

                val wrapped = wrapParagraphsIntoWidths(paragraphs, widths, ::measure) ?: continue
                val usedLines = wrapped.size
                if (usedLines == 0 || usedLines > targetLines) continue

                // 二次严格校验每行测量宽度 <= 该行在气泡轮廓内的实际可用宽度
                var allWithinWidth = true
                val measuredWidths = FloatArray(usedLines)
                for (i in 0 until usedLines) {
                    val w = measure(wrapped[i])
                    if (w > widths[i]) {
                        allWithinWidth = false
                        break
                    }
                    measuredWidths[i] = w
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
                val unusedSlotPenalty = (targetLines - usedLines) * 0.5
                val score = centerPenalty * 2.0 + balancePenalty * 0.6 + unusedSlotPenalty + usedLines * 0.02

                if (score < bestScore) {
                    bestScore = score
                    bestResult = buildResult(
                        linesText = wrapped,
                        measuredWidths = measuredWidths,
                        spans = spans,
                        startTopF = candidateTop,
                        lineStepFrame = lineStepFrame,
                        glyphBoxHFrame = glyphBoxHFrame,
                        fontSizePx = fontSizePx,
                        spacingFactor = spacingFactor,
                        scaleX = scaleX,
                        textColor = textColor
                    )
                }
            }
            // 找到当前字号下最紧凑且居中良好的行数后，允许再多试 1 行以获得更宽中部跨度或更均衡换行
            if (bestResult != null && targetLines >= minRequiredLines + 1) break
        }

        return bestResult
    }

    private fun buildResult(
        linesText: List<String>,
        measuredWidths: FloatArray,
        spans: Array<SafeSpan?>,
        startTopF: Float,
        lineStepFrame: Float,
        glyphBoxHFrame: Float,
        fontSizePx: Float,
        spacingFactor: Float,
        scaleX: Float,
        textColor: Int
    ): BubbleTypesetResult {
        val outLines = ArrayList<FrameTypesetLine>(linesText.size)
        var minL = Int.MAX_VALUE
        var minT = Int.MAX_VALUE
        var maxR = Int.MIN_VALUE
        var maxB = Int.MIN_VALUE

        for (i in linesText.indices) {
            val span = spans[i]!!
            val lineTopF = startTopF + i * lineStepFrame
            val lineBottomF = lineTopF + glyphBoxHFrame
            val usableLeftF = span.leftF + span.hPadFrame
            val usableRightF = span.rightF - span.hPadFrame
            val lineWidthFrame = measuredWidths[i] / scaleX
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
                    availableWidthPx = span.availWidthScreen
                )
            )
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
            reason = "ok"
        )
    }

    /**
     * 对 [lineTopF, lineBottomF] 区间内的顶部、底部及中间每一行求 `widestHorizontalSpanAt(y)` 交集，
     * 并减去左右安全内边距。
     */
    private fun safeSpanForBand(
        lineTopF: Float,
        lineBottomF: Float,
        rowSpans: Array<IntRange?>,
        maskOriginY: Int,
        density: Float,
        scaleX: Float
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
        val hPadScreen = minOf(maxOf(2f, 3f * density), rawWidthScreen * 0.08f).coerceAtLeast(2f)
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
        val isWord: Boolean,
        val isNoLineStart: Boolean,
        val isNoLineEnd: Boolean
    )

    private data class AtomicUnit(
        val text: String,
        val isSpace: Boolean
    )

    private fun buildKinsokuParagraphs(text: String): List<List<AtomicUnit>> =
        text.lineSequence().map { rawLine ->
            val rawTokens = tokenizeRaw(rawLine.trim())
            combineKinsokuUnits(rawTokens)
        }.toList()

    private fun tokenizeRaw(line: String): List<RawToken> {
        if (line.isEmpty()) return emptyList()
        val clusters = graphemes(line)
        val tokens = ArrayList<RawToken>(clusters.size)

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
                tokens.add(RawToken(" ", isSpace = true, isWord = false, isNoLineStart = false, isNoLineEnd = false))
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
                    } else if (isWordConnectorCluster(next) &&
                        i + 1 < clusters.size &&
                        isWordCoreCluster(clusters[i + 1])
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
                        isWord = true,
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
                    isWord = false,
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
                        units.add(AtomicUnit(prev.text + token.text, isSpace = false))
                    } else {
                        // 整段文本本身即以省略号/标点开头（如 "……什么？"），放于段首
                        units.add(AtomicUnit(token.text, isSpace = false))
                    }
                }
                continue
            }

            val combined = if (pendingPrefix.isNotEmpty()) {
                val s = pendingPrefix.toString() + token.text
                pendingPrefix.clear()
                s
            } else {
                token.text
            }
            units.add(AtomicUnit(combined, isSpace = false))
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

    private fun wrapParagraphsIntoWidths(
        paragraphs: List<List<AtomicUnit>>,
        widths: FloatArray,
        measure: (String) -> Float
    ): List<String>? {
        val result = ArrayList<String>(widths.size)
        var lineIdx = 0

        for (para in paragraphs) {
            if (para.isEmpty()) {
                if (lineIdx >= widths.size) return null
                result.add("")
                lineIdx++
                continue
            }

            var current = ""
            var pendingSpace = ""

            for (unit in para) {
                if (unit.isSpace) {
                    if (current.isNotEmpty()) pendingSpace = unit.text
                    continue
                }

                if (lineIdx >= widths.size) return null
                val limit = widths[lineIdx]

                if (current.isEmpty()) {
                    if (measure(unit.text) <= limit) {
                        current = unit.text
                    } else {
                        // 该原子块（中文+标点或完整英文单词）单行放不下：严禁截断或拆词
                        return null
                    }
                } else {
                    val candidate = current + pendingSpace + unit.text
                    if (measure(candidate) <= limit) {
                        current = candidate
                    } else {
                        result.add(current)
                        lineIdx++
                        if (lineIdx >= widths.size) return null
                        if (measure(unit.text) > widths[lineIdx]) {
                            return null
                        }
                        current = unit.text
                    }
                }
                pendingSpace = ""
            }

            if (current.isNotEmpty()) {
                if (lineIdx >= widths.size) return null
                result.add(current)
                lineIdx++
            }
        }
        return result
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

    private fun graphemes(text: String): List<String> {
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
