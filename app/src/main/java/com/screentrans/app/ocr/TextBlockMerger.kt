package com.screentrans.app.ocr

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.OcrBlockInfo
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.OcrTextBlock
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.Point2i
import com.screentrans.app.model.RegionRole
import com.screentrans.app.model.TextRegion
import com.screentrans.app.model.boxToPolygon
import java.lang.Character.UnicodeScript
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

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

    /**
     * 结构化 OCR 分组：
     * - 保留稳定 regionId、原始未重排 rawOcrText、按阅读顺序重组后的 mergedSourceText、
     *   四角多边形 sourcePolygonInFrame、逐行/列精确矩形 sourceLineBoxesInFrame 及均值置信度；
     * - 当传入 [image] 时，基于像素级缝隙扫描检测气泡黑色/高对比轮廓线，拒绝跨泡串译；
     * - 区分 [RegionRole.SMALL_NOTE]（振假名/小注）、[RegionRole.SFX_OR_DISPLAY]（超大或倾斜拟声词/艺术字）、
     *   [RegionRole.NARRATION]（规整矩形旁白框）与 [RegionRole.DIALOGUE]，且绝不删除英文、罗马音、人名、片假名或拟声词。
     */
    fun groupStructuredBlocks(
        blocks: List<OcrBlockInfo>,
        frameId: Long,
        screenWidth: Int,
        screenHeight: Int,
        script: OcrScript = OcrScript.JAPANESE,
        image: ArgbImage? = null
    ): List<TextRegion> {
        if (screenWidth <= 0 || screenHeight <= 0 || blocks.isEmpty()) return emptyList()
        val screen = PixelBox(0, 0, screenWidth, screenHeight)
        val units = expandStructuredUnits(blocks, screen, script, image)
        if (units.isEmpty()) return emptyList()

        val sfxSet = detectSfxUnits(units, screenWidth, screenHeight)
        val remainingAfterSfx = units.filter { it !in sfxSet }
        val smallNoteSet = detectSmallNoteUnits(remainingAfterSfx, image)
        val mainUnits = remainingAfterSfx.filter { it !in smallNoteSet }.sortedWith(structuredUnitOrder)

        val mainGroups = groupMainStructuredUnits(mainUnits, screenWidth, script, image).map { group ->
            val role = if (image != null && detectRectangularNarrationBox(image, group.box)) {
                RegionRole.NARRATION
            } else {
                RegionRole.DIALOGUE
            }
            group.copy(role = role)
        }

        val smallNoteGroups = groupSmallNoteUnits(
            units = smallNoteSet.sortedWith(structuredUnitOrder),
            script = script,
            image = image
        )

        val sfxGroups = sfxSet.sortedWith(structuredUnitOrder).map { unit ->
            val orientation = if ((script == OcrScript.JAPANESE || script == OcrScript.CHINESE) &&
                isVerticalCandidate(unit)
            ) {
                TextOrientation.VERTICAL
            } else {
                TextOrientation.HORIZONTAL
            }
            StructuredGroup(
                firstId = unit.id,
                partsInOrder = listOf(unit),
                box = unit.box,
                lineCount = unit.lineCount,
                orientation = orientation,
                role = RegionRole.SFX_OR_DISPLAY,
                columnBoxesInOrder = unit.lineBoxes.ifEmpty { listOf(unit.box) },
                columnTextsInOrder = listOf(unit.rawText.trim()).filter { it.isNotEmpty() }
            )
        }

        val allGroups = mainGroups + smallNoteGroups + sfxGroups
        val (verticalGroups, horizontalGroups) = allGroups.partition { it.orientation == TextOrientation.VERTICAL }
        val sortedGroups = sortStructuredPage(verticalGroups, horizontalGroups)

        return sortedGroups.mapIndexed { index, group ->
            val rawOcrText = group.partsInOrder
                .sortedBy { it.inputOrder }
                .map { it.rawText.trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n")
            val mergedSourceText = joinReadingOrderText(group.partsInOrder.map { it.rawText })
            val lineBoxes = group.partsInOrder.flatMap { it.lineBoxes }.ifEmpty { listOf(group.box) }
            val polygon = if (group.partsInOrder.size == 1) {
                group.partsInOrder.single().polygon
            } else {
                boxToPolygon(group.box)
            }
            val confValues = group.partsInOrder.mapNotNull { it.confidence }
            val avgConfidence = if (confValues.isEmpty()) null else confValues.average().toFloat().coerceIn(0f, 1f)

            TextRegion(
                regionId = "f${frameId}_r${index}",
                frameId = frameId,
                rawOcrText = rawOcrText,
                mergedSourceText = mergedSourceText,
                sourceBoundsInFrame = group.box,
                sourcePolygonInFrame = polygon,
                orientation = group.orientation,
                role = group.role,
                confidence = avgConfidence,
                sourceLineBoxesInFrame = lineBoxes,
                columnBoxesInOrder = group.columnBoxesInOrder.ifEmpty { lineBoxes },
                columnTextsInOrder = group.columnTextsInOrder
            )
        }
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

    private fun verticalGap(a: PixelBox, b: PixelBox): Int = (-verticalOverlap(a, b)).coerceAtLeast(0)

    private data class StructuredUnit(
        val inputOrder: Int,
        val id: Int,
        val rawText: String,
        val box: PixelBox,
        val polygon: List<Point2i>,
        val lineCount: Int,
        val lineBoxes: List<PixelBox>,
        val confidence: Float?
    )

    private data class StructuredGroup(
        val firstId: Int,
        val partsInOrder: List<StructuredUnit>,
        val box: PixelBox,
        val lineCount: Int,
        val orientation: TextOrientation,
        val role: RegionRole,
        val columnBoxesInOrder: List<PixelBox> = emptyList(),
        val columnTextsInOrder: List<String> = emptyList()
    )

    private val structuredUnitOrder = compareBy<StructuredUnit>({ it.box.top }, { it.box.left }, { it.id })
    private val structuredGroupOrder = compareBy<StructuredGroup>({ it.box.top }, { it.box.left }, { it.firstId })
    private val structuredColumnOrder = compareByDescending<StructuredVerticalColumn> { it.box.centerX }
        .thenBy { it.box.top }.thenByDescending { it.box.right }.thenBy { it.parts.first().id }

    private fun expandStructuredUnits(
        blocks: List<OcrBlockInfo>,
        screen: PixelBox,
        script: OcrScript,
        image: ArgbImage?
    ): List<StructuredUnit> {
        val units = mutableListOf<StructuredUnit>()
        var seq = 0

        for (block in blocks) {
            val blockConf = block.confidence?.takeIf { it.isFinite() && it > 0f }?.coerceIn(0f, 1f)
            val validLines = block.lines.flatMap { line ->
                val clipped = line.box.intersect(screen) ?: return@flatMap emptyList()
                if (clipped.width < 4 || clipped.height < 6 || line.text.isBlank()) return@flatMap emptyList()
                val elemConf = averageConfidence(line.elements.mapNotNull { it.confidence })
                val lineConf = line.confidence?.takeIf { it.isFinite() && it > 0f }?.coerceIn(0f, 1f) ?: elemConf
                val splitFromMergedColumns = splitMergedVerticalLineElements(line, clipped, screen, script, lineConf)
                if (splitFromMergedColumns != null) {
                    splitFromMergedColumns
                } else {
                    listOf(
                        StructuredUnit(
                            inputOrder = 0,
                            id = 0,
                            rawText = line.text.trim(),
                            box = clipped,
                            polygon = clampPolygon(line.polygon, clipped, screen),
                            lineCount = 1,
                            lineBoxes = listOf(clipped),
                            confidence = lineConf
                        )
                    )
                }
            }

            if (validLines.isEmpty()) {
                val clipped = block.box.intersect(screen) ?: continue
                if (clipped.width < 4 || clipped.height < 6 || block.text.isBlank()) continue
                val order = seq++
                units.add(
                    StructuredUnit(
                        inputOrder = order,
                        id = order,
                        rawText = block.text.trim(),
                        box = clipped,
                        polygon = clampPolygon(block.polygon, clipped, screen),
                        lineCount = block.lines.size.coerceAtLeast(1),
                        lineBoxes = listOf(clipped),
                        confidence = blockConf
                    )
                )
            } else if (validLines.size == 1) {
                val single = validLines.single()
                val order = seq++
                units.add(
                    single.copy(
                        inputOrder = order,
                        id = order,
                        confidence = single.confidence ?: blockConf
                    )
                )
            } else {
                val shouldSplit = shouldSplitMultiLineBlock(validLines, script, image)
                if (shouldSplit) {
                    for (lineUnit in validLines) {
                        val order = seq++
                        units.add(
                            lineUnit.copy(
                                inputOrder = order,
                                id = order,
                                confidence = lineUnit.confidence ?: blockConf
                            )
                        )
                    }
                } else {
                    val unionBox = validLines.map { it.box }.reduce { acc, b -> acc.union(b) }
                    val rawText = block.text.trim().ifEmpty { validLines.joinToString("\n") { it.rawText } }
                    val combinedConf = blockConf ?: averageConfidence(validLines.mapNotNull { it.confidence })
                    val order = seq++
                    units.add(
                        StructuredUnit(
                            inputOrder = order,
                            id = order,
                            rawText = rawText,
                            box = unionBox,
                            polygon = clampPolygon(block.polygon, unionBox, screen),
                            lineCount = validLines.size,
                            lineBoxes = validLines.map { it.box },
                            confidence = combinedConf
                        )
                    )
                }
            }
        }
        return units
    }

    /**
     * 当 ML Kit 将日/中文气泡中相邻的两列（或多列）错误合并进同一个宽 Line 时，
     * 利用其内部 Element 几何聚类拆分为独立竖列单元，确保后续按气泡内从右到左、列内从上到下排序。
     */
    private fun splitMergedVerticalLineElements(
        line: com.screentrans.app.model.OcrLineInfo,
        clippedLineBox: PixelBox,
        screen: PixelBox,
        script: OcrScript,
        fallbackConf: Float?
    ): List<StructuredUnit>? {
        if (script != OcrScript.JAPANESE && script != OcrScript.CHINESE) return null
        if (line.elements.size < 2) return null
        val validElems = line.elements.mapNotNull { elem ->
            val eBox = elem.box.intersect(screen) ?: return@mapNotNull null
            if (eBox.width < 3 || eBox.height < 5 || elem.text.isBlank()) return@mapNotNull null
            elem.copy(box = eBox)
        }
        if (validElems.size < 2) return null
        if (!validElems.any { it.text.codePoints().anyMatch(::isCjk) }) return null

        // 按水平重叠聚类到若干候选竖列（不依赖输入顺序）
        val sortedByX = validElems.sortedWith(compareByDescending<com.screentrans.app.model.OcrElementInfo> { it.box.centerX }.thenBy { it.box.top })
        val clusters = mutableListOf<MutableList<com.screentrans.app.model.OcrElementInfo>>()
        for (elem in sortedByX) {
            val target = clusters.firstOrNull { cluster ->
                val clusterBox = cluster.map { it.box }.reduce { acc, b -> acc.union(b) }
                horizontalOverlap(clusterBox, elem.box) >= 0.40 * minOf(clusterBox.width, elem.box.width)
            }
            if (target == null) clusters.add(mutableListOf(elem)) else target.add(elem)
        }
        if (clusters.size < 2) return null

        val clusterBoxes = clusters.map { c -> c.map { it.box }.reduce { acc, b -> acc.union(b) } }
        val verticalClusters = clusterBoxes.count { hasVerticalAspect(it.width, it.height) }
        val hasStackedVertical = clusters.any { it.size >= 2 && hasVerticalAspect(it.map { e -> e.box }.reduce(PixelBox::union).width, it.map { e -> e.box }.reduce(PixelBox::union).height) }
        if (verticalClusters < 2 && !(hasStackedVertical && verticalClusters >= 1)) return null
        // 避免误拆普通横排短词行（横排词行通常整体宽远大于高且各词高度与行高一致、不呈多列竖排）
        val maxClusterHeight = clusterBoxes.maxOf { it.height }
        val maxClusterWidth = clusterBoxes.maxOf { it.width }
        if (clippedLineBox.width > clippedLineBox.height * 2.6 && maxClusterHeight < maxClusterWidth * 1.4) return null

        return clusters.map { cluster ->
            val ordered = cluster.sortedWith(compareBy<com.screentrans.app.model.OcrElementInfo> { it.box.top }.thenBy { it.box.left })
            val unionBox = ordered.map { it.box }.reduce { acc, b -> acc.union(b) }
            val text = joinReadingOrderText(ordered.map { it.text })
            val conf = averageConfidence(ordered.mapNotNull { it.confidence }) ?: fallbackConf
            StructuredUnit(
                inputOrder = 0,
                id = 0,
                rawText = text,
                box = unionBox,
                polygon = boxToPolygon(unionBox),
                lineCount = 1,
                lineBoxes = listOf(unionBox),
                confidence = conf
            )
        }
    }

    private fun shouldSplitMultiLineBlock(
        lines: List<StructuredUnit>,
        script: OcrScript,
        image: ArgbImage?
    ): Boolean {
        if (lines.size <= 1) return false
        if ((script == OcrScript.JAPANESE || script == OcrScript.CHINESE) &&
            lines.count { hasVerticalAspect(it.box.width, it.box.height) } > lines.size / 2
        ) {
            return true
        }
        if (lines.any { polygonTiltDegrees(it.polygon) >= 12.0 }) return true

        val dims = lines.map { unitGlyphDim(it) }
        val maxDim = dims.maxOrNull() ?: 0.0
        val minDim = dims.minOrNull() ?: 0.0
        if (maxDim > 0.0 && minDim <= 0.55 * maxDim) return true

        if (image != null) {
            for (i in 0 until lines.size - 1) {
                val a = lines[i].box
                val b = lines[i + 1].box
                if (hasHorizontalBarrier(image, a, b) || hasVerticalBarrier(image, a, b)) {
                    return true
                }
            }
        }
        return false
    }

    private fun detectSfxUnits(
        units: List<StructuredUnit>,
        screenWidth: Int,
        screenHeight: Int
    ): Set<StructuredUnit> {
        if (units.isEmpty()) return emptySet()
        val minScreen = minOf(screenWidth, screenHeight)
        val absOversizedThreshold = maxOf(64.0, 0.068 * minScreen)
        val dims = units.map { unitGlyphDim(it) }.sorted()
        val medianDim = dims[dims.size / 2]

        val result = LinkedHashSet<StructuredUnit>()
        for (unit in units) {
            if (polygonTiltDegrees(unit.polygon) >= 12.0) {
                result.add(unit)
                continue
            }
            val dim = unitGlyphDim(unit)
            if (dim >= absOversizedThreshold) {
                result.add(unit)
                continue
            }
            if (units.size >= 2 &&
                unit.lineCount == 1 &&
                unit.rawText.trim().length <= 12 &&
                dim >= maxOf(50.0, 2.1 * medianDim) &&
                !hasCloseSameSizePeer(unit, units)
            ) {
                result.add(unit)
            }
        }
        return result
    }

    private fun hasCloseSameSizePeer(target: StructuredUnit, units: List<StructuredUnit>): Boolean {
        val targetDim = unitGlyphDim(target)
        val maxDist = maxOf(2.0 * targetDim, 48.0)
        return units.any { other ->
            if (other === target) return@any false
            val otherDim = unitGlyphDim(other)
            val similarSize = maxOf(targetDim, otherDim) <= 1.35 * minOf(targetDim, otherDim)
            if (!similarSize) return@any false
            val hGap = horizontalGap(target.box, other.box)
            val vGap = verticalGap(target.box, other.box)
            (hGap <= maxDist && verticalOverlap(target.box, other.box) > 0) ||
                (vGap <= maxDist && horizontalOverlap(target.box, other.box) > 0)
        }
    }

    private fun detectSmallNoteUnits(
        units: List<StructuredUnit>,
        image: ArgbImage?
    ): Set<StructuredUnit> {
        if (units.size < 2) return emptySet()
        val result = LinkedHashSet<StructuredUnit>()
        for (unit in units) {
            if (isSmallNoteAgainstNeighbors(unit, units, image)) {
                result.add(unit)
            }
        }
        return result
    }

    private fun isSmallNoteAgainstNeighbors(
        unit: StructuredUnit,
        candidates: List<StructuredUnit>,
        image: ArgbImage?
    ): Boolean {
        val uVert = isVerticalCandidate(unit)
        val uLineH = unit.box.height.toDouble() / unit.lineCount

        for (other in candidates) {
            if (other === unit) continue
            if (isVerticalCandidate(other)) {
                val otherColW = other.box.width.toDouble()
                if (unit.box.width > 0.55 * otherColW) continue
                val hGap = horizontalGap(unit.box, other.box)
                if (hGap > maxOf(1.8 * otherColW, 32.0)) continue
                if (horizontalOverlap(unit.box, other.box) > 0.35 * minOf(unit.box.width, other.box.width)) continue
                val vOverlap = verticalOverlap(unit.box, other.box)
                val withinVerticalSpan = unit.box.centerY in
                    (other.box.top - other.box.width)..(other.box.bottom + other.box.width)
                if (vOverlap < 0.30 * minOf(unit.box.height, other.box.height) && !withinVerticalSpan) continue
                if (image != null && hasVerticalBarrier(image, unit.box, other.box)) continue
                return true
            } else {
                if (uVert) continue
                val otherLineH = other.box.height.toDouble() / other.lineCount
                if (uLineH > 0.55 * otherLineH) continue
                val vGap = verticalGap(unit.box, other.box)
                if (vGap > maxOf(1.6 * otherLineH, 28.0)) continue
                val hOverlap = horizontalOverlap(unit.box, other.box)
                val sideBySide = verticalOverlap(unit.box, other.box) >=
                    0.40 * minOf(unit.box.height, other.box.height) &&
                    horizontalGap(unit.box, other.box) <= maxOf(1.6 * otherLineH, 28.0)
                if (hOverlap < 0.25 * minOf(unit.box.width, other.box.width) && !sideBySide) continue
                if (image != null) {
                    if (hasHorizontalBarrier(image, unit.box, other.box)) continue
                    if (sideBySide && hasVerticalBarrier(image, unit.box, other.box)) continue
                }
                return true
            }
        }
        return false
    }

    private fun groupMainStructuredUnits(
        sorted: List<StructuredUnit>,
        screenWidth: Int,
        script: OcrScript,
        image: ArgbImage?
    ): List<StructuredGroup> {
        if (sorted.isEmpty()) return emptyList()
        if (script != OcrScript.JAPANESE && script != OcrScript.CHINESE) {
            return mergeStructuredHorizontal(sorted, screenWidth, image)
        }

        val verticalSet = sorted.filter(::isStructuredVerticalSeed).toMutableSet()
        var expanded = true
        while (expanded) {
            expanded = false
            for (unit in sorted) {
                if (unit !in verticalSet && isStructuredVerticalSlice(unit, verticalSet, image)) {
                    verticalSet.add(unit)
                    expanded = true
                }
            }
        }
        val (vertical, horizontal) = sorted.partition { it in verticalSet }
        return mergeStructuredVertical(vertical, screenWidth, image) +
            mergeStructuredHorizontal(horizontal, screenWidth, image)
    }

    private fun groupSmallNoteUnits(
        units: List<StructuredUnit>,
        script: OcrScript,
        image: ArgbImage?
    ): List<StructuredGroup> {
        if (units.isEmpty()) return emptyList()
        val verticalCandidates = mutableListOf<StructuredUnit>()
        val horizontalCandidates = mutableListOf<StructuredUnit>()
        for (unit in units) {
            if ((script == OcrScript.JAPANESE || script == OcrScript.CHINESE) && isVerticalCandidate(unit)) {
                verticalCandidates.add(unit)
            } else {
                horizontalCandidates.add(unit)
            }
        }

        val groups = mutableListOf<StructuredGroup>()
        val columns = mutableListOf<StructuredVerticalColumn>()
        for (unit in verticalCandidates) {
            val column = bestMatch(columns) { it.matchCost(unit.box, image) }
            if (column == null) columns.add(StructuredVerticalColumn(unit)) else column.append(unit)
        }
        for (column in columns) {
            groups.add(
                StructuredGroup(
                    firstId = column.parts.first().id,
                    partsInOrder = column.parts.toList(),
                    box = column.box,
                    lineCount = 1,
                    orientation = TextOrientation.VERTICAL,
                    role = RegionRole.SMALL_NOTE,
                    columnBoxesInOrder = listOf(column.box),
                    columnTextsInOrder = listOf(joinReadingOrderText(column.parts.map { it.rawText }))
                )
            )
        }
        for (unit in horizontalCandidates) {
            groups.add(
                StructuredGroup(
                    firstId = unit.id,
                    partsInOrder = listOf(unit),
                    box = unit.box,
                    lineCount = unit.lineCount,
                    orientation = TextOrientation.HORIZONTAL,
                    role = RegionRole.SMALL_NOTE,
                    columnBoxesInOrder = unit.lineBoxes.ifEmpty { listOf(unit.box) },
                    columnTextsInOrder = listOf(unit.rawText.trim()).filter { it.isNotEmpty() }
                )
            )
        }
        return groups
    }

    private fun isVerticalCandidate(unit: StructuredUnit): Boolean {
        val box = unit.box
        if (!hasVerticalAspect(box.width, box.height)) return false
        if (unit.lineCount > 1 && box.width >= 1.5 * box.height / unit.lineCount) return false
        return true
    }

    private fun isStructuredVerticalSeed(unit: StructuredUnit): Boolean =
        isVerticalCandidate(unit) && unit.rawText.codePoints().anyMatch(::isCjk)

    private fun isStructuredVerticalSlice(
        unit: StructuredUnit,
        seeds: Set<StructuredUnit>,
        image: ArgbImage?
    ): Boolean {
        val box = unit.box
        if (unit.lineCount != 1 || box.width > 1.15 * box.height || unit.rawText.trim().any(Char::isWhitespace)) {
            return false
        }
        return seeds.any { seed ->
            val a = seed.box
            val continuesColumn = if (box.top < a.top) {
                continuationCost(box, a) != null && (image == null || !hasHorizontalBarrier(image, box, a))
            } else {
                continuationCost(a, box) != null && (image == null || !hasHorizontalBarrier(image, a, box))
            }
            val sideNeighbor = similarWidth(a, box, 1.8) && horizontalOverlap(a, box) <= 0 &&
                horizontalGap(a, box) <= averageWidth(a, box) &&
                verticalOverlap(a, box) >= 0.5 * minOf(a.height, box.height) &&
                (image == null || !hasVerticalBarrier(image, a, box))
            continuesColumn || sideNeighbor
        }
    }

    private fun mergeStructuredVertical(
        units: List<StructuredUnit>,
        screenWidth: Int,
        image: ArgbImage?
    ): List<StructuredGroup> {
        val columns = mutableListOf<StructuredVerticalColumn>()
        for (unit in units) {
            val column = bestMatch(columns) { it.matchCost(unit.box, image) }
            if (column == null) columns.add(StructuredVerticalColumn(unit)) else column.append(unit)
        }

        val bubbles = mutableListOf<StructuredVerticalBubble>()
        for (column in columns.sortedWith(structuredColumnOrder)) {
            val bubble = bestMatch(bubbles) { it.matchCost(column.box, screenWidth, image) }
            if (bubble == null) bubbles.add(StructuredVerticalBubble(column)) else bubble.append(column)
        }
        return bubbles.map { it.toGroup() }
    }

    private class StructuredVerticalColumn(first: StructuredUnit) {
        val parts = mutableListOf(first)
        var box = first.box
            private set

        fun matchCost(next: PixelBox, image: ArgbImage?): Double? {
            if (!sameColumnWidth(parts.first().box, next)) return null
            val cost = continuationCost(parts.last().box, next) ?: return null
            if (image != null && hasHorizontalBarrier(image, parts.last().box, next)) return null
            return cost
        }

        fun append(unit: StructuredUnit) {
            parts.add(unit)
            box = box.union(unit.box)
        }
    }

    private class StructuredVerticalBubble(first: StructuredVerticalColumn) {
        private val columns = mutableListOf(first)
        private var box = first.box
        private var totalColumnWidth = first.box.width.toDouble()

        fun matchCost(next: PixelBox, screenWidth: Int, image: ArgbImage?): Double? {
            val adjacent = columns.last().box
            val anchor = columns.first().box
            if (!similarWidth(adjacent, next, 2.2) || !similarWidth(anchor, next, 2.2)) return null
            if (horizontalOverlap(adjacent, next) > 0.3 * minOf(adjacent.width, next.width)) return null
            if (!alignedInBubble(adjacent, next) || !alignedInBubble(anchor, next)) return null

            val gap = horizontalGap(adjacent, next)
            val glyphWidth = averageWidth(adjacent, next)
            val maxGap = minOf(maxOf(1.35 * glyphWidth, 0.03 * screenWidth), 1.55 * glyphWidth)
            if (gap > maxGap) return null

            val meanColumnWidth = (totalColumnWidth + next.width) / (columns.size + 1)
            if (box.union(next).width > minOf(0.42 * screenWidth, 13.0 * meanColumnWidth)) return null

            // 像素级气泡边框防串译：两列中间缝隙存在贯穿轮廓线则拒绝跨泡合并。
            if (image != null && hasVerticalBarrier(image, adjacent, next)) return null

            val offset = minOf(abs(adjacent.top - next.top), abs(adjacent.centerY - next.centerY))
            return (gap + 0.5 * offset) / glyphWidth
        }

        fun append(column: StructuredVerticalColumn) {
            columns.add(column)
            box = box.union(column.box)
            totalColumnWidth += column.box.width
        }

        fun toGroup(): StructuredGroup {
            val filteredColumns = filterIsolatedVerticalNoiseColumns(columns)
            val effectiveColumns = filteredColumns.ifEmpty { columns }
            val orderedParts = effectiveColumns.flatMap { it.parts }
            val orderedColBoxes = effectiveColumns.map { it.box }
            val orderedColTexts = effectiveColumns.map { col ->
                joinReadingOrderText(col.parts.map { it.rawText })
            }
            val effectiveBox = orderedColBoxes.reduce { acc, b -> acc.union(b) }
            return StructuredGroup(
                firstId = orderedParts.first().id,
                partsInOrder = orderedParts,
                box = effectiveBox,
                lineCount = effectiveColumns.size,
                orientation = TextOrientation.VERTICAL,
                role = RegionRole.DIALOGUE,
                columnBoxesInOrder = orderedColBoxes,
                columnTextsInOrder = orderedColTexts
            )
        }
    }

    /**
     * 基于通用几何与置信度信号过滤紧贴竖排日文边缘的孤立单字符 ASCII/孤立引号噪声（如发光边缘误识出的单个 T/I/`），
     * 绝不删除正常英文单词（长度 >= 2）、日文假名/汉字或高置信度内容。
     */
    private fun filterIsolatedVerticalNoiseColumns(
        columns: List<StructuredVerticalColumn>
    ): List<StructuredVerticalColumn> {
        if (columns.size < 2) return columns
        val cjkCols = columns.filter { col ->
            col.parts.any { p -> p.rawText.codePoints().anyMatch(::isCjk) }
        }
        if (cjkCols.isEmpty()) return columns
        val medianCjkHeight = cjkCols.map { it.box.height }.sorted()[cjkCols.size / 2]
        return columns.filter { col ->
            val text = joinReadingOrderText(col.parts.map { it.rawText }).trim()
            if (text.length != 1) return@filter true
            val ch = text[0]
            val isStrayAsciiOrQuote = ch in 'A'..'Z' || ch in 'a'..'z' || ch in "'\"`|"
            if (!isStrayAsciiOrQuote) return@filter true
            val avgConf = averageConfidence(col.parts.mapNotNull { it.confidence })
            val tinyRelativeToBubble = col.box.height <= (medianCjkHeight * 0.42).toInt()
            val lowConf = avgConf != null && avgConf < 0.62f
            !(tinyRelativeToBubble && (lowConf || col.parts.size == 1))
        }
    }

    private fun mergeStructuredHorizontal(
        units: List<StructuredUnit>,
        screenWidth: Int,
        image: ArgbImage?
    ): List<StructuredGroup> {
        val paragraphs = mutableListOf<StructuredParagraph>()
        for (unit in units) {
            val paragraph = bestMatch(paragraphs) { it.matchCost(unit, screenWidth, image) }
            if (paragraph == null) paragraphs.add(StructuredParagraph(unit)) else paragraph.append(unit)
        }
        return paragraphs.map { it.toGroup() }
    }

    private class StructuredParagraph(first: StructuredUnit) {
        private val parts = mutableListOf(first)
        private var bounds = first.box
        private var widest = bounds.width
        private var lineCount = first.lineCount

        fun matchCost(next: StructuredUnit, screenWidth: Int, image: ArgbImage?): Double? {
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

            if (image != null && hasHorizontalBarrier(image, a, b)) return null
            return (abs(gap) + 0.5 * offset) / height
        }

        fun append(unit: StructuredUnit) {
            parts.add(unit)
            bounds = bounds.union(unit.box)
            widest = maxOf(widest, unit.box.width)
            lineCount += unit.lineCount
        }

        fun toGroup(): StructuredGroup = StructuredGroup(
            firstId = parts.first().id,
            partsInOrder = parts.toList(),
            box = bounds,
            lineCount = lineCount,
            orientation = TextOrientation.HORIZONTAL,
            role = RegionRole.DIALOGUE,
            columnBoxesInOrder = parts.map { it.box },
            columnTextsInOrder = parts.map { it.rawText.trim() }.filter { it.isNotEmpty() }
        )
    }

    private fun sortStructuredPage(
        vertical: List<StructuredGroup>,
        horizontal: List<StructuredGroup>
    ): List<StructuredGroup> {
        val bands = mutableListOf<MutableList<StructuredGroup>>()
        for (bubble in vertical.sortedWith(structuredGroupOrder)) {
            val band = bands.lastOrNull()
            if (band != null && inSameStructuredBand(band.first(), bubble)) band.add(bubble)
            else bands.add(mutableListOf(bubble))
        }
        val sections: List<List<StructuredGroup>> = bands + horizontal.map { listOf(it) }
        return sections.sortedWith { a, b -> structuredGroupOrder.compare(a.first(), b.first()) }.flatMap { section ->
            section.sortedWith(compareByDescending<StructuredGroup> { it.box.centerX }.then(structuredGroupOrder))
        }
    }

    private fun inSameStructuredBand(a: StructuredGroup, b: StructuredGroup): Boolean {
        val smallerHeight = minOf(a.box.height, b.box.height)
        val glyphWidth = minOf(
            a.box.width.toDouble() / a.lineCount.coerceAtLeast(1),
            b.box.width.toDouble() / b.lineCount.coerceAtLeast(1)
        )
        val offset = minOf(abs(a.box.top - b.box.top), abs(a.box.centerY - b.box.centerY))
        return verticalOverlap(a.box, b.box) >= 0.45 * smallerHeight &&
            offset <= maxOf(0.5 * smallerHeight, 1.5 * glyphWidth)
    }

    /**
     * 检查左右相邻两框之间的竖向缝隙带是否存在贯穿两框高度的深色气泡轮廓/分格线（支持直线与弧形气泡边框）。
     */
    private fun hasVerticalBarrier(image: ArgbImage, boxA: PixelBox, boxB: PixelBox): Boolean {
        val (leftBox, rightBox) = if (boxA.centerX <= boxB.centerX) boxA to boxB else boxB to boxA
        val gapLeft = leftBox.right.coerceIn(0, image.width)
        val gapRight = rightBox.left.coerceIn(0, image.width)
        val gapWidth = gapRight - gapLeft
        if (gapWidth <= 0) return false

        var spanTop = maxOf(leftBox.top, rightBox.top).coerceIn(0, image.height)
        var spanBottom = minOf(leftBox.bottom, rightBox.bottom).coerceIn(0, image.height)
        if (spanBottom - spanTop < 8) {
            val unionTop = minOf(leftBox.top, rightBox.top).coerceIn(0, image.height)
            val unionBottom = maxOf(leftBox.bottom, rightBox.bottom).coerceIn(0, image.height)
            val minH = minOf(leftBox.height, rightBox.height).coerceAtLeast(8)
            val midY = (leftBox.centerY + rightBox.centerY) / 2
            spanTop = (midY - minH / 2).coerceIn(unionTop, (unionBottom - 1).coerceAtLeast(unionTop))
            spanBottom = (spanTop + minH).coerceAtMost(unionBottom)
        }
        val spanHeight = spanBottom - spanTop
        if (spanHeight < 6) return false

        val bgLeft = estimateLocalBgLuma(image, leftBox)
        val bgRight = estimateLocalBgLuma(image, rightBox)
        if (abs(bgLeft - bgRight) >= 110) return true

        val checkDark = bgLeft >= 85 && bgRight >= 85
        val checkBright = !checkDark && bgLeft <= 65 && bgRight <= 65
        if (!checkDark && !checkBright) return false

        val minBg = minOf(bgLeft, bgRight)
        val maxBg = maxOf(bgLeft, bgRight)
        val darkThreshold = minOf(minBg - 48, (minBg * 0.65).toInt()).coerceAtLeast(20)
        val brightThreshold = maxOf(maxBg + 55, 135)

        var prevRun = IntArray(gapWidth)
        var currRun = IntArray(gapWidth)
        var maxRun = 0
        var activeRows = 0
        for (y in spanTop until spanBottom) {
            var rowHasBarrier = false
            for (i in 0 until gapWidth) {
                val luma = pixelLuma(image.getPixel(gapLeft + i, y))
                val isBarrier = if (checkDark) luma <= darkThreshold else luma >= brightThreshold
                if (isBarrier) {
                    rowHasBarrier = true
                    var bestPrev = 0
                    val lo = (i - 2).coerceAtLeast(0)
                    val hi = (i + 2).coerceAtMost(gapWidth - 1)
                    for (p in lo..hi) {
                        if (prevRun[p] > bestPrev) bestPrev = prevRun[p]
                    }
                    val run = bestPrev + 1
                    currRun[i] = run
                    if (run > maxRun) maxRun = run
                } else {
                    currRun[i] = 0
                }
            }
            if (rowHasBarrier) activeRows++
            val tmp = prevRun
            prevRun = currRun
            currRun = tmp
        }

        val runRatio = maxRun.toDouble() / spanHeight
        val rowRatio = activeRows.toDouble() / spanHeight
        return runRatio >= 0.55 || (rowRatio >= 0.72 && maxRun >= (0.30 * spanHeight).toInt().coerceAtLeast(6))
    }

    /**
     * 检查上下相邻两框之间的横向缝隙带是否存在贯穿两框宽度的深色气泡轮廓/分格线。
     */
    private fun hasHorizontalBarrier(image: ArgbImage, boxA: PixelBox, boxB: PixelBox): Boolean {
        val (upperBox, lowerBox) = if (boxA.centerY <= boxB.centerY) boxA to boxB else boxB to boxA
        val gapTop = upperBox.bottom.coerceIn(0, image.height)
        val gapBottom = lowerBox.top.coerceIn(0, image.height)
        val gapHeight = gapBottom - gapTop
        if (gapHeight <= 0) return false

        var spanLeft = maxOf(upperBox.left, lowerBox.left).coerceIn(0, image.width)
        var spanRight = minOf(upperBox.right, lowerBox.right).coerceIn(0, image.width)
        if (spanRight - spanLeft < 8) {
            val unionLeft = minOf(upperBox.left, lowerBox.left).coerceIn(0, image.width)
            val unionRight = maxOf(upperBox.right, lowerBox.right).coerceIn(0, image.width)
            val minW = minOf(upperBox.width, lowerBox.width).coerceAtLeast(8)
            val midX = (upperBox.centerX + lowerBox.centerX) / 2
            spanLeft = (midX - minW / 2).coerceIn(unionLeft, (unionRight - 1).coerceAtLeast(unionLeft))
            spanRight = (spanLeft + minW).coerceAtMost(unionRight)
        }
        val spanWidth = spanRight - spanLeft
        if (spanWidth < 6) return false

        val bgUpper = estimateLocalBgLuma(image, upperBox)
        val bgLower = estimateLocalBgLuma(image, lowerBox)
        if (abs(bgUpper - bgLower) >= 110) return true

        val checkDark = bgUpper >= 85 && bgLower >= 85
        val checkBright = !checkDark && bgUpper <= 65 && bgLower <= 65
        if (!checkDark && !checkBright) return false

        val minBg = minOf(bgUpper, bgLower)
        val maxBg = maxOf(bgUpper, bgLower)
        val darkThreshold = minOf(minBg - 48, (minBg * 0.65).toInt()).coerceAtLeast(20)
        val brightThreshold = maxOf(maxBg + 55, 135)

        var prevRun = IntArray(gapHeight)
        var currRun = IntArray(gapHeight)
        var maxRun = 0
        var activeCols = 0
        for (x in spanLeft until spanRight) {
            var colHasBarrier = false
            for (i in 0 until gapHeight) {
                val luma = pixelLuma(image.getPixel(x, gapTop + i))
                val isBarrier = if (checkDark) luma <= darkThreshold else luma >= brightThreshold
                if (isBarrier) {
                    colHasBarrier = true
                    var bestPrev = 0
                    val lo = (i - 2).coerceAtLeast(0)
                    val hi = (i + 2).coerceAtMost(gapHeight - 1)
                    for (p in lo..hi) {
                        if (prevRun[p] > bestPrev) bestPrev = prevRun[p]
                    }
                    val run = bestPrev + 1
                    currRun[i] = run
                    if (run > maxRun) maxRun = run
                } else {
                    currRun[i] = 0
                }
            }
            if (colHasBarrier) activeCols++
            val tmp = prevRun
            prevRun = currRun
            currRun = tmp
        }

        val runRatio = maxRun.toDouble() / spanWidth
        val colRatio = activeCols.toDouble() / spanWidth
        return runRatio >= 0.55 || (colRatio >= 0.72 && maxRun >= (0.30 * spanWidth).toInt().coerceAtLeast(6))
    }

    /**
     * 检测文本区域四周是否存在规整的矩形旁白框（含四角连续直边校验，避免将椭圆气泡误判为旁白框）。
     */
    private fun detectRectangularNarrationBox(image: ArgbImage, box: PixelBox): Boolean {
        val clipped = box.intersect(PixelBox(0, 0, image.width, image.height)) ?: return false
        if (clipped.width < 12 || clipped.height < 12) return false

        val interiorBg = estimateLocalBgLuma(image, clipped)
        val maxDx = minOf(maxOf(clipped.width / 2, 32), 64)
        val maxDy = minOf(maxOf(clipped.height / 2, 32), 64)

        if (interiorBg >= 85) {
            val darkThreshold = minOf(interiorBg - 48, (interiorBg * 0.65).toInt()).coerceAtLeast(20)
            fun isDark(x: Int, y: Int): Boolean = pixelLuma(image.getPixel(x, y)) <= darkThreshold

            val topY = findStraightHorizontalEdge(
                startY = clipped.top - 1,
                endY = (clipped.top - maxDy).coerceAtLeast(0),
                step = -1,
                xStart = clipped.left,
                xEnd = clipped.right,
                predicate = ::isDark
            ) ?: return false

            val bottomY = findStraightHorizontalEdge(
                startY = clipped.bottom,
                endY = (clipped.bottom + maxDy).coerceAtMost(image.height - 1),
                step = 1,
                xStart = clipped.left,
                xEnd = clipped.right,
                predicate = ::isDark
            ) ?: return false

            val leftX = findStraightVerticalEdge(
                startX = clipped.left - 1,
                endX = (clipped.left - maxDx).coerceAtLeast(0),
                step = -1,
                yStart = clipped.top,
                yEnd = clipped.bottom,
                predicate = ::isDark
            ) ?: return false

            val rightX = findStraightVerticalEdge(
                startX = clipped.right,
                endX = (clipped.right + maxDx).coerceAtMost(image.width - 1),
                step = 1,
                yStart = clipped.top,
                yEnd = clipped.bottom,
                predicate = ::isDark
            ) ?: return false

            return verifyRectanglePerimeter(image, leftX, topY, rightX, bottomY, ::isDark)
        }

        if (interiorBg <= 60) {
            val brightThreshold = maxOf(interiorBg + 60, 125)
            fun isBright(x: Int, y: Int): Boolean = pixelLuma(image.getPixel(x, y)) >= brightThreshold

            val topY = findStraightHorizontalEdge(
                startY = clipped.top - 1,
                endY = (clipped.top - maxDy).coerceAtLeast(0),
                step = -1,
                xStart = clipped.left,
                xEnd = clipped.right,
                predicate = ::isBright
            ) ?: return false

            val bottomY = findStraightHorizontalEdge(
                startY = clipped.bottom,
                endY = (clipped.bottom + maxDy).coerceAtMost(image.height - 1),
                step = 1,
                xStart = clipped.left,
                xEnd = clipped.right,
                predicate = ::isBright
            ) ?: return false

            val leftX = findStraightVerticalEdge(
                startX = clipped.left - 1,
                endX = (clipped.left - maxDx).coerceAtLeast(0),
                step = -1,
                yStart = clipped.top,
                yEnd = clipped.bottom,
                predicate = ::isBright
            ) ?: return false

            val rightX = findStraightVerticalEdge(
                startX = clipped.right,
                endX = (clipped.right + maxDx).coerceAtMost(image.width - 1),
                step = 1,
                yStart = clipped.top,
                yEnd = clipped.bottom,
                predicate = ::isBright
            ) ?: return false

            return verifyRectanglePerimeter(image, leftX, topY, rightX, bottomY, ::isBright)
        }

        return false
    }

    private fun findStraightHorizontalEdge(
        startY: Int,
        endY: Int,
        step: Int,
        xStart: Int,
        xEnd: Int,
        predicate: (Int, Int) -> Boolean
    ): Int? {
        val len = xEnd - xStart
        if (len <= 0) return null
        var y = startY
        while (if (step < 0) y >= endY else y <= endY) {
            var hits = 0
            for (x in xStart until xEnd) {
                if (predicate(x, y)) hits++
            }
            if (hits * 100 >= len * 85) return y
            y += step
        }
        return null
    }

    private fun findStraightVerticalEdge(
        startX: Int,
        endX: Int,
        step: Int,
        yStart: Int,
        yEnd: Int,
        predicate: (Int, Int) -> Boolean
    ): Int? {
        val len = yEnd - yStart
        if (len <= 0) return null
        var x = startX
        while (if (step < 0) x >= endX else x <= endX) {
            var hits = 0
            for (y in yStart until yEnd) {
                if (predicate(x, y)) hits++
            }
            if (hits * 100 >= len * 85) return x
            x += step
        }
        return null
    }

    private fun verifyRectanglePerimeter(
        image: ArgbImage,
        leftX: Int,
        topY: Int,
        rightX: Int,
        bottomY: Int,
        predicate: (Int, Int) -> Boolean
    ): Boolean {
        val w = rightX - leftX + 1
        val h = bottomY - topY + 1
        if (w < 12 || h < 12) return false

        fun horizontalLineRatio(y: Int): Int {
            var hits = 0
            for (x in leftX..rightX) {
                val match = predicate(x, y) ||
                    (y > 0 && predicate(x, y - 1)) ||
                    (y + 1 < image.height && predicate(x, y + 1))
                if (match) hits++
            }
            return hits * 100 / w
        }

        fun verticalLineRatio(x: Int): Int {
            var hits = 0
            for (y in topY..bottomY) {
                val match = predicate(x, y) ||
                    (x > 0 && predicate(x - 1, y)) ||
                    (x + 1 < image.width && predicate(x + 1, y))
                if (match) hits++
            }
            return hits * 100 / h
        }

        return horizontalLineRatio(topY) >= 88 &&
            horizontalLineRatio(bottomY) >= 88 &&
            verticalLineRatio(leftX) >= 88 &&
            verticalLineRatio(rightX) >= 88
    }

    private fun estimateLocalBgLuma(image: ArgbImage, box: PixelBox): Int {
        val clipped = box.intersect(PixelBox(0, 0, image.width, image.height)) ?: return 255
        val samples = IntArray(128)
        var count = 0
        fun addSample(x: Int, y: Int) {
            if (count < samples.size && x in 0 until image.width && y in 0 until image.height) {
                samples[count++] = pixelLuma(image.getPixel(x, y))
            }
        }
        val edgeSteps = 8
        for (i in 0 until edgeSteps) {
            val x = clipped.left + (2 * i + 1) * clipped.width / (2 * edgeSteps)
            addSample(x, clipped.top - 2)
            addSample(x, clipped.top - 1)
            addSample(x, clipped.bottom)
            addSample(x, clipped.bottom + 1)
        }
        val grid = 8
        for (r in 0 until grid) {
            val y = clipped.top + (2 * r + 1) * clipped.height / (2 * grid)
            for (c in 0 until grid) {
                val x = clipped.left + (2 * c + 1) * clipped.width / (2 * grid)
                addSample(x, y)
            }
        }
        if (count == 0) return 255
        samples.sort(0, count)
        return samples[count / 2]
    }

    private fun pixelLuma(argb: Int): Int {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return (2126 * r + 7152 * g + 722 * b) / 10000
    }

    private fun unitGlyphDim(unit: StructuredUnit): Double =
        if (isVerticalCandidate(unit)) {
            unit.box.width.toDouble()
        } else {
            unit.box.height.toDouble() / unit.lineCount.coerceAtLeast(1)
        }

    private fun polygonTiltDegrees(polygon: List<Point2i>): Double {
        if (polygon.size < 4) return 0.0
        val p0 = polygon[0]
        val p1 = polygon[1]
        val p2 = polygon[2]
        val p3 = polygon[3]
        val edges = arrayOf(
            (p1.x - p0.x).toDouble() to (p1.y - p0.y).toDouble(),
            (p2.x - p3.x).toDouble() to (p2.y - p3.y).toDouble(),
            (p3.x - p0.x).toDouble() to (p3.y - p0.y).toDouble(),
            (p2.x - p1.x).toDouble() to (p2.y - p1.y).toDouble()
        )
        var bestLen = 0.0
        var bestDx = 0.0
        var bestDy = 0.0
        for ((dx, dy) in edges) {
            val len = hypot(dx, dy)
            if (len > bestLen) {
                bestLen = len
                bestDx = dx
                bestDy = dy
            }
        }
        if (bestLen < 16.0) return 0.0
        val deg = Math.toDegrees(atan2(abs(bestDy), abs(bestDx)))
        return minOf(deg, 90.0 - deg)
    }

    private fun clampPolygon(polygon: List<Point2i>, fallbackBox: PixelBox, screen: PixelBox): List<Point2i> {
        if (polygon.size < 4) return boxToPolygon(fallbackBox)
        val clamped = polygon.take(4).map { pt ->
            Point2i(
                x = pt.x.coerceIn(screen.left, screen.right),
                y = pt.y.coerceIn(screen.top, screen.bottom)
            )
        }
        val minX = clamped.minOf { it.x }
        val maxX = clamped.maxOf { it.x }
        val minY = clamped.minOf { it.y }
        val maxY = clamped.maxOf { it.y }
        return if (maxX > minX && maxY > minY) clamped else boxToPolygon(fallbackBox)
    }

    private fun joinReadingOrderText(parts: List<String>): String = buildString {
        for (part in parts) {
            for (raw in part.lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty()) continue
                if (isNotEmpty() && !isCjk(codePointBefore(length)) && !isCjk(line.codePointAt(0))) append(' ')
                append(line)
            }
        }
    }

    private fun averageConfidence(values: List<Float>): Float? {
        val valid = values.filter { it.isFinite() && it > 0f }.map { it.coerceIn(0f, 1f) }
        return if (valid.isEmpty()) null else valid.average().toFloat()
    }

    private fun isCjk(codePoint: Int): Boolean = when (UnicodeScript.of(codePoint)) {
        UnicodeScript.HAN, UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA, UnicodeScript.HANGUL -> true
        else -> codePoint in 0x3001..0x303F || codePoint == 0x30FC || codePoint == 0xFF70 ||
            codePoint in 0xFE10..0xFE19 || codePoint in 0xFE30..0xFE4F ||
            codePoint in 0xFF01..0xFF0F || codePoint in 0xFF1A..0xFF20 ||
            codePoint in 0xFF3B..0xFF40 || codePoint in 0xFF5B..0xFF65
    }
}
