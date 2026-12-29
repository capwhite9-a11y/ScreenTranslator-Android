package com.screentrans.app.inpaint

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.BackgroundKind
import com.screentrans.app.model.Mask2D
import com.screentrans.app.model.PixelBox
import kotlin.math.roundToInt

/**
 * 局部背景恢复补丁输出。
 */
data class InpaintPatchResult(
    val patchBoundsInFrame: PixelBox,
    val patchImage: ArgbImage,
    val restoredBgColor: Int
)

/**
 * 仅针对字形遮罩紧凑 ROI 生成透明底背景恢复补丁：
 * - 遮罩 `alpha == 0` 处像素严格输出 `0x00000000` 全透明，绝不涂白整块气泡或碰伤黑框；
 * - [BackgroundKind.SOLID_BUBBLE]：从 `erodedMask` 内且 `glyphMask` 外的干净像素计算 RGB 中位数填充；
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

        val imageBounds = PixelBox(0, 0, image.width, image.height)
        val safeErodedBounds = erodedMask.bounds.intersect(imageBounds) ?: return null
        val excluded = samplingExclusion(glyphMask)
        val medianBg = computeCleanMedianBg(image, erodedMask, safeErodedBounds, excluded, bubble.bgColor)

        return when (bubble.kind) {
            BackgroundKind.SOLID_BUBBLE -> inpaintSolid(glyphMask, medianBg)
            BackgroundKind.LIGHT_GRADIENT -> inpaintGradient(image, erodedMask, safeErodedBounds, glyphMask, excluded, medianBg)
            BackgroundKind.COMPLEX_OR_UNSAFE -> null
        }
    }

    fun inpaintImage(
        image: ArgbImage,
        bubble: BubbleAnalysis,
        glyphMask: Mask2D
    ): ArgbImage? = inpaint(image, bubble, glyphMask)?.patchImage

    // Exclude a two-pixel moat from both median and directional samples.
    private fun samplingExclusion(mask: Mask2D): Mask2D {
        val box = mask.bounds.expand(2, 2)
        val alpha = ByteArray(box.width * box.height)
        for (y in 0 until mask.height) {
            for (x in 0 until mask.width) {
                if (mask.alpha[y * mask.width + x].toInt() == 0) continue
                for (row in y..y + 4) {
                    val start = row * box.width + x
                    alpha.fill(255.toByte(), start, start + 5)
                }
            }
        }
        return Mask2D(box.left, box.top, box.width, box.height, alpha)
    }

    private fun computeCleanMedianBg(
        image: ArgbImage,
        erodedMask: Mask2D,
        safeErodedBounds: PixelBox,
        excluded: Mask2D,
        fallbackColor: Int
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
                if (maxChannelDiff(c, fallbackColor) > 48) continue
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

    private fun inpaintSolid(glyphMask: Mask2D, medianBg: Int): InpaintPatchResult {
        val w = glyphMask.width
        val h = glyphMask.height
        val opaqueBg = medianBg or 0xFF000000.toInt()
        val pixels = IntArray(w * h)

        for (i in 0 until w * h) {
            val a = glyphMask.alpha[i].toInt() and 0xFF
            if (a != 0) pixels[i] = opaqueBg
        }
        return InpaintPatchResult(
            patchBoundsInFrame = glyphMask.bounds,
            patchImage = ArgbImage(w, h, pixels),
            restoredBgColor = medianBg
        )
    }

    private fun inpaintGradient(
        image: ArgbImage,
        erodedMask: Mask2D,
        safeErodedBounds: PixelBox,
        glyphMask: Mask2D,
        excluded: Mask2D,
        fallbackMedianBg: Int
    ): InpaintPatchResult {
        val gw = glyphMask.width
        val gh = glyphMask.height
        val size = gw * gh
        val ox = glyphMask.originX
        val oy = glyphMask.originY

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
                if (excluded.alphaAt(gx, gy) == 0 && maxChannelDiff(sample, fallbackMedianBg) <= 48) {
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
                if (excluded.alphaAt(gx, gy) == 0 && maxChannelDiff(sample, fallbackMedianBg) <= 48) {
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
                if (excluded.alphaAt(gx, gy) == 0 && maxChannelDiff(sample, fallbackMedianBg) <= 48) {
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
                if (excluded.alphaAt(gx, gy) == 0 && maxChannelDiff(sample, fallbackMedianBg) <= 48) {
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

        val pixels = IntArray(size)
        val histR = IntArray(256)
        val histG = IntArray(256)
        val histB = IntArray(256)
        var restoredCount = 0

        val fbR = argbRed(fallbackMedianBg)
        val fbG = argbGreen(fallbackMedianBg)
        val fbB = argbBlue(fallbackMedianBg)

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

            val r: Int
            val g: Int
            val b: Int
            if (wSum > 0.0) {
                r = (rSum / wSum).roundToInt().coerceIn(0, 255)
                g = (gSum / wSum).roundToInt().coerceIn(0, 255)
                b = (bSum / wSum).roundToInt().coerceIn(0, 255)
            } else {
                r = fbR
                g = fbG
                b = fbB
            }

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
}