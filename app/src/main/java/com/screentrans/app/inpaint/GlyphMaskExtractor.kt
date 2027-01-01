package com.screentrans.app.inpaint

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.BackgroundKind
import com.screentrans.app.model.DETECTOR_STRONG_ALPHA
import com.screentrans.app.model.DETECTOR_WEAK_ALPHA
import com.screentrans.app.model.Mask2D
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.TextRegion
import com.screentrans.app.ocr.TextOrientation
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Seed inside padded OCR boxes, but check connectivity across the whole safe interior. */
object GlyphMaskExtractor {
    private const val STRONG: Byte = 1
    private const val CANDIDATE: Byte = 2
    private const val CONNECTED: Byte = 3

    private const val NO_INK: Byte = 0
    private const val INK: Byte = 1
    private const val FAINT_INK: Byte = 2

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
        if (rawLineBoxes.isEmpty() || rawLineBoxes.size < region.sourceLineBoxesInFrame.size) return null
        if (bubble.crossPanelGrouped) {
            if (bubble.panels.size != rawLineBoxes.size) return null
            val masks = bubble.panels.mapIndexed { index, panel ->
                val box = rawLineBoxes[index]
                val line = region.copy(sourceBoundsInFrame = box, sourceLineBoxesInFrame = listOf(box))
                extract(image, line, panel, density) ?: return null
            }
            return BubbleMaskDetector.mergeMasksUnion(masks, masks.map { it.bounds }.reduce(PixelBox::union))
        }

        val estimatedGlyphSize = estimateGlyphSize(rawLineBoxes, region.orientation)
        val solid = bubble.kind == BackgroundKind.SOLID_BUBBLE
        val zones = rawLineBoxes.map { line ->
            val pad = maxOf(
                6,
                (minOf(line.width, line.height) * (if (solid) 0.50f else 0.28f)).roundToInt(),
                (4f * density).roundToInt()
            ).coerceAtMost(24)
            line.expand(pad, pad)
        }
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
        val detector = region.detectorGlyphMask
        val detectorState = detector?.let { ByteArray(roiSize) }
        val queue = IntArray(roiSize)
        var detectorTail = 0
        var hasDetectorSeed = false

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
                val euclidDiff = sqrt(rgbDistSq(c, bg).toDouble()).roundToInt()
                // 同时覆盖深色字芯、彩色字迹以及带白/亮色描边的高对比外沿（避免单向亮度差漏掉描边或蓝色 AA 边缘）
                val score = maxOf(
                    directionalDiff,
                    (colorDiff * 0.90f).roundToInt(),
                    (euclidDiff * 0.65f).roundToInt()
                ).coerceIn(0, 255)
                pixelContrast[idx] = score
                pixelColorDiff[idx] = colorDiff
                if (detector != null && detectorState != null) {
                    val alpha = detector.alphaAt(roi.left + lx, gy)
                    if (alpha >= DETECTOR_STRONG_ALPHA) {
                        detectorState[idx] = STRONG
                        queue[detectorTail++] = idx
                        if (seedMask[idx]) hasDetectorSeed = true
                    } else if (alpha >= DETECTOR_WEAK_ALPHA) {
                        detectorState[idx] = CANDIDATE
                    }
                }

                if (seedMask[idx] && (score >= 10 || colorDiff >= 12 || euclidDiff >= 16)) {
                    inkContrastHist[score]++
                    inkCandidateCount++
                }
            }
        }

        if (inkCandidateCount == 0 && !hasDetectorSeed) return null
        val inkPeak = histogramPercentile(inkContrastHist, inkCandidateCount, 0.85)
        val coreThreshold = if (solid) {
            (inkPeak * 0.09f).coerceIn(9f, 22f).roundToInt()
        } else {
            (inkPeak * 0.12f).coerceIn(12f, 26f).roundToInt()
        }
        val edgeThreshold = if (solid) {
            (inkPeak * 0.03f).coerceIn(4f, 10f).roundToInt()
        } else {
            (inkPeak * 0.045f).coerceIn(5f, 12f).roundToInt()
        }
        // 复用连通域队列，从安全区内的强种子追踪带局部 RGB 色差的中概率描边。
        if (detectorState != null) {
            var head = 0
            while (head < detectorTail) {
                val i = queue[head++]
                val x = i % roiW
                val y = i / roiW
                for (ny in maxOf(0, y - 1)..minOf(roiH - 1, y + 1)) {
                    for (nx in maxOf(0, x - 1)..minOf(roiW - 1, x + 1)) {
                        val n = ny * roiW + nx
                        if (detectorState[n] == CANDIDATE && pixelColorDiff[n] >= 3) {
                            detectorState[n] = CONNECTED
                            queue[detectorTail++] = n
                        }
                    }
                }
            }
        }
        // 纯色底上单独跟踪极浅的灰边。不能用低对比度噪声把字芯与独立线稿连在一起。
        val inkClasses = ByteArray(roiSize) { i ->
            if (!insideEroded[i]) NO_INK else when (detectorState?.get(i)) {
                STRONG, CONNECTED -> INK
                CANDIDATE -> NO_INK
                else -> when {
                    pixelContrast[i] >= edgeThreshold || pixelColorDiff[i] >= edgeThreshold + 1 -> INK
                    solid && pixelColorDiff[i] >= 3 -> FAINT_INK
                    else -> NO_INK
                }
            }
        }
        val markPad = (1.5f * density).roundToInt().coerceIn(3, 6)
        val visited = BooleanArray(roiSize)
        val keptGlyph = BooleanArray(roiSize)
        for (start in seedMask.indices) {
            val inkKind = inkClasses[start]
            if (!seedMask[start] || inkKind == NO_INK || visited[start]) continue
            var head = 0
            var tail = 0
            var borderContactCount = 0
            var outsideSeedCount = 0
            var insideSeedCount = 0
            var hasCore = false
            var strongCount = 0
            var touchesText = false
            var left = roiW
            var top = roiH
            var right = -1
            var bottom = -1
            visited[start] = true
            queue[tail++] = start
            while (head < tail) {
                val i = queue[head++]
                val x = i % roiW
                val y = i / roiW
                left = minOf(left, x)
                top = minOf(top, y)
                right = maxOf(right, x)
                bottom = maxOf(bottom, y)
                if (!touchesText && seedMask[i]) {
                    touchesText = isInsideAnyBox(roi.left + x, roi.top + y, rawLineBoxes)
                }
                if (!seedMask[i]) outsideSeedCount++ else insideSeedCount++
                if (detectorState?.get(i) == STRONG) strongCount++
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
                    } else if (inkClasses[next] == inkKind && !visited[next]) {
                        visited[next] = true
                        queue[tail++] = next
                    }
                }
                if (pixelTouchesBorder) borderContactCount++
            }
            // 仅排除真正属于外部气泡边框/长线稿的连通域（绝大多数像素在 seedMask 外且紧贴边界）；
            // 绝不因大字号汉字/感叹号或英文笔画擦到 erodedMask 内沿就把字形丢弃导致残影！
            val isExternalBorderLine = borderContactCount > 0 &&
                outsideSeedCount * 100 >= tail * 75 &&
                borderContactCount * 100 >= tail * 40 &&
                insideSeedCount < 8
            // 保留连到行框的描边。行框外仅接受邻近且大小像漏切字符、长音符/韩文单笔画或浊点的组件，排除远离行框的独立装饰长线。
            val longSide = maxOf(right - left, bottom - top) + 1
            val shortSide = minOf(right - left, bottom - top) + 1
            val compGlobalBox = PixelBox(roi.left + left, roi.top + top, roi.left + right + 1, roi.top + bottom + 1)
            val nearLineDist = rawLineBoxes.minOf { b ->
                val dx = maxOf(0, maxOf(b.left - compGlobalBox.right, compGlobalBox.left - b.right))
                val dy = maxOf(0, maxOf(b.top - compGlobalBox.bottom, compGlobalBox.top - b.bottom))
                maxOf(dx, dy)
            }
            val tightNearLine = nearLineDist <= maxOf(4, (estimatedGlyphSize * 0.35f).roundToInt())
            val detachedMark = longSide <= estimatedGlyphSize && tail >= 2 && (
                longSide <= shortSide * 6 || (tightNearLine && longSide <= shortSide * 12)
            )
            // 跨出行邻域的长线始终受保护。行内细竖笔可能比字宽长，需结合检测器强前景占比。
            val longRule = solid && longSide > estimatedGlyphSize && longSide > shortSide * 6 &&
                (outsideSeedCount > 0 || (shortSide <= 3 && strongCount * 2 < tail))
            // 单像素浊点、框外半字和低对比度笔画只在行框近邻放行，不能接触安全边界。
            val nearbyMark = solid && borderContactCount == 0 && nearLineDist < markPad && (
                (longSide <= estimatedGlyphSize && longSide <= shortSide * 12) ||
                    (longSide <= estimatedGlyphSize + markPad && longSide <= shortSide * 3)
            )
            val keep = when {
                isExternalBorderLine || longRule -> false
                inkKind == FAINT_INK -> nearbyMark
                else -> nearbyMark || ((touchesText || detachedMark) && (solid || hasCore || strongCount > 0 || tail > 1))
            }
            if (keep) {
                for (j in 0 until tail) {
                    val px = queue[j]
                    if (insideEroded[px]) keptGlyph[px] = true
                }
            } else if (inkKind == FAINT_INK && (longRule || isExternalBorderLine)) {
                // 即便只有极淡的装饰线，也禁止随周围字形膨胀被擦除。
                for (j in 0 until tail) inkClasses[queue[j]] = INK
            }
        }

        // 在膨胀和羽化前逐行检查真实笔画，避免相邻行扩张的透明边缘冒充本行字形。
        for (box in rawLineBoxes) {
            val clipped = box.intersect(roi) ?: return null
            var ink = 0
            scan@ for (y in clipped.top until clipped.bottom) {
                val row = (y - roi.top) * roiW
                for (x in clipped.left until clipped.right) {
                    val i = row + x - roi.left
                    val core = pixelContrast[i] >= coreThreshold || detectorState?.get(i) == STRONG
                    if (keptGlyph[i] && core && ++ink >= 4) break@scan
                }
            }
            if (ink < 4) return null
        }

        val baseDilate = maxOf(
            2,
            (estimatedGlyphSize * 0.10f).roundToInt(),
            (1.8f * density).roundToInt()
        )
        val dilateRadius = (if (solid) baseDilate + 1 else baseDilate).coerceIn(2, 7)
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
                        if (insideEroded[wIdx] && (inkClasses[wIdx] != INK || keptGlyph[wIdx])) {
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

        // 严格保证：字形核心与抗锯齿晕圈（dilatedCore 内）100% 不透明（alpha = 255）；
        // 仅在 LIGHT_GRADIENT 模式下，于 dilatedCore 严格外侧的 1~2px 纯净底色环上施加平滑余弦羽化。
        val featherRing1 = (0.5 * (1.0 + cos(PI * 1.0 / 3.0)) * 255.0).roundToInt().coerceIn(1, 254)
        val featherRing2 = (0.5 * (1.0 + cos(PI * 2.0 / 3.0)) * 255.0).roundToInt().coerceIn(1, 254)
        val ring1 = BooleanArray(workW * workH)

        if (gradient) {
            for (wy in 0 until workH) {
                val row = wy * workW
                for (wx in 0 until workW) {
                    val idx = row + wx
                    if (!workEroded[idx] || dilatedCore[idx] || pixelColorDiff[idx] > 4) continue
                    val hasCoreNeighbor =
                        (wx > 0 && dilatedCore[idx - 1]) ||
                            (wx + 1 < workW && dilatedCore[idx + 1]) ||
                            (wy > 0 && dilatedCore[idx - workW]) ||
                            (wy + 1 < workH && dilatedCore[idx + workW])
                    if (hasCoreNeighbor) ring1[idx] = true
                }
            }
        }

        for (wy in 0 until workH) {
            val row = wy * workW
            for (wx in 0 until workW) {
                val idx = row + wx
                if (!workEroded[idx]) continue
                // 膨胀与羽化也不能把未连通的有色候选重新纳入擦除区。
                if (detectorState?.get(idx) == CANDIDATE && pixelColorDiff[idx] >= 3) continue
                val a = when {
                    dilatedCore[idx] -> 255
                    gradient && ring1[idx] -> featherRing1
                    gradient && pixelColorDiff[idx] <= 3 -> {
                        val hasRing1Neighbor =
                            (wx > 0 && ring1[idx - 1]) ||
                                (wx + 1 < workW && ring1[idx + 1]) ||
                                (wy > 0 && ring1[idx - workW]) ||
                                (wy + 1 < workH && ring1[idx + workW])
                        if (hasRing1Neighbor) featherRing2 else 0
                    }
                    else -> 0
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

        // 水平扫描（左右）：要求低局部梯度，防止 AA 灰边/描边像素污染局部背景估计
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
                val sample = image.pixels[imgRow + gx]
                val clean = !isInsideAnyBox(gx, gy, lineBoxes) &&
                    isCleanGradientSample(image, gx, gy, sample, fallbackBgColor)
                if (clean) {
                    lastX = gx
                    lastC = sample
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
                val sample = image.pixels[imgRow + gx]
                val clean = !isInsideAnyBox(gx, gy, lineBoxes) &&
                    isCleanGradientSample(image, gx, gy, sample, fallbackBgColor)
                if (clean) {
                    lastX = gx
                    lastC = sample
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
                val sample = image.pixels[gy * image.width + gx]
                val clean = !isInsideAnyBox(gx, gy, lineBoxes) &&
                    isCleanGradientSample(image, gx, gy, sample, fallbackBgColor)
                if (clean) {
                    lastY = gy
                    lastC = sample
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
                val sample = image.pixels[gy * image.width + gx]
                val clean = !isInsideAnyBox(gx, gy, lineBoxes) &&
                    isCleanGradientSample(image, gx, gy, sample, fallbackBgColor)
                if (clean) {
                    lastY = gy
                    lastC = sample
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

    private fun isCleanGradientSample(
        image: ArgbImage,
        gx: Int,
        gy: Int,
        sample: Int,
        fallbackBgColor: Int
    ): Boolean {
        val diff = maxChannelDiff(sample, fallbackBgColor)
        if (diff > 80) return false
        var maxGrad = 0
        if (gx > 0) maxGrad = maxOf(maxGrad, maxChannelDiff(sample, image.getPixel(gx - 1, gy)))
        if (gx + 1 < image.width) maxGrad = maxOf(maxGrad, maxChannelDiff(sample, image.getPixel(gx + 1, gy)))
        if (gy > 0) maxGrad = maxOf(maxGrad, maxChannelDiff(sample, image.getPixel(gx, gy - 1)))
        if (gy + 1 < image.height) maxGrad = maxOf(maxGrad, maxChannelDiff(sample, image.getPixel(gx, gy + 1)))
        return if (diff <= 48) maxGrad <= 14 else maxGrad <= 10
    }

    private fun isInsideAnyBox(gx: Int, gy: Int, boxes: List<PixelBox>): Boolean {
        for (b in boxes) {
            if (gx in b.left until b.right && gy in b.top until b.bottom) return true
        }
        return false
    }
}
