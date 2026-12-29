package com.screentrans.app.ocr

import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.OcrTextBlock
import com.screentrans.app.model.PixelBox
import java.lang.Character.UnicodeScript
import kotlin.math.abs

enum class TextOrientation { HORIZONTAL, VERTICAL }

data class OcrRawItem(val id: Int, val text: String, val box: PixelBox, val lineCount: Int = 1)

data class MergedTextGroup(
    val id: Int,
    val text: String,
    val box: PixelBox,
    val lineCount: Int,
    val orientation: TextOrientation,
    val sourceIds: List<Int>
)

object TextBlockMerger {
    private val itemOrder = compareBy<OcrRawItem>({ it.box.top }, { it.box.left }, { it.id })
    private val groupOrder = compareBy<MergedTextGroup>({ it.box.top }, { it.box.left }, { it.id })
    private val columnOrder = compareByDescending<VerticalColumn> { it.box.centerX }
        .thenBy { it.box.top }.thenByDescending { it.box.right }.thenBy { it.parts.first().id }

    fun merge(
        blocks: List<OcrTextBlock>,
        screenWidth: Int,
        screenHeight: Int,
        script: OcrScript = OcrScript.JAPANESE
    ): List<OcrTextBlock> {
        val originals = blocks.associateBy { it.id }
        val items = blocks.map {
            OcrRawItem(it.id, it.text, PixelBox.fromAndroidRect(it.boundingBox), it.lineCount)
        }
        return mergeBoxes(items, screenWidth, screenHeight, script).map { group ->
            originals.getValue(group.id).copy(
                text = group.text,
                boundingBox = group.box.toAndroidRect(),
                lineCount = group.lineCount
            )
        }
    }

    fun mergeBoxes(
        items: List<OcrRawItem>,
        screenWidth: Int,
        screenHeight: Int,
        script: OcrScript = OcrScript.JAPANESE
    ): List<MergedTextGroup> {
        if (screenWidth <= 0 || screenHeight <= 0) return emptyList()
        val screen = PixelBox(0, 0, screenWidth, screenHeight)
        val sorted = items.mapNotNull { item ->
            val box = item.box.intersect(screen) ?: return@mapNotNull null
            if (box.width < 4 || box.height < 6 || item.text.isBlank()) return@mapNotNull null
            item.copy(box = box, lineCount = item.lineCount.coerceAtLeast(1))
        }.sortedWith(itemOrder)

        if (script != OcrScript.JAPANESE && script != OcrScript.CHINESE) {
            return mergeHorizontal(sorted, screenWidth).sortedWith(groupOrder)
        }

        val verticalSet = sorted.filter(::isVerticalSeed).toMutableSet()
        // 迭代吸收同竖列中紧随其后的短片段（如竖排中的连续英文词 OK -> System）。
        var expanded = true
        while (expanded) {
            expanded = false
            for (item in sorted) {
                if (item !in verticalSet && isVerticalSlice(item, verticalSet)) {
                    verticalSet.add(item)
                    expanded = true
                }
            }
        }
        val (vertical, horizontal) = sorted.partition { it in verticalSet }
        return sortPage(mergeVertical(vertical, screenWidth), mergeHorizontal(horizontal, screenWidth))
    }

    internal fun hasVerticalAspect(width: Int, height: Int): Boolean = width > 0 && height >= 1.35 * width

    private fun isVerticalSeed(item: OcrRawItem): Boolean {
        val box = item.box
        if (!hasVerticalAspect(box.width, box.height)) return false
        // A tall block may already contain multiple short horizontal lines.
        if (item.lineCount > 1 && box.width >= 1.5 * box.height / item.lineCount) return false
        return item.text.codePoints().anyMatch(::isCjk)
    }

    private fun isVerticalSlice(item: OcrRawItem, seeds: Set<OcrRawItem>): Boolean {
        val box = item.box
        // A single glyph or compact Latin token needs a nearby, confirmed vertical column.
        if (item.lineCount != 1 || box.width > 1.15 * box.height || item.text.trim().any(Char::isWhitespace)) {
            return false
        }
        return seeds.any { seed ->
            val a = seed.box
            val continuesColumn = if (box.top < a.top) {
                continuationCost(box, a) != null
            } else {
                continuationCost(a, box) != null
            }
            continuesColumn || (
                similarWidth(a, box, 1.8) && horizontalOverlap(a, box) <= 0 &&
                    horizontalGap(a, box) <= averageWidth(a, box) &&
                    verticalOverlap(a, box) >= 0.5 * minOf(a.height, box.height)
                )
        }
    }

    private fun mergeVertical(items: List<OcrRawItem>, screenWidth: Int): List<MergedTextGroup> {
        val columns = mutableListOf<VerticalColumn>()
        for (item in items) {
            val column = bestMatch(columns) { it.matchCost(item.box) }
            if (column == null) columns.add(VerticalColumn(item)) else column.append(item)
        }

        val bubbles = mutableListOf<VerticalBubble>()
        for (column in columns.sortedWith(columnOrder)) {
            val bubble = bestMatch(bubbles) { it.matchCost(column.box, screenWidth) }
            if (bubble == null) bubbles.add(VerticalBubble(column)) else bubble.append(column)
        }
        return bubbles.map { it.toGroup() }
    }

    private class VerticalColumn(first: OcrRawItem) {
        val parts = mutableListOf(first)
        var box = first.box
            private set

        fun matchCost(next: PixelBox): Double? {
            if (!sameColumnWidth(parts.first().box, next)) return null
            return continuationCost(parts.last().box, next)
        }

        fun append(item: OcrRawItem) {
            parts.add(item)
            box = box.union(item.box)
        }
    }

    private fun sameColumnWidth(a: PixelBox, b: PixelBox): Boolean =
        similarWidth(a, b, 1.8) && horizontalOverlap(a, b) >= 0.5 * minOf(a.width, b.width)

    private fun continuationCost(upper: PixelBox, lower: PixelBox): Double? {
        if (!sameColumnWidth(upper, lower)) return null
        val glyphWidth = averageWidth(upper, lower)
        val gap = lower.top - upper.bottom
        if (gap < -0.25 * minOf(upper.height, lower.height) || gap > 1.2 * glyphWidth) return null
        return (abs(gap) + abs(upper.centerX - lower.centerX)) / glyphWidth
    }

    private class VerticalBubble(first: VerticalColumn) {
        private val columns = mutableListOf(first)
        private var box = first.box
        private var totalColumnWidth = first.box.width.toDouble()

        fun matchCost(next: PixelBox, screenWidth: Int): Double? {
            val adjacent = columns.last().box
            val anchor = columns.first().box
            if (!similarWidth(adjacent, next, 2.2) || !similarWidth(anchor, next, 2.2)) return null
            if (horizontalOverlap(adjacent, next) > 0.3 * minOf(adjacent.width, next.width)) return null
            if (!alignedInBubble(adjacent, next) || !alignedInBubble(anchor, next)) return null

            val gap = horizontalGap(adjacent, next)
            val glyphWidth = averageWidth(adjacent, next)
            val maxGap = minOf(maxOf(1.35 * glyphWidth, 0.03 * screenWidth), 1.55 * glyphWidth)
            // Bound the screen-relative tolerance so tiny text does not bridge panel gutters.
            if (gap > maxGap) return null

            val meanColumnWidth = (totalColumnWidth + next.width) / (columns.size + 1)
            if (box.union(next).width > minOf(0.42 * screenWidth, 13.0 * meanColumnWidth)) return null
            val offset = minOf(abs(adjacent.top - next.top), abs(adjacent.centerY - next.centerY))
            return (gap + 0.5 * offset) / glyphWidth
        }

        fun append(column: VerticalColumn) {
            columns.add(column)
            box = box.union(column.box)
            totalColumnWidth += column.box.width
        }

        fun toGroup(): MergedTextGroup =
            mergedGroup(columns.flatMap { it.parts }, box, columns.size, TextOrientation.VERTICAL)
    }

    private fun alignedInBubble(a: PixelBox, b: PixelBox): Boolean {
        val minHeight = minOf(a.height, b.height)
        val glyphWidth = averageWidth(a, b)
        val overlap = verticalOverlap(a, b)
        val centersClose = abs(a.centerY - b.centerY) <= maxOf(1.4 * glyphWidth, 0.3 * minHeight)
        if (centersClose) return true
        val edgeOffset = minOf(abs(a.top - b.top), abs(a.bottom - b.bottom))
        // Modest overlap alone can come from two bubbles staggered into different rows.
        return overlap >= 0.35 * minHeight && (overlap >= 0.65 * minHeight || edgeOffset <= 2 * glyphWidth)
    }

    private fun sortPage(
        vertical: List<MergedTextGroup>,
        horizontal: List<MergedTextGroup>
    ): List<MergedTextGroup> {
        val bands = mutableListOf<MutableList<MergedTextGroup>>()
        for (bubble in vertical.sortedWith(groupOrder)) {
            val band = bands.lastOrNull()
            if (band != null && inSameBand(band.first(), bubble)) band.add(bubble)
            else bands.add(mutableListOf(bubble))
        }
        // Interleave each vertical band with horizontal paragraphs by its topmost box.
        val sections: List<List<MergedTextGroup>> = bands + horizontal.map { listOf(it) }
        return sections.sortedWith { a, b -> groupOrder.compare(a.first(), b.first()) }.flatMap { section ->
            section.sortedWith(compareByDescending<MergedTextGroup> { it.box.centerX }.then(groupOrder))
        }
    }

    private fun inSameBand(a: MergedTextGroup, b: MergedTextGroup): Boolean {
        val smallerHeight = minOf(a.box.height, b.box.height)
        val glyphWidth = minOf(a.box.width.toDouble() / a.lineCount, b.box.width.toDouble() / b.lineCount)
        val offset = minOf(abs(a.box.top - b.box.top), abs(a.box.centerY - b.box.centerY))
        return verticalOverlap(a.box, b.box) >= 0.45 * smallerHeight &&
            offset <= maxOf(0.5 * smallerHeight, 1.5 * glyphWidth)
    }

    private fun mergeHorizontal(items: List<OcrRawItem>, screenWidth: Int): List<MergedTextGroup> {
        val paragraphs = mutableListOf<Paragraph>()
        for (item in items) {
            // Search all paragraph tails so gaps between columns do not disrupt row matching.
            val paragraph = bestMatch(paragraphs) { it.matchCost(item, screenWidth) }
            if (paragraph == null) paragraphs.add(Paragraph(item)) else paragraph.append(item)
        }
        return paragraphs.map { it.toGroup() }
    }

    private class Paragraph(first: OcrRawItem) {
        private val parts = mutableListOf(first)
        private var bounds = first.box
        private var widest = bounds.width
        private var lineCount = first.lineCount

        fun matchCost(next: OcrRawItem, screenWidth: Int): Double? {
            val last = parts.last()
            val a = last.box
            val b = next.box
            val h1 = a.height.toDouble() / last.lineCount
            val h2 = b.height.toDouble() / next.lineCount
            val height = minOf(h1, h2)
            if (maxOf(h1, h2) > 1.65 * height) return null

            val gap = b.top - a.bottom
            val shortLabels = maxOf(a.width, b.width) <= 3.5 * height
            val maxGap = height * (if (shortLabels) 0.45 else 0.85)
            if (gap < -0.2 * height || gap > maxGap) return null

            val overlap = horizontalOverlap(a, b)
            val leftOffset = abs(a.left - b.left)
            if (overlap <= 0) return null
            if (overlap < 0.6 * minOf(a.width, b.width) && leftOffset > 0.6 * height) return null

            val unionWidth = bounds.union(b).width
            val maxWidth = maxOf(widest, b.width)
            if (unionWidth - maxWidth > minOf(0.25 * maxWidth, 0.06 * screenWidth)) return null

            val offset = minOf(leftOffset, abs(a.centerX - b.centerX))
            if (offset > maxOf(1.5 * height, 0.25 * maxWidth)) return null
            return (abs(gap) + 0.5 * offset) / height
        }

        fun append(item: OcrRawItem) {
            parts.add(item)
            bounds = bounds.union(item.box)
            widest = maxOf(widest, item.box.width)
            lineCount += item.lineCount
        }

        fun toGroup(): MergedTextGroup = mergedGroup(parts, bounds, lineCount, TextOrientation.HORIZONTAL)
    }

    private fun mergedGroup(
        parts: List<OcrRawItem>,
        bounds: PixelBox,
        lineCount: Int,
        orientation: TextOrientation
    ): MergedTextGroup {
        val text = buildString {
            for (item in parts) {
                for (raw in item.text.lineSequence()) {
                    val line = raw.trim()
                    if (line.isEmpty()) continue
                    if (isNotEmpty() && !isCjk(codePointBefore(length)) && !isCjk(line.codePointAt(0))) append(' ')
                    append(line)
                }
            }
        }
        return MergedTextGroup(parts.first().id, text, bounds, lineCount, orientation, parts.map { it.id })
    }

    private fun <T> bestMatch(candidates: List<T>, costOf: (T) -> Double?): T? {
        var best: T? = null
        var bestCost = Double.POSITIVE_INFINITY
        for (candidate in candidates) {
            val cost = costOf(candidate) ?: continue
            if (cost < bestCost) {
                bestCost = cost
                best = candidate
            }
        }
        return best
    }

    private fun similarWidth(a: PixelBox, b: PixelBox, ratio: Double): Boolean =
        maxOf(a.width, b.width) <= ratio * minOf(a.width, b.width)

    private fun averageWidth(a: PixelBox, b: PixelBox): Double = (a.width.toDouble() + b.width) / 2

    private fun horizontalOverlap(a: PixelBox, b: PixelBox): Int = minOf(a.right, b.right) - maxOf(a.left, b.left)

    private fun horizontalGap(a: PixelBox, b: PixelBox): Int = (-horizontalOverlap(a, b)).coerceAtLeast(0)

    private fun verticalOverlap(a: PixelBox, b: PixelBox): Int = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)

    private fun isCjk(codePoint: Int): Boolean = when (UnicodeScript.of(codePoint)) {
        UnicodeScript.HAN, UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA, UnicodeScript.HANGUL -> true
        else -> codePoint in 0x3001..0x303F || codePoint == 0x30FC || codePoint == 0xFF70 ||
            codePoint in 0xFE10..0xFE19 || codePoint in 0xFE30..0xFE4F ||
            codePoint in 0xFF01..0xFF0F || codePoint in 0xFF1A..0xFF20 ||
            codePoint in 0xFF3B..0xFF40 || codePoint in 0xFF5B..0xFF65
    }
}
