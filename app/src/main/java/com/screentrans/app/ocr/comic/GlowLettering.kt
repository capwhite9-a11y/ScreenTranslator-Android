package com.screentrans.app.ocr.comic

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.DetectorLineHint
import com.screentrans.app.model.PixelBox
import com.screentrans.app.ocr.KoreanSfxPreprocessor
import com.screentrans.app.ocr.checkOcrFrame
import kotlin.math.roundToInt

/** Bright ridges with color on both sides. Never use this binary image as an erase mask. */
internal object GlowLettering {
    private data class Stroke(val box: PixelBox, val points: IntArray)

    // A portrait page on a landscape display often straddles two detector tiles.
    // Restrict inference only when both side bars are uniformly dark and symmetric.
    internal fun pageBounds(image: ArgbImage, bounds: PixelBox): PixelBox {
        if (bounds.width < bounds.height * 1.5f || bounds.height < 240) return bounds
        val ref = image.pixels[bounds.centerY * image.width + bounds.left]
        if (ref and 0x00c0c0c0 != 0) return bounds
        fun isMargin(x: Int): Boolean {
            var different = 0
            for (i in 1..32) {
                val y = bounds.top + bounds.height * i / 33
                val color = image.pixels[y * image.width + x]
                if (color != ref && ++different > 4) return false
            }
            return true
        }
        var left = bounds.left
        var right = bounds.right
        while (left < bounds.centerX && isMargin(left)) left++
        while (right > bounds.centerX && isMargin(right - 1)) right--
        val l = left - bounds.left
        val r = bounds.right - right
        if (minOf(l, r) < bounds.width / 8 || kotlin.math.abs(l - r) > bounds.width / 40 ||
            right - left !in maxOf(240, bounds.height / 3)..bounds.height) return bounds
        return bounds.copy(left = left, right = right)
    }

    suspend fun refine(image: ArgbImage, bounds: PixelBox, lines: List<DetectorLineHint>,
               valid: () -> Boolean): List<DetectorLineHint> {
        if (lines.isEmpty() || lines.size > 80 || lines.any { it.glowInput != null }) return lines
        val frame = bounds.intersect(PixelBox(0, 0, image.width, image.height)) ?: return lines
        val area = pageBounds(image, frame)
        val short = minOf(area.width, area.height)
        if (short < 240 || lines.none { it.bounds.height >= short / 16 }) return lines
        val step = maxOf(1, (short + 959) / 960, (maxOf(area.width, area.height) + 1599) / 1600)
        val w = area.width / step
        val h = area.height / step
        val d = (minOf(w, h) * 0.015f).roundToInt().coerceIn(4, 15)
        val diag = (d * 0.707f).roundToInt()
        val mask = ByteArray(w * h)
        val stride = image.width
        val offsets = intArrayOf(d, d * stride, diag * (stride - 1), diag * (stride + 1))
        fun floorChannel(index: Int): Int {
            val v = image.pixels[index]
            return minOf(v and 255, (v ushr 8) and 255, (v ushr 16) and 255)
        }
        for (y in d until h - d) {
            if (y % 32 == 0) checkOcrFrame(valid)
            var i = (area.top + y * step) * stride + area.left + d * step
            for (x in d until w - d) {
                if (floorChannel(i) >= 242) {
                    for (offset in offsets) {
                        if (floorChannel(i - offset * step) <= 228 && floorChannel(i + offset * step) <= 228) {
                            mask[y * w + x] = 1
                            break
                        }
                    }
                }
                i += step
            }
        }
        val strokes = strokes(mask, w, d, valid) ?: return lines
        val result = lines.toMutableList()
        val gap = (d * 1.25f).roundToInt()
        var changes = 0
        while (strokes.isNotEmpty() && changes < 3) {
            checkOcrFrame(valid)
            val cluster = mutableListOf(strokes.removeAt(strokes.lastIndex))
            var cursor = 0
            while (cursor < cluster.size) {
                val neighbor = cluster[cursor++].box.expand(gap, gap)
                for (index in strokes.indices.reversed()) {
                    if (neighbor.intersect(strokes[index].box) != null) cluster.add(strokes.removeAt(index))
                }
            }
            if (cluster.size !in 4..18) continue
            val b = cluster.map { it.box }.reduce(PixelBox::union)
            if (b.height !in d * 6..d * 23 || b.width !in d * 10..d * 35 ||
                b.width.toFloat() / b.height !in 1.1f..2.8f ||
                cluster.sumOf { it.points.size }.toFloat() / (b.width * b.height) !in 0.065f..0.28f) continue
            val pad = (d * 0.7f).roundToInt()
            val patch = b.expand(pad, pad)
            val box = PixelBox(area.left + patch.left * step, area.top + patch.top * step,
                area.left + patch.right * step, area.top + patch.bottom * step)
            val overlapping = result.filter { it.bounds.intersect(box) != null }
            val hits = overlapping.filter {
                val r = it.bounds.intersect(box) ?: return@filter false
                val covered = r.width.toLong() * r.height
                val original = it.bounds.width.toLong() * it.bounds.height
                val candidate = box.width.toLong() * box.height
                covered >= original * 0.78 || (covered >= candidate * 0.90 && original <= candidate * 1.6)
            }
            // DBNet normally supplies a probability mask. Keep it and the raw box for
            // the first pass. Never delete neighboring lines to make a candidate fit.
            val anchor = hits.singleOrNull() ?: if (overlapping.isEmpty() &&
                result.size == lines.size && crossesRule(image, box, area)) {
                DetectorLineHint(box, supplementalGlow = true)
            } else continue
            if (anchor.glowInput != null || anchor.bubbleId != null) continue
            val complete = !anchor.supplementalGlow && anchor.bounds.width >= box.width * 0.65f
            val broken = anchor.supplementalGlow || !complete && anchor.bounds.width < box.width * 0.55f &&
                crossesRule(image, box, area)
            if (!broken && !complete) continue
            val mark = cluster.firstOrNull {
                val r = it.box
                r.right >= b.right - d / 2 && r.top < b.top + b.height / 5 &&
                    r.height in b.height / 4..b.height / 2 && r.width < b.width / 4
            }?.box
            if (complete && mark == null) continue
            val ink = IntArray(patch.width * patch.height) { -1 }
            for (stroke in cluster) for (p in stroke.points) {
                ink[(p / w - patch.top) * patch.width + p % w - patch.left] = 0xff000000.toInt()
            }
            val binary = ArgbImage(patch.width, patch.height, ink)
            val prepared = if (mark == null) thicken(binary) else separateMark(binary, mark.left - patch.left - pad, pad)
            val doubleBar = mark != null && cluster.any {
                val r = it.box
                r.left - b.left in b.width / 5..b.width / 3 && r.right < b.centerX &&
                    r.height > b.height / 2 && r.width < r.height * 0.65f && doubleArm(it.points, w, r)
            }
            if (anchor.supplementalGlow) result.add(anchor)
            val index = result.indexOf(anchor)
            result[index] = anchor.copy(glowBounds = box, glowInput = prepared,
                doubleVowelArm = doubleBar, joinedFragments = broken)
            changes++
        }
        return result
    }

    // Keep raw coordinates and detector masks when the fallback fails. A partial
    // detector mask cannot be used as an erase mask for a larger, recovered glyph.
    fun resolvedLines(lines: List<DetectorLineHint>, texts: List<String>): List<DetectorLineHint> =
        if (lines.none { it.glowBounds != null }) lines else lines.mapIndexed { i, line ->
            val box = line.glowBounds
            val text = texts[i]
            if (box != null && text.length in 2..6 && text.count { it in '가'..'힣' } >= 2 &&
                text.all { it in '가'..'힣' || it in "!?…~ " }) {
                line.copy(bounds = box, glyphMask = null, glowInput = null)
            } else line
        }

    private suspend fun strokes(mask: ByteArray, width: Int, d: Int, valid: () -> Boolean): MutableList<Stroke>? {
        val result = mutableListOf<Stroke>()
        val queue = IntArray(minOf(mask.size, 32768))
        val neighbors = intArrayOf(-1, 1, -width, width, -width-1, -width+1, width-1, width+1)
        for (start in mask.indices) {
            if (start % 32768 == 0) checkOcrFrame(valid)
            if (mask[start].toInt() == 0) continue
            var size = 1
            var pos = 0
            queue[0] = start
            mask[start] = 0
            var left = start % width
            var right = left
            val top = start / width
            var bottom = top
            while (pos < size) {
                val p = queue[pos++]
                left = minOf(left, p % width)
                right = maxOf(right, p % width)
                bottom = maxOf(bottom, p / width)
                for (offset in neighbors) {
                    val n = p + offset
                    if (mask[n].toInt() == 0) continue
                    if (size == queue.size) return null
                    mask[n] = 0
                    queue[size++] = n
                }
            }
            if (size < d * d * 1.2f) continue
            val b = PixelBox(left, top, right + 1, bottom + 1)
            if (b.height > d * 17 || b.width > d * 18) continue
            // Reject long diagonal highlights following hair or the frame border.
            if (b.height > b.width && b.height > 5 * d && size < b.width * b.height * 0.15f) {
                val band = (0 until size).count {
                    val p = queue[it]
                    kotlin.math.abs((p % width - left).toFloat() / b.width +
                        (p / width - top).toFloat() / b.height - 1f) < 0.25f
                }
                if (band > size * 0.8f) continue
            }
            result.add(Stroke(b, queue.copyOf(size)))
            if (result.size > 96) return null
        }
        return result
    }

    private fun crossesRule(image: ArgbImage, b: PixelBox, area: PixelBox): Boolean {
        val band = b.expand(b.width / 3, 0).intersect(area) ?: return false
        for (y in b.top + b.height / 6 until b.bottom - b.height / 6) {
            // Require the same thin rule to emerge on both sides of the lettering.
            val offset = maxOf(2, b.height / 16) * image.width
            fun visible(start: Int, end: Int): Boolean {
                if (end - start < b.width / 8) return false
                var count = 0
                for (x in start until end) {
                    val i = y * image.width + x
                    if (image.pixels[i] and 0x00c0c0c0 == 0 &&
                        image.pixels[i - offset] and 0x00c0c0c0 != 0 &&
                        image.pixels[i + offset] and 0x00c0c0c0 != 0) count++
                }
                return count >= (end - start) * 0.75f
            }
            if (visible(band.left, b.left) && visible(b.right, band.right)) return true
        }
        return false
    }

    private fun thicken(src: ArgbImage): ArgbImage {
        val out = src.pixels.copyOf()
        for (i in src.pixels.indices) if (src.pixels[i] != -1) {
            for (dy in -1..1) for (dx in -1..1) out[i + dy * src.width + dx] = src.pixels[i]
        }
        return ArgbImage(src.width, src.height, out)
    }

    // Give a high, overlapping punctuation glyph its own horizontal CTC interval.
    private fun separateMark(src: ArgbImage, cut: Int, pad: Int): ArgbImage {
        val h = src.height
        val bottom = (h * 0.64f).roundToInt()
        val mark = src.crop(PixelBox(cut, 0, src.width - pad, bottom))
        val resized = KoreanSfxPreprocessor.resizeBilinear(mark, (h * 0.375f).roundToInt(), (h * 0.71f).roundToInt())
        val start = cut + 4 * pad
        val w = start + resized.width + pad
        val data = IntArray(w * h) { -1 }
        for (y in 0 until h) {
            val count = if (y < bottom) cut else minOf(src.width, cut + 2 * pad)
            src.pixels.copyInto(data, y * w, y * src.width, y * src.width + count)
        }
        for (y in 0 until resized.height) {
            resized.pixels.copyInto(data, (y + (h * 0.12f).roundToInt()) * w + start,
                y * resized.width, (y + 1) * resized.width)
        }
        return ArgbImage(w, h, data)
    }

    internal fun doubleArm(points: IntArray, width: Int, b: PixelBox): Boolean {
        val low = IntArray(b.height) { width }
        val high = IntArray(b.height) { -1 }
        for (p in points) {
            val y = p / width - b.top
            low[y] = minOf(low[y], p % width)
            high[y] = maxOf(high[y], p % width)
        }
        val runs = mutableListOf<IntRange>()
        var start = -1
        for (y in 0..b.height) {
            if (y < b.height && high[y] - low[y] >= b.height * 0.18f) {
                if (start == -1) start = y
            } else if (start >= 0) {
                if (y - start >= b.height * 0.065f) runs.add(start until y)
                start = -1
            }
        }
        if (runs.size != 2 || runs[0].first < b.height * 0.08 || runs[1].last > b.height * 0.82 ||
            runs[1].first - runs[0].last < b.height * 0.05) return false
        return (1 until b.height).all { kotlin.math.abs(low[it] - low[it-1]) <= maxOf(3, b.height / 12) }
    }

    fun restoreVowel(text: String, twoArms: Boolean): String {
        if (!twoArms || text.length !in 2..3 || text[0] !in '가'..'힣' || text[1] !in '가'..'힣' ||
            (text.length == 3 && text.last() !in "!?")) return text
        // Unicode Hangul composition: 21 medial vowels, 28 trailing consonants.
        // Only a leading syllable with medial ㅏ and no coda can become ㅑ.
        if ((text.first() - '가') % (21 * 28) != 0) return text
        return (text.first() + 2 * 28) + text.drop(1)
    }
}
