package com.screentrans.app.inpaint

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.BackgroundKind
import com.screentrans.app.model.Mask2D
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.TextRegion
import com.screentrans.app.ocr.TextOrientation
import kotlin.math.roundToInt

/** Seed inside padded OCR boxes, but check connectivity across the whole safe interior. */
object GlyphMaskExtractor {
    fun extract(
        image: ArgbImage,
        region: TextRegion,
        bubble: BubbleAnalysis,
        density: Float = 1f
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
        val envelope = rawLineBoxes.reduce { a, b -> a.union(b) }
        val avgDim = rawLineBoxes.map { minOf(it.width, it.height) }.average()
        val margin = maxOf(4, (avgDim * 0.15).roundToInt())
        val zones = rawLineBoxes.map { line ->
            val pad = maxOf(
                6,
                (minOf(line.width, line.height) * 0.28f).roundToInt(),
                (4f * density).roundToInt()
            ).coerceAtMost(24)
            line.expand(pad, pad)
        } + envelope.expand(margin, margin)
        val roi = safeMaskBounds
        val roiW = roi.width
        val roiH = roi.height
        val roiSize = roiW * roiH

        val insideEroded = BooleanArray(roiSize)
        val seedMask = BooleanArray(roiSize)
        for (ly in 0 until roiH) {
            val gy = roi.top + ly
            val row = ly * roiW
            for (lx in 0 until roiW) {
                if (erodedMask.isInside(roi.left + lx, gy)) {
                    insideEroded[row + lx] = true
                }
            }
        }
        for (zone in zones) {
            val clipped = zone.intersect(roi) ?: continue
            for (gy in clipped.top until clipped.bottom) {
                val row = (gy - roi.top) * roiW
                for (gx in clipped.left until clipped.right) {
                    val idx = row + (gx - roi.left)
                    if (insideEroded[idx]) seedMask[idx] = true
                }
            }
        }

        val cleanBgColor = estimateCleanBackground(image, erodedMask, roi, zones, bubble.bgColor)
        val gradient = bubble.kind == BackgroundKind.LIGHT_GRADIENT
        val localBgPerPixel = if (gradient) {
            buildGradientLocalBackground(image, erodedMask, roi, zones, roi, cleanBgColor)
        } else null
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
                if (!insideEroded[idx]) continue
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

                if (seedMask[idx] && (score >= 12 || colorDiff >= 14)) {
                    inkContrastHist[score]++
                    inkCandidateCount++
                }
            }
        }

        if (inkCandidateCount == 0) return null
        val solid = bubble.kind == BackgroundKind.SOLID_BUBBLE
        val inkPeak = histogramPercentile(inkContrastHist, inkCandidateCount, 0.85)
        val coreThreshold = if (solid) {
            (inkPeak * 0.10f).coerceIn(10f, 24f).roundToInt()
        } else {
            (inkPeak * 0.14f).coerceIn(14f, 30f).roundToInt()
        }
        val edgeThreshold = if (solid) {
            (inkPeak * 0.04f).coerceIn(5f, 12f).roundToInt()
        } else {
            (inkPeak * 0.06f).coerceIn(8f, 16f).roundToInt()
        }
        val weak = BooleanArray(roiSize) { i ->
            insideEroded[i] && (pixelContrast[i] >= edgeThreshold || pixelColorDiff[i] >= edgeThreshold + 2)
        }
        val visited = BooleanArray(roiSize)
        val keptGlyph = BooleanArray(roiSize)
        val queue = IntArray(roiSize)
        for (start in seedMask.indices) {
            if (!seedMask[start] || !weak[start] || visited[start]) continue
            var head = 0
            var tail = 0
            var borderContactCount = 0
            var outsideSeedCount = 0
            var hasCore = false
            visited[start] = true
            queue[tail++] = start
            while (head < tail) {
                val i = queue[head++]
                val x = i % roiW
                val y = i / roiW
                if (!seedMask[i]) outsideSeedCount++
                if (pixelContrast[i] >= coreThreshold || pixelColorDiff[i] >= coreThreshold + 2) {
                    hasCore = true
                }
                var pixelTouchesBorder = false
                for (dy in -1..1) for (dx in -1..1) {
                    val nx = x + dx
                    val ny = y + dy
                    val next = ny * roiW + nx
                    if (nx !in 0 until roiW || ny !in 0 until roiH || !insideEroded[next]) {
                        pixelTouchesBorder = true
                    } else if (weak[next] && !visited[next]) {
                        visited[next] = true
                        queue[tail++] = next
                    }
                }
                if (pixelTouchesBorder) borderContactCount++
            }
            // 仅排除真正属于外部气泡边框/长线稿的连通域（大量像素位于 seedMask 外且紧贴边界）；
            // 绝不因为字形边缘的抗锯齿灰边擦到 erodedMask 内沿就把整个日文字丢弃导致残影！
            val isExternalBorderLine = borderContactCount > 0 &&
                outsideSeedCount * 100 >= tail * 45 &&
                borderContactCount * 100 >= tail * 35
            if (!isExternalBorderLine && (hasCore || tail > 1)) {
                for (j in 0 until tail) {
                    val px = queue[j]
                    if (insideEroded[px]) keptGlyph[px] = true
                }
            }
        }

        // 纯色气泡内：seedMask 安全内区残留的任意淡灰抗锯齿/JPEG 压缩晕边像素一并收进字形核心
        if (solid) {
            for (idx in seedMask.indices) {
                if (seedMask[idx] && insideEroded[idx] && weak[idx] && !keptGlyph[idx]) {
                    keptGlyph[idx] = true
                }
            }
        }

        val baseDilate = maxOf(
            2,
            (estimatedGlyphSize * 0.09f).roundToInt(),
            (1.6f * density).roundToInt()
        )
        val dilateRadius = (if (solid) baseDilate + 1 else baseDilate).coerceIn(2, 6)
        val workW = roiW
        val workH = roiH
        val workEroded = insideEroded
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
                val cx = lx
                val cy = ly
                for (k in 0 until kCount) {
                    val nx = cx + dxArr[k]
                    val ny = cy + dyArr[k]
                    if (nx in 0 until workW && ny in 0 until workH) {
                        val wIdx = ny * workW + nx
                        // 严格限制在 erodedMask 安全内区（保护黑框与人物线稿），完整覆盖笔画外围抗锯齿灰边
                        if (insideEroded[wIdx]) {
                            dilatedCore[wIdx] = true
                        }
                    }
                }
            }
        }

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
                    255
                } else if (gradient && pixelColorDiff[idx] <= 3) {
                    val hasCoreNeighbor =
                        (wx > 0 && dilatedCore[idx - 1]) ||
                            (wx + 1 < workW && dilatedCore[idx + 1]) ||
                            (wy > 0 && dilatedCore[idx - workW]) ||
                            (wy + 1 < workH && dilatedCore[idx + workW])
                    if (hasCoreNeighbor) 96 else 0
                } else 0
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
            originX = roi.left + minX,
            originY = roi.top + minY,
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
        fallbackBgColor: Int
    ): Int {
        val histR = IntArray(256)
        val histG = IntArray(256)
        val histB = IntArray(256)
        var count = 0

        for (gy in safeBounds.top until safeBounds.bottom) {
            val imgRow = gy * image.width
            for (gx in safeBounds.left until safeBounds.right) {
                if (!erodedMask.isInside(gx, gy)) continue
                if (isInsideAnyBox(gx, gy, lineBoxes)) continue
                val c = image.pixels[imgRow + gx]
                if (maxChannelDiff(c, fallbackBgColor) > 16) continue
                histR[argbRed(c)]++
                histG[argbGreen(c)]++
                histB[argbBlue(c)]++
                count++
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
                val clean = !isInsideAnyBox(gx, gy, lineBoxes) &&
                    maxChannelDiff(image.getPixel(gx, gy), fallbackBgColor) <= 48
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
                val clean = !isInsideAnyBox(gx, gy, lineBoxes) &&
                    maxChannelDiff(image.getPixel(gx, gy), fallbackBgColor) <= 48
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
                val clean = !isInsideAnyBox(gx, gy, lineBoxes) &&
                    maxChannelDiff(image.getPixel(gx, gy), fallbackBgColor) <= 48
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
                val clean = !isInsideAnyBox(gx, gy, lineBoxes) &&
                    maxChannelDiff(image.getPixel(gx, gy), fallbackBgColor) <= 48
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