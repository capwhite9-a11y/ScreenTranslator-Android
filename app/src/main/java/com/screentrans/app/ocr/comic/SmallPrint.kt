package com.screentrans.app.ocr.comic

import com.screentrans.app.model.DetectorLineHint
import com.screentrans.app.model.PixelBox
import kotlin.math.ceil

/** Look for small print discarded as fragments by the DBNet component decoder. */
internal object SmallPrint {
    const val SIZE = 896
    const val MAX_LINES = 10

    fun needsDetail(output: DetectorTensorOutput, size: Int): Boolean {
        val prob = output.textMaskProb ?: return false
        if (output.maskWidth != size || output.maskHeight != size || prob.size < size * size) return false
        // Require at least two small, strong text lines at the original scale.
        var anchors = 0
        for (i in 0 until output.count) {
            val w = output.rights[i] - output.lefts[i]
            val h = output.bottoms[i] - output.tops[i]
            if (output.classIds[i] == 0 && output.scores[i] >= .90f &&
                minOf(w, h) in 8f..24f && maxOf(w, h) >= 1.8f * minOf(w, h)) anchors++
        }
        if (anchors < 2) return false
        // Probability outside decoded boxes is evidence of small, disjoint
        // strokes. Don't modify that map: the first pass still needs its masks.
        val covered = BooleanArray(size * size)
        for (i in 0 until output.count) {
            val l = output.lefts[i].toInt().coerceIn(0, size)
            val r = ceil(output.rights[i]).toInt().coerceIn(l, size)
            val t = output.tops[i].toInt().coerceIn(0, size)
            val b = ceil(output.bottoms[i]).toInt().coerceIn(t, size)
            for (y in t until b) covered.fill(true, y * size + l, y * size + r)
        }
        var strokes = 0
        var strong = 0
        for (i in covered.indices) {
            if (covered[i] || prob[i] <= .30f || !prob[i].isFinite()) continue
            strokes++
            if (prob[i] > .80f) strong++
            if (strokes >= 20 && strong >= 6) return true
        }
        return false
    }

    fun plausible(box: PixelBox, window: DetectionWindow, existing: List<DetectorLineHint>): Boolean {
        val short = minOf(box.width, box.height)
        val long = maxOf(box.width, box.height)
        if (short * window.scale !in 11f..32f || long < short * 1.5f || long > short * 10f) return false
        return existing.none { line ->
            val b = line.bounds
            val overlap = box.intersect(b) ?: return@none false
            val area = minOf(box.width.toLong() * box.height, b.width.toLong() * b.height)
            overlap.width.toLong() * overlap.height >= area * .2
        }
    }

    fun confident(result: CtcDecodeResult): Boolean {
        if (!(result.meanConfidence >= .75f)) return false
        val text = result.text.trim()
        var letters = 0
        for (c in text) when {
            c in '\u3041'..'\u3096' || c in '\u30a1'..'\u30fa' || c in '\u3400'..'\u9fff' -> letters++
            c !in "ー・。、…！？!?「」『』〜～♡♥ " -> return false
        }
        return letters >= 2 && text.any { it != text.first() }
    }
}
