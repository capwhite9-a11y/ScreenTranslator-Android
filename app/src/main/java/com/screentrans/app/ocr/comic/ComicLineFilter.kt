package com.screentrans.app.ocr.comic

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.DetectorLineHint
import com.screentrans.app.model.Mask2D
import com.screentrans.app.model.PixelBox
import java.lang.Character.UnicodeScript

internal object ComicLineFilter {
    private fun DetectorLineHint.prepared() =
        supplementalGlow || joinedFragments || glowInput != null || glowBounds != null

    // Final CTC confidence only. A high detector score also occurs on ink strokes.
    fun isNoise(line: DetectorLineHint, result: CtcDecodeResult, shortSide: Int): Boolean {
        if (line.prepared() || result.meanConfidence >= 0.60f) return false
        val text = result.text.trim()
        if (text.isEmpty() || text.length > 4) return false
        val box = line.bounds
        val a = minOf(box.width, box.height)
        val b = maxOf(box.width, box.height)
        val tiny = (shortSide * 0.024f).coerceIn(8f, 26f)
        if (!(a <= tiny && b <= tiny * 2 && text.length <= 3) && b < 12f * a) return false
        // Protect short effects, laughter, emphatic punctuation and Latin sound words.
        if (text.any { it in "!?！？…‥〜～♪♫" || it.isSurrogate() } || "..." in text) return false
        if (text.count { it.isLetter() } >= 2 || text.any { it in "ー・☆★♡♥" }) return false
        return text.none {
            when (UnicodeScript.of(it.code)) {
                UnicodeScript.HAN, UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA -> true
                else -> it in '가'..'힣' || it in "ㅋㅎㅠㅜ"
            }
        }
    }

    // DB boxes expand into each other slightly where a column was split.
    // Require one tall segment, avoid stacking independent square effects.
    fun joinColumns(lines: List<DetectorLineHint>, frame: ComicRetryFrame): List<DetectorLineHint> {
        if (lines.size < 2) return lines
        val order = lines.indices.filter { !lines[it].prepared() }.sortedBy { lines[it].bounds.top }
        val consumed = BooleanArray(lines.size)
        val out = lines.toMutableList()
        val merged = BooleanArray(lines.size)
        for (start in order) {
            val first = lines[start]
            if (merged[start] || consumed[start] || first.bounds.height < first.bounds.width * 1.8f) continue
            val parts = mutableListOf(start)
            var box = first.bounds
            for (idx in order) {
                if (merged[idx] || consumed[idx] || idx == start || first.bubbleId != lines[idx].bubbleId) continue
                val next = lines[idx].bounds
                if (next.top > box.bottom) break
                if (next.bottom <= box.bottom || next.height < next.width * 0.8f) continue
                val overlap = minOf(box.right, next.right) - maxOf(box.left, next.left)
                if (overlap < maxOf(box.width, next.width) * 0.75f) continue
                val shared = box.bottom - next.top
                if (shared <= 0 || shared > minOf(box.width, next.width, next.height) * 0.5f) continue
                val union = box.union(next)
                if (union.height > 12f * union.width) break
                parts.add(idx)
                box = union
            }
            if (parts.size == 1 || box.height < box.width * 3f || box.width.toLong() * box.height > 1_048_576) continue
            val dst = parts.minOrNull()!!
            val masks = parts.mapNotNull { lines[it].glyphMask }
            if (masks.isNotEmpty() && masks.size != parts.size) continue
            parts.forEach { consumed[it] = it != dst }
            merged[dst] = true
            frame.joinedColumns.add(box)
            val mask = if (masks.isEmpty()) null else unionMask(masks, box)
            out[dst] = first.copy(bounds = box, confidence = parts.maxOf { lines[it].confidence }, glyphMask = mask)
        }
        return out.filterIndexed { i, _ -> !consumed[i] }
    }

    // Tighten only verified paper margins on the recognition copy. The screen
    // coordinates and mask used for erasing and typesetting stay unchanged.
    fun trimPaper(image: ArgbImage, box: PixelBox): PixelBox {
        val inset = box.width / 10
        if (inset < 1) return box
        for (y in box.top until box.bottom) {
            val row = image.width * y
            for (x in 0..inset) {
                val left = image.pixels[row + box.left + x]
                val right = image.pixels[row + box.right - 1 - x]
                for (shift in 0..16 step 8) {
                    if (((left ushr shift) and 255) < 208 || ((right ushr shift) and 255) < 208) return box
                }
            }
        }
        return box.expand(-inset, 0)
    }

    private fun unionMask(masks: List<Mask2D>, box: PixelBox): Mask2D {
        val alpha = ByteArray(box.width * box.height)
        for (mask in masks) {
            val area = mask.bounds.intersect(box) ?: continue
            for (y in area.top until area.bottom) {
                var pos = (y - box.top) * box.width + area.left - box.left
                for (x in area.left until area.right) {
                    alpha[pos] = maxOf(alpha[pos].toInt() and 255, mask.alphaAt(x, y)).toByte()
                    pos++
                }
            }
        }
        return Mask2D(box.left, box.top, box.width, box.height, alpha)
    }

    // Keep the index contract even when a repeated detection spans two batches.
    fun deduplicate(lines: List<DetectorLineHint>, texts: List<String>): List<String> {
        val kept = mutableMapOf<String, MutableList<Int>>()
        val out = texts.toMutableList()
        for (i in lines.indices.sortedByDescending { lines[it].confidence }) {
            val key = texts.getOrNull(i)?.trim().orEmpty()
            if (key.isEmpty()) continue
            val seen = kept.getOrPut(key) { mutableListOf() }
            val a = lines[i].bounds
            val duplicate = seen.any { j ->
                if (lines[i].bubbleId != lines[j].bubbleId) return@any false
                val b = lines[j].bounds
                val common = a.intersect(b) ?: return@any false
                val overlap = common.width.toLong() * common.height
                val union = a.width.toLong() * a.height + b.width.toLong() * b.height - overlap
                overlap >= union * 0.85
            }
            if (duplicate) out[i] = "" else seen.add(i)
        }
        return out
    }
}
