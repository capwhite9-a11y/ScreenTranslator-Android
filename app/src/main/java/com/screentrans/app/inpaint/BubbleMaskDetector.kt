package com.screentrans.app.inpaint

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.BackgroundKind
import com.screentrans.app.model.DETECTOR_STRONG_ALPHA
import com.screentrans.app.model.Mask2D
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.RegionRole
import com.screentrans.app.model.TextRegion
import com.screentrans.app.ocr.TextOrientation
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 气泡遮罩与局部背景安全性分析结果。
 */
data class BubbleAnalysis(
    val kind: BackgroundKind,
    val bubbleBounds: PixelBox?,
    val interiorMask: Mask2D?,
    val erodedMask: Mask2D?,
    val bgColor: Int,
    val isDarkBackground: Boolean,
    val reason: String,
    val validBgSampleCount: Int = 0,
    val dominantColorRatio: Float = 0f,
    val bgLuminance: Float = 0f,
    val bgVariance: Float = 0f,
    val boundaryEvidence: String = "",
    val cropReason: String = "",
    // 合并遮罩只用于排版，逐行保留独立的安全区、底色与渐变估计。
    val panels: List<BubbleAnalysis> = emptyList(),
    // 紧框外可擦除漏切的小笔画，但这部分不用于新文字排版。
    val typesetLimits: PixelBox? = null
) {
    val crossPanelGrouped: Boolean get() = panels.isNotEmpty()
}

/**
 * 基于受控局部 ROI 的漫画气泡连通域检测器：
 * 1. 从文本框内采样低梯度、非极值背景种子像素，自适应识别浅底深字 / 深底浅字与彩色气泡；
 * 2. 以 4 连通双阈值（相邻平滑容差 + 种子全局漂移上限）漫水填充识别气泡内部，遇黑框/线稿/分镜线停止；
 * 3. 通过外部逆向填充闭合气泡内的字形笔画与汉字中空洞，还原完整内部区域；
 * 4. 综合邻域灰度跃变率、边缘密度、局部拉普拉斯/方差、非文本区空洞率与 ROI 边界泄漏率，
 *    区分 [BackgroundKind.SOLID_BUBBLE]、[BackgroundKind.LIGHT_GRADIENT] 与 [BackgroundKind.COMPLEX_OR_UNSAFE]；
 * 5. 对安全气泡执行 2~3px 形态学腐蚀得到 [BubbleAnalysis.erodedMask]，100% 保护气泡黑框与相邻线稿。
 */
object BubbleMaskDetector {
    private const val MIN_ROI_PAD = 80
    private const val ROI_PAD_X_FACTOR = 1.2f
    private const val ROI_PAD_Y_FACTOR = 0.8f
    private const val LEFT = 1
    private const val RIGHT = 2
    private const val TOP = 4
    private const val BOTTOM = 8

    private const val STEP_MAX_CHANNEL_TOL = 20
    private const val STEP_RGB_L1_TOL = 46
    private const val GLOBAL_MAX_CHANNEL_TOL = 56
    private const val GLOBAL_RGB_L1_TOL = 130
    private const val SMOOTH_STEP_MAX_CHANNEL_TOL = 12
    private const val SMOOTH_STEP_RGB_DIST_SQ = 324 // 18^2
    private const val GLOBAL_SMOOTH_MAX_CHANNEL_TOL = 82
    private const val GLOBAL_SMOOTH_RGB_L1_TOL = 205
    private const val CONTOUR_CHROMA_JUMP = 20
    private const val CONTOUR_SEED_CHROMA_DELTA = 22
    private const val CONTOUR_EDGE_RGB_DIST_SQ = 625 // 25^2

    private const val DARK_BG_LUMINANCE_THRESHOLD = 0.20
    private const val MIN_INK_PIXELS = 24
    private const val MAX_MISSED_CORE_PIXELS = 24
    private const val MIN_SOURCE_AXIS_COVERAGE = 0.60

    private fun isInk(luma: Int, bg: Int, darkBackground: Boolean): Boolean =
        (if (darkBackground) luma - bg else bg - luma) >= 36

    fun computeUnrecognizedInkRatio(
        image: ArgbImage,
        erodedMask: Mask2D,
        recognizedBoxes: List<PixelBox>,
        bgColor: Int,
        isDarkBackground: Boolean
    ): Float {
        val bounds = erodedMask.bounds.intersect(PixelBox(0, 0, image.width, image.height)) ?: return 0f
        val boxes = recognizedBoxes.map { it.expand(6, 6) }
        val bg = fastLuma(bgColor)
        var total = 0
        var outside = 0
        for (y in bounds.top until bounds.bottom) for (x in bounds.left until bounds.right) {
            if (!erodedMask.isInside(x, y)) continue
            if (!isInk(fastLuma(image.getPixel(x, y)), bg, isDarkBackground)) continue
            total++
            if (boxes.none { x in it.left until it.right && y in it.top until it.bottom }) outside++
        }
        return if (total < MIN_INK_PIXELS) 0f else outside.toFloat() / total
    }

    fun detect(
        image: ArgbImage,
        region: TextRegion,
        contentBounds: PixelBox? = null,
        otherRegionBoxes: List<PixelBox> = emptyList()
    ): BubbleAnalysis {
        val first = detectInBounds(image, region, contentBounds, otherRegionBoxes)
        // 大范围统计会把远处的网点和插图归入开口气泡。仅当外圈纹理导致拒绝时，
        // 对连续的正文框再做一次独立检测，仍保留邻框、腐蚀和原字覆盖检查。
        if (first.reason != "complex_bg:screentone_or_artwork_holes" &&
            first.reason != "complex_bg:high_outer_jump_rate" &&
            first.reason != "complex_bg:high_edge_density" &&
            first.reason != "complex_bg:high_local_variance") return first
        if (region.role != RegionRole.DIALOGUE && region.role != RegionRole.NARRATION) return first
        val source = region.sourceBoundsInFrame
        val local = source.expand(9, 9)
        if (local.intersect(PixelBox(0, 0, image.width, image.height)) != local ||
            (contentBounds != null && local.intersect(contentBounds) != local) ||
            otherRegionBoxes.any { it.intersect(local) != null }) return first
        val lines = region.sourceLineBoxesInFrame.ifEmpty { listOf(source) }
        val vertical = region.orientation == TextOrientation.VERTICAL
        if (lines.any { it.intersect(source) != it } ||
            lines.sortedBy { if (vertical) it.left else it.top }.zipWithNext().any { (a, b) ->
                (if (vertical) b.left - a.right else b.top - a.bottom) > 4
            }) return first
        val retry = detectInBounds(image, region.copy(sourceLineBoxesInFrame = listOf(source)), local, otherRegionBoxes)
        val safe = retry.erodedMask ?: return first
        if (retry.kind != BackgroundKind.SOLID_BUBBLE || retry.bgLuminance < 235f ||
            retry.dominantColorRatio < 0.94f || retry.bgVariance > 20f ||
            lines.any { line -> lineMaskOverlapRatio(safe, line) < 0.90 ||
                !coversSourceInk(image, line, retry) { x, y -> safe.isInside(x, y) }
            }) return first
        // 紧裁时外圈可能落入原有的文字排除带。逐像素复核实际可写区域，
        // 圆角外的线稿不计入白底，行间空隙也必须干净，框外保留足够的纯色采样带。
        val border = source.expand(4, 4)
        var clear = 0
        for (y in local.top until local.bottom) for (x in local.left until local.right) {
            if (!safe.isInside(x, y)) continue
            val insideSource = x in source.left until source.right && y in source.top until source.bottom
            if (insideSource && lines.any { x in it.left until it.right && y in it.top until it.bottom }) continue
            if (maxChannelDiff(image.getPixel(x, y), retry.bgColor) > 20) return first
            if (!insideSource && x in border.left until border.right && y in border.top until border.bottom) clear++
        }
        if (clear < (border.width * border.height - source.width * source.height) * 0.80f) return first
        return retry.copy(cropReason = "local_solid_roi;" + retry.cropReason)
    }

    private fun detectInBounds(
        image: ArgbImage,
        region: TextRegion,
        contentBounds: PixelBox?,
        otherRegionBoxes: List<PixelBox>
    ): BubbleAnalysis {
        val imageBounds = PixelBox(0, 0, image.width, image.height)
        val effectiveBounds = contentBounds?.intersect(imageBounds) ?: imageBounds
        val sourceBox = region.sourceBoundsInFrame.intersect(effectiveBounds)
            ?: return unsafe(
                bgColor = 0xFFFFFFFF.toInt(),
                isDark = false,
                reason = "unreliable_bubble:empty_source_bounds"
            )
        if (sourceBox.width < 4 || sourceBox.height < 4) {
            return unsafe(
                bgColor = 0xFFFFFFFF.toInt(),
                isDark = false,
                reason = "unreliable_bubble:source_too_small"
            )
        }

        val padX = maxOf(MIN_ROI_PAD, (sourceBox.width * ROI_PAD_X_FACTOR).roundToInt())
        val padY = maxOf(MIN_ROI_PAD, (sourceBox.height * ROI_PAD_Y_FACTOR).roundToInt())
        val roi = sourceBox.expand(padX, padY).intersect(effectiveBounds)
            ?: return unsafe(
                bgColor = 0xFFFFFFFF.toInt(),
                isDark = false,
                reason = "unreliable_bubble:empty_roi"
            )

        val roiW = roi.width
        val roiH = roi.height
        val roiSize = roiW * roiH
        val roiPixels = IntArray(roiSize)
        val roiLuma = IntArray(roiSize)
        for (ly in 0 until roiH) {
            val gy = roi.top + ly
            val srcRow = gy * image.width + roi.left
            val dstRow = ly * roiW
            for (lx in 0 until roiW) {
                val argb = image.pixels[srcRow + lx]
                roiPixels[dstRow + lx] = argb
                roiLuma[dstRow + lx] = fastLuma(argb)
            }
        }

        val lineBoxes = region.sourceLineBoxesInFrame
            .mapNotNull { it.intersect(roi) }
            .ifEmpty { listOf(sourceBox) }
        if (lineBoxes.size < region.sourceLineBoxesInFrame.size) {
            return unsafe(reason = "unreliable_bubble:incomplete_line_coverage")
        }

        // 1. 采样非极值、低梯度背景种子颜色
        val foreground = region.detectorGlyphMask?.let { mask ->
            BooleanArray(roiSize).also { excluded ->
                mask.bounds.intersect(roi)?.let { clip ->
                    for (y in clip.top until clip.bottom) for (x in clip.left until clip.right) {
                        excluded[(y - roi.top) * roiW + x - roi.left] = mask.isInside(x, y, DETECTOR_STRONG_ALPHA)
                    }
                }
            }
        }
        val seedInfo = estimateSeedBackground(roiPixels, roiW, roiH, roi, sourceBox, foreground)
            ?: return unsafe(
                bgColor = 0xFFFFFFFF.toInt(),
                isDark = false,
                reason = "complex_bg:no_stable_background_seed"
            )

        val seedColor = seedInfo.bgColor
        val seedChroma = rgbChroma(seedColor)
        val isDarkBg = relativeLuminance(argbRed(seedColor), argbGreen(seedColor), argbBlue(seedColor)) <
            DARK_BG_LUMINANCE_THRESHOLD

        // 文本区局部低梯度率过低通常是高密棋盘格/高频网点
        if (seedInfo.totalSampleCount >= 180 && seedInfo.lowGradRatio < 0.08) {
            return unsafe(
                bgColor = seedColor,
                isDark = isDarkBg,
                reason = "complex_bg:high_frequency_text_region",
                boundaryEvidence = "seed_low_grad=${"%.2f".format(seedInfo.lowGradRatio)},samples=${seedInfo.totalSampleCount}"
            )
        }

        // 识别非黑/彩色轮廓边界候选统计（区分黑框、彩色描边轮廓与开口区域）
        var coloredContourHits = 0
        var darkContourHits = 0
        val roiChroma = IntArray(roiSize) { rgbChroma(roiPixels[it]) }

        // 2. 从文本框内核心区域多点启动 4 连通 BFS，避免四角溢出误吞外部留白
        val compId = IntArray(roiSize)
        val queue = IntArray(roiSize)
        val seedIndices = collectCoreSeedIndices(roiPixels, roiW, roiH, roi, sourceBox, lineBoxes, seedColor, foreground)
        if (seedIndices.isEmpty()) {
            return unsafe(
                bgColor = seedColor,
                isDark = isDarkBg,
                reason = "unreliable_bubble:no_bfs_seed",
                boundaryEvidence = "seed_bg=#${Integer.toHexString(seedColor and 0xFFFFFF)},bfs_seeds=0"
            )
        }

        val srcLeft = sourceBox.left - roi.left
        val srcTop = sourceBox.top - roi.top
        val srcRight = sourceBox.right - roi.left
        val srcBottom = sourceBox.bottom - roi.top

        val components = mutableListOf<ComponentStats>()
        var nextCid = 0
        for (startIdx in seedIndices) {
            if (compId[startIdx] != 0) continue
            val cid = ++nextCid
            var head = 0
            var tail = 0
            compId[startIdx] = cid
            queue[tail++] = startIdx

            var area = 0
            var inSourceCount = 0
            var borderPixels = 0
            var sidesMask = 0

            while (head < tail) {
                val idx = queue[head++]
                val lx = idx % roiW
                val ly = idx / roiW
                val currColor = roiPixels[idx]
                val currChroma = roiChroma[idx]
                area++

                if (lx in srcLeft until srcRight && ly in srcTop until srcBottom) {
                    inSourceCount++
                }
                var onBorder = false
                if (lx == 0) {
                    sidesMask = sidesMask or LEFT
                    onBorder = true
                }
                if (lx == roiW - 1) {
                    sidesMask = sidesMask or RIGHT
                    onBorder = true
                }
                if (ly == 0) {
                    sidesMask = sidesMask or TOP
                    onBorder = true
                }
                if (ly == roiH - 1) {
                    sidesMask = sidesMask or BOTTOM
                    onBorder = true
                }
                if (onBorder) borderPixels++

                fun tryStep(nIdx: Int) {
                    if (compId[nIdx] != 0) return
                    val nextColor = roiPixels[nIdx]
                    val nextChroma = roiChroma[nIdx]
                    if (canStepContourAware(currColor, nextColor, seedColor, currChroma, nextChroma, seedChroma)) {
                        compId[nIdx] = cid
                        queue[tail++] = nIdx
                    } else if (isColoredContourBarrier(currColor, nextColor, currChroma, nextChroma, seedChroma)) {
                        coloredContourHits++
                    } else if (abs(roiLuma[idx] - roiLuma[nIdx]) >= 45) {
                        darkContourHits++
                    }
                }
                if (lx > 0) tryStep(idx - 1)
                if (lx + 1 < roiW) tryStep(idx + 1)
                if (ly > 0) tryStep(idx - roiW)
                if (ly + 1 < roiH) tryStep(idx + roiW)
            }
            components.add(ComponentStats(cid, area, inSourceCount, borderPixels, sidesMask))
        }

        if (components.isEmpty()) {
            return unsafe(
                bgColor = seedColor,
                isDark = isDarkBg,
                reason = "unreliable_bubble:empty_components"
            )
        }

        val roiPerimeter = (2 * (roiW + roiH)).coerceAtLeast(1)
        val maxInSource = components.maxOf { it.inSourceCount }
        val chosen = components
            .filter { it.inSourceCount >= maxOf(6, (maxInSource * 0.45).toInt()) }
            .sortedWith(
                compareBy<ComponentStats>(
                    { it.touchedSidesMask.countOneBits() >= 3 || it.borderPixels.toDouble() / roiPerimeter > 0.22 },
                    { it.touchedSidesMask.countOneBits() },
                    { -it.inSourceCount },
                    { -it.area }
                )
            )
            .firstOrNull()
            ?: components.maxBy { it.inSourceCount }

        val bgVisited = BooleanArray(roiSize) { compId[it] == chosen.id }

        // 3. 外部逆向 4 连通填充：完整闭合气泡内的文字笔画与封闭孔洞，绝不吞并气泡外框
        val exterior = BooleanArray(roiSize)
        var extHead = 0
        var extTail = 0
        fun enqueueExterior(lx: Int, ly: Int) {
            val idx = ly * roiW + lx
            if (!bgVisited[idx] && !exterior[idx]) {
                exterior[idx] = true
                queue[extTail++] = idx
            }
        }
        for (lx in 0 until roiW) {
            enqueueExterior(lx, 0)
            enqueueExterior(lx, roiH - 1)
        }
        for (ly in 0 until roiH) {
            enqueueExterior(0, ly)
            enqueueExterior(roiW - 1, ly)
        }
        while (extHead < extTail) {
            val idx = queue[extHead++]
            val lx = idx % roiW
            val ly = idx / roiW
            if (lx > 0) {
                val nIdx = idx - 1
                if (!bgVisited[nIdx] && !exterior[nIdx]) {
                    exterior[nIdx] = true
                    queue[extTail++] = nIdx
                }
            }
            if (lx + 1 < roiW) {
                val nIdx = idx + 1
                if (!bgVisited[nIdx] && !exterior[nIdx]) {
                    exterior[nIdx] = true
                    queue[extTail++] = nIdx
                }
            }
            if (ly > 0) {
                val nIdx = idx - roiW
                if (!bgVisited[nIdx] && !exterior[nIdx]) {
                    exterior[nIdx] = true
                    queue[extTail++] = nIdx
                }
            }
            if (ly + 1 < roiH) {
                val nIdx = idx + roiW
                if (!bgVisited[nIdx] && !exterior[nIdx]) {
                    exterior[nIdx] = true
                    queue[extTail++] = nIdx
                }
            }
        }

        val filledInterior = BooleanArray(roiSize) { !exterior[it] }

        // 4. 覆盖度检查（气泡连通域必须有效包裹源文本区域）
        val sourceArea = sourceBox.width * sourceBox.height
        var filledInSource = 0
        var filledTotal = 0
        for (ly in 0 until roiH) {
            val row = ly * roiW
            val inSrcY = ly in srcTop until srcBottom
            for (lx in 0 until roiW) {
                if (filledInterior[row + lx]) {
                    filledTotal++
                    if (inSrcY && lx in srcLeft until srcRight) {
                        filledInSource++
                    }
                }
            }
        }
        val sourceCoverage = filledInSource.toDouble() / sourceArea.coerceAtLeast(1)
        val bgInSourceRatio = chosen.inSourceCount.toDouble() / sourceArea.coerceAtLeast(1)
        val minBackground = if (sourceCoverage >= 0.60) 0.12 else 0.22
        if (filledTotal < 64 || sourceCoverage < 0.55 || bgInSourceRatio < minBackground) {
            if (lineBoxes.size >= 2 && region.role != RegionRole.SFX_OR_DISPLAY) {
                tryDetectCrossPanelSafeRegion(image, region, lineBoxes, effectiveBounds, otherRegionBoxes)?.let { return it }
            }
            return unsafe(
                bgColor = seedColor,
                isDark = isDarkBg,
                reason = "unreliable_bubble:coverage_too_low",
                boundaryEvidence = "coverage=${"%.2f".format(sourceCoverage)},bgInSrc=${"%.2f".format(bgInSourceRatio)},coloredHits=$coloredContourHits,darkHits=$darkContourHits"
            )
        }

        // 5. 构建全量文本排除区（当前文字簇扩张 + 相邻/相连气泡文字框），并按文字簇切分相连气泡归属区
        val avgLineDim = lineBoxes.map { minOf(it.width, it.height) }.average().takeIf { !it.isNaN() }
            ?: minOf(sourceBox.width, sourceBox.height).toDouble()
        val textPad = maxOf(6, (avgLineDim * 0.24).roundToInt()).coerceAtMost(18)
        // 统计相邻像素差时也排除检测前景，不扩大控制开口气泡线稿保护的 ownTextZone。
        val textZone = foreground?.copyOf() ?: BooleanArray(roiSize)
        val ownTextZone = BooleanArray(roiSize)
        for (lb in lineBoxes) {
            val ex = lb.expand(textPad, textPad).intersect(roi) ?: continue
            for (gy in ex.top until ex.bottom) {
                val row = (gy - roi.top) * roiW
                for (gx in ex.left until ex.right) {
                    val idx = row + (gx - roi.left)
                    textZone[idx] = true
                    ownTextZone[idx] = true
                }
            }
        }
        val expandedSource = sourceBox.expand(4, 4).intersect(roi)
        if (expandedSource != null) {
            for (gy in expandedSource.top until expandedSource.bottom) {
                val row = (gy - roi.top) * roiW
                for (gx in expandedSource.left until expandedSource.right) {
                    val idx = row + (gx - roi.left)
                    textZone[idx] = true
                    ownTextZone[idx] = true
                }
            }
        }

        // 将相连气泡或同一白底区域中的其他文字簇也纳入 textZone 排除，避免把相邻气泡的黑字误算为网点或线稿
        val activeOtherBoxes = otherRegionBoxes.mapNotNull { it.intersect(roi) }.filter { !it.isEmpty }
        for (other in activeOtherBoxes) {
            val ex = other.expand(6, 6).intersect(roi) ?: continue
            for (gy in ex.top until ex.bottom) {
                val row = (gy - roi.top) * roiW
                for (gx in ex.left until ex.right) {
                    textZone[row + (gx - roi.left)] = true
                }
            }
        }

        // 相连气泡切分：若同一白色/纯色连通域内包含其他文字簇，按到各文字框的最近距离（Voronoi）划分独立归属区，
        // 让相连气泡彼此独立评估背景与独立排版，绝不因一侧存在复杂线稿而跳过相邻的纯白对白区域。
        var ownedInterior = filledInterior
        if (activeOtherBoxes.isNotEmpty()) {
            val hasSharedNeighbor = activeOtherBoxes.any { other ->
                val cx = (other.centerX - roi.left).coerceIn(0, roiW - 1)
                val cy = (other.centerY - roi.top).coerceIn(0, roiH - 1)
                filledInterior[cy * roiW + cx]
            }
            if (hasSharedNeighbor) {
                val partitioned = BooleanArray(roiSize)
                for (ly in 0 until roiH) {
                    val gy = roi.top + ly
                    val row = ly * roiW
                    for (lx in 0 until roiW) {
                        val idx = row + lx
                        if (!filledInterior[idx]) continue
                        val gx = roi.left + lx
                        val distOwn = squaredDistanceToBox(gx, gy, sourceBox)
                        var closerToOther = false
                        for (other in activeOtherBoxes) {
                            if (gx in (other.left - 4) until (other.right + 4) &&
                                gy in (other.top - 4) until (other.bottom + 4)
                            ) {
                                closerToOther = true
                                break
                            }
                            val distOther = squaredDistanceToBox(gx, gy, other)
                            if (distOther + 16 < distOwn) {
                                closerToOther = true
                                break
                            }
                        }
                        if (!closerToOther) partitioned[idx] = true
                    }
                }
                ownedInterior = keepComponentsOverlapping(partitioned, roiW, roiH, srcLeft, srcTop, srcRight, srcBottom)
            } else {
                // 邻框中心在气泡外也可能有部分文字伸入。腐蚀前剔除交叠区，避免补丁和排版侵入邻框。
                for (other in activeOtherBoxes) {
                    for (gy in other.top until other.bottom) {
                        val row = (gy - roi.top) * roiW
                        ownedInterior.fill(false, row + other.left - roi.left, row + other.right - roi.left)
                    }
                }
            }
        }

        // 边界泄漏 / 开口气泡 / 无边框纯色或平滑渐变背景处理：
        // 区分“气泡外形复杂/未闭合”与“气泡内部背景复杂”：
        // 若连通域触及 ROI 边界（如相连浅蓝框 f502_r1、彩色轮廓 f1103_r2、跨分镜对白 f88_r2 或开口白底），
        // 先把评估与擦除区域收敛到当前文字簇的安全局部邻域，
        // 仅在该局部内部安全区（排除文字遮罩、轮廓线、阴影与外部线稿）统计有效背景复杂度。
        val leakedSides = chosen.touchedSidesMask.countOneBits()
        val leakRatio = chosen.borderPixels.toDouble() / roiPerimeter
        var effectiveInterior = ownedInterior
        val hasSevereLeak = leakedSides >= 3 || leakRatio > 0.22
        val cropNotes = ArrayList<String>(4)
        val voronoiPartitioned = ownedInterior !== filledInterior
        if (voronoiPartitioned) {
            cropNotes.add("voronoi_partition")
        }
        if (hasSevereLeak && region.role == RegionRole.SFX_OR_DISPLAY) {
            return unsafe(
                finalBgColor = seedColor,
                isDark = isDarkBg,
                reason = "complex_bg:sfx_boundary_leak",
                boundaryEvidence = "contour=open_leaked,sides=$leakedSides,leak=${"%.2f".format(leakRatio)},coloredHits=$coloredContourHits"
            )
        }

        // 任一侧碰到 ROI 就限制该侧。严重泄漏阈值只用于背景分类，不能拿来判断排版边界。
        val clampPadX = (sourceBox.width * 0.28f).roundToInt().coerceIn(24, 48)
        val clampPadY = (sourceBox.height * 0.28f).roundToInt().coerceIn(24, 48)
        var clampSides = chosen.touchedSidesMask
        if (leakedSides < 4 && region.role != RegionRole.SFX_OR_DISPLAY) {
            // 开口可能拐入邻侧画作。完全闭合时留出双倍探测距离，避免把紧邻的漏识列当作画作。
            val distance = if (leakedSides == 0) 2 else 1
            val near = sourceBox.expand(clampPadX * distance, clampPadY * distance)
            val bg = fastLuma(seedColor)
            var sourceInk = 0
            val sides = listOf(LEFT, RIGHT, TOP, BOTTOM)
            val farInk = Array(sides.size) { FarInk() }
            for (idx in ownedInterior.indices) {
                if (!ownedInterior[idx]) continue
                val lx = idx % roiW
                val ly = idx / roiW
                if (lx in srcLeft until srcRight && ly in srcTop until srcBottom) {
                    if (!bgVisited[idx] && isInk(roiLuma[idx], bg, isDarkBg)) sourceInk++
                    continue
                }
                if (textZone[idx]) continue
                val x = roi.left + lx
                val y = roi.top + ly
                if (x in near.left until near.right && y in near.top until near.bottom) continue
                val ink = isInk(roiLuma[idx], bg, isDarkBg)
                val holeInk = ink && !bgVisited[idx]
                // 平滑步进能沿画作灰阶进入网点。只补计有局部色差的连通墨迹，保留平滑渐变。
                val texturedInk = ink && bgVisited[idx] && maxNeighborDiff4(roiPixels, roiW, roiH, lx, ly) >= 12
                if (x < near.left) farInk[0].add(holeInk, texturedInk)
                if (x >= near.right) farInk[1].add(holeInk, texturedInk)
                if (y < near.top) farInk[2].add(holeInk, texturedInk)
                if (y >= near.bottom) farInk[3].add(holeInk, texturedInk)
            }
            // 该侧远端墨迹至少占它与原文字墨迹之和的四分之一，同时排除零星噪点。
            val minInk = maxOf(MIN_INK_PIXELS, (sourceInk + 2) / 3)
            for ((i, side) in sides.withIndex()) {
                if (farInk[i].isSignificant(minInk)) clampSides = clampSides or side
            }
        }
        if (clampSides != 0) {
            val padded = sourceBox.expand(clampPadX, clampPadY)
            val clampBox = PixelBox(
                if (clampSides and LEFT != 0) padded.left else roi.left,
                if (clampSides and TOP != 0) padded.top else roi.top,
                if (clampSides and RIGHT != 0) padded.right else roi.right,
                if (clampSides and BOTTOM != 0) padded.bottom else roi.bottom
            )
            val clamped = BooleanArray(roiSize) { idx ->
                if (!ownedInterior[idx]) return@BooleanArray false
                val gx = roi.left + (idx % roiW)
                val gy = roi.top + (idx / roiW)
                gx in clampBox.left until clampBox.right && gy in clampBox.top until clampBox.bottom
            }
            effectiveInterior = keepComponentsOverlapping(clamped, roiW, roiH, srcLeft, srcTop, srcRight, srcBottom)
            cropNotes.add("open_clamp[pad=${clampPadX}x${clampPadY},sideMask=$clampSides]")
        }

        val contourType = when {
            hasSevereLeak -> "open_or_connected"
            coloredContourHits >= maxOf(20, darkContourHits / 2) -> "colored_contour"
            darkContourHits >= 12 -> "dark_outline"
            else -> "soft_boundary"
        }
        val baseBoundaryEvidence = "type=$contourType,sides=$leakedSides,leak=${"%.2f".format(leakRatio)},coloredHits=$coloredContourHits,darkHits=$darkContourHits"

        // 在统计有效背景前，先排除距离非内部边界 <= 2px 的边缘环，防止黑框抗锯齿边线与外部线稿混入背景统计
        val interiorSafeForStats = erodeDisk(effectiveInterior, roiW, roiH, 2)

        val histR = IntArray(256)
        val histG = IntArray(256)
        val histB = IntArray(256)
        val histL = IntArray(256)
        val outerR = IntArray(256)
        val outerG = IntArray(256)
        val outerB = IntArray(256)
        var cleanCount = 0
        var bgCount = 0
        var dominantBgCount = 0
        var lumaSum = 0.0
        var lumaSqSum = 0.0
        var bgPairCount = 0
        var bgJumpCount = 0

        var outerCount = 0
        var outerHoleCount = 0
        var outerPairCount = 0
        var outerJumpCount = 0
        var outerEdgeCount = 0
        var outerLaplacianSum = 0.0
        var outerLaplacianCount = 0
        var outerLocalVarSum = 0.0
        var outerLocalVarCount = 0

        for (ly in 0 until roiH) {
            val row = ly * roiW
            for (lx in 0 until roiW) {
                val idx = row + lx
                if (!effectiveInterior[idx] || foreground?.get(idx) == true) continue
                val c = roiPixels[idx]
                val l = roiLuma[idx]
                val safeStat = interiorSafeForStats[idx]

                if (bgVisited[idx] && (!textZone[idx] || maxChannelDiff(c, seedColor) <= 22)) {
                    val withinSeed = maxChannelDiff(c, seedColor) <= 18
                    if (!textZone[idx] && safeStat && withinSeed) {
                        outerR[argbRed(c)]++
                        outerG[argbGreen(c)]++
                        outerB[argbBlue(c)]++
                        cleanCount++
                    }
                    if (!textZone[idx] || !ownTextZone[idx] || withinSeed) {
                        histR[argbRed(c)]++
                        histG[argbGreen(c)]++
                        histB[argbBlue(c)]++
                        histL[l]++
                        bgCount++
                        if (withinSeed) dominantBgCount++
                        lumaSum += l
                        lumaSqSum += l.toDouble() * l

                        if (safeStat && lx + 1 < roiW && bgVisited[idx + 1] && interiorSafeForStats[idx + 1] && !textZone[idx] && !textZone[idx + 1]) {
                            bgPairCount++
                            if (abs(l - roiLuma[idx + 1]) >= 16 || maxChannelDiff(c, roiPixels[idx + 1]) >= 20) {
                                bgJumpCount++
                            }
                        }
                        if (safeStat && ly + 1 < roiH && bgVisited[idx + roiW] && interiorSafeForStats[idx + roiW] && !textZone[idx] && !textZone[idx + roiW]) {
                            bgPairCount++
                            if (abs(l - roiLuma[idx + roiW]) >= 16 || maxChannelDiff(c, roiPixels[idx + roiW]) >= 20) {
                                bgJumpCount++
                            }
                        }
                    }
                }

                if (safeStat && !textZone[idx]) {
                    outerCount++
                    if (!bgVisited[idx]) {
                        outerHoleCount++
                    }

                    if (lx + 1 < roiW && interiorSafeForStats[idx + 1] && !textZone[idx + 1]) {
                        outerPairCount++
                        if (abs(l - roiLuma[idx + 1]) >= 16 || maxChannelDiff(c, roiPixels[idx + 1]) >= 20) {
                            outerJumpCount++
                        }
                    }
                    if (ly + 1 < roiH && interiorSafeForStats[idx + roiW] && !textZone[idx + roiW]) {
                        outerPairCount++
                        if (abs(l - roiLuma[idx + roiW]) >= 16 || maxChannelDiff(c, roiPixels[idx + roiW]) >= 20) {
                            outerJumpCount++
                        }
                    }

                    var maxDiff = 0
                    if (lx > 0 && interiorSafeForStats[idx - 1] && !textZone[idx - 1]) {
                        maxDiff = maxOf(maxDiff, maxChannelDiff(c, roiPixels[idx - 1]))
                    }
                    if (lx + 1 < roiW && interiorSafeForStats[idx + 1] && !textZone[idx + 1]) {
                        maxDiff = maxOf(maxDiff, maxChannelDiff(c, roiPixels[idx + 1]))
                    }
                    if (ly > 0 && interiorSafeForStats[idx - roiW] && !textZone[idx - roiW]) {
                        maxDiff = maxOf(maxDiff, maxChannelDiff(c, roiPixels[idx - roiW]))
                    }
                    if (ly + 1 < roiH && interiorSafeForStats[idx + roiW] && !textZone[idx + roiW]) {
                        maxDiff = maxOf(maxDiff, maxChannelDiff(c, roiPixels[idx + roiW]))
                    }
                    if (maxDiff >= 24) {
                        outerEdgeCount++
                    }

                    if (lx in 1 until roiW - 1 && ly in 1 until roiH - 1 &&
                        interiorSafeForStats[idx - 1] && interiorSafeForStats[idx + 1] &&
                        interiorSafeForStats[idx - roiW] && interiorSafeForStats[idx + roiW] &&
                        !textZone[idx - 1] && !textZone[idx + 1] &&
                        !textZone[idx - roiW] && !textZone[idx + roiW]
                    ) {
                        val lL = roiLuma[idx - 1]
                        val lR = roiLuma[idx + 1]
                        val lU = roiLuma[idx - roiW]
                        val lD = roiLuma[idx + roiW]
                        val mean4 = (lL + lR + lU + lD) / 4.0
                        outerLaplacianSum += abs(l - mean4)
                        outerLaplacianCount++

                        val mean5 = (l + lL + lR + lU + lD) / 5.0
                        val d0 = l - mean5
                        val d1 = lL - mean5
                        val d2 = lR - mean5
                        val d3 = lU - mean5
                        val d4 = lD - mean5
                        outerLocalVarSum += (d0 * d0 + d1 * d1 + d2 * d2 + d3 * d3 + d4 * d4) / 5.0
                        outerLocalVarCount++
                    }
                }
            }
        }

        if (bgCount < 16) {
            return unsafe(
                bgColor = seedColor,
                isDark = isDarkBg,
                reason = "unreliable_bubble:too_few_background_pixels",
                validBgSampleCount = bgCount
            )
        }

        val medR = histogramPercentile(histR, bgCount, 0.50)
        val medG = histogramPercentile(histG, bgCount, 0.50)
        val medB = histogramPercentile(histB, bgCount, 0.50)
        val finalBgColor = packArgb(255, medR, medG, medB)
        val finalIsDark = relativeLuminance(medR, medG, medB) < DARK_BG_LUMINANCE_THRESHOLD

        val spanR = histogramPercentile(histR, bgCount, 0.95) - histogramPercentile(histR, bgCount, 0.05)
        val spanG = histogramPercentile(histG, bgCount, 0.95) - histogramPercentile(histG, bgCount, 0.05)
        val spanB = histogramPercentile(histB, bgCount, 0.95) - histogramPercentile(histB, bgCount, 0.05)
        val maxChannelSpan = maxOf(spanR, spanG, spanB)
        val lumaSpan = histogramPercentile(histL, bgCount, 0.95) - histogramPercentile(histL, bgCount, 0.05)

        val lumaMean = lumaSum / bgCount
        val lumaVariance = (lumaSqSum / bgCount - lumaMean * lumaMean).coerceAtLeast(0.0)
        val lumaStdDev = sqrt(lumaVariance)
        val dominantColorRatio = (dominantBgCount.toDouble() / bgCount.coerceAtLeast(1)).toFloat().coerceIn(0f, 1f)

        val bgJumpRate = if (bgPairCount > 0) bgJumpCount.toDouble() / bgPairCount else 0.0
        val outerHoleRatio = if (outerCount > 0) outerHoleCount.toDouble() / outerCount else 0.0
        val outerJumpRate = if (outerPairCount > 0) outerJumpCount.toDouble() / outerPairCount else 0.0
        val outerEdgeDensity = if (outerCount > 0) outerEdgeCount.toDouble() / outerCount else 0.0
        val outerMeanLaplacian = if (outerLaplacianCount > 0) outerLaplacianSum / outerLaplacianCount else 0.0
        val outerMeanLocalVar = if (outerLocalVarCount > 0) outerLocalVarSum / outerLocalVarCount else 0.0

        fun reject(reason: String): BubbleAnalysis = unsafe(
            bgColor = finalBgColor,
            isDark = finalIsDark,
            reason = reason,
            validBgSampleCount = bgCount,
            dominantColorRatio = dominantColorRatio,
            bgLuminance = lumaMean.toFloat(),
            bgVariance = lumaVariance.toFloat(),
            boundaryEvidence = "$baseBoundaryEvidence,samples=$bgCount,span=$maxChannelSpan,edge=${"%.3f".format(outerEdgeDensity)},hole=${"%.3f".format(outerHoleRatio)},var=${"%.1f".format(outerMeanLocalVar)}",
            cropReason = cropNotes.joinToString(";")
        )

        // 若多行对白整体因跨分镜黑线/边界复杂被拦，优先尝试逐行局部安全内区评估（保留分镜边线，不整块盖掉）
        fun tryCrossPanelFallback(): BubbleAnalysis? {
            if (lineBoxes.size < 2 || region.role == RegionRole.SFX_OR_DISPLAY) return null
            return tryDetectCrossPanelSafeRegion(image, region, lineBoxes, effectiveBounds, otherRegionBoxes)
        }

        if (lumaMean < 45.0 && (leakedSides >= 2 || leakRatio > 0.25) && lumaVariance > 200.0) {
            return reject("complex_bg:dark_open_high_variance")
        }

        // 高频纹理 / 网点 / 杂线检测（仅基于已剔除文字与气泡边框的有效内部背景！）
        if (bgJumpRate > 0.065) {
            tryCrossPanelFallback()?.let { return it }
            return reject("complex_bg:high_bg_jump_rate")
        }
        if (outerCount >= 40) {
            if (outerHoleRatio > 0.12) {
                tryCrossPanelFallback()?.let { return it }
                return reject("complex_bg:screentone_or_artwork_holes")
            }
            if (outerJumpRate > 0.065) {
                tryCrossPanelFallback()?.let { return it }
                return reject("complex_bg:high_outer_jump_rate")
            }
            if (outerEdgeDensity > 0.085) {
                tryCrossPanelFallback()?.let { return it }
                return reject("complex_bg:high_edge_density")
            }
            if (outerMeanLaplacian > 7.5 || outerMeanLocalVar > 150.0) {
                tryCrossPanelFallback()?.let { return it }
                return reject("complex_bg:high_local_variance")
            }
        }

        // 开口/相连/非黑轮廓背景评估：
        // 允许局部均匀纯色（SOLID_BUBBLE）以及局部平滑可恢复渐变（LIGHT_GRADIENT，如相连浅蓝渐变框），
        // 绝不再因为“未找到闭合黑框”直接判复杂背景；同时严格保留纹理/线稿/高频方差拦截阈值。
        val localSolidSafe = dominantColorRatio >= 0.80f &&
            maxChannelSpan <= 30 && lumaSpan <= 26 && lumaStdDev <= 10.5 &&
            outerHoleRatio <= 0.07 && outerEdgeDensity <= 0.055 && outerJumpRate <= 0.055
        val localGradientSafe = maxChannelSpan <= 95 &&
            lumaSpan <= 85 &&
            outerMeanLaplacian <= 6.5 &&
            outerMeanLocalVar <= 110.0 &&
            outerJumpRate <= 0.055 &&
            bgJumpRate <= 0.055 &&
            outerEdgeDensity <= 0.075 &&
            outerHoleRatio <= 0.08

        if (hasSevereLeak) {
            if (!localSolidSafe && !localGradientSafe) {
                tryCrossPanelFallback()?.let { return it }
                return reject("complex_bg:unframed_boundary_leak")
            }
        } else if (leakedSides == 2 && leakRatio > 0.12) {
            if (region.role == RegionRole.SFX_OR_DISPLAY) {
                return reject("complex_bg:sfx_partial_leak")
            }
            if (outerHoleRatio > 0.08 || outerJumpRate > 0.05 || outerEdgeDensity > 0.06) {
                tryCrossPanelFallback()?.let { return it }
                return reject("complex_bg:partial_leak_textured")
            }
        }

        // 纯色背景快速路径 vs 轻/彩色渐变路径（含开口/相连平滑渐变区域！）
        // 开口/相连区域若局部色差 > 18，同样走 LIGHT_GRADIENT 四向边界平滑插值，避免单色块阶跃。
        val strictUniformSolid = maxChannelSpan <= 18 &&
            lumaSpan <= 16 &&
            lumaStdDev <= 6.5 &&
            dominantColorRatio >= 0.88f
        val isSolid = if (hasSevereLeak) {
            localSolidSafe && strictUniformSolid
        } else {
            strictUniformSolid
        }
        val isLightGradient = !isSolid && (localGradientSafe || (hasSevereLeak && localSolidSafe))

        if (region.role == RegionRole.SFX_OR_DISPLAY) {
            val closedSolid = isSolid &&
                leakedSides == 0 &&
                outerHoleRatio <= 0.03 &&
                outerEdgeDensity <= 0.03 &&
                outerJumpRate <= 0.02
            if (!closedSolid) {
                return reject("complex_bg:sfx_requires_closed_solid_bubble")
            }
        }

        val backgroundKind = when {
            isSolid -> BackgroundKind.SOLID_BUBBLE
            isLightGradient -> BackgroundKind.LIGHT_GRADIENT
            else -> return reject("complex_bg:non_uniform_background")
        }

        // 一处细开口即可绕过上下轮廓进入整片白边。远端是白色时，单靠墨量永远锁不住该端。
        val openColumn = leakedSides > 0 && region.orientation == TextOrientation.VERTICAL &&
            sourceBox.height > sourceBox.width && region.role != RegionRole.SFX_OR_DISPLAY
        if (openColumn) {
            // 保留原始背景统计。提前裁掉远端白边会抬高局部纹理占比，误触跨分镜回退。
            if (srcTop > clampPadY && effectiveInterior.anyInRow(srcTop - clampPadY - 1, roiW)) clampSides = clampSides or TOP
            if (srcBottom + clampPadY < roiH && effectiveInterior.anyInRow(srcBottom + clampPadY, roiW)) clampSides = clampSides or BOTTOM
        }
        if (hasSevereLeak || openColumn) {
            // An open field has no outline separating enclosed artwork from glyphs.
            // Remove entire non-background components extending beyond our text zone.
            var head = 0
            var tail = 0
            val bg = fastLuma(finalBgColor)
            fun exclude(i: Int) {
                // 漫水可沿抗锯齿灰阶穿过浅色描边，连通到框外的高对比墨迹也要保留。
                if (effectiveInterior[i] && (!bgVisited[i] ||
                        (openColumn && isInk(roiLuma[i], bg, finalIsDark) &&
                            maxNeighborDiff4(roiPixels, roiW, roiH, i % roiW, i / roiW) >= 12))) {
                    effectiveInterior[i] = false
                    queue[tail++] = i
                }
            }
            for (i in effectiveInterior.indices) {
                if (!ownTextZone[i]) exclude(i)
            }
            while (head < tail) {
                val i = queue[head++]
                val x = i % roiW
                val y = i / roiW
                for (ny in maxOf(0, y - 1)..minOf(roiH - 1, y + 1)) {
                    for (nx in maxOf(0, x - 1)..minOf(roiW - 1, x + 1)) exclude(ny * roiW + nx)
                }
            }
            effectiveInterior = keepComponentsOverlapping(effectiveInterior, roiW, roiH, srcLeft, srcTop, srcRight, srcBottom)
        }
        val interiorMask = toTightMask(effectiveInterior, roiW, roiH, roi.left, roi.top)
            ?: return reject("unreliable_bubble:empty_interior_mask")

        // 6. 对有效 interiorMask 执行 2~3px 形态学腐蚀得到 erodedMask，100% 保护气泡外框与相邻线稿
        val smallSide = minOf(interiorMask.width, interiorMask.height)
        val erodeRadius = if (smallSide >= (if (isSolid) 128 else 80)) 3 else 2
        val erodedBool = erodeDisk(effectiveInterior, roiW, roiH, erodeRadius)
        // 外扩供底色采样与发现轮廓使用，开放长轴的首尾字不能沿外扩留白滑出原文字区。
        var typesetLimits: PixelBox? = null
        if (openColumn && clampSides and (TOP or BOTTOM) != 0) {
            // 仅纯色底允许补齐紧框外的小浊点和淡笔，渐变边缘可能已是水印。
            val top = if (clampSides and TOP != 0) srcTop else 0
            val bottom = if (clampSides and BOTTOM != 0) srcBottom else roiH
            typesetLimits = roi.copy(top = roi.top + top, bottom = roi.top + bottom)
            val extra = if (isSolid) 4 else 0
            erodedBool.fill(false, 0, maxOf(0, top - extra) * roiW)
            erodedBool.fill(false, minOf(roiH, bottom + extra) * roiW)
            cropNotes.add("column_end_guard[sideMask=$clampSides]")
        }
        val filteredEroded = keepComponentsOverlapping(erodedBool, roiW, roiH, srcLeft, srcTop, srcRight, srcBottom)
        val erodedMask = toTightMask(filteredEroded, roiW, roiH, roi.left, roi.top)
        if (erodedMask == null || erodedMask.width < 12 || erodedMask.height < 12 || erodedMask.activePixelCount() < 64) {
            return reject("unreliable_bubble:eroded_mask_too_small")
        }
        cropNotes.add("erode=${erodeRadius}px")
        if (erodedMask.bounds.bottom < sourceBox.bottom) {
            cropNotes.add("mask_bottom_clamped(${erodedMask.bounds.bottom}<${sourceBox.bottom},diff=${sourceBox.bottom - erodedMask.bounds.bottom})")
        }
        if (erodedMask.bounds.top > sourceBox.top) {
            cropNotes.add("mask_top_clamped(${erodedMask.bounds.top}>${sourceBox.top},diff=${erodedMask.bounds.top - sourceBox.top})")
        }
        if (erodedMask.bounds.left > sourceBox.left) {
            cropNotes.add("mask_left_clamped(${erodedMask.bounds.left}>${sourceBox.left},diff=${erodedMask.bounds.left - sourceBox.left})")
        }
        if (erodedMask.bounds.right < sourceBox.right) {
            cropNotes.add("mask_right_clamped(${erodedMask.bounds.right}<${sourceBox.right},diff=${sourceBox.right - erodedMask.bounds.right})")
        }

        val coveredSource = erodedMask.bounds.intersect(sourceBox)
        val coveredWidth = coveredSource?.width ?: 0
        val coveredHeight = coveredSource?.height ?: 0
        val sourceTruncated = sourceBox.width - coveredWidth > erodeRadius ||
            sourceBox.height - coveredHeight > erodeRadius
        // 局部裁剪可把半透明属性面板裁成近似平滑的灰色块，仍须保留裁剪前的泄漏证据。
        val openNeutralGray = lumaMean in 50.0..150.0 && rgbChroma(finalBgColor) <= 20 &&
            leakedSides > 0 && (hasSevereLeak || leakRatio > 0.05 || (voronoiPartitioned && clampSides != 0))
        if (openNeutralGray && (dominantColorRatio < 0.92f || lumaVariance > 45.0 || sourceTruncated)) {
            return reject("complex_bg:open_neutral_gray_panel")
        }
        if (coveredWidth < sourceBox.width * MIN_SOURCE_AXIS_COVERAGE ||
            coveredHeight < sourceBox.height * MIN_SOURCE_AXIS_COVERAGE
        ) {
            return tryCrossPanelFallback() ?: reject("unreliable_bubble:source_mask_truncated")
        }

        // 若多行对白中存在未覆盖的行（例如跨分镜黑线将气泡切开），补充逐行局部安全检测以保护分镜线
        if (lineBoxes.size >= 2 && lineBoxes.any { lineMaskOverlapRatio(erodedMask, it) < 0.35 }) {
            return tryCrossPanelFallback() ?: reject("unreliable_bubble:incomplete_line_coverage")
        }

        val okReason = when {
            hasSevereLeak && isSolid -> "ok:solid_open_or_connected"
            hasSevereLeak && isLightGradient -> "ok:light_gradient_open_or_connected"
            else -> "ok:${backgroundKind.name.lowercase()}"
        }

        return BubbleAnalysis(
            kind = backgroundKind,
            bubbleBounds = interiorMask.bounds,
            interiorMask = interiorMask,
            erodedMask = erodedMask,
            bgColor = if (isSolid && cleanCount >= 16) {
                packArgb(
                    255,
                    histogramPercentile(outerR, cleanCount, 0.50),
                    histogramPercentile(outerG, cleanCount, 0.50),
                    histogramPercentile(outerB, cleanCount, 0.50)
                )
            } else finalBgColor,
            isDarkBackground = finalIsDark,
            reason = okReason,
            validBgSampleCount = bgCount,
            dominantColorRatio = dominantColorRatio,
            bgLuminance = lumaMean.toFloat(),
            bgVariance = lumaVariance.toFloat(),
            boundaryEvidence = "$baseBoundaryEvidence,samples=$bgCount,span=$maxChannelSpan,box=[${erodedMask.bounds.left},${erodedMask.bounds.top}-${erodedMask.bounds.right},${erodedMask.bounds.bottom}]",
            cropReason = cropNotes.joinToString(";"),
            typesetLimits = typesetLimits
        )
    }

    /**
     * 跨分镜对白逐行安全检测（f88_r2 等跨分镜边线场景）：
     * 对每行独立在紧致局部 ROI 内做背景安全性与轮廓边界检测，
     * 严格排除分镜边线像素（留出 >= 2px 腐蚀安全间距），绝不擦除分镜线或将整块外接矩形盖白。
     * 若任意关键行本身背景复杂/不可靠，则返回 null，交由调用方保留原文。
     */
    private fun tryDetectCrossPanelSafeRegion(
        image: ArgbImage,
        region: TextRegion,
        lineBoxes: List<PixelBox>,
        effectiveBounds: PixelBox,
        otherRegionBoxes: List<PixelBox>
    ): BubbleAnalysis? {
        if (lineBoxes.size < 2) return null
        // 相接或重叠的 OCR 框未必跨分镜。逐行互斥再腐蚀会在两列之间切掉真实笔画。
        // 先以同一紧致 ROI 复核整组。单框检测不会递归，且仍须保留真实分隔线。
        val group = lineBoxes.reduce(PixelBox::union)
        val vertical = region.orientation == TextOrientation.VERTICAL
        val ordered = lineBoxes.sortedBy { if (vertical) it.left else it.top }
        if (ordered.zipWithNext().all { (a, b) ->
                (if (vertical) b.left - a.right else b.top - a.bottom) <= 4
            }) {
            val whole = detectSingleLineLocal(
                image, region.copy(sourceBoundsInFrame = group, sourceLineBoxesInFrame = listOf(group)),
                effectiveBounds, otherRegionBoxes
            )
            if (whole?.erodedMask != null && lineBoxes.all { line ->
                    lineMaskOverlapRatio(whole.erodedMask, line) >= 0.85 &&
                        coversSourceInk(image, line, whole) { x, y -> whole.erodedMask.isInside(x, y) }
                }) {
                return whole.copy(cropReason = "joint_line_roi;" + whole.cropReason)
            }
        }
        val subResults = ArrayList<BubbleAnalysis>(lineBoxes.size)
        for ((idx, lb) in lineBoxes.withIndex()) {
            val otherLines = lineBoxes.filterIndexed { i, _ -> i != idx }
            val subRegion = region.copy(
                sourceBoundsInFrame = lb,
                sourceLineBoxesInFrame = listOf(lb)
            )
            // 使用更紧致的局部 ROI，避免跨过分镜线吞入相邻分镜的背景纹理
            val sub = detectSingleLineLocal(image, subRegion, effectiveBounds, otherRegionBoxes + otherLines)
            if (sub == null || sub.kind == BackgroundKind.COMPLEX_OR_UNSAFE || sub.erodedMask == null ||
                sub.interiorMask == null || lineMaskOverlapRatio(sub.erodedMask, lb) < 0.35 ||
                !coversSourceInk(image, lb, sub) { x, y -> sub.erodedMask.isInside(x, y) }
            ) {
                return null
            }
            // 整组译文只能使用一种字色。明暗底色冲突时无法保证对比度。
            if (subResults.isNotEmpty() && sub.isDarkBackground != subResults.first().isDarkBackground) return null
            subResults.add(sub)
        }
        val unionBounds = subResults.mapNotNull { it.interiorMask?.bounds }.reduceOrNull(PixelBox::union) ?: return null
        val erodedUnionBounds = subResults.mapNotNull { it.erodedMask?.bounds }.reduceOrNull(PixelBox::union) ?: return null
        val mergedInterior = mergeMasksUnion(subResults.mapNotNull { it.interiorMask }, unionBounds) ?: return null
        val mergedEroded = mergeMasksUnion(subResults.mapNotNull { it.erodedMask }, erodedUnionBounds) ?: return null
        if (mergedEroded.activePixelCount() < 64) return null

        val allSolid = subResults.all { it.kind == BackgroundKind.SOLID_BUBBLE }
        val kind = if (allSolid) BackgroundKind.SOLID_BUBBLE else BackgroundKind.LIGHT_GRADIENT
        val totalSamples = subResults.sumOf { it.validBgSampleCount }
        val minDominant = subResults.minOf { it.dominantColorRatio }
        val avgLum = subResults.map { it.bgLuminance }.average().toFloat()
        val maxVar = subResults.maxOf { it.bgVariance }
        val primaryBg = subResults.first().bgColor
        return BubbleAnalysis(
            kind = kind,
            bubbleBounds = mergedInterior.bounds,
            interiorMask = mergedInterior,
            erodedMask = mergedEroded,
            bgColor = primaryBg,
            isDarkBackground = subResults.first().isDarkBackground,
            reason = if (allSolid) "ok:cross_panel_solid_safe" else "ok:cross_panel_gradient_safe",
            validBgSampleCount = totalSamples,
            dominantColorRatio = minDominant,
            bgLuminance = avgLum,
            bgVariance = maxVar,
            boundaryEvidence = "type=cross_panel_safe,lines=${subResults.size},panel_divider_preserved=true,samples=$totalSamples",
            cropReason = "cross_panel_per_line_erode",
            panels = subResults
        )
    }

    private fun detectSingleLineLocal(
        image: ArgbImage,
        singleLineRegion: TextRegion,
        effectiveBounds: PixelBox,
        otherBoxes: List<PixelBox>
    ): BubbleAnalysis? {
        val lb = singleLineRegion.sourceBoundsInFrame.intersect(effectiveBounds) ?: return null
        if (lb.width < 4 || lb.height < 4) return null
        val padX = maxOf(14, (lb.width * 0.25f).roundToInt()).coerceAtMost(40)
        val padY = maxOf(10, (lb.height * 0.35f).roundToInt()).coerceAtMost(24)
        val tightBounds = lb.expand(padX, padY).intersect(effectiveBounds) ?: return null
        return detectInBounds(image, singleLineRegion, tightBounds, otherBoxes)
    }

    private fun BooleanArray.anyInRow(row: Int, width: Int): Boolean =
        (row * width until (row + 1) * width).any { this[it] }

    // 分母来自未裁切的原图，不能用已丢掉笔画的 glyphMask 反证补丁完整。
    internal fun coversSourceInk(
        image: ArgbImage,
        line: PixelBox,
        panel: BubbleAnalysis,
        source: PixelBox? = null,
        covered: (Int, Int) -> Boolean
    ): Boolean {
        val box = line.intersect(PixelBox(0, 0, image.width, image.height)) ?: return false
        val bg = fastLuma(panel.bgColor)
        // 纯色底也检查灰字。渐变底仅用较强字芯，避免把底色本身的起伏算成笔画。
        val contrast = if (panel.kind == BackgroundKind.SOLID_BUBBLE) 36 else 64
        fun isCore(x: Int, y: Int): Boolean {
            val luma = fastLuma(image.getPixel(x, y))
            return (if (panel.isDarkBackground) luma - bg else bg - luma) >= contrast
        }
        var ink = 0
        var missed = 0
        for (y in box.top until box.bottom) for (x in box.left until box.right) {
            if (!isCore(x, y)) continue
            ink++
            if (!covered(x, y)) missed++
        }
        // 每行至少覆盖 95% 的字芯，长行也不能留下超过 24 个像素。
        fun sufficient() = missed <= minOf(MAX_MISSED_CORE_PIXELS, ink / 20)
        if (sufficient()) return true
        // 椭圆角上可能有框外画作落在 OCR 矩形内。只有连到整组框外且完全在内区外的墨迹可豁免。
        // 逐分镜没有这个豁免，防止两栏间被错误切开的笔画冒充边框。
        val interior = panel.interiorMask ?: return false
        val roi = source?.expand(4, 4)?.intersect(PixelBox(0, 0, image.width, image.height)) ?: return false
        val seen = BooleanArray(roi.width * roi.height)
        val queue = IntArray(seen.size)
        var head = 0
        var tail = 0
        fun visit(x: Int, y: Int) {
            if (x !in roi.left until roi.right || y !in roi.top until roi.bottom) return
            val i = (y - roi.top) * roi.width + x - roi.left
            if (seen[i] || interior.isInside(x, y) ||
                !isInk(fastLuma(image.getPixel(x, y)), bg, panel.isDarkBackground)) return
            seen[i] = true
            queue[tail++] = i
            if (x in box.left until box.right && y in box.top until box.bottom && isCore(x, y) && !covered(x, y)) {
                ink--
                missed--
            }
        }
        for (x in roi.left until roi.right) {
            visit(x, roi.top)
            visit(x, roi.bottom - 1)
        }
        for (y in roi.top until roi.bottom) {
            visit(roi.left, y)
            visit(roi.right - 1, y)
        }
        while (head < tail) {
            val i = queue[head++]
            val x = roi.left + i % roi.width
            val y = roi.top + i / roi.width
            for (ny in y - 1..y + 1) for (nx in x - 1..x + 1) visit(nx, ny)
        }
        return ink > 0 && sufficient()
    }

    private fun lineMaskOverlapRatio(mask: Mask2D, lineBox: PixelBox): Double {
        val clipped = lineBox.intersect(mask.bounds) ?: return 0.0
        var inside = 0
        val total = (lineBox.width * lineBox.height).coerceAtLeast(1)
        for (y in clipped.top until clipped.bottom) {
            for (x in clipped.left until clipped.right) {
                if (mask.isInside(x, y)) inside++
            }
        }
        return inside.toDouble() / total
    }

    internal fun mergeMasksUnion(masks: List<Mask2D>, bounds: PixelBox): Mask2D? {
        if (masks.isEmpty() || bounds.width <= 0 || bounds.height <= 0) return null
        val alpha = ByteArray(bounds.width * bounds.height)
        for (m in masks) {
            for (ly in 0 until m.height) {
                val gy = m.originY + ly
                if (gy !in bounds.top until bounds.bottom) continue
                val dstRow = (gy - bounds.top) * bounds.width
                val srcRow = ly * m.width
                for (lx in 0 until m.width) {
                    val gx = m.originX + lx
                    if (gx !in bounds.left until bounds.right) continue
                    val a = m.alpha[srcRow + lx].toInt() and 0xFF
                    if (a > 0) {
                        val dstIdx = dstRow + (gx - bounds.left)
                        val prev = alpha[dstIdx].toInt() and 0xFF
                        if (a > prev) alpha[dstIdx] = a.toByte()
                    }
                }
            }
        }
        return Mask2D(bounds.left, bounds.top, bounds.width, bounds.height, alpha)
    }

    private fun squaredDistanceToBox(x: Int, y: Int, box: PixelBox): Int {
        val dx = when {
            x < box.left -> box.left - x
            x >= box.right -> x - (box.right - 1)
            else -> 0
        }
        val dy = when {
            y < box.top -> box.top - y
            y >= box.bottom -> y - (box.bottom - 1)
            else -> 0
        }
        return dx * dx + dy * dy
    }

    private fun unsafe(
        bgColor: Int = 0xFFFFFFFF.toInt(),
        isDark: Boolean = false,
        reason: String,
        finalBgColor: Int = bgColor,
        validBgSampleCount: Int = 0,
        dominantColorRatio: Float = 0f,
        bgLuminance: Float = 0f,
        bgVariance: Float = 0f,
        boundaryEvidence: String = "",
        cropReason: String = ""
    ): BubbleAnalysis = BubbleAnalysis(
        kind = BackgroundKind.COMPLEX_OR_UNSAFE,
        bubbleBounds = null,
        interiorMask = null,
        erodedMask = null,
        bgColor = finalBgColor,
        isDarkBackground = isDark,
        reason = reason,
        validBgSampleCount = validBgSampleCount,
        dominantColorRatio = dominantColorRatio,
        bgLuminance = bgLuminance,
        bgVariance = bgVariance,
        boundaryEvidence = boundaryEvidence,
        cropReason = cropReason
    )

    private data class ComponentStats(
        val id: Int,
        val area: Int,
        val inSourceCount: Int,
        val borderPixels: Int,
        val touchedSidesMask: Int
    )

    private class FarInk {
        private var pixels = 0
        private var holes = 0
        private var textured = 0

        fun add(holeInk: Boolean, texturedInk: Boolean) {
            pixels++
            if (holeInk) holes++
            if (texturedInk) textured++
        }

        // 少量渐变边缘或抗锯齿不能触发裁剪。连通墨迹至少覆盖该侧远端的 8%。
        fun isSignificant(minInk: Int): Boolean = holes >= minInk ||
            (textured >= MIN_INK_PIXELS && textured >= pixels * 0.08 && holes + textured >= minInk)
    }

    private data class SeedEstimate(
        val bgColor: Int,
        val totalSampleCount: Int,
        val lowGradRatio: Double
    )

    private fun estimateSeedBackground(
        roiPixels: IntArray,
        roiW: Int,
        roiH: Int,
        roi: PixelBox,
        sourceBox: PixelBox,
        foreground: BooleanArray?,
        excludeInner: PixelBox? = null
    ): SeedEstimate? {
        val pad = if (excludeInner == null) 2 else 10
        val sampleBox = sourceBox.expand(pad, pad).intersect(roi) ?: sourceBox
        fun inRing(x: Int, y: Int) = foreground?.get(y * roiW + x) != true &&
            (excludeInner == null || roi.left + x !in excludeInner.left until excludeInner.right ||
                roi.top + y !in excludeInner.top until excludeInner.bottom)
        val sx0 = sampleBox.left - roi.left
        val sy0 = sampleBox.top - roi.top
        val sx1 = sampleBox.right - roi.left
        val sy1 = sampleBox.bottom - roi.top

        val sampleW = sx1 - sx0
        val sampleH = sy1 - sy0
        val totalPixels = sampleW * sampleH
        if (totalPixels <= 0) return null

        val step = if (totalPixels > 6400) sqrt(totalPixels / 4000.0).toInt().coerceAtLeast(1) else 1

        val lowGradHist = IntArray(4096)
        val allHist = IntArray(4096)
        var sampledCount = 0
        var lowGradCount = 0

        var ly = sy0
        while (ly < sy1) {
            val row = ly * roiW
            var lx = sx0
            while (lx < sx1) {
                if (!inRing(lx, ly)) {
                    lx += step
                    continue
                }
                val idx = row + lx
                val c = roiPixels[idx]
                val bin = colorBin16(c)
                allHist[bin]++
                sampledCount++
                if (maxNeighborDiff4(roiPixels, roiW, roiH, lx, ly) <= 18) {
                    lowGradHist[bin]++
                    lowGradCount++
                }
                lx += step
            }
            ly += step
        }

        if (sampledCount == 0) return null
        if (excludeInner == null && lowGradCount.toDouble() / sampledCount < 0.12) {
            val ring = estimateSeedBackground(roiPixels, roiW, roiH, roi, sourceBox, foreground, sampleBox)
            if (ring != null && ring.lowGradRatio >= 0.12) return ring
        }
        val useLowGrad = lowGradCount >= maxOf(8, sampledCount / 15)
        val hist = if (useLowGrad) lowGradHist else allHist

        // 在 3x3x3 邻域上聚合寻找主色模式，避免箱边界分裂
        var bestBin = -1
        var bestSum = -1
        for (br in 0 until 16) {
            for (bg in 0 until 16) {
                for (bb in 0 until 16) {
                    val centerBin = (br shl 8) or (bg shl 4) or bb
                    if (hist[centerBin] == 0) continue
                    var sum = 0
                    for (dr in -1..1) {
                        val nr = br + dr
                        if (nr !in 0 until 16) continue
                        for (dg in -1..1) {
                            val ng = bg + dg
                            if (ng !in 0 until 16) continue
                            for (db in -1..1) {
                                val nb = bb + db
                                if (nb !in 0 until 16) continue
                                sum += hist[(nr shl 8) or (ng shl 4) or nb]
                            }
                        }
                    }
                    if (sum > bestSum) {
                        bestSum = sum
                        bestBin = centerBin
                    }
                }
            }
        }
        if (bestBin < 0 || bestSum <= 0) return null

        val modeR = ((bestBin ushr 8) and 0xF) * 16 + 8
        val modeG = ((bestBin ushr 4) and 0xF) * 16 + 8
        val modeB = (bestBin and 0xF) * 16 + 8
        val modeColor = packArgb(255, modeR, modeG, modeB)

        // 对主簇像素做非极值中位数估计
        val rHist = IntArray(256)
        val gHist = IntArray(256)
        val bHist = IntArray(256)
        var clusterCount = 0

        ly = sy0
        while (ly < sy1) {
            val row = ly * roiW
            var lx = sx0
            while (lx < sx1) {
                val c = roiPixels[row + lx]
                val okGrad = !useLowGrad || maxNeighborDiff4(roiPixels, roiW, roiH, lx, ly) <= 18
                if (okGrad && inRing(lx, ly) && maxChannelDiff(c, modeColor) <= 26) {
                    rHist[argbRed(c)]++
                    gHist[argbGreen(c)]++
                    bHist[argbBlue(c)]++
                    clusterCount++
                }
                lx += step
            }
            ly += step
        }

        val bgColor = if (clusterCount > 0) {
            packArgb(
                255,
                histogramPercentile(rHist, clusterCount, 0.50),
                histogramPercentile(gHist, clusterCount, 0.50),
                histogramPercentile(bHist, clusterCount, 0.50)
            )
        } else {
            modeColor
        }

        return SeedEstimate(
            bgColor = bgColor,
            totalSampleCount = sampledCount,
            lowGradRatio = lowGradCount.toDouble() / sampledCount
        )
    }

    private fun collectCoreSeedIndices(
        roiPixels: IntArray,
        roiW: Int,
        roiH: Int,
        roi: PixelBox,
        sourceBox: PixelBox,
        lineBoxes: List<PixelBox>,
        seedColor: Int,
        foreground: BooleanArray?
    ): IntArray {
        val result = ArrayList<Int>(64)
        val added = HashSet<Int>()

        fun addFromEllipse(box: PixelBox, rxScale: Double, ryScale: Double, maxDiff: Int, maxL1: Int, maxGrad: Int) {
            val x0 = box.left - roi.left
            val y0 = box.top - roi.top
            val x1 = box.right - roi.left
            val y1 = box.bottom - roi.top
            val cx = (x0 + x1 - 1) / 2.0
            val cy = (y0 + y1 - 1) / 2.0
            val rx = maxOf(1.0, (x1 - x0) * rxScale)
            val ry = maxOf(1.0, (y1 - y0) * ryScale)
            val step = maxOf(1, minOf(x1 - x0, y1 - y0) / 14)

            var ly = y0
            while (ly < y1) {
                val dy = (ly - cy) / ry
                val dy2 = dy * dy
                if (dy2 <= 1.0) {
                    val row = ly * roiW
                    var lx = x0
                    while (lx < x1) {
                        val dx = (lx - cx) / rx
                        if (dx * dx + dy2 <= 1.0) {
                            val idx = row + lx
                            val c = roiPixels[idx]
                            if (foreground?.get(idx) != true && maxChannelDiff(c, seedColor) <= maxDiff &&
                                rgbL1(c, seedColor) <= maxL1 &&
                                (maxGrad < 0 || maxNeighborDiff4(roiPixels, roiW, roiH, lx, ly) <= maxGrad) &&
                                added.add(idx)
                            ) {
                                result.add(idx)
                            }
                        }
                        lx += step
                    }
                }
                ly += step
            }
        }

        // 优先从内接椭圆与各文本行内部采集低梯度种子，避免外框矩形四角漏入气泡外
        addFromEllipse(sourceBox, 0.42, 0.42, maxDiff = 22, maxL1 = 48, maxGrad = 20)
        for (lb in lineBoxes) {
            addFromEllipse(lb, 0.44, 0.44, maxDiff = 22, maxL1 = 48, maxGrad = 20)
        }
        if (result.isEmpty()) {
            // 退化兜底：放宽梯度与内接范围
            addFromEllipse(sourceBox, 0.48, 0.48, maxDiff = 30, maxL1 = 68, maxGrad = -1)
        }
        if (result.isEmpty()) {
            val x0 = sourceBox.left - roi.left
            val y0 = sourceBox.top - roi.top
            val x1 = sourceBox.right - roi.left
            val y1 = sourceBox.bottom - roi.top
            for (ly in y0 until y1) {
                val row = ly * roiW
                for (lx in x0 until x1) {
                    val idx = row + lx
                    val c = roiPixels[idx]
                    if (foreground?.get(idx) != true && maxChannelDiff(c, seedColor) <= 34 &&
                        rgbL1(c, seedColor) <= 80 && added.add(idx)
                    ) {
                        result.add(idx)
                    }
                }
            }
        }
        return result.toIntArray()
    }

    private fun canStepContourAware(
        currColor: Int,
        nextColor: Int,
        seedColor: Int,
        currChroma: Int,
        nextChroma: Int,
        seedChroma: Int
    ): Boolean {
        if (isColoredContourBarrier(currColor, nextColor, currChroma, nextChroma, seedChroma)) {
            return false
        }
        val stepMax = maxChannelDiff(currColor, nextColor)
        val stepDistSq = rgbDistSq(currColor, nextColor)
        // 平滑渐变通道：单步变化很小时允许在较宽全局色域内连续漫水，停在彩色或深色轮廓线处
        if (stepMax <= SMOOTH_STEP_MAX_CHANNEL_TOL && stepDistSq <= SMOOTH_STEP_RGB_DIST_SQ) {
            return maxChannelDiff(seedColor, nextColor) <= GLOBAL_SMOOTH_MAX_CHANNEL_TOL &&
                rgbL1(seedColor, nextColor) <= GLOBAL_SMOOTH_RGB_L1_TOL
        }
        return stepMax <= STEP_MAX_CHANNEL_TOL &&
            rgbL1(currColor, nextColor) <= STEP_RGB_L1_TOL &&
            maxChannelDiff(seedColor, nextColor) <= GLOBAL_MAX_CHANNEL_TOL &&
            rgbL1(seedColor, nextColor) <= GLOBAL_RGB_L1_TOL
    }

    private fun isColoredContourBarrier(
        currColor: Int,
        nextColor: Int,
        currChroma: Int,
        nextChroma: Int,
        seedChroma: Int
    ): Boolean {
        val stepMax = maxChannelDiff(currColor, nextColor)
        if (stepMax < 10) return false
        val stepDistSq = rgbDistSq(currColor, nextColor)
        if (stepMax >= 18 && stepDistSq >= CONTOUR_EDGE_RGB_DIST_SQ) return true
        if (abs(nextChroma - currChroma) >= CONTOUR_CHROMA_JUMP && stepMax >= 10) return true
        if (nextChroma - seedChroma >= CONTOUR_SEED_CHROMA_DELTA && stepMax >= 12) return true
        return false
    }

    private data class RoiCleanStats(val cleanRatio: Double, val edgeDensity: Double)

    private fun measureRoiOutsideTextCleanliness(
        roiPixels: IntArray,
        roiW: Int,
        roiH: Int,
        textZone: BooleanArray,
        bgColor: Int
    ): RoiCleanStats {
        var total = 0
        var clean = 0
        var edges = 0
        for (ly in 0 until roiH) {
            val row = ly * roiW
            for (lx in 0 until roiW) {
                val idx = row + lx
                if (textZone[idx]) continue
                total++
                val c = roiPixels[idx]
                if (maxChannelDiff(c, bgColor) <= 14) {
                    clean++
                }
                if (maxNeighborDiff4(roiPixels, roiW, roiH, lx, ly) >= 24) {
                    edges++
                }
            }
        }
        if (total == 0) return RoiCleanStats(cleanRatio = 1.0, edgeDensity = 0.0)
        return RoiCleanStats(
            cleanRatio = clean.toDouble() / total,
            edgeDensity = edges.toDouble() / total
        )
    }

    private fun erodeDisk(mask: BooleanArray, w: Int, h: Int, radius: Int): BooleanArray {
        val out = BooleanArray(w * h)
        val r2 = radius * radius
        val offsetsX = ArrayList<Int>()
        val offsetsY = ArrayList<Int>()
        for (dy in -radius..radius) {
            for (dx in -radius..radius) {
                if (dx * dx + dy * dy <= r2) {
                    offsetsX.add(dx)
                    offsetsY.add(dy)
                }
            }
        }
        val dxArr = offsetsX.toIntArray()
        val dyArr = offsetsY.toIntArray()
        val kCount = dxArr.size

        for (ly in radius until h - radius) {
            val row = ly * w
            for (lx in radius until w - radius) {
                if (!mask[row + lx]) continue
                var allInside = true
                for (k in 0 until kCount) {
                    val nx = lx + dxArr[k]
                    val ny = ly + dyArr[k]
                    if (!mask[ny * w + nx]) {
                        allInside = false
                        break
                    }
                }
                if (allInside) {
                    out[row + lx] = true
                }
            }
        }
        return out
    }

    private fun keepComponentsOverlapping(
        mask: BooleanArray,
        w: Int,
        h: Int,
        srcLeft: Int,
        srcTop: Int,
        srcRight: Int,
        srcBottom: Int
    ): BooleanArray {
        val size = w * h
        val visited = BooleanArray(size)
        val kept = BooleanArray(size)
        val queue = IntArray(size)

        for (ly in srcTop.coerceIn(0, h) until srcBottom.coerceIn(0, h)) {
            val row = ly * w
            for (lx in srcLeft.coerceIn(0, w) until srcRight.coerceIn(0, w)) {
                val start = row + lx
                if (!mask[start] || visited[start]) continue
                var head = 0
                var tail = 0
                visited[start] = true
                kept[start] = true
                queue[tail++] = start
                while (head < tail) {
                    val idx = queue[head++]
                    val cx = idx % w
                    val cy = idx / w
                    if (cx > 0) {
                        val n = idx - 1
                        if (mask[n] && !visited[n]) {
                            visited[n] = true
                            kept[n] = true
                            queue[tail++] = n
                        }
                    }
                    if (cx + 1 < w) {
                        val n = idx + 1
                        if (mask[n] && !visited[n]) {
                            visited[n] = true
                            kept[n] = true
                            queue[tail++] = n
                        }
                    }
                    if (cy > 0) {
                        val n = idx - w
                        if (mask[n] && !visited[n]) {
                            visited[n] = true
                            kept[n] = true
                            queue[tail++] = n
                        }
                    }
                    if (cy + 1 < h) {
                        val n = idx + w
                        if (mask[n] && !visited[n]) {
                            visited[n] = true
                            kept[n] = true
                            queue[tail++] = n
                        }
                    }
                }
            }
        }
        return kept
    }

    private fun toTightMask(mask: BooleanArray, w: Int, h: Int, originX: Int, originY: Int): Mask2D? {
        var minX = w
        var minY = h
        var maxX = -1
        var maxY = -1
        for (ly in 0 until h) {
            val row = ly * w
            for (lx in 0 until w) {
                if (mask[row + lx]) {
                    if (lx < minX) minX = lx
                    if (lx > maxX) maxX = lx
                    if (ly < minY) minY = ly
                    if (ly > maxY) maxY = ly
                }
            }
        }
        if (maxX < minX || maxY < minY) return null
        val tw = maxX - minX + 1
        val th = maxY - minY + 1
        val alpha = ByteArray(tw * th)
        for (y in 0 until th) {
            val srcRow = (minY + y) * w + minX
            val dstRow = y * tw
            for (x in 0 until tw) {
                if (mask[srcRow + x]) {
                    alpha[dstRow + x] = 0xFF.toByte()
                }
            }
        }
        return Mask2D(originX + minX, originY + minY, tw, th, alpha)
    }

    private fun colorBin16(argb: Int): Int =
        ((argbRed(argb) ushr 4) shl 8) or ((argbGreen(argb) ushr 4) shl 4) or (argbBlue(argb) ushr 4)

    private fun maxNeighborDiff4(pixels: IntArray, w: Int, h: Int, x: Int, y: Int): Int {
        val c = pixels[y * w + x]
        var diff = 0
        if (x > 0) diff = maxOf(diff, maxChannelDiff(c, pixels[y * w + x - 1]))
        if (x + 1 < w) diff = maxOf(diff, maxChannelDiff(c, pixels[y * w + x + 1]))
        if (y > 0) diff = maxOf(diff, maxChannelDiff(c, pixels[(y - 1) * w + x]))
        if (y + 1 < h) diff = maxOf(diff, maxChannelDiff(c, pixels[(y + 1) * w + x]))
        return diff
    }
}

internal fun argbAlpha(argb: Int): Int = (argb ushr 24) and 0xFF
internal fun argbRed(argb: Int): Int = (argb ushr 16) and 0xFF
internal fun argbGreen(argb: Int): Int = (argb ushr 8) and 0xFF
internal fun argbBlue(argb: Int): Int = argb and 0xFF

internal fun packArgb(a: Int, r: Int, g: Int, b: Int): Int =
    ((a and 0xFF) shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

internal fun fastLuma(argb: Int): Int {
    val r = argbRed(argb)
    val g = argbGreen(argb)
    val b = argbBlue(argb)
    return (77 * r + 150 * g + 29 * b) ushr 8
}

internal fun maxChannelDiff(c1: Int, c2: Int): Int = maxOf(
    abs(argbRed(c1) - argbRed(c2)),
    abs(argbGreen(c1) - argbGreen(c2)),
    abs(argbBlue(c1) - argbBlue(c2))
)

internal fun rgbL1(c1: Int, c2: Int): Int =
    abs(argbRed(c1) - argbRed(c2)) +
        abs(argbGreen(c1) - argbGreen(c2)) +
        abs(argbBlue(c1) - argbBlue(c2))

internal fun rgbDistSq(c1: Int, c2: Int): Int {
    val dr = argbRed(c1) - argbRed(c2)
    val dg = argbGreen(c1) - argbGreen(c2)
    val db = argbBlue(c1) - argbBlue(c2)
    return dr * dr + dg * dg + db * db
}

internal fun rgbChroma(argb: Int): Int {
    val r = argbRed(argb)
    val g = argbGreen(argb)
    val b = argbBlue(argb)
    return maxOf(r, g, b) - minOf(r, g, b)
}

internal fun relativeLuminance(r: Int, g: Int, b: Int): Double {
    fun linear(channel: Int): Double {
        val s = channel / 255.0
        return if (s <= 0.04045) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
    }
    return 0.2126 * linear(r) + 0.7152 * linear(g) + 0.0722 * linear(b)
}

internal fun histogramPercentile(hist: IntArray, total: Int, p: Double): Int {
    if (total <= 0) return 0
    val target = (total * p).toInt().coerceIn(0, total - 1)
    var acc = 0
    for (v in 0 until 256) {
        acc += hist[v]
        if (acc > target) return v
    }
    return 255
}
