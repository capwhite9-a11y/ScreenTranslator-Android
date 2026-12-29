package com.screentrans.app.inpaint

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.BackgroundKind
import com.screentrans.app.model.Mask2D
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.TextRegion
import com.screentrans.app.ocr.TextOrientation
import kotlin.math.roundToInt

/**
 * 精细字形遮罩提取器：
 * 1. 仅在 `sourceLineBoxesInFrame` 适度外扩且严格与 `erodedMask` 求交的局部 ROI 内工作；
 * 2. 自动适应深字浅底 / 浅字深底及轻渐变底色，用滞后双阈值分离字形主体与抗锯齿边缘；
 * 3. 仅保留落在或连通于行框附近的字形像素，按估算字高动态膨胀 1~3px 并严格与 `erodedMask` 求交，
 *    确保绝不越出气泡内部、绝不碰伤气泡黑框；
 * 4. 内核 alpha = 255，外缘 1px 柔和抗锯齿（180），输出紧致 [Mask2D]（零多余透明空边）。
 */
object GlyphMaskExtractor {
    private const val CORE_ALPHA = 255
    private const val FEATHER_ALPHA = 180

    fun extract(
        image: ArgbImage,
        region: TextRegion,
        bubble: BubbleAnalysis
    ): Mask2D? {
        val erodedMask = bubble.erodedMask ?: return null
        if (bubble.kind == BackgroundKind.COMPLEX_OR_UNSAFE) return null

        val imageBounds = PixelBox(0, 0, image.width, image.height)
        val safeMaskBounds = erodedMask.bounds.intersect(imageBounds) ?: return null
        val rawLineBoxes = region.sourceLineBoxesInFrame
            .mapNotNull { it.intersect(imageBounds) }
            .ifEmpty { listOfNotNull(region.sourceBoundsInFrame.intersect(imageBounds)) }
        if (rawLineBoxes.isEmpty()) return null

        val estimatedGlyphSize = estimateGlyphSize(rawLineBoxes, region.orientation)
        val linePad = (estimatedGlyphSize * 0.18f).roundToInt().coerceIn(3, 10)
        val expandedLines = rawLineBoxes.mapNotNull { it.expand(linePad, linePad).intersect(safeMaskBounds) }
        if (expandedLines.isEmpty()) return null

        var roi = expandedLines.first()
        for (i in 1 until expandedLines.size) {
            roi = roi.union(expandedLines[i])
        }
        roi = roi.intersect(safeMaskBounds) ?: return null
        if (roi.isEmpty) return null

        val roiW = roi.width
        val roiH = roi.height
        val roiSize = roiW * roiH

        // 标记每个 ROI 像素是否位于 erodedMask、严格行框(微扩 2px)或外扩行框内
        val insideEroded = BooleanArray(roiSize)
        val insideTightLine = BooleanArray(roiSize)
        val insideExpandedLine = BooleanArray(roiSize)

        for (ly in 0 until roiH) {
            val gy = roi.top + ly
            val row = ly * roiW
            for (lx in 0 until roiW) {
                if (erodedMask.isInside(roi.left + lx, gy)) {
                    insideEroded[row + lx] = true
                }
            }
        }
        for (lb in rawLineBoxes) {
            val tight = lb.expand(2, 2).intersect(roi) ?: continue
            for (gy in tight.top until tight.bottom) {
                val row = (gy - roi.top) * roiW
                for (gx in tight.left until tight.right) {
                    val idx = row + (gx - roi.left)
                    if (insideEroded[idx]) insideTightLine[idx] = true
                }
            }
        }
        for (el in expandedLines) {
            val clipped = el.intersect(roi) ?: continue
            for (gy in clipped.top until clipped.bottom) {
                val row = (gy - roi.top) * roiW
                for (gx in clipped.left until clipped.right) {
                    val idx = row + (gx - roi.left)
                    if (insideEroded[idx]) insideExpandedLine[idx] = true
                }
            }
        }

        // 从 erodedMask 内、行框外（或行框边界）估计干净背景色
        val cleanBgColor = estimateCleanBackground(image, erodedMask, safeMaskBounds, rawLineBoxes, roi, bubble.bgColor)
        val localBgPerPixel = if (bubble.kind == BackgroundKind.LIGHT_GRADIENT) {
            buildGradientLocalBackground(image, erodedMask, safeMaskBounds, rawLineBoxes, roi, cleanBgColor)
        } else {
            null
        }

        // 第一遍：统计行框内显著墨迹像素对比度（避免细笔画占比 < 4% 时被 96 分位淹没），计算自适应阈值
        val inkContrastHist = IntArray(256)
        var inkCandidateCount = 0
        val pixelContrast = IntArray(roiSize)
        val pixelColorDiff = IntArray(roiSize)

        for (ly in 0 until roiH) {
            val gy = roi.top + ly
            val imgRow = gy * image.width + roi.left
            val row = ly * roiW
            for (lx in 0 until roiW) {
                val idx = row + lx
                if (!insideExpandedLine[idx]) continue
                val c = image.pixels[imgRow + lx]
                val bg = localBgPerPixel?.get(idx) ?: cleanBgColor
                val luma = fastLuma(c)
                val bgLuma = fastLuma(bg)
                val directionalDiff = if (bubble.isDarkBackground) {
                    (luma - bgLuma).coerceAtLeast(0)
                } else {
                    (bgLuma - luma).coerceAtLeast(0)
                }
                val colorDiff = maxChannelDiff(c, bg)
                val score = maxOf(directionalDiff, (colorDiff * 0.85f).roundToInt()).coerceIn(0, 255)
                pixelContrast[idx] = score
                pixelColorDiff[idx] = colorDiff

                if (insideTightLine[idx] && (score >= 18 || colorDiff >= 20)) {
                    inkContrastHist[score]++
                    inkCandidateCount++
                }
            }
        }

        if (inkCandidateCount == 0) return null
        val inkPeak = histogramPercentile(inkContrastHist, inkCandidateCount, 0.85)
        if (inkPeak < 18) return null

        val coreLumaThresh = (inkPeak * 0.24f).coerceIn(26f, 54f).roundToInt()
        val aaLumaThresh = (inkPeak * 0.11f).coerceIn(14f, 28f).roundToInt()
        val coreColorThresh = maxOf(coreLumaThresh + 4, 32)
        val aaColorThresh = maxOf(aaLumaThresh + 2, 18)

        val coreGlyph = BooleanArray(roiSize)
        val weakGlyph = BooleanArray(roiSize)
        for (idx in 0 until roiSize) {
            if (!insideExpandedLine[idx]) continue
            val sc = pixelContrast[idx]
            val cd = pixelColorDiff[idx]
            if (sc >= coreLumaThresh || cd >= coreColorThresh) {
                coreGlyph[idx] = true
                weakGlyph[idx] = true
            } else if (sc >= aaLumaThresh || cd >= aaColorThresh) {
                weakGlyph[idx] = true
            }
        }

        // 第二遍：滞后连通滤波，仅保留落在/连通于行框附近的字形像素及其抗锯齿边缘
        val keptGlyph = BooleanArray(roiSize)
        val queue = IntArray(roiSize)
        var head = 0
        var tail = 0
        for (idx in 0 until roiSize) {
            if (coreGlyph[idx] && insideTightLine[idx]) {
                keptGlyph[idx] = true
                queue[tail++] = idx
            }
        }
        if (tail == 0) {
            // 极淡文字兜底：从行框内 weakGlyph 种子启动
            for (idx in 0 until roiSize) {
                if (weakGlyph[idx] && insideTightLine[idx]) {
                    keptGlyph[idx] = true
                    queue[tail++] = idx
                }
            }
        }
        if (tail == 0) return null

        while (head < tail) {
            val idx = queue[head++]
            val lx = idx % roiW
            val ly = idx / roiW
            for (dy in -1..1) {
                val ny = ly + dy
                if (ny !in 0 until roiH) continue
                val nRow = ny * roiW
                for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val nx = lx + dx
                    if (nx !in 0 until roiW) continue
                    val nIdx = nRow + nx
                    if (!keptGlyph[nIdx] && weakGlyph[nIdx] && insideExpandedLine[nIdx]) {
                        keptGlyph[nIdx] = true
                        queue[tail++] = nIdx
                    }
                }
            }
        }

        // 第三遍：按估算字高动态计算膨胀半径（1~3px）并严格与 erodedMask 求交
        val dilateRadius = when {
            estimatedGlyphSize >= 34 -> 3
            estimatedGlyphSize >= 18 -> 2
            else -> 1
        }

        // 膨胀可能稍微超出原始 expandedLines，但在 safeMaskBounds 之内工作以确保边缘不截断
        val workBox = roi.expand(dilateRadius + 1, dilateRadius + 1).intersect(safeMaskBounds) ?: roi
        val workW = workBox.width
        val workH = workBox.height
        val offX = roi.left - workBox.left
        val offY = roi.top - workBox.top

        val workEroded = BooleanArray(workW * workH)
        for (wy in 0 until workH) {
            val gy = workBox.top + wy
            val row = wy * workW
            for (wx in 0 until workW) {
                if (erodedMask.isInside(workBox.left + wx, gy)) {
                    workEroded[row + wx] = true
                }
            }
        }

        val dilatedCore = BooleanArray(workW * workH)
        val r2 = dilateRadius * dilateRadius
        val offsetsX = ArrayList<Int>()
        val offsetsY = ArrayList<Int>()
        for (dy in -dilateRadius..dilateRadius) {
            for (dx in -dilateRadius..dilateRadius) {
                if (dx * dx + dy * dy <= r2) {
                    offsetsX.add(dx)
                    offsetsY.add(dy)
                }
            }
        }
        val dxArr = offsetsX.toIntArray()
        val dyArr = offsetsY.toIntArray()
        val kCount = dxArr.size

        for (ly in 0 until roiH) {
            val row = ly * roiW
            for (lx in 0 until roiW) {
                if (!keptGlyph[row + lx]) continue
                val cx = lx + offX
                val cy = ly + offY
                for (k in 0 until kCount) {
                    val nx = cx + dxArr[k]
                    val ny = cy + dyArr[k]
                    if (nx in 0 until workW && ny in 0 until workH) {
                        val wIdx = ny * workW + nx
                        if (workEroded[wIdx]) {
                            dilatedCore[wIdx] = true
                        }
                    }
                }
            }
        }

        // 内核 alpha = 255，外缘 1px 柔和抗锯齿（180），同样严格位于 erodedMask 内
        val workAlpha = ByteArray(workW * workH)
        var minX = workW
        var minY = workH
        var maxX = -1
        var maxY = -1

        for (wy in 0 until workH) {
            val row = wy * workW
            for (wx in 0 until workW) {
                val idx = row + wx
                if (!workEroded[idx]) continue
                val a = if (dilatedCore[idx]) {
                    CORE_ALPHA
                } else {
                    val hasCoreNeighbor =
                        (wx > 0 && dilatedCore[idx - 1]) ||
                            (wx + 1 < workW && dilatedCore[idx + 1]) ||
                            (wy > 0 && dilatedCore[idx - workW]) ||
                            (wy + 1 < workH && dilatedCore[idx + workW])
                    if (hasCoreNeighbor) FEATHER_ALPHA else 0
                }
                if (a > 0) {
                    workAlpha[idx] = a.toByte()
                    if (wx < minX) minX = wx
                    if (wx > maxX) maxX = wx
                    if (wy < minY) minY = wy
                    if (wy > maxY) maxY = wy
                }
            }
        }

        if (maxX < minX || maxY < minY) return null

        // 裁剪到紧致包围盒（零多余透明空边）
        val tightW = maxX - minX + 1
        val tightH = maxY - minY + 1
        val tightAlpha = ByteArray(tightW * tightH)
        for (y in 0 until tightH) {
            System.arraycopy(workAlpha, (minY + y) * workW + minX, tightAlpha, y * tightW, tightW)
        }
        return Mask2D(
            originX = workBox.left + minX,
            originY = workBox.top + minY,
            width = tightW,
            height = tightH,
            alpha = tightAlpha
        )
    }

    private fun estimateGlyphSize(lineBoxes: List<PixelBox>, orientation: TextOrientation): Int {
        val sizes = lineBoxes.map { box ->
            if (orientation == TextOrientation.VERTICAL) box.width else box.height
        }.filter { it > 0 }
        if (sizes.isEmpty()) return 24
        val sorted = sizes.sorted()
        return sorted[sorted.size / 2].coerceIn(10, 64)
    }

    private fun estimateCleanBackground(
        image: ArgbImage,
        erodedMask: Mask2D,
        safeBounds: PixelBox,
        lineBoxes: List<PixelBox>,
        roi: PixelBox,
        fallbackBgColor: Int
    ): Int {
        val sampleBounds = roi.expand(12, 12).intersect(safeBounds) ?: safeBounds
        val histR = IntArray(256)
        val histG = IntArray(256)
        val histB = IntArray(256)
        var count = 0

        for (gy in sampleBounds.top until sampleBounds.bottom) {
            val imgRow = gy * image.width
            for (gx in sampleBounds.left until sampleBounds.right) {
                if (!erodedMask.isInside(gx, gy)) continue
                if (isInsideAnyBox(gx, gy, lineBoxes)) continue
                val c = image.pixels[imgRow + gx]
                histR[argbRed(c)]++
                histG[argbGreen(c)]++
                histB[argbBlue(c)]++
                count++
            }
        }

        // 若行框几乎填满 erodedMask，退化到行框边缘采样
        if (count < 12) {
            for (lb in lineBoxes) {
                val clipped = lb.intersect(safeBounds) ?: continue
                for (gx in clipped.left until clipped.right) {
                    val topY = clipped.top
                    val botY = clipped.bottom - 1
                    if (erodedMask.isInside(gx, topY)) {
                        val c = image.getPixel(gx, topY)
                        histR[argbRed(c)]++
                        histG[argbGreen(c)]++
                        histB[argbBlue(c)]++
                        count++
                    }
                    if (botY != topY && erodedMask.isInside(gx, botY)) {
                        val c = image.getPixel(gx, botY)
                        histR[argbRed(c)]++
                        histG[argbGreen(c)]++
                        histB[argbBlue(c)]++
                        count++
                    }
                }
                for (gy in clipped.top until clipped.bottom) {
                    val leftX = clipped.left
                    val rightX = clipped.right - 1
                    if (erodedMask.isInside(leftX, gy)) {
                        val c = image.getPixel(leftX, gy)
                        histR[argbRed(c)]++
                        histG[argbGreen(c)]++
                        histB[argbBlue(c)]++
                        count++
                    }
                    if (rightX != leftX && erodedMask.isInside(rightX, gy)) {
                        val c = image.getPixel(rightX, gy)
                        histR[argbRed(c)]++
                        histG[argbGreen(c)]++
                        histB[argbBlue(c)]++
                        count++
                    }
                }
            }
        }

        if (count < 6) return fallbackBgColor
        return packArgb(
            255,
            histogramPercentile(histR, count, 0.50),
            histogramPercentile(histG, count, 0.50),
            histogramPercentile(histB, count, 0.50)
        )
    }

    /**
     * 对轻渐变气泡，按每个 ROI 像素四方向最近的干净未遮罩背景像素做距离反比插值，
     * 避免渐变两端亮度漂移被误判为字形像素。
     */
    private fun buildGradientLocalBackground(
        image: ArgbImage,
        erodedMask: Mask2D,
        safeBounds: PixelBox,
        lineBoxes: List<PixelBox>,
        roi: PixelBox,
        fallbackBgColor: Int
    ): IntArray {
        val roiW = roi.width
        val roiH = roi.height
        val size = roiW * roiH

        val leftColor = IntArray(size)
        val leftDist = IntArray(size)
        val rightColor = IntArray(size)
        val rightDist = IntArray(size)
        val upColor = IntArray(size)
        val upDist = IntArray(size)
        val downColor = IntArray(size)
        val downDist = IntArray(size)

        // 水平扫描（左右）
        for (ly in 0 until roiH) {
            val gy = roi.top + ly
            val row = ly * roiW
            val imgRow = gy * image.width

            var lastX = -1
            var lastC = 0
            for (gx in safeBounds.left until safeBounds.right) {
                val inside = erodedMask.isInside(gx, gy)
                if (!inside) {
                    lastX = -1
                    continue
                }
                val clean = !isInsideAnyBox(gx, gy, lineBoxes)
                if (clean) {
                    lastX = gx
                    lastC = image.pixels[imgRow + gx]
                }
                val lx = gx - roi.left
                if (lx in 0 until roiW && lastX >= 0) {
                    leftColor[row + lx] = lastC
                    leftDist[row + lx] = (gx - lastX).coerceAtLeast(1)
                }
            }

            lastX = -1
            for (gx in safeBounds.right - 1 downTo safeBounds.left) {
                val inside = erodedMask.isInside(gx, gy)
                if (!inside) {
                    lastX = -1
                    continue
                }
                val clean = !isInsideAnyBox(gx, gy, lineBoxes)
                if (clean) {
                    lastX = gx
                    lastC = image.pixels[imgRow + gx]
                }
                val lx = gx - roi.left
                if (lx in 0 until roiW && lastX >= 0) {
                    rightColor[row + lx] = lastC
                    rightDist[row + lx] = (lastX - gx).coerceAtLeast(1)
                }
            }
        }

        // 垂直扫描（上下）
        for (lx in 0 until roiW) {
            val gx = roi.left + lx

            var lastY = -1
            var lastC = 0
            for (gy in safeBounds.top until safeBounds.bottom) {
                val inside = erodedMask.isInside(gx, gy)
                if (!inside) {
                    lastY = -1
                    continue
                }
                val clean = !isInsideAnyBox(gx, gy, lineBoxes)
                if (clean) {
                    lastY = gy
                    lastC = image.pixels[gy * image.width + gx]
                }
                val ly = gy - roi.top
                if (ly in 0 until roiH && lastY >= 0) {
                    upColor[ly * roiW + lx] = lastC
                    upDist[ly * roiW + lx] = (gy - lastY).coerceAtLeast(1)
                }
            }

            lastY = -1
            for (gy in safeBounds.bottom - 1 downTo safeBounds.top) {
                val inside = erodedMask.isInside(gx, gy)
                if (!inside) {
                    lastY = -1
                    continue
                }
                val clean = !isInsideAnyBox(gx, gy, lineBoxes)
                if (clean) {
                    lastY = gy
                    lastC = image.pixels[gy * image.width + gx]
                }
                val ly = gy - roi.top
                if (ly in 0 until roiH && lastY >= 0) {
                    downColor[ly * roiW + lx] = lastC
                    downDist[ly * roiW + lx] = (lastY - gy).coerceAtLeast(1)
                }
            }
        }

        val out = IntArray(size)
        for (idx in 0 until size) {
            var wSum = 0.0
            var rSum = 0.0
            var gSum = 0.0
            var bSum = 0.0
            if (leftDist[idx] > 0) {
                val w = 1.0 / leftDist[idx]
                val c = leftColor[idx]
                wSum += w; rSum += w * argbRed(c); gSum += w * argbGreen(c); bSum += w * argbBlue(c)
            }
            if (rightDist[idx] > 0) {
                val w = 1.0 / rightDist[idx]
                val c = rightColor[idx]
                wSum += w; rSum += w * argbRed(c); gSum += w * argbGreen(c); bSum += w * argbBlue(c)
            }
            if (upDist[idx] > 0) {
                val w = 1.0 / upDist[idx]
                val c = upColor[idx]
                wSum += w; rSum += w * argbRed(c); gSum += w * argbGreen(c); bSum += w * argbBlue(c)
            }
            if (downDist[idx] > 0) {
                val w = 1.0 / downDist[idx]
                val c = downColor[idx]
                wSum += w; rSum += w * argbRed(c); gSum += w * argbGreen(c); bSum += w * argbBlue(c)
            }
            out[idx] = if (wSum > 0.0) {
                packArgb(
                    255,
                    (rSum / wSum).roundToInt().coerceIn(0, 255),
                    (gSum / wSum).roundToInt().coerceIn(0, 255),
                    (bSum / wSum).roundToInt().coerceIn(0, 255)
                )
            } else {
                fallbackBgColor
            }
        }
        return out
    }

    private fun isInsideAnyBox(gx: Int, gy: Int, boxes: List<PixelBox>): Boolean {
        for (b in boxes) {
            if (gx in b.left until b.right && gy in b.top until b.bottom) return true
        }
        return false
    }
}
