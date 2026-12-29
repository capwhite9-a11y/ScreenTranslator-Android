package com.screentrans.app.overlay

import com.screentrans.app.model.PixelBox
import java.lang.Character.UnicodeScript
import java.text.BreakIterator
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

data class LayoutBlockInput(
    val id: Int,
    val originalText: String,
    val translatedText: String,
    val anchorBox: PixelBox,
    val backgroundColor: Int,
    val textColor: Int
)

data class PlannedBlockLayout(
    val id: Int,
    val originalText: String,
    val translatedText: String,
    val box: PixelBox,
    val paddingPx: Int,
    val fontSizePx: Float,
    val lines: List<String>,
    val overflowed: Boolean,
    val backgroundColor: Int,
    val textColor: Int
)

object OverlayLayoutPlanner {
    const val MIN_READABLE_DP = 12f
    private const val MAX_FONT_DP = 22f
    private const val COLLISION_PASSES = 4

    fun overflowFooterHeightPx(density: Float): Int =
        ceil(maxOf(22f * density, 22f)).toInt()

    /** [measureWidth] and [lineHeight] must use the same font metrics as the renderer. */
    fun plan(
        blocks: List<LayoutBlockInput>,
        safeBounds: PixelBox,
        density: Float,
        measureWidth: (String, Float) -> Float,
        lineHeight: (Float) -> Float = { it * 1.25f }
    ): List<PlannedBlockLayout> {
        if (safeBounds.isEmpty) return emptyList()
        val minFont = maxOf(MIN_READABLE_DP * density, MIN_READABLE_DP)
        val maxFont = maxOf(MAX_FONT_DP * density, minFont)
        val padding = minOf(ceil(4f * density).toInt(), (safeBounds.width - 1) / 2, (safeBounds.height - 1) / 2)
        val blocksWithText = blocks.filter { it.translatedText.isNotBlank() }
        val layouts = blocksWithText.map { block ->
            val paragraphs = tokenize(block.translatedText)
            val widthsAtMin = mutableMapOf<String, Float>()
            fun measureAtMin(value: String): Float = widthsAtMin.getOrPut(value) { measureWidth(value, minFont) }

            fun fittingLines(
                size: Float, width: Int, height: Int, emergencyBreak: Boolean = false
            ): List<String>? {
                val capacity = lineCapacity(height, padding, lineHeight(size))
                val availableWidth = (width - 2 * padding).toFloat()
                if (capacity == 0 || availableWidth <= 0f) return null
                val measure: (String) -> Float = if (size == minFont) ::measureAtMin else { value ->
                    measureWidth(value, size)
                }
                val lines = wrap(paragraphs, availableWidth, measure, emergencyBreak).take(capacity + 1).toList()
                return lines.takeIf { it.size <= capacity && it.all { line -> measure(line) <= availableWidth } }
            }

            fun layout(box: PixelBox, size: Float, lines: List<String>, overflowed: Boolean = false) =
                PlannedBlockLayout(
                    block.id, block.originalText, block.translatedText, box, padding, size, lines,
                    overflowed, block.backgroundColor, block.textColor
                )

            val anchor = block.anchorBox.clampTo(safeBounds)
            fittingLines(minFont, anchor.width, anchor.height)?.let { minLines ->
                var bestSize = minFont
                var bestLines = minLines
                val maxLines = fittingLines(maxFont, anchor.width, anchor.height)
                if (maxLines != null) return@map layout(anchor, maxFont, maxLines)
                var upper = maxFont
                repeat(6) {
                    val candidate = (bestSize + upper) / 2f
                    val lines = fittingLines(candidate, anchor.width, anchor.height)
                    if (lines == null) upper = candidate else {
                        bestSize = candidate
                        bestLines = lines
                    }
                }
                return@map layout(anchor, bestSize, bestLines)
            }

            val safeTextWidth = (safeBounds.width - 2 * padding).toFloat()
            var longestWordWidth = 0f
            var textAdvance = 0.0
            for (paragraph in paragraphs) for (token in paragraph) {
                val tokenWidth = measureAtMin(token.text)
                textAdvance += tokenWidth
                if (token.isWord) longestWordWidth = maxOf(longestWordWidth, tokenWidth)
            }
            val minLineHeight = lineHeight(minFont)
            val comfortableWidth = sqrt(textAdvance * minLineHeight * 2.6).toFloat()
            var width = maxOf(
                anchor.width,
                ceil(96f * density).toInt(),
                ceil(maxOf(comfortableWidth, longestWordWidth).coerceAtMost(safeTextWidth)).toInt() + 2 * padding
            ).coerceAtMost(safeBounds.width)
            while (width < safeBounds.width) {
                fittingLines(minFont, width, safeBounds.height)?.let { lines ->
                    val height = ceil(lines.size * minLineHeight).toInt() + 2 * padding
                    return@map layout(centeredBox(block.anchorBox, width, height, safeBounds), minFont, lines)
                }
                width = maxOf(width + 1, ceil(width * 1.35f).toInt()).coerceAtMost(safeBounds.width)
            }
            // Only the widest possible frame is allowed to break an overlong word.
            fittingLines(minFont, width, safeBounds.height, emergencyBreak = true)?.let { lines ->
                val height = ceil(lines.size * minLineHeight).toInt() + 2 * padding
                return@map layout(centeredBox(block.anchorBox, width, height, safeBounds), minFont, lines)
            }

            val footerHeight = overflowFooterHeightPx(density)
            // Once full text is out of reach, leave space for nearby blocks and offer a short preview.
            val previewCapacity = minOf(6, lineCapacity(safeBounds.height - footerHeight, padding, minLineHeight))
            val preview = wrap(paragraphs, safeTextWidth, ::measureAtMin, emergencyBreak = true)
                .take(previewCapacity).takeWhile { measureAtMin(it) <= safeTextWidth }.toList()
            val previewHeight = (ceil(preview.size * minLineHeight).toInt() + 2 * padding + footerHeight)
                .coerceAtMost(safeBounds.height)
            val previewBox = centeredBox(block.anchorBox, width, previewHeight, safeBounds)
            layout(previewBox, minFont, preview, overflowed = true)
        }
        return avoidCollisions(layouts, safeBounds)
    }

    /** Call with the screen's maximum content width to enable the emergency split. */
    fun wrapTextNoMidWordBreak(text: String, maxWidthPx: Float, measureWidth: (String) -> Float): List<String> =
        wrap(tokenize(text), maxWidthPx, measureWidth, emergencyBreak = true).toList()

    private data class Token(val text: String, val isWord: Boolean, val isSpace: Boolean)

    private fun graphemes(text: String): Sequence<String> = sequence {
        val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
        iterator.setText(text)
        var start = iterator.first()
        var end = iterator.next()
        while (end != BreakIterator.DONE) {
            yield(text.substring(start, end))
            start = end
            end = iterator.next()
        }
    }

    private fun tokenize(text: String): List<List<Token>> = text.lineSequence().map { paragraph ->
        buildList {
            val run = StringBuilder()
            var runIsWord = false
            fun flush() {
                if (run.isNotEmpty()) {
                    add(Token(run.toString(), isWord = runIsWord, isSpace = !runIsWord))
                    run.clear()
                }
            }
            for (cluster in graphemes(paragraph)) {
                val cp = cluster.codePointAt(0)
                val isSpace = Character.isWhitespace(cp) || Character.isSpaceChar(cp)
                val isWord = Character.isDigit(cp) ||
                    (UnicodeScript.of(cp) == UnicodeScript.LATIN && Character.isLetter(cp)) ||
                    cp == '-'.code || cp == '‐'.code || cp == '‑'.code || cp == '－'.code ||
                    cp == '\''.code || cp == '’'.code || cp == 'ʼ'.code
                if (!isSpace && !isWord) {
                    flush()
                    add(Token(cluster, isWord = false, isSpace = false))
                } else {
                    if (runIsWord != isWord) flush()
                    runIsWord = isWord
                    run.append(cluster)
                }
            }
            flush()
        }
    }.toList()

    private fun wrap(
        paragraphs: List<List<Token>>,
        width: Float,
        measure: (String) -> Float,
        emergencyBreak: Boolean
    ): Sequence<String> = sequence {
        for (paragraph in paragraphs) {
            var line = ""
            var space = ""
            for (token in paragraph) {
                if (token.isSpace) {
                    if (line.isNotEmpty()) space = token.text
                    continue
                }
                val candidate = line + space + token.text
                if (measure(candidate) <= width) {
                    line = candidate
                } else {
                    if (line.isNotEmpty()) yield(line)
                    line = ""
                    if (emergencyBreak && token.isWord && measure(token.text) > width) {
                        for (cluster in graphemes(token.text)) {
                            if (line.isNotEmpty() && measure(line + cluster) > width) {
                                yield(line)
                                line = ""
                            }
                            line += cluster
                        }
                    } else {
                        line = token.text
                    }
                }
                space = ""
            }
            yield(line)
        }
    }

    private fun lineCapacity(height: Int, padding: Int, lineHeight: Float): Int =
        floor((height - 2 * padding) / lineHeight).toInt().coerceAtLeast(0)

    private fun centeredBox(anchor: PixelBox, width: Int, height: Int, bounds: PixelBox): PixelBox {
        val left = anchor.centerX - width / 2
        val top = anchor.centerY - height / 2
        return PixelBox(left, top, left + width, top + height).clampTo(bounds)
    }

    private fun avoidCollisions(layouts: List<PlannedBlockLayout>, bounds: PixelBox): List<PlannedBlockLayout> {
        val boxes = layouts.map { it.box }.toMutableList()
        fun overlap(a: PixelBox, b: PixelBox): Long = a.intersect(b)?.let { it.width.toLong() * it.height } ?: 0L
        repeat(COLLISION_PASSES) {
            var changed = false
            for (i in boxes.indices) for (j in i + 1 until boxes.size) {
                val a = boxes[i]
                val b = boxes[j]
                if (a.intersect(b) == null) continue

                fun score(first: PixelBox, second: PixelBox): Long {
                    var area = overlap(first, second)
                    for (k in boxes.indices) {
                        if (k == i || k == j) continue
                        area += overlap(first, boxes[k]) + overlap(second, boxes[k])
                    }
                    return area
                }

                var bestArea = score(a, b)
                var bestDistance = 0
                var bestLargestMove = 0
                var bestA = a
                var bestB = b
                fun tryAxis(horizontal: Boolean, direction: Int) {
                    val need: Int
                    val roomA: Int
                    val roomB: Int
                    if (horizontal && direction < 0) {
                        need = a.right - b.left
                        roomA = a.left - bounds.left
                        roomB = bounds.right - b.right
                    } else if (horizontal) {
                        need = b.right - a.left
                        roomA = bounds.right - a.right
                        roomB = b.left - bounds.left
                    } else if (direction < 0) {
                        need = a.bottom - b.top
                        roomA = a.top - bounds.top
                        roomB = bounds.bottom - b.bottom
                    } else {
                        need = b.bottom - a.top
                        roomA = bounds.bottom - a.bottom
                        roomB = b.top - bounds.top
                    }
                    val distance = minOf(need, roomA + roomB)
                    if (distance == 0) return
                    val minMoveA = maxOf(0, distance - roomB)
                    val maxMoveA = minOf(roomA, distance)
                    for (moveA in setOf((distance / 2).coerceIn(minMoveA, maxMoveA), minMoveA, maxMoveA)) {
                        val moveB = distance - moveA
                        val movedA = shift(a, moveA * direction, horizontal)
                        val movedB = shift(b, -moveB * direction, horizontal)
                        val area = score(movedA, movedB)
                        val largestMove = maxOf(moveA, moveB)
                        if (area < bestArea || area == bestArea && (distance < bestDistance ||
                                distance == bestDistance && largestMove < bestLargestMove)) {
                            bestArea = area
                            bestDistance = distance
                            bestLargestMove = largestMove
                            bestA = movedA
                            bestB = movedB
                        }
                    }
                }
                tryAxis(false, if (a.centerY <= b.centerY) -1 else 1)
                tryAxis(false, if (a.centerY <= b.centerY) 1 else -1)
                tryAxis(true, if (a.centerX <= b.centerX) -1 else 1)
                tryAxis(true, if (a.centerX <= b.centerX) 1 else -1)
                if (bestDistance != 0) {
                    boxes[i] = bestA
                    boxes[j] = bestB
                    changed = true
                }
            }
            if (!changed) return layouts.mapIndexed { i, layout -> layout.copy(box = boxes[i]) }
        }
        return layouts.mapIndexed { i, layout -> layout.copy(box = boxes[i]) }
    }

    private fun shift(box: PixelBox, delta: Int, horizontal: Boolean): PixelBox =
        if (horizontal) PixelBox(box.left + delta, box.top, box.right + delta, box.bottom)
        else PixelBox(box.left, box.top + delta, box.right, box.bottom + delta)
}
