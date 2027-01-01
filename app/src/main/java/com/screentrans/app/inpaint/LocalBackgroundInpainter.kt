package com.screentrans.app.inpaint

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.BackgroundKind
import com.screentrans.app.model.Mask2D
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.TextRegion
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 局部背景恢复补丁输出。
 */
data class InpaintPatchResult(
    val patchBoundsInFrame: PixelBox,
    val patchImage: ArgbImage,
    val restoredBgColor: Int,
    // 仅当纯色补绘扩大了提取器的字形遮罩时返回，供渲染和调试层共用。
    internal val expandedGlyphMask: Mask2D? = null
) {
    // 逐行回查原图，包括提取阶段就已被裁掉的笔画。透明空洞和羽化边缘均不算擦除。
    internal fun coversSourceLines(image: ArgbImage, bubble: BubbleAnalysis, region: TextRegion): Boolean {
        val lines = region.sourceLineBoxesInFrame.ifEmpty { listOf(region.sourceBoundsInFrame) }
        if (bubble.crossPanelGrouped && bubble.panels.size != lines.size) return false
        val source = region.sourceBoundsInFrame.takeUnless { bubble.crossPanelGrouped }
        val bounds = patchBoundsInFrame
        return lines.withIndex().all { (index, line) ->
            val panel = bubble.panels.getOrNull(index) ?: bubble
            BubbleMaskDetector.coversSourceInk(image, line, panel, source) { x, y ->
                if (x !in bounds.left until bounds.right || y !in bounds.top until bounds.bottom) {
                    false
                } else {
                    val restored = patchImage.getPixel(x - bounds.left, y - bounds.top)
                    // 即使补丁不透明，也不能把采样到的原字原样画回去。
                    val change = fastLuma(restored) - fastLuma(image.getPixel(x, y))
                    argbAlpha(restored) == 255 && (if (panel.isDarkBackground) -change else change) >= 16
                }
            }
        }
    }

    // 字形提取阶段已对每一行检查过笔画。提交前再确认所有实心字形像素均有不透明补丁。
    internal fun coversGlyphs(mask: Mask2D): Boolean {
        val bounds = patchBoundsInFrame
        if (patchImage.width != bounds.width || patchImage.height != bounds.height ||
            bounds.intersect(mask.bounds) != mask.bounds) return false
        val dx = mask.originX - bounds.left
        val dy = mask.originY - bounds.top
        for (y in 0 until mask.height) {
            val row = (y + dy) * patchImage.width + dx
            for (x in 0 until mask.width) {
                if ((mask.alpha[y * mask.width + x].toInt() and 0xFF) >= 128 &&
                    argbAlpha(patchImage.pixels[row + x]) != 255) return false
            }
        }
        return true
    }
}

/**
 * 生成透明底背景恢复补丁，最终遮罩之外始终全透明。
 * - [BackgroundKind.SOLID_BUBBLE]：单个气泡补齐安全区内漏框墨迹，跨分镜则严格按原遮罩分区恢复；
 * - [BackgroundKind.LIGHT_GRADIENT]：对每个字形遮罩像素沿左右上下四方向寻找最近干净 `erodedMask` 像素，
 *   按距离反比加权插值局部 RGB（无有效邻居时回退局部中位数），保持线性与平滑渐变连续无色块；
 * - [BackgroundKind.COMPLEX_OR_UNSAFE]：返回 `null`。
 */
object LocalBackgroundInpainter {

    fun inpaint(
        image: ArgbImage,
        bubble: BubbleAnalysis,
        glyphMask: Mask2D
    ): InpaintPatchResult? {
        if (bubble.kind == BackgroundKind.COMPLEX_OR_UNSAFE) return null
        val erodedMask = bubble.erodedMask ?: return null
        if (glyphMask.width <= 0 || glyphMask.height <= 0) return null
        if (bubble.crossPanelGrouped) return inpaintPanels(image, bubble, glyphMask)
        if (bubble.kind == BackgroundKind.SOLID_BUBBLE) {
            val mask = completeSolidMask(image, erodedMask, glyphMask, bubble.bgColor) ?: return null
            return inpaintSolid(mask, bubble.bgColor, expanded = mask !== glyphMask)
        }
        return inpaintMasked(image, bubble, glyphMask)
    }

    private fun inpaintMasked(
        image: ArgbImage,
        bubble: BubbleAnalysis,
        glyphMask: Mask2D
    ): InpaintPatchResult? {
        val erodedMask = bubble.erodedMask ?: return null
        val imageBounds = PixelBox(0, 0, image.width, image.height)
        val safeErodedBounds = erodedMask.bounds.intersect(imageBounds) ?: return null
        val excluded = samplingExclusion(glyphMask, moatRadius = 3)
        // 纯色底已有本分区的背景估计，不能用渐变的宽容差把残留灰墨采入填充色。
        val maxSampleDiff = if (bubble.kind == BackgroundKind.SOLID_BUBBLE) 3 else 64
        val medianBg = computeCleanMedianBg(image, erodedMask, safeErodedBounds, excluded, bubble.bgColor, maxSampleDiff)

        return when (bubble.kind) {
            BackgroundKind.SOLID_BUBBLE -> inpaintSolid(glyphMask, medianBg)
            BackgroundKind.LIGHT_GRADIENT -> inpaintGradient(
                image = image,
                erodedMask = erodedMask,
                safeErodedBounds = safeErodedBounds,
                glyphMask = glyphMask,
                excluded = excluded,
                fallbackMedianBg = medianBg,
                bgVariance = bubble.bgVariance
            )
            BackgroundKind.COMPLEX_OR_UNSAFE -> null
        }
    }

    fun inpaintImage(
        image: ArgbImage,
        bubble: BubbleAnalysis,
        glyphMask: Mask2D
    ): ArgbImage? = inpaint(image, bubble, glyphMask)?.patchImage

    // 跨分镜时各块即使都是纯色，也不能共用一个中位数。只在各自安全区内取样和修复。
    private fun inpaintPanels(
        image: ArgbImage,
        bubble: BubbleAnalysis,
        glyphMask: Mask2D
    ): InpaintPatchResult? {
        val bounds = glyphMask.bounds
        val pixels = IntArray(glyphMask.alpha.size)
        for (panel in bubble.panels) {
            val safe = panel.erodedMask ?: return null
            val box = safe.bounds.intersect(bounds) ?: return null
            val alpha = ByteArray(box.width * box.height)
            for (y in box.top until box.bottom) for (x in box.left until box.right) {
                if (safe.isInside(x, y)) {
                    alpha[(y - box.top) * box.width + x - box.left] = glyphMask.alphaAt(x, y).toByte()
                }
            }
            val mask = Mask2D(box.left, box.top, box.width, box.height, alpha)
            // 子分区本身没有 panels，不能递归触发单气泡的全安全区补绘。
            val patch = inpaintMasked(image, panel, mask)?.patchImage ?: return null
            for (y in box.top until box.bottom) for (x in box.left until box.right) {
                val color = patch.getPixel(x - box.left, y - box.top)
                if (argbAlpha(color) == 0) continue
                val index = (y - bounds.top) * bounds.width + x - bounds.left
                val existing = pixels[index]
                if (existing != 0 && maxChannelDiff(existing, color) > 4) return null
                if (existing == 0 || argbAlpha(color) >= argbAlpha(existing)) {
                    pixels[index] = color
                }
            }
        }
        return InpaintPatchResult(bounds, ArgbImage(bounds.width, bounds.height, pixels), bubble.bgColor)
    }

    // Exclude a configurable moat (default 3px) around glyphMask to block AA halos and JPEG ringing.
    private fun samplingExclusion(mask: Mask2D, moatRadius: Int = 3): Mask2D {
        val r = moatRadius.coerceIn(1, 5)
        val span = r * 2 + 1
        val box = mask.bounds.expand(r, r)
        val alpha = ByteArray(box.width * box.height)
        for (y in 0 until mask.height) {
            for (x in 0 until mask.width) {
                if (mask.alpha[y * mask.width + x].toInt() == 0) continue
                for (row in y..y + r * 2) {
                    val start = row * box.width + x
                    alpha.fill(255.toByte(), start, start + span)
                }
            }
        }
        return Mask2D(box.left, box.top, box.width, box.height, alpha)
    }

    private fun isCleanGradientBoundaryPixel(
        image: ArgbImage,
        gx: Int,
        gy: Int,
        sample: Int,
        medianBg: Int,
        maxEuclidDistSq: Double
    ): Boolean {
        if (rgbDistSq(sample, medianBg) > maxEuclidDistSq) return false
        var maxGrad = 0
        if (gx > 0) maxGrad = maxOf(maxGrad, maxChannelDiff(sample, image.getPixel(gx - 1, gy)))
        if (gx + 1 < image.width) maxGrad = maxOf(maxGrad, maxChannelDiff(sample, image.getPixel(gx + 1, gy)))
        if (gy > 0) maxGrad = maxOf(maxGrad, maxChannelDiff(sample, image.getPixel(gx, gy - 1)))
        if (gy + 1 < image.height) maxGrad = maxOf(maxGrad, maxChannelDiff(sample, image.getPixel(gx, gy + 1)))
        return maxGrad <= 14
    }

    private fun computeCleanMedianBg(
        image: ArgbImage,
        erodedMask: Mask2D,
        safeErodedBounds: PixelBox,
        excluded: Mask2D,
        fallbackColor: Int,
        maxSampleDiff: Int
    ): Int {
        val histR = IntArray(256)
        val histG = IntArray(256)
        val histB = IntArray(256)
        var count = 0

        for (gy in safeErodedBounds.top until safeErodedBounds.bottom) {
            val imgRow = gy * image.width
            for (gx in safeErodedBounds.left until safeErodedBounds.right) {
                if (!erodedMask.isInside(gx, gy)) continue
                if (excluded.alphaAt(gx, gy) != 0) continue
                val c = image.pixels[imgRow + gx]
                if (maxChannelDiff(c, fallbackColor) > maxSampleDiff) continue
                histR[argbRed(c)]++
                histG[argbGreen(c)]++
                histB[argbBlue(c)]++
                count++
            }
        }
        if (count == 0) return fallbackColor
        return packArgb(
            255,
            histogramPercentile(histR, count, 0.50),
            histogramPercentile(histG, count, 0.50),
            histogramPercentile(histB, count, 0.50)
        )
    }

    private const val PAPER: Byte = 1
    private const val FAINT: Byte = 2
    private const val INK: Byte = 3
    private const val VISITED: Byte = 4
    private const val ERASE: Byte = -1
    private const val ERASE_FRINGE: Byte = -2

    /** 原字形只用于确定气泡归属。补绘时不再要求每个笔画都与 OCR 框相交。 */
    private fun completeSolidMask(
        image: ArgbImage,
        safe: Mask2D,
        glyph: Mask2D,
        bg: Int
    ): Mask2D? {
        val roi = safe.bounds.intersect(PixelBox(0, 0, image.width, image.height)) ?: return null
        if (glyph.bounds.intersect(roi) != glyph.bounds) return null
        val w = roi.width
        val h = roi.height
        val state = ByteArray(w * h)
        val queue = IntArray(state.size)
        var tail = 0

        // 只访问与已验证字形四连通的安全区，保留孔洞以及被分割出去的相邻气泡。
        fun visit(i: Int, x: Int, y: Int) {
            if (state[i].toInt() != 0 || !safe.isInside(x, y)) return
            state[i] = when (maxChannelDiff(image.getPixel(x, y), bg)) {
                0 -> PAPER
                1, 2 -> FAINT
                else -> INK
            }
            queue[tail++] = i
        }
        for (y in 0 until glyph.height) for (x in 0 until glyph.width) {
            if (glyph.alpha[y * glyph.width + x].toInt() == 0) continue
            val gx = glyph.originX + x
            val gy = glyph.originY + y
            if (!safe.isInside(gx, gy)) return null
            visit((gy - roi.top) * w + gx - roi.left, gx, gy)
        }
        if (tail == 0) return null
        var head = 0
        while (head < tail) {
            val i = queue[head++]
            val x = roi.left + i % w
            val y = roi.top + i / w
            if (x > roi.left) visit(i - 1, x - 1, y)
            if (x + 1 < roi.right) visit(i + 1, x + 1, y)
            if (y > roi.top) visit(i - w, x, y - 1)
            if (y + 1 < roi.bottom) visit(i + w, x, y + 1)
        }

        // 在完整墨迹上判断形状，不能把跨过字框的长线切成若干看似标点的小段。
        val ruleLength = minOf(glyph.width, glyph.height).coerceIn(12, 24)
        for (start in state.indices) {
            if (state[start] != INK) continue
            head = 0
            tail = 0
            queue[tail++] = start
            state[start] = VISITED
            var left = w
            var top = h
            var right = 0
            var bottom = 0
            var touchesEdge = false
            while (head < tail) {
                val i = queue[head++]
                val x = i % w
                val y = i / w
                left = minOf(left, x)
                right = maxOf(right, x)
                top = minOf(top, y)
                bottom = maxOf(bottom, y)
                for (ny in y - 1..y + 1) for (nx in x - 1..x + 1) {
                    val n = ny * w + nx
                    if (nx !in 0 until w || ny !in 0 until h || state[n].toInt() == 0) {
                        touchesEdge = true
                    } else if (state[n] == INK) {
                        state[n] = VISITED
                        queue[tail++] = n
                    }
                }
            }
            val longSide = maxOf(right - left, bottom - top) + 1
            val shortSide = minOf(right - left, bottom - top) + 1
            if (touchesEdge || (longSide >= ruleLength && longSide > 6 * shortSide)) continue
            for (j in 0 until tail) state[queue[j]] = ERASE
        }

        // 色差仅 1~2 的灰边只随相邻笔画补入，防止压缩噪声把字和装饰线连成一片。
        var left = glyph.bounds.left
        var top = glyph.bounds.top
        var right = glyph.bounds.right
        var bottom = glyph.bounds.bottom
        var changed = false
        for (i in state.indices) {
            if (state[i] != ERASE && state[i] != FAINT) continue
            val x = i % w
            val y = i / w
            if (state[i] == FAINT) {
                val nearInk = (maxOf(0, y - 2)..minOf(h - 1, y + 2)).any { ny ->
                    (maxOf(0, x - 2)..minOf(w - 1, x + 2)).any { nx -> state[ny * w + nx] == ERASE }
                }
                if (!nearInk) continue
                state[i] = ERASE_FRINGE // 灰边不能继续向外传播
            }
            val gx = roi.left + x
            val gy = roi.top + y
            if (glyph.alphaAt(gx, gy) != 0) continue
            changed = true
            left = minOf(left, gx)
            top = minOf(top, gy)
            right = maxOf(right, gx + 1)
            bottom = maxOf(bottom, gy + 1)
        }
        if (!changed) return glyph
        val width = right - left
        val height = bottom - top
        val alpha = ByteArray(width * height)
        for (y in top until bottom) for (x in left until right) {
            val i = (y - roi.top) * w + x - roi.left
            if (glyph.alphaAt(x, y) != 0 || state[i] == ERASE || state[i] == ERASE_FRINGE) {
                alpha[(y - top) * width + x - left] = ERASE
            }
        }
        return Mask2D(left, top, width, height, alpha)
    }

    private fun inpaintSolid(glyphMask: Mask2D, medianBg: Int, expanded: Boolean = false): InpaintPatchResult {
        val w = glyphMask.width
        val h = glyphMask.height
        val opaqueBg = medianBg or 0xFF000000.toInt()
        // 纯色补丁只允许全透明或全不透明，包括低 alpha 的抗锯齿边缘。
        val pixels = IntArray(w * h) { i ->
            if (glyphMask.alpha[i].toInt() == 0) 0 else opaqueBg
        }
        return InpaintPatchResult(
            patchBoundsInFrame = glyphMask.bounds,
            patchImage = ArgbImage(w, h, pixels),
            restoredBgColor = opaqueBg,
            expandedGlyphMask = if (expanded) glyphMask else null
        )
    }

    /**
     * 借鉴 DeepTranslate 轻量 CPU 四边双线性插值 + 1D 边界平滑（并严格约束在安全遮罩内）：
     * 1. 四方向扫描时排除字形隔离带与高梯度/离群像素，避免原字描边、抗锯齿与 JPEG 振铃污染采样；
     * 2. 对采集到的四边颜色做 1D 盒式平滑（radius=2），消除单像素噪点造成的条纹伪影；
     * 3. 以距离反比加权融合上下左右四边颜色（方差较高时微幅混合中位数底色抑制色带）；
     * 4. 严格维持字形核心与晕圈 alpha=255，仅在纯净外环保留平滑余弦羽化 alpha。
     */
    private fun inpaintGradient(
        image: ArgbImage,
        erodedMask: Mask2D,
        safeErodedBounds: PixelBox,
        glyphMask: Mask2D,
        excluded: Mask2D,
        fallbackMedianBg: Int,
        bgVariance: Float
    ): InpaintPatchResult {
        val gw = glyphMask.width
        val gh = glyphMask.height
        val size = gw * gh
        val ox = glyphMask.originX
        val oy = glyphMask.originY

        val maxEuclidDist = (sqrt(bgVariance.coerceAtLeast(0f).toDouble()) * 3.5 + 56.0).coerceIn(58.0, 140.0)
        val maxEuclidDistSq = maxEuclidDist * maxEuclidDist

        val leftColor = IntArray(size)
        val leftDist = IntArray(size)
        val rightColor = IntArray(size)
        val rightDist = IntArray(size)
        val upColor = IntArray(size)
        val upDist = IntArray(size)
        val downColor = IntArray(size)
        val downDist = IntArray(size)

        // 水平四方向扫描：左 -> 右、右 -> 左
        for (ly in 0 until gh) {
            val gy = oy + ly
            if (gy !in safeErodedBounds.top until safeErodedBounds.bottom) continue
            val row = ly * gw

            var lastCleanX = -1
            var lastCleanColor = 0
            for (gx in safeErodedBounds.left until safeErodedBounds.right) {
                if (!erodedMask.isInside(gx, gy)) {
                    lastCleanX = -1
                    continue
                }
                val sample = image.pixels[gy * image.width + gx]
                if (excluded.alphaAt(gx, gy) == 0 &&
                    isCleanGradientBoundaryPixel(image, gx, gy, sample, fallbackMedianBg, maxEuclidDistSq)
                ) {
                    lastCleanX = gx
                    lastCleanColor = sample
                } else {
                    val lx = gx - ox
                    if (lx in 0 until gw && lastCleanX >= 0) {
                        leftColor[row + lx] = lastCleanColor
                        leftDist[row + lx] = gx - lastCleanX
                    }
                }
            }

            lastCleanX = -1
            for (gx in safeErodedBounds.right - 1 downTo safeErodedBounds.left) {
                if (!erodedMask.isInside(gx, gy)) {
                    lastCleanX = -1
                    continue
                }
                val sample = image.pixels[gy * image.width + gx]
                if (excluded.alphaAt(gx, gy) == 0 &&
                    isCleanGradientBoundaryPixel(image, gx, gy, sample, fallbackMedianBg, maxEuclidDistSq)
                ) {
                    lastCleanX = gx
                    lastCleanColor = sample
                } else {
                    val lx = gx - ox
                    if (lx in 0 until gw && lastCleanX >= 0) {
                        rightColor[row + lx] = lastCleanColor
                        rightDist[row + lx] = lastCleanX - gx
                    }
                }
            }
        }

        // 垂直四方向扫描：上 -> 下、下 -> 上
        for (lx in 0 until gw) {
            val gx = ox + lx
            if (gx !in safeErodedBounds.left until safeErodedBounds.right) continue

            var lastCleanY = -1
            var lastCleanColor = 0
            for (gy in safeErodedBounds.top until safeErodedBounds.bottom) {
                if (!erodedMask.isInside(gx, gy)) {
                    lastCleanY = -1
                    continue
                }
                val sample = image.pixels[gy * image.width + gx]
                if (excluded.alphaAt(gx, gy) == 0 &&
                    isCleanGradientBoundaryPixel(image, gx, gy, sample, fallbackMedianBg, maxEuclidDistSq)
                ) {
                    lastCleanY = gy
                    lastCleanColor = sample
                } else {
                    val ly = gy - oy
                    if (ly in 0 until gh && lastCleanY >= 0) {
                        upColor[ly * gw + lx] = lastCleanColor
                        upDist[ly * gw + lx] = gy - lastCleanY
                    }
                }
            }

            lastCleanY = -1
            for (gy in safeErodedBounds.bottom - 1 downTo safeErodedBounds.top) {
                if (!erodedMask.isInside(gx, gy)) {
                    lastCleanY = -1
                    continue
                }
                val sample = image.pixels[gy * image.width + gx]
                if (excluded.alphaAt(gx, gy) == 0 &&
                    isCleanGradientBoundaryPixel(image, gx, gy, sample, fallbackMedianBg, maxEuclidDistSq)
                ) {
                    lastCleanY = gy
                    lastCleanColor = sample
                } else {
                    val ly = gy - oy
                    if (ly in 0 until gh && lastCleanY >= 0) {
                        downColor[ly * gw + lx] = lastCleanColor
                        downDist[ly * gw + lx] = lastCleanY - gy
                    }
                }
            }
        }

        // 1D 边界盒式平滑（消除单像素压缩噪点引起的水平/垂直条纹）
        val smoothLeft = smoothBoundaryVertical(leftColor, leftDist, gw, gh, radius = 2)
        val smoothRight = smoothBoundaryVertical(rightColor, rightDist, gw, gh, radius = 2)
        val smoothUp = smoothBoundaryHorizontal(upColor, upDist, gw, gh, radius = 2)
        val smoothDown = smoothBoundaryHorizontal(downColor, downDist, gw, gh, radius = 2)

        val pixels = IntArray(size)
        val histR = IntArray(256)
        val histG = IntArray(256)
        val histB = IntArray(256)
        var restoredCount = 0

        val fbR = argbRed(fallbackMedianBg)
        val fbG = argbGreen(fallbackMedianBg)
        val fbB = argbBlue(fallbackMedianBg)
        // 仅在局部方差较高时做极轻度中位数融合（0.0..0.14），抑制条带但不抹平平滑渐变
        val medianBlend = if (bgVariance > 180f) ((bgVariance - 180f) / 1400f).coerceIn(0f, 0.14f) else 0f

        for (idx in 0 until size) {
            val a = glyphMask.alpha[idx].toInt() and 0xFF
            if (a == 0) {
                pixels[idx] = 0x00000000
                continue
            }

            var wSum = 0.0
            var rSum = 0.0
            var gSum = 0.0
            var bSum = 0.0

            if (leftDist[idx] > 0) {
                val w = 1.0 / leftDist[idx]
                val c = smoothLeft[idx]
                wSum += w; rSum += w * argbRed(c); gSum += w * argbGreen(c); bSum += w * argbBlue(c)
            }
            if (rightDist[idx] > 0) {
                val w = 1.0 / rightDist[idx]
                val c = smoothRight[idx]
                wSum += w; rSum += w * argbRed(c); gSum += w * argbGreen(c); bSum += w * argbBlue(c)
            }
            if (upDist[idx] > 0) {
                val w = 1.0 / upDist[idx]
                val c = smoothUp[idx]
                wSum += w; rSum += w * argbRed(c); gSum += w * argbGreen(c); bSum += w * argbBlue(c)
            }
            if (downDist[idx] > 0) {
                val w = 1.0 / downDist[idx]
                val c = smoothDown[idx]
                wSum += w; rSum += w * argbRed(c); gSum += w * argbGreen(c); bSum += w * argbBlue(c)
            }

            val r: Int
            val g: Int
            val b: Int
            if (wSum > 0.0) {
                val ir = rSum / wSum
                val ig = gSum / wSum
                val ib = bSum / wSum
                r = (ir * (1f - medianBlend) + fbR * medianBlend).roundToInt().coerceIn(0, 255)
                g = (ig * (1f - medianBlend) + fbG * medianBlend).roundToInt().coerceIn(0, 255)
                b = (ib * (1f - medianBlend) + fbB * medianBlend).roundToInt().coerceIn(0, 255)
            } else {
                r = fbR
                g = fbG
                b = fbB
            }

            // 严格契约：字形核心与 AA 晕圈（a >= 128）始终 alpha = 255 完全不透明；
            // 仅在纯净底色外环（1..127）保留平滑余弦羽化。
            pixels[idx] = packArgb(if (a >= 128) 255 else a, r, g, b)
            histR[r]++
            histG[g]++
            histB[b]++
            restoredCount++
        }

        val restoredBg = if (restoredCount > 0) {
            packArgb(
                255,
                histogramPercentile(histR, restoredCount, 0.50),
                histogramPercentile(histG, restoredCount, 0.50),
                histogramPercentile(histB, restoredCount, 0.50)
            )
        } else {
            fallbackMedianBg
        }

        return InpaintPatchResult(
            patchBoundsInFrame = glyphMask.bounds,
            patchImage = ArgbImage(gw, gh, pixels),
            restoredBgColor = restoredBg
        )
    }

    private fun smoothBoundaryVertical(
        colors: IntArray,
        dists: IntArray,
        w: Int,
        h: Int,
        radius: Int
    ): IntArray {
        val out = colors.copyOf()
        for (ly in 0 until h) {
            val row = ly * w
            for (lx in 0 until w) {
                val idx = row + lx
                if (dists[idx] <= 0) continue
                val base = colors[idx]
                var rSum = argbRed(base)
                var gSum = argbGreen(base)
                var bSum = argbBlue(base)
                var count = 1
                for (dy in -radius..radius) {
                    if (dy == 0) continue
                    val ny = ly + dy
                    if (ny !in 0 until h) continue
                    val nIdx = ny * w + lx
                    if (dists[nIdx] <= 0) continue
                    val nc = colors[nIdx]
                    if (maxChannelDiff(base, nc) <= 24) {
                        rSum += argbRed(nc)
                        gSum += argbGreen(nc)
                        bSum += argbBlue(nc)
                        count++
                    }
                }
                if (count > 1) {
                    out[idx] = packArgb(255, rSum / count, gSum / count, bSum / count)
                }
            }
        }
        return out
    }

    private fun smoothBoundaryHorizontal(
        colors: IntArray,
        dists: IntArray,
        w: Int,
        h: Int,
        radius: Int
    ): IntArray {
        val out = colors.copyOf()
        for (ly in 0 until h) {
            val row = ly * w
            for (lx in 0 until w) {
                val idx = row + lx
                if (dists[idx] <= 0) continue
                val base = colors[idx]
                var rSum = argbRed(base)
                var gSum = argbGreen(base)
                var bSum = argbBlue(base)
                var count = 1
                for (dx in -radius..radius) {
                    if (dx == 0) continue
                    val nx = lx + dx
                    if (nx !in 0 until w) continue
                    val nIdx = row + nx
                    if (dists[nIdx] <= 0) continue
                    val nc = colors[nIdx]
                    if (maxChannelDiff(base, nc) <= 24) {
                        rSum += argbRed(nc)
                        gSum += argbGreen(nc)
                        bSum += argbBlue(nc)
                        count++
                    }
                }
                if (count > 1) {
                    out[idx] = packArgb(255, rSum / count, gSum / count, bSum / count)
                }
            }
        }
        return out
    }
}
