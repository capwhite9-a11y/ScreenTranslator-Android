package com.screentrans.app.ocr.comic

import com.screentrans.app.model.PixelBox
import java.lang.Character.UnicodeScript
import kotlin.math.abs
import kotlin.math.exp

/** Both step indices are inclusive. Scores are averages over the non-blank run. */
data class CtcGlyph(
    val text: String,
    val confidence: Float,
    val top2Margin: Float,
    val startStep: Int,
    val endStep: Int
)

data class CtcDecodeResult(
    val text: String,
    val glyphs: List<CtcGlyph>,
    val meanConfidence: Float,
    val needsEdgeReOcr: Boolean
)

object CtcPostProcessor {
    /** Row-major [timeSteps] x [vocabSize]. The alphabet may include or omit the blank. */
    fun decodeGreedy(
        logits: FloatArray,
        timeSteps: Int,
        vocabSize: Int,
        alphabet: List<String>,
        blankIndex: Int = 0,
        insertKoreanBlankSpaces: Boolean = false,
        isProbabilities: Boolean = false
    ): CtcDecodeResult {
        require(timeSteps.toLong() * vocabSize == logits.size.toLong())
        return decodeBatchItem(logits, 0, timeSteps, vocabSize, alphabet, blankIndex,
            insertKoreanBlankSpaces, isProbabilities)
    }

    // Read one [T,V] region in the shared [B,T,V] result without copying its logits.
    internal fun decodeBatchItem(
        logits: FloatArray, startOffset: Int, timeSteps: Int, vocabSize: Int,
        alphabet: List<String>, blankIndex: Int, insertKoreanBlankSpaces: Boolean, isProbabilities: Boolean
    ): CtcDecodeResult {
        require(blankIndex in 0 until vocabSize)
        require(startOffset >= 0 && timeSteps >= 0 &&
            startOffset + timeSteps.toLong() * vocabSize <= logits.size)
        require(alphabet.size == vocabSize || alphabet.size == vocabSize - 1)

        val glyphs = mutableListOf<CtcGlyph>()
        var label = blankIndex
        var start = 0
        var confidenceSum = 0.0
        var marginSum = 0.0

        fun finishRun(untilStep: Int) {
            if (label == blankIndex) return
            val index = if (alphabet.size < vocabSize && label > blankIndex) label - 1 else label
            val count = untilStep - start
            glyphs += CtcGlyph(
                alphabet[index], (confidenceSum / count).toFloat(), (marginSum / count).toFloat(),
                start, untilStep - 1
            )
        }

        for (step in 0 until timeSteps) {
            val offset = startOffset + step * vocabSize
            // In normalized probability output the blank wins outright above 0.5.
            // Leave a margin for rounding. Ties and raw logits still scan the whole row.
            // An intervening blank must end the run even when the next token repeats.
            if (isProbabilities && logits[offset + blankIndex] in 0.55f..1f) {
                if (label != blankIndex) {
                    finishRun(step)
                    label = blankIndex
                }
                continue
            }
            var winner = 0
            var best = Float.NEGATIVE_INFINITY
            var second = Float.NEGATIVE_INFINITY
            for (i in 0 until vocabSize) {
                val score = logits[offset + i]
                if (score > best) {
                    second = best
                    best = score
                    winner = i
                } else if (score > second) {
                    second = score
                }
            }
            require(best.isFinite()) { "Invalid logits at step $step" }
            if (winner != label) {
                finishRun(step)
                label = winner
                start = step
                confidenceSum = 0.0
                marginSum = 0.0
            }
            if (label == blankIndex) continue

            if (isProbabilities) {
                val top1 = best.coerceIn(0f, 1f).toDouble()
                val top2 = if (second.isFinite()) second.coerceIn(0f, 1f).toDouble() else 0.0
                confidenceSum += top1
                marginSum += (top1 - top2).coerceAtLeast(0.0)
            } else {
                // Subtract the winning logit so its unnormalized softmax weight is exactly 1.
                var sum = 0.0
                for (i in 0 until vocabSize) {
                    sum += exp((logits[offset + i] - best).toDouble())
                }
                confidenceSum += 1.0 / sum
                marginSum += (1.0 - exp((second - best).toDouble())) / sum
            }
        }
        finishRun(timeSteps)
        if (glyphs.isEmpty()) return CtcDecodeResult("", glyphs, 0f, false)

        val text = if (insertKoreanBlankSpaces && glyphs.size > 1) {
            restoreSpaces(glyphs)
        } else {
            glyphs.joinToString("") { it.text }
        }
        fun uncertain(glyph: CtcGlyph) = glyph.confidence < 0.70f || glyph.top2Margin < 0.15f
        return CtcDecodeResult(
            text, glyphs, glyphs.sumOf { it.confidence.toDouble() }.toFloat() / glyphs.size,
            uncertain(glyphs.first()) || uncertain(glyphs.last())
        )
    }

    private fun restoreSpaces(glyphs: List<CtcGlyph>): String {
        // If this line already contains a decoded space, trust the word boundaries
        // supplied by the recognizer. Blank runs inside words are not extra tokens.
        if (glyphs.any { it.text.any(Char::isWhitespace) }) return glyphs.joinToString("") { it.text }
        val gaps = glyphs.zipWithNext { a, b -> (b.startStep - a.endStep - 1).toDouble() }
        val median = median(gaps)
        val mad = median(gaps.map { abs(it - median) })
        val threshold = median + 2.5 * mad
        return buildString {
            append(glyphs.first().text)
            for (i in gaps.indices) {
                val next = glyphs[i + 1].text
                // Short blank runs can simply separate two copies of the same label.
                // Quantized CTC positions can jitter by one step even inside a word.
                if (gaps[i] >= maxOf(3.0, median + 2.0) && gaps[i] > threshold &&
                    isNotEmpty() && next.isNotEmpty()) {
                    val a = codePointBefore(length)
                    val b = next.codePointAt(0)
                    if (Character.isLetterOrDigit(a) && Character.isLetterOrDigit(b) &&
                        (UnicodeScript.of(a) == UnicodeScript.HANGUL || UnicodeScript.of(b) == UnicodeScript.HANGUL)
                    ) {
                        append(' ')
                    }
                }
                append(next)
            }
        }
    }

    private fun median(values: List<Double>): Double {
        val sorted = values.sorted()
        return (sorted[sorted.lastIndex / 2] + sorted[sorted.size / 2]) / 2.0
    }

    private fun Char.isHanOrKana() = when (UnicodeScript.of(code)) {
        UnicodeScript.HAN, UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA -> true
        else -> false
    }

    private fun String.latinCount() = count { UnicodeScript.of(it.code) == UnicodeScript.LATIN }

    internal fun weakMixedColumn(result: CtcDecodeResult, box: PixelBox): Boolean =
        box.height >= 2f * box.width && result.meanConfidence < 0.40f &&
            result.text.any { it.isHanOrKana() } && result.text.latinCount() >= 2

    /** Compare alternatives from the same recognizer only. Keep confident anchors
     * even if the new crop yields a much more confident, but different, short word. */
    internal fun preferRetry(old: CtcDecodeResult, next: CtcDecodeResult): Boolean {
        if (next.text.isBlank() || next.glyphs.isEmpty() || next.meanConfidence < 0.55f) return false
        val a = old.glyphs
        val b = next.glyphs
        if (b.size < a.size || b.size > a.size + 2) return false
        // A sudden switch to mostly Latin letters is not a correction of a
        // Japanese/Chinese phrase. Keep existing acronyms and single-letter edits.
        if (old.text.count { it.isHanOrKana() } >= 2 && old.text.latinCount() == 0) {
            val latin = next.text.latinCount()
            if (latin >= 2 && latin > next.text.count { it.isHanOrKana() }) return false
        }
        // A small crop change can swap the last syllable of an otherwise
        // plausible short token. Require weaker evidence for such substitutions.
        if (a.size == b.size && a.size <= 2 && old.meanConfidence >= 0.70f && old.text != next.text) return false
        if (b.count { it.text.any(Char::isLetterOrDigit) } < a.count { it.text.any(Char::isLetterOrDigit) }) return false
        if (b.size >= 3 && b.all { it.text == b.first().text } && a.any { it.text != b.first().text }) return false
        // At most one missing glyph on either end. Do not permit an inserted or
        // lost glyph in the middle to move a stable character to another position.
        if ((0..minOf(1, b.size - a.size)).none { offset ->
                b.size - a.size - offset <= 1 && a.indices.all { i ->
                    val g = a[i]
                    g.confidence < 0.60f || g.top2Margin < 0.35f || g.text == b[i + offset].text
                }
            }) return false
        fun quality(r: CtcDecodeResult): Float {
            if (r.glyphs.isEmpty()) return 0f
            val first = r.glyphs.first()
            val last = r.glyphs.last()
            return 0.65f * r.meanConfidence + 0.20f * minOf(first.confidence, last.confidence) +
                0.15f * minOf(first.top2Margin, last.top2Margin)
        }
        val added = (b.size - a.size) * 0.03f
        return next.meanConfidence >= old.meanConfidence - 0.04f && quality(next) + added > quality(old) + 0.03f
    }

    /** Small, scale-relative retry. Preserve the original 90-degree orientation
     * and respect the halfway mark in both row and column gaps. */
    internal fun retryCrop(
        box: PixelBox, neighbors: List<PixelBox>, frame: PixelBox,
        preserveVerticalEnds: Boolean = false
    ): PixelBox {
        val short = minOf(box.width, box.height)
        val pad = (short * 0.05f + 0.5f).toInt().coerceIn(1, 16)
        val vertical = box.height > box.width * 1.45f
        val along = if (vertical || box.width > box.height * 1.45f) 2 * pad else pad
        val ideal = if (vertical) box.expand(pad, along) else box.expand(along, pad)
        val safe = computeSafeColumnCrop(box, neighbors, null, frame)
        var crop = safe.intersect(ideal) ?: return box
        for (other in neighbors) {
            if (other.right <= crop.left || other.left >= crop.right) continue
            if (other.bottom <= box.top) crop = crop.copy(top = maxOf(crop.top, box.top - (box.top - other.bottom) / 2))
            if (other.top >= box.bottom) crop = crop.copy(bottom = minOf(crop.bottom, box.bottom + (other.top - box.bottom) / 2))
        }
        if (vertical == (crop.height > crop.width * 1.45f)) return crop
        // At a frame edge or row midpoint a 12x18 column may only grow to
        // 14x20, which would disable rotation. Keep the safe end margin at
        // the original glyph scale. This subset cannot cross a neighbor.
        if (preserveVerticalEnds && vertical && crop.intersect(box) == box) {
            return crop.copy(left = box.left, right = box.right)
        }
        return box
    }

    /** An empty box means there is no safe crop retaining the visible column. */
    fun computeSafeColumnCrop(
        columnBox: PixelBox,
        allColumnBoxes: List<PixelBox>,
        bubbleBounds: PixelBox?,
        frameBounds: PixelBox
    ): PixelBox {
        val empty = PixelBox(0, 0, 0, 0)
        val bounds = frameBounds.intersect(bubbleBounds ?: frameBounds) ?: return empty
        val b = columnBox
        if (b.intersect(bounds) == null) return empty
        val padX = (b.width * 0.55f).toInt().coerceIn(18, 48)
        val padY = (b.width * 1.15f).toInt().coerceIn(28, 64)
        val crop = b.expand(padX, padY).intersect(bounds) ?: return empty
        var left = crop.left
        var right = crop.right
        var top = crop.top
        var bottom = crop.bottom
        for (other in allColumnBoxes) {
            if (other == b || other.isEmpty || other.top >= crop.bottom || other.bottom <= crop.top) continue
            // Round odd gaps inward on both sides, independent of column reading order.
            when {
                other.right <= b.left -> left = maxOf(left, b.left - (b.left - other.right) / 2)
                other.left >= b.right -> right = minOf(right, b.right + (other.left - b.right) / 2)
                other.bottom <= b.top -> top = maxOf(top, other.bottom)
                other.top >= b.bottom -> bottom = minOf(bottom, other.top)
                other.intersect(crop) != null -> return empty
            }
        }
        return PixelBox(left, top, right, bottom)
    }
}
