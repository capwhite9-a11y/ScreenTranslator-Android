package com.screentrans.app.ocr

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.ComicDetectorHints
import com.screentrans.app.model.DETECTOR_WEAK_ALPHA
import com.screentrans.app.model.DetectorBubbleHint
import com.screentrans.app.model.DetectorLineHint
import com.screentrans.app.model.Mask2D
import com.screentrans.app.model.OcrBlockInfo
import com.screentrans.app.model.OcrElementInfo
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.OcrTextBlock
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.Point2i
import com.screentrans.app.model.RegionDiagnostics
import com.screentrans.app.model.RegionRole
import com.screentrans.app.model.TextRegion
import com.screentrans.app.model.boxToPolygon
import java.lang.Character.UnicodeScript
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.min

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
        script: OcrScript = OcrScript.JAPANESE,
        image: ArgbImage? = null
    ): List<OcrTextBlock> {
        val originals = blocks.associateBy { it.id }
        val items = blocks.map {
            OcrRawItem(it.id, it.text, PixelBox.fromAndroidRect(it.boundingBox), it.lineCount)
        }
        return mergeBoxes(items, screenWidth, screenHeight, script, image).map { group ->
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
        script: OcrScript = OcrScript.JAPANESE,
        image: ArgbImage? = null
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
                if (item !in verticalSet && isVerticalSlice(item, verticalSet, image)) {
                    verticalSet.add(item)
                    expanded = true
                }
            }
        }
        val (vertical, horizontal) = sorted.partition { it in verticalSet }
        return sortPage(mergeVertical(vertical, screenWidth, image), mergeHorizontal(horizontal, screenWidth))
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
        image: ArgbImage? = null,
        rawRecognizerLineCount: Int = 0,
        detectorHints: ComicDetectorHints? = null
    ): List<TextRegion> {
        if (screenWidth <= 0 || screenHeight <= 0 || blocks.isEmpty()) return emptyList()
        val screen = PixelBox(0, 0, screenWidth, screenHeight)
        val inputLineCount = if (rawRecognizerLineCount > 0) {
            rawRecognizerLineCount
        } else {
            blocks.sumOf { it.lines.size.coerceAtLeast(1) }
        }
        val expandedUnits = expandStructuredUnits(blocks, screen, script, image)
        if (expandedUnits.isEmpty()) return emptyList()

        // 1) 合并前先对高重叠/高相似度重复 OCR 框去重（如同一行被重复识别出 seating / sweating）
        val (unique, dedupNotes) = deduplicateOverlappingUnits(expandedUnits)
        val units = if (detectorHints == null) unique else unique.map { it.withHints(detectorHints) }
        if (units.isEmpty()) return emptyList()

        // 2) 先按气泡、空间邻近度与一致方向分组，避免倾斜/彩色多行对白在分组前被拆成独立 SFX
        val smallNoteSet = detectSmallNoteUnits(units, image, screenWidth, screenHeight)
        val mainUnits = units.filter { it !in smallNoteSet }.sortedWith(structuredUnitOrder)

        val rawMainGroups = groupMainStructuredUnits(mainUnits, screenWidth, script, image)
        // The expanded bounds of a recovered cross-panel effect can touch another
        // effect by just a few pixels. It is not evidence for a row of body text.
        val glowBoxes = detectorHints?.lines.orEmpty().filter {
            it.glowBounds == it.bounds && it.bubbleId == null
        }.mapTo(HashSet()) { it.bounds }
        fun isGlowEffect(group: StructuredGroup): Boolean {
            if (group.lineCount != 1 || group.partsInOrder.size != 1 || group.box !in glowBoxes) return false
            val text = group.partsInOrder.single().rawText.trim()
            return text.length in 2..6 && text.count { it in '가'..'힣' } >= 2 &&
                text.all { it in '가'..'힣' || it in "!?…~ " }
        }
        val bodyGroups = if (glowBoxes.isEmpty()) rawMainGroups else rawMainGroups.filterNot(::isGlowEffect)
        val mainGroups = rawMainGroups.map { group ->
            val glow = isGlowEffect(group)
            val role = when {
                glow || isSfxOrDisplayGroup(group, bodyGroups, screenWidth, screenHeight) -> RegionRole.SFX_OR_DISPLAY
                image != null && detectRectangularNarrationBox(image, group.box) -> RegionRole.NARRATION
                else -> RegionRole.DIALOGUE
            }
            val roleReason = when (role) {
                RegionRole.SFX_OR_DISPLAY -> if (glow) "role=SFX_OR_DISPLAY(recovered_glow)"
                    else "role=SFX_OR_DISPLAY(isolated_oversized_or_tilted_onomatopoeia)"
                RegionRole.NARRATION -> "role=NARRATION(rect_border)"
                RegionRole.DIALOGUE -> {
                    val maxTilt = group.partsInOrder.maxOfOrNull { polygonTiltDegrees(it.polygon) } ?: 0.0
                    if (maxTilt >= 12.0) {
                        "role=DIALOGUE(tilt=${maxTilt.toInt()}d_not_sfx)"
                    } else {
                        "role=DIALOGUE"
                    }
                }
                RegionRole.SMALL_NOTE -> "role=SMALL_NOTE"
            }
            group.copy(role = role, decisionNotes = group.decisionNotes + roleReason)
        }

        val smallNoteGroups = groupSmallNoteUnits(
            units = smallNoteSet.sortedWith(structuredUnitOrder),
            script = script,
            image = image
        ).map { it.copy(decisionNotes = it.decisionNotes + "role=SMALL_NOTE") }

        val allGroups = mainGroups + smallNoteGroups
        val (verticalGroups, horizontalGroups) = allGroups.partition { it.orientation == TextOrientation.VERTICAL }
        val sortedGroups = sortStructuredPage(verticalGroups, horizontalGroups)

        return sortedGroups.mapIndexed { index, group ->
            val orderedParts = group.partsInOrder
            val sanitizedParts = orderedParts.map { part ->
                sanitizeTrailingDecorativeMisread(part, image)
            }
            val rawOcrText = originalRecognizerText(orderedParts)
            val mergedSourceText = joinReadingOrderText(
                sanitizedParts.map { it.text }, orderedParts.flatMap { it.lineBoxes }
            )
            val sanitizedColumnTexts = if (group.columnTextsInOrder.size == sanitizedParts.size) {
                sanitizedParts.map { it.text.trim() }.filter { it.isNotEmpty() }
            } else {
                group.columnTextsInOrder
            }
            val lineBoxes = orderedParts.flatMap { it.lineBoxes }.ifEmpty { listOf(group.box) }
            val polygon = if (orderedParts.size == 1) {
                orderedParts.single().polygon
            } else {
                boxToPolygon(group.box)
            }
            val confValues = orderedParts.mapNotNull { it.confidence }
            val avgConfidence = if (confValues.isEmpty()) null else confValues.average().toFloat().coerceIn(0f, 1f)

            val scriptInfo = KoreanSfxPreprocessor.classifyRegionScript(mergedSourceText)
            val noteParts = mutableListOf<String>()
            noteParts.add("rawBoxes=${orderedParts.size}")
            noteParts.add("orient=${group.orientation.name}")
            if (orderedParts.size > 1) {
                val ids = orderedParts.joinToString(",") { it.id.toString() }
                noteParts.add("merged=[$ids]")
            } else {
                noteParts.add("single=[${orderedParts.first().id}]")
            }
            for (part in orderedParts) {
                dedupNotes[part.id]?.let { noteParts.add(it) }
            }
            for (sr in sanitizedParts) {
                if (sr.note.isNotEmpty()) noteParts.add(sr.note)
            }
            noteParts.addAll(group.decisionNotes)
            noteParts.add(scriptInfo.note)
            val mergeDecisionNote = noteParts.joinToString("; ")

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
                columnTextsInOrder = sanitizedColumnTexts,
                detectorGlyphMask = if (detectorHints == null) null else mergeDetectorMasks(orderedParts, screen),
                diagnostics = RegionDiagnostics(
                    rawRecognizerLineCount = inputLineCount,
                    mergeDecisionNote = mergeDecisionNote
                )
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

    // DBNet 扩框会让紧排的两列相交。中心足够分离才放宽，短片段缺少竖排证据，限制更严。
    private fun allowsColumnOverlap(a: PixelBox, b: PixelBox, maxRatio: Double = 0.55): Boolean {
        val minWidth = minOf(a.width, b.width)
        val separated = abs(a.centerX - b.centerX) >= 0.45 * minWidth
        val limit = if (separated) maxRatio else 0.30
        return horizontalOverlap(a, b) <= limit * minWidth
    }

    private fun isSideNeighbor(a: PixelBox, b: PixelBox): Boolean =
        similarWidth(a, b, 1.8) && allowsColumnOverlap(a, b, maxRatio = 0.45) &&
            horizontalGap(a, b) <= averageWidth(a, b) &&
            verticalOverlap(a, b) >= 0.5 * minOf(a.height, b.height)

    private fun isVerticalSliceOf(box: PixelBox, seed: PixelBox, image: ArgbImage?): Boolean {
        val continuation = if (box.top < seed.top) continuationCost(box, seed) else continuationCost(seed, box)
        if (continuation != null) return image == null || !hasHorizontalBarrier(image, box, seed)
        return isSideNeighbor(seed, box) && (image == null || !hasVerticalBarrier(image, seed, box))
    }

    private fun isVerticalSlice(item: OcrRawItem, seeds: Set<OcrRawItem>, image: ArgbImage?): Boolean {
        val box = item.box
        // A single glyph or compact Latin token needs a nearby, confirmed vertical column.
        if (item.lineCount != 1 || box.width > 1.15 * box.height || item.text.trim().any(Char::isWhitespace)) {
            return false
        }
        return seeds.any { isVerticalSliceOf(box, it.box, image) }
    }

    private fun mergeVertical(items: List<OcrRawItem>, screenWidth: Int, image: ArgbImage?): List<MergedTextGroup> {
        val columns = mutableListOf<VerticalColumn>()
        for (item in items) {
            val column = bestMatch(columns) { it.matchCost(item.box) }
            if (column == null) columns.add(VerticalColumn(item)) else column.append(item)
        }

        val bubbles = mutableListOf<VerticalBubble>()
        for (column in columns.sortedWith(columnOrder)) {
            val bubble = bestMatch(bubbles) { it.matchCost(column.box, screenWidth, image) }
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

        fun matchCost(next: PixelBox, screenWidth: Int, image: ArgbImage?): Double? {
            val adjacent = columns.last().box
            val anchor = columns.first().box
            if (!similarWidth(adjacent, next, 2.2) || !similarWidth(anchor, next, 2.2)) return null
            if (!allowsColumnOverlap(adjacent, next)) return null
            if (!alignedInBubble(adjacent, next) || !alignedInBubble(anchor, next)) return null

            val gap = horizontalGap(adjacent, next)
            val glyphWidth = averageWidth(adjacent, next)
            val maxGap = minOf(maxOf(1.35 * glyphWidth, 0.03 * screenWidth), 1.55 * glyphWidth)
            // Bound the screen-relative tolerance so tiny text does not bridge panel gutters.
            if (gap > maxGap) return null

            val meanColumnWidth = (totalColumnWidth + next.width) / (columns.size + 1)
            if (box.union(next).width > minOf(0.42 * screenWidth, 13.0 * meanColumnWidth)) return null
            if (image != null && hasVerticalBarrier(image, adjacent, next)) return null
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
        val text = joinReadingOrderText(parts.map { it.text }, parts.map { it.box })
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

    // 同一识别行拆出的列共享该对象。相同文字的不同输入行仍各自保留。
    private class SplitLine(val text: String, val columnCount: Int)

    private data class StructuredUnit(
        val inputOrder: Int,
        val id: Int,
        val rawText: String,
        val box: PixelBox,
        val polygon: List<Point2i>,
        val lineCount: Int,
        val lineBoxes: List<PixelBox>,
        val confidence: Float?,
        val elements: List<OcrElementInfo> = emptyList(),
        val splitLine: SplitLine? = null,
        val bubbleHint: DetectorBubbleHint? = null,
        val lineHints: List<DetectorLineHint> = emptyList()
    )

    private const val MIN_HINT_CONFIDENCE = 0.75f

    // 用 OCR 框的覆盖率匹配，避免大气泡内的小列因 IoU 过小而失配。
    private fun PixelBox.coverageBy(bounds: PixelBox): Double {
        val overlap = intersect(bounds) ?: return 0.0
        return overlap.width.toDouble() * overlap.height / (width.toDouble() * height)
    }

    private fun StructuredUnit.withHints(hints: ComicDetectorHints): StructuredUnit {
        val bubble = hints.bubbles.asSequence()
            .filter { it.confidence in MIN_HINT_CONFIDENCE..1f && box.coverageBy(it.bounds) >= 0.6 }
            .maxWithOrNull(compareBy<DetectorBubbleHint> { box.coverageBy(it.bounds) }
                .thenByDescending { it.bounds.width.toLong() * it.bounds.height }
                .thenBy { it.confidence })
        val lines = hints.lines.filter { line ->
            if (bubble != null && line.bubbleId != null && line.bubbleId != bubble.bubbleId) return@filter false
            lineBoxes.any { ocr ->
                val overlap = ocr.intersect(line.bounds) ?: return@any false
                (line.confidence in MIN_HINT_CONFIDENCE..1f && ocr.coverageBy(line.bounds) >= 0.5) ||
                    line.glyphMask?.supports(overlap) == true
            }
        }
        return copy(bubbleHint = bubble, lineHints = lines)
    }

    private fun Mask2D.supports(box: PixelBox): Boolean {
        val clip = bounds.intersect(box) ?: return false
        for (y in clip.top until clip.bottom) for (x in clip.left until clip.right) {
            if (alphaAt(x, y) >= DETECTOR_WEAK_ALPHA) return true
        }
        return false
    }

    // 行掩膜可能共用整帧缓冲，只合成匹配行的局部区域，重叠处保留较高概率。
    private fun mergeDetectorMasks(parts: List<StructuredUnit>, screen: PixelBox): Mask2D? {
        val clips = parts.flatMap { it.lineHints }.distinct().mapNotNull { line ->
            val mask = line.glyphMask ?: return@mapNotNull null
            val clip = mask.bounds.intersect(line.bounds)?.intersect(screen) ?: return@mapNotNull null
            mask to clip
        }
        val bounds = clips.map { it.second }.reduceOrNull(PixelBox::union) ?: return null
        val alpha = ByteArray(bounds.width * bounds.height)
        for ((mask, clip) in clips) {
            for (y in clip.top until clip.bottom) for (x in clip.left until clip.right) {
                val i = (y - bounds.top) * bounds.width + x - bounds.left
                val a = mask.alphaAt(x, y)
                if (a > (alpha[i].toInt() and 255)) alpha[i] = a.toByte()
            }
        }
        return Mask2D(bounds.left, bounds.top, bounds.width, bounds.height, alpha)
    }

    private fun originalRecognizerText(parts: List<StructuredUnit>): String {
        val splitCounts = parts.mapNotNull { it.splitLine }.groupingBy { it }.eachCount()
        val emitted = mutableSetOf<SplitLine>()
        return parts.sortedBy { it.inputOrder }.mapNotNull { part ->
            val line = part.splitLine
            when {
                // 不同气泡各自保留本组的片段，避免另一气泡的文字出现在原文里。
                line == null || splitCounts[line] != line.columnCount -> part.rawText
                emitted.add(line) -> line.text
                else -> null
            }
        }.joinToString("\n")
    }

    private data class StructuredGroup(
        val firstId: Int,
        val partsInOrder: List<StructuredUnit>,
        val box: PixelBox,
        val lineCount: Int,
        val orientation: TextOrientation,
        val role: RegionRole,
        val columnBoxesInOrder: List<PixelBox> = emptyList(),
        val columnTextsInOrder: List<String> = emptyList(),
        val decisionNotes: List<String> = emptyList()
    )

    internal data class TrailingSanitizeResult(
        val text: String,
        val stripped: Boolean,
        val note: String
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
                            confidence = lineConf,
                            elements = line.elements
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
                            confidence = combinedConf,
                            elements = validLines.flatMap { it.elements }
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
        // 单字字框也可能偏窄。沿同一基线的单字缺乏分列证据，保留识别器的原始行序。
        val verticalClusters = clusterBoxes.indices.filter { i ->
            hasVerticalAspect(clusterBoxes[i].width, clusterBoxes[i].height)
        }
        val hasStackedVertical = verticalClusters.any { i ->
            val col = clusters[i]
            col.maxOf { it.box.centerY } - col.minOf { it.box.centerY } >= 0.4 * clusterBoxes[i].height
        }
        if (!hasStackedVertical) {
            if (verticalClusters.size < 2) return null
            val multiCharColumns = verticalClusters.count { i ->
                clusters[i].any { it.text.codePointCount(0, it.text.length) >= 2 }
            }
            val centerSpread = clusterBoxes.maxOf { it.centerY } - clusterBoxes.minOf { it.centerY }
            val sameBaseline = centerSpread <= 0.30 * clippedLineBox.height ||
                clusterBoxes.maxOf { it.bottom } - clusterBoxes.minOf { it.bottom } <= 0.20 * clippedLineBox.height
            if (multiCharColumns == 0 || (sameBaseline && multiCharColumns < 2 &&
                    clippedLineBox.width >= clippedLineBox.height)) return null
        }
        // 避免误拆普通横排短词行（横排词行通常整体宽远大于高且各词高度与行高一致、不呈多列竖排）
        val maxClusterHeight = clusterBoxes.maxOf { it.height }
        val maxClusterWidth = clusterBoxes.maxOf { it.width }
        if (clippedLineBox.width > clippedLineBox.height * 2.6 && maxClusterHeight < maxClusterWidth * 1.4) return null

        val splitLine = SplitLine(line.text.trim(), clusters.size)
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
                confidence = conf,
                splitLine = splitLine
            )
        }
    }

    private fun shouldSplitMultiLineBlock(
        lines: List<StructuredUnit>,
        script: OcrScript,
        image: ArgbImage?
    ): Boolean {
        if (lines.size <= 1) return false
        if (script == OcrScript.JAPANESE || script == OcrScript.CHINESE) {
            val vertCount = lines.count { hasVerticalAspect(it.box.width, it.box.height) }
            if (vertCount > lines.size / 2) return true
            // 当双列竖排中其中一列较短导致高宽比不足 1.35 时，若仍呈左右并排排列也应拆分为独立列
            if (vertCount >= 1 && lines.size >= 2) {
                var sideBySide = true
                for (i in 0 until lines.size - 1) {
                    val a = lines[i].box
                    val b = lines[i + 1].box
                    val hOverlap = horizontalOverlap(a, b)
                    if (hOverlap >= 0.30 * minOf(a.width, b.width) && !isSideNeighbor(a, b)) {
                        sideBySide = false
                        break
                    }
                }
                if (sideBySide) return true
            }
        }
        // 仅在多行倾斜角明显不一致时拆分；同一气泡内一致倾斜的对白行不应仅因倾斜被拆散
        val tilts = lines.map { polygonTiltDegrees(it.polygon) }
        val maxTilt = tilts.maxOrNull() ?: 0.0
        val minTilt = tilts.minOrNull() ?: 0.0
        if (maxTilt >= 12.0 && maxTilt - minTilt >= 15.0) return true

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

    /**
     * 对同一行带内高重叠、文本高度相似或相互包含的重复 OCR 框去重（如 f88_r2 中重叠识别出的 seating / sweating），
     * 严格要求垂直重叠 + 水平重叠 + 文本相似三重条件，避免误删上下堆叠的正常对白行。
     */
    private fun deduplicateOverlappingUnits(
        units: List<StructuredUnit>
    ): Pair<List<StructuredUnit>, Map<Int, String>> {
        if (units.size < 2) return units to emptyMap()
        val dropped = BooleanArray(units.size)
        val notes = mutableMapOf<Int, String>()

        for (i in units.indices) {
            if (dropped[i]) continue
            for (j in i + 1 until units.size) {
                if (dropped[j]) continue
                val a = units[i]
                val b = units[j]
                val inter = a.box.intersect(b.box) ?: continue
                val interArea = inter.width.toLong() * inter.height.toLong()
                if (interArea <= 0L) continue
                val areaA = a.box.width.toLong() * a.box.height.toLong()
                val areaB = b.box.width.toLong() * b.box.height.toLong()
                val minArea = minOf(areaA, areaB).coerceAtLeast(1L)
                val unionArea = (areaA + areaB - interArea).coerceAtLeast(1L)
                val iou = interArea.toFloat() / unionArea.toFloat()
                val containment = interArea.toFloat() / minArea.toFloat()
                val vOverlapRatio = verticalOverlap(a.box, b.box).toFloat() / minOf(a.box.height, b.box.height).coerceAtLeast(1).toFloat()
                val hOverlapRatio = horizontalOverlap(a.box, b.box).toFloat() / minOf(a.box.width, b.box.width).coerceAtLeast(1).toFloat()

                if (vOverlapRatio < 0.55f || hOverlapRatio < 0.45f) continue
                if (iou < 0.45f && containment < 0.65f) continue

                val sim = normalizedTextSimilarity(a.rawText, b.rawText)
                val normA = normalizeForDedup(a.rawText)
                val normB = normalizeForDedup(b.rawText)
                val isSubstring = normA.length >= 2 && normB.length >= 2 && (normA.contains(normB) || normB.contains(normA))
                if (!isSubstring && sim < 0.60) continue

                val keepA = pickPreferredDuplicate(a, b, normA, normB)
                val winner = if (keepA) a else b
                val loser = if (keepA) b else a
                val loserIdx = if (keepA) j else i
                dropped[loserIdx] = true
                val prevNote = notes[winner.id]
                val reason = "dedup_overlap_dropped:'${loser.rawText.trim()}'(iou=${"%.2f".format(iou)},sim=${"%.2f".format(sim)})"
                notes[winner.id] = if (prevNote == null) reason else "$prevNote; $reason"
                if (!keepA) break
            }
        }
        return units.filterIndexed { idx, _ -> !dropped[idx] } to notes
    }

    private fun pickPreferredDuplicate(
        a: StructuredUnit,
        b: StructuredUnit,
        normA: String,
        normB: String
    ): Boolean {
        val lenDiff = normA.length - normB.length
        if (lenDiff != 0) return lenDiff > 0
        val confA = a.confidence ?: 0f
        val confB = b.confidence ?: 0f
        if (abs(confA - confB) >= 0.04f) return confA > confB
        val punctA = a.rawText.count { it == '…' || it == '!' || it == '?' || it == '.' }
        val punctB = b.rawText.count { it == '…' || it == '!' || it == '?' || it == '.' }
        if (punctA != punctB) return punctA > punctB
        return a.inputOrder <= b.inputOrder
    }

    private fun normalizeForDedup(text: String): String = buildString {
        for (ch in text.lowercase()) {
            if (ch.isLetterOrDigit() || isCjk(ch.code)) append(ch)
        }
    }

    private fun normalizedTextSimilarity(a: String, b: String): Double {
        val s1 = normalizeForDedup(a)
        val s2 = normalizeForDedup(b)
        if (s1.isEmpty() || s2.isEmpty()) return 0.0
        if (s1 == s2) return 1.0
        val maxLen = maxOf(s1.length, s2.length)
        val dist = levenshteinDistance(s1, s2)
        return 1.0 - dist.toDouble() / maxLen.toDouble()
    }

    private fun levenshteinDistance(a: String, b: String): Int {
        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            System.arraycopy(curr, 0, prev, 0, prev.size)
        }
        return prev[b.length]
    }

    /**
     * 仅在可验证条件下剥离紧跟省略号/句末标点后的装饰符号误读数字（如爱心 ♡ 被误读为 9/6，出现 sweating..9）。
     * 绝不全局删除数字：对 "Room 9"、"at 9"、"3.9"、"19"、"No. 9" 等真实数字一律原样保留。
     */
    private fun sanitizeTrailingDecorativeMisread(
        unit: StructuredUnit,
        image: ArgbImage?
    ): TrailingSanitizeResult = sanitizeTrailingDecorativeMisreadText(
        text = unit.rawText,
        box = unit.box,
        lineConfidence = unit.confidence,
        elements = unit.elements,
        image = image
    )

    internal fun sanitizeTrailingDecorativeMisreadText(
        text: String,
        box: PixelBox,
        lineConfidence: Float?,
        elements: List<OcrElementInfo> = emptyList(),
        image: ArgbImage? = null
    ): TrailingSanitizeResult {
        val trimmed = text.trim()
        if (trimmed.length < 3) return TrailingSanitizeResult(trimmed, false, "")
        val lastChar = trimmed.last()
        if (lastChar != '9' && lastChar != '6') {
            return TrailingSanitizeResult(trimmed, false, "")
        }
        val beforeLast = trimmed.dropLast(1)
        // 若末尾数字前是空白、字母或普通数字（如 "Room 9"、"Room9"、"19"、"02"），绝不处理
        val prev = beforeLast.lastOrNull() ?: return TrailingSanitizeResult(trimmed, false, "")
        if (prev.isWhitespace() || prev.isLetterOrDigit()) {
            return TrailingSanitizeResult(trimmed, false, "")
        }
        val followsEllipsis = beforeLast.endsWith("…") || beforeLast.endsWith("..")
        val followsSentencePunct = (prev == '!' || prev == '?') &&
            beforeLast.length >= 2 &&
            beforeLast[beforeLast.length - 2].isLetter()
        if (!followsEllipsis && !followsSentencePunct) {
            return TrailingSanitizeResult(trimmed, false, "")
        }

        // 若是 "3..9" 等数字前缀异常，仍不误删
        val prefixWithoutPunct = beforeLast.trimEnd('.', '…', '!', '?')
        if (prefixWithoutPunct.isEmpty() || prefixWithoutPunct.last().isDigit()) {
            return TrailingSanitizeResult(trimmed, false, "")
        }

        val lastElem = elements.lastOrNull { it.text.trim() == lastChar.toString() || it.text.trim().endsWith(lastChar) }
        val elemConf = lastElem?.confidence
        val effectiveConf = elemConf ?: lineConfidence
        val lowConfEvidence = effectiveConf != null && (
            (followsEllipsis && effectiveConf < 0.72f) ||
                (followsSentencePunct && elemConf != null && elemConf < 0.65f)
            )

        var pixelEvidenceReason: String? = null
        if (image != null && box.width >= 16 && box.height >= 8) {
            val refBox = if (lastElem != null && !lastElem.box.isEmpty) lastElem.box else box
            val glyphBox = if (lastElem != null && lastElem.text.trim() == lastChar.toString()) {
                lastElem.box
            } else {
                val estW = (refBox.height * 0.75).toInt().coerceIn(6, (refBox.width / 3).coerceAtLeast(6))
                PixelBox((refBox.right - estW).coerceAtLeast(refBox.left), refBox.top, refBox.right, refBox.bottom)
            }
            val bodyBox = PixelBox(
                left = box.left,
                top = box.top,
                right = (glyphBox.left - 2).coerceAtLeast(box.left + 4),
                bottom = box.bottom
            )
            if (hasDecorativeChromaMismatch(image, bodyBox, glyphBox)) {
                pixelEvidenceReason = "chroma_mismatch"
            } else if (followsEllipsis && hasHeartLikeSilhouette(image, glyphBox)) {
                pixelEvidenceReason = "heart_shape"
            }
        }

        val evidence = when {
            pixelEvidenceReason != null -> pixelEvidenceReason
            lowConfEvidence -> "low_conf=${"%.2f".format(effectiveConf)}"
            else -> null
        }

        return if (evidence != null) {
            TrailingSanitizeResult(
                text = beforeLast,
                stripped = true,
                note = "trailing_symbol_misread_stripped:'$lastChar'(ctx=${if (followsEllipsis) "ellipsis" else "punct"}+$evidence)"
            )
        } else {
            TrailingSanitizeResult(
                text = trimmed,
                stripped = false,
                note = "trailing_digit_preserved:'$lastChar'(insufficient_evidence)"
            )
        }
    }

    private fun hasDecorativeChromaMismatch(image: ArgbImage, bodyBox: PixelBox, glyphBox: PixelBox): Boolean {
        val bodyClip = bodyBox.intersect(PixelBox(0, 0, image.width, image.height)) ?: return false
        val glyphClip = glyphBox.intersect(PixelBox(0, 0, image.width, image.height)) ?: return false
        val bodyBgLuma = estimateLocalBgLuma(image, bodyClip)
        val glyphBgLuma = estimateLocalBgLuma(image, glyphClip)

        fun avgForegroundColor(clip: PixelBox, bgLuma: Int): DoubleArray? {
            var sr = 0.0
            var sg = 0.0
            var sb = 0.0
            var satSum = 0.0
            var count = 0
            for (y in clip.top until clip.bottom) {
                for (x in clip.left until clip.right) {
                    val px = image.getPixel(x, y)
                    val luma = pixelLuma(px)
                    if (abs(luma - bgLuma) >= 35) {
                        val r = (px ushr 16) and 0xFF
                        val g = (px ushr 8) and 0xFF
                        val b = px and 0xFF
                        val maxC = maxOf(r, g, b)
                        val minC = minOf(r, g, b)
                        sr += r
                        sg += g
                        sb += b
                        satSum += if (maxC == 0) 0.0 else (maxC - minC).toDouble() / maxC.toDouble()
                        count++
                    }
                }
            }
            if (count < 6) return null
            return doubleArrayOf(sr / count, sg / count, sb / count, satSum / count)
        }

        val bodyStats = avgForegroundColor(bodyClip, bodyBgLuma) ?: return false
        val glyphStats = avgForegroundColor(glyphClip, glyphBgLuma) ?: return false
        val colorDist = hypot(hypot(bodyStats[0] - glyphStats[0], bodyStats[1] - glyphStats[1]), bodyStats[2] - glyphStats[2])
        val satDiff = abs(glyphStats[3] - bodyStats[3])
        return glyphStats[3] >= 0.35 && (colorDist >= 65.0 || satDiff >= 0.25)
    }

    private fun hasHeartLikeSilhouette(image: ArgbImage, glyphBox: PixelBox): Boolean {
        val clip = glyphBox.intersect(PixelBox(0, 0, image.width, image.height)) ?: return false
        if (clip.width < 8 || clip.height < 8) return false
        val bgLuma = estimateLocalBgLuma(image, clip)
        val midX = (clip.left + clip.right) / 2
        val topY = clip.top + clip.height / 5
        val botY = clip.bottom - maxOf(2, clip.height / 4)

        var topCenterInk = 0
        var topLeftInk = 0
        var topRightInk = 0
        var botCenterInk = 0
        var botOuterInk = 0

        for (y in clip.top until topY.coerceAtLeast(clip.top + 1)) {
            for (x in clip.left until clip.right) {
                if (abs(pixelLuma(image.getPixel(x, y)) - bgLuma) >= 40) {
                    when {
                        abs(x - midX) <= maxOf(1, clip.width / 8) -> topCenterInk++
                        x < midX -> topLeftInk++
                        else -> topRightInk++
                    }
                }
            }
        }
        for (y in botY.coerceAtMost(clip.bottom - 1) until clip.bottom) {
            for (x in clip.left until clip.right) {
                if (abs(pixelLuma(image.getPixel(x, y)) - bgLuma) >= 40) {
                    if (abs(x - midX) <= maxOf(1, clip.width / 4)) botCenterInk++ else botOuterInk++
                }
            }
        }
        return topLeftInk >= 2 && topRightInk >= 2 && topCenterInk < minOf(topLeftInk, topRightInk) &&
            botCenterInk >= 2 && botOuterInk <= botCenterInk / 2
    }

    /**
     * 分组后角色判定：
     * - 颜色、倾斜度或装饰字体本身不足以把多行对白或正常句子判为 SFX_OR_DISPLAY；
     * - 仅对孤立的超大字号拟声词/艺术字，或孤立且明显倾斜的短拟声词/紧凑符号标记 SFX_OR_DISPLAY。
     */
    private fun isSfxOrDisplayGroup(
        group: StructuredGroup,
        allMainGroups: List<StructuredGroup>,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        if (group.lineCount != 1 || group.partsInOrder.size != 1) return false
        val unit = group.partsInOrder.single()
        val trimmed = unit.rawText.trim()
        if (trimmed.isEmpty()) return false

        val minScreen = minOf(screenWidth, screenHeight)
        val absOversizedThreshold = maxOf(64.0, 0.068 * minScreen)
        val dims = allMainGroups.map { groupGlyphDim(it) }.sorted()
        val medianDim = dims[dims.size / 2]
        val dim = groupGlyphDim(group)

        val sameSizePagePeers = allMainGroups.count { other ->
            if (other === group) return@count false
            val otherDim = groupGlyphDim(other)
            maxOf(dim, otherDim) <= 1.35 * minOf(dim, otherDim)
        }
        val matchesPageBodyFont = allMainGroups.size >= 3 &&
            sameSizePagePeers >= 2 &&
            dim <= 1.35 * medianDim &&
            dim < 0.11 * minScreen

        if (dim >= absOversizedThreshold &&
            !matchesPageBodyFont &&
            !hasCloseSameSizeGroupPeer(group, allMainGroups)
        ) {
            return true
        }
        if (allMainGroups.size >= 2 &&
            trimmed.length <= 12 &&
            dim >= maxOf(50.0, 2.1 * medianDim) &&
            !hasCloseSameSizeGroupPeer(group, allMainGroups)
        ) {
            return true
        }

        // 仅倾斜度 >= 15° 且本身是孤立无空格的短拟声词/全大写短喊声时标 SFX；
        // 普通英文对白（带空格、多词、或小写单词如 "sweating…"）一律保留为 DIALOGUE。
        val tilt = polygonTiltDegrees(unit.polygon)
        if (tilt >= 15.0 && !trimmed.any(Char::isWhitespace) && trimmed.length <= 8) {
            val hasCjkOrHangul = trimmed.codePoints().anyMatch(::isCjk)
            val isAllCapsShout = trimmed.any { it.isLetter() } && trimmed.none { it.isLowerCase() }
            if (hasCjkOrHangul || isAllCapsShout) {
                return true
            }
        }
        return false
    }

    private fun groupGlyphDim(group: StructuredGroup): Double =
        if (group.orientation == TextOrientation.VERTICAL) {
            group.box.width.toDouble() / group.lineCount.coerceAtLeast(1)
        } else {
            group.box.height.toDouble() / group.lineCount.coerceAtLeast(1)
        }

    private fun hasCloseSameSizeGroupPeer(target: StructuredGroup, groups: List<StructuredGroup>): Boolean {
        val targetDim = groupGlyphDim(target)
        val maxDist = maxOf(2.0 * targetDim, 48.0)
        return groups.any { other ->
            if (other === target) return@any false
            val otherDim = groupGlyphDim(other)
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
        image: ArgbImage?,
        screenWidth: Int,
        screenHeight: Int
    ): Set<StructuredUnit> {
        if (units.size < 2) return emptySet()
        val absOversizedThreshold = maxOf(64.0, 0.068 * minOf(screenWidth, screenHeight))
        val anchorCandidates = units.filter { u ->
            val dim = unitGlyphDim(u)
            val isTiltedCompactSfx = polygonTiltDegrees(u.polygon) >= 15.0 &&
                !u.rawText.trim().any(Char::isWhitespace) &&
                u.rawText.trim().length <= 8
            dim < absOversizedThreshold && !isTiltedCompactSfx
        }
        val result = LinkedHashSet<StructuredUnit>()
        for (unit in units) {
            if (!isSmallNoteAgainstNeighbors(unit, anchorCandidates, image)) continue
            // A narrow vertical subtitle wedged between two overlapping body
            // columns belongs to that speech. Keep its text and box in reading
            // order instead of placing a second caption outside the balloon.
            val b = unit.box
            val interlinear = isVerticalCandidate(unit) && b.height >= 3 * b.width &&
                unit.rawText.any { it in 'ぁ'..'ヿ' } && listOf(false, true).all { right ->
                    anchorCandidates.any { peer ->
                        val a = peer.box
                        peer !== unit && isVerticalCandidate(peer) && (a.centerX > b.centerX) == right &&
                            a.width > b.width && a.width <= 2.2 * b.width &&
                            horizontalOverlap(a, b) in 1..(b.width * .55).toInt() &&
                            verticalOverlap(a, b) >= minOf(a.height, b.height) * .8 &&
                            abs(a.top - b.top) <= b.width &&
                            (image == null || !hasVerticalBarrier(image, a, b))
                    }
                }
            if (!interlinear) result.add(unit)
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
            val column = bestMatch(columns) { it.matchCost(unit, image) }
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
        // Two touching one-glyph crops can compete for the very same column.
        // Do not let a lone Latin fragment win by a one-pixel center offset.
        // It stays independent for the normal text/context filter.
        val ch = unit.rawText.trim().singleOrNull()
        if (ch != null && (ch in 'a'..'z' || ch in 'A'..'Z') && seeds.any { peer ->
                val a = peer.box
                peer.rawText.trim().singleOrNull()?.let { isCjk(it.code) } == true &&
                    horizontalOverlap(a, box) >= .85 * minOf(a.width, box.width) &&
                    verticalOverlap(a, box) >= .25 * minOf(a.height, box.height) &&
                    abs(a.centerX - box.centerX) <= minOf(a.width, box.width) * .15
            }
        ) return false
        return seeds.any { isVerticalSliceOf(box, it.box, image) }
    }

    private fun mergeStructuredVertical(
        units: List<StructuredUnit>,
        screenWidth: Int,
        image: ArgbImage?
    ): List<StructuredGroup> {
        val columns = mutableListOf<StructuredVerticalColumn>()
        for (unit in units) {
            val column = bestMatch(columns) { it.matchCost(unit, image) }
            if (column == null) columns.add(StructuredVerticalColumn(unit)) else column.append(unit)
        }

        val bubbles = mutableListOf<StructuredVerticalBubble>()
        for (column in columns.sortedWith(structuredColumnOrder)) {
            val bubble = bestMatch(bubbles) { it.matchCost(column, screenWidth, image) }
            if (bubble == null) bubbles.add(StructuredVerticalBubble(column)) else bubble.append(column)
        }
        return bubbles.map { it.toGroup() }
    }

    private class StructuredVerticalColumn(first: StructuredUnit) {
        val parts = mutableListOf(first)
        var box = first.box
            private set

        fun matchCost(unit: StructuredUnit, image: ArgbImage?): Double? {
            val next = unit.box
            val hint = unit.bubbleHint
            if (hint != null && parts.any { it.bubbleHint != null && it.bubbleHint != hint }) return null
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

        fun matchCost(column: StructuredVerticalColumn, screenWidth: Int, image: ArgbImage?): Double? {
            val next = column.box
            val adjacent = columns.last().box
            val anchor = columns.first().box
            if (!similarWidth(adjacent, next, 2.2) || !similarWidth(anchor, next, 2.2)) return null
            if (!allowsColumnOverlap(adjacent, next)) return null
            if (!alignedInBubble(adjacent, next) || !alignedInBubble(anchor, next)) return null

            val gap = horizontalGap(adjacent, next)
            val glyphWidth = averageWidth(adjacent, next)
            val hint = column.parts.firstNotNullOfOrNull { it.bubbleHint }
            if (hint != null && columns.any { col ->
                    col.parts.any { it.bubbleHint != null && it.bubbleHint != hint }
                }) return null
            val sameBubble = hint != null && column.parts.all { it.bubbleHint == hint } &&
                columns.all { col -> col.parts.all { it.bubbleHint == hint } }
            val baseMaxGap = minOf(maxOf(1.35 * glyphWidth, 0.03 * screenWidth), 1.55 * glyphWidth)
            val wideGapAllowed = !sameBubble && gap > baseMaxGap &&
                image != null &&
                gap <= 2.35 * glyphWidth &&
                verticalOverlap(adjacent, next) >= 0.45 * minOf(adjacent.height, next.height) &&
                !hasVerticalBarrier(image, adjacent, next) &&
                hasUniformSameBubbleGap(image, adjacent, next)
            if (!sameBubble && gap > baseMaxGap && !wideGapAllowed) return null

            val meanColumnWidth = (totalColumnWidth + next.width) / (columns.size + 1)
            val maxGroupWidth = if (wideGapAllowed) {
                minOf(0.50 * screenWidth, 16.0 * meanColumnWidth)
            } else {
                minOf(0.42 * screenWidth, 13.0 * meanColumnWidth)
            }
            if (!sameBubble && box.union(next).width > maxGroupWidth) return null

            // 像素级气泡边框防串译：两列中间缝隙存在贯穿轮廓线则拒绝跨泡合并。
            if (image != null && !wideGapAllowed && hasVerticalBarrier(image, adjacent, next)) return null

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
        return columns.filterIndexed { index, col ->
            if (index != 0 && index != columns.lastIndex) return@filterIndexed true
            if (col.parts.any { it.lineHints.isNotEmpty() }) return@filterIndexed true
            val text = joinReadingOrderText(col.parts.map { it.rawText }).trim()
            if (text.length != 1) return@filterIndexed true
            val ch = text[0]
            val isStrayAsciiOrQuote = ch in 'A'..'Z' || ch in 'a'..'z' || ch in "'\"`|"
            if (!isStrayAsciiOrQuote) return@filterIndexed true
            val avgConf = averageConfidence(col.parts.mapNotNull { it.confidence })
            val isAsciiLetter = ch in 'A'..'Z' || ch in 'a'..'z'
            // ML Kit 部分脚本/模型会返回 null 置信度：无显式低置信度证据时保留合法单字母列，仅过滤明确低置信度或孤立标点噪声。
            if (isAsciiLetter && (avgConf == null || avgConf >= 0.62f)) return@filterIndexed true
            if (avgConf != null && avgConf >= 0.62f) return@filterIndexed true
            val tinyRelativeToBubble = col.box.height <= (medianCjkHeight * 0.42).toInt()
            !(tinyRelativeToBubble && col.parts.size == 1)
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
            val hint = next.bubbleHint
            if (hint != null && parts.any { it.bubbleHint != null && it.bubbleHint != hint }) return null
            val last = parts.last()
            val a = last.box
            val b = next.box
            val h1 = a.height.toDouble() / last.lineCount
            val h2 = b.height.toDouble() / next.lineCount
            val height = minOf(h1, h2)
            if (maxOf(h1, h2) > 1.65 * height) return null

            val tiltA = polygonTiltDegrees(last.polygon)
            val tiltB = polygonTiltDegrees(next.polygon)
            val maxTilt = maxOf(tiltA, tiltB)
            val tiltDiff = abs(tiltA - tiltB)
            // 倾斜角差异过大通常属于不同气泡或效果字，拒绝误合并
            if (maxTilt >= 8.0 && tiltDiff > 14.0) return null
            val consistentlyTilted = maxTilt >= 6.0 && tiltDiff <= 10.0

            val gap = b.top - a.bottom
            // DBNet expands both edges of each row. Dense horizontal body text
            // can overlap the neighbouring box by a third of the line height.
            // Only relax spacing within one left-aligned column, never across a
            // gutter or between unrelated labels or short effects.
            val compactColumn = maxTilt < 6.0 && minOf(a.width, b.width) >= 4 * height &&
                abs(a.left - b.left) <= 0.65 * height && maxOf(h1, h2) <= screenWidth * 0.056
            val minGap = when {
                consistentlyTilted -> -0.68 * height
                compactColumn -> -0.46 * height
                else -> -0.2 * height
            }
            if (compactColumn && (lineCount + next.lineCount > 5 || gap > 0.38 * height)) return null
            val shortLabels = maxOf(a.width, b.width) <= 3.5 * height
            val maxGap = height * (if (shortLabels) 0.70 else 0.95)
            if (gap < minGap || gap > maxGap) return null
            if (consistentlyTilted && (b.centerY - a.centerY) < 0.35 * height) return null

            val overlap = horizontalOverlap(a, b)
            val leftOffset = abs(a.left - b.left)
            if (overlap <= 0) return null
            val minOverlapRatio = if (consistentlyTilted) 0.35 else 0.50
            if (overlap < minOverlapRatio * minOf(a.width, b.width) && leftOffset > 0.65 * height) return null

            val unionWidth = bounds.union(b).width
            val maxWidth = maxOf(widest, b.width)
            val allowedGrowRatio = if (consistentlyTilted) 0.32 else 0.25
            val allowedGrowScreen = if (consistentlyTilted) 0.08 else 0.06
            if (unionWidth - maxWidth > minOf(allowedGrowRatio * maxWidth, allowedGrowScreen * screenWidth)) return null

            val offset = minOf(leftOffset, abs(a.centerX - b.centerX))
            val maxOffsetRatio = if (consistentlyTilted) 0.32 else 0.25
            if (offset > maxOf(1.5 * height, maxOffsetRatio * maxWidth)) return null

            if (image != null && hasHorizontalBarrier(image, a, b)) return null
            // A URL must remain filtered on its own. Joining it with the preceding
            // paragraph would incorrectly withhold the entire paragraph.
            fun address(unit: StructuredUnit): Boolean =
                com.screentrans.app.translator.TranslationContentFilter.classifyTextOnly(
                    unit.rawText
                ).category.requiresVisionExclusion
            if (address(last) != address(next)) return null
            // Do not join a logo to a clean line: the combined string is no longer
            // a standalone mark, and blocking the whole paragraph loses dialogue.
            if (com.screentrans.app.translator.TranslationContentFilter.isStandaloneComicMark(last.rawText) ||
                com.screentrans.app.translator.TranslationContentFilter.isStandaloneComicMark(next.rawText)
            ) return null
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
        // 相交或相切的扩框没有空隙，改扫两列中心之间的开区间，避免漏掉被扩框覆盖的边线。
        val betweenCenters = leftBox.right >= rightBox.left
        if (betweenCenters && !allowsColumnOverlap(leftBox, rightBox)) return false
        val gapLeft = (if (betweenCenters) leftBox.centerX + 1 else leftBox.right).coerceIn(0, image.width)
        val gapRight = (if (betweenCenters) rightBox.centerX else rightBox.left).coerceIn(0, image.width)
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
        // 中心间可能包含两列字形，不能把多个字的零散笔画按行累加成边框。
        if (betweenCenters) return runRatio >= 0.72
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
     * 宽列距同泡强证据校验（仅用于 1.55×~2.35× 字宽之间的宽松竖排气泡）：
     * 要求两列两侧局部底色高度一致，且两列之间缝隙带内 >= 88% 的采样像素属于同一均匀底色，
     * 任何气泡黑边、异色漫画底图或密集网点都会直接拒绝，避免跨气泡误合并。
     */
    private fun hasUniformSameBubbleGap(image: ArgbImage, boxA: PixelBox, boxB: PixelBox): Boolean {
        val (leftBox, rightBox) = if (boxA.centerX <= boxB.centerX) boxA to boxB else boxB to boxA
        val gapLeft = (leftBox.right + 1).coerceIn(0, image.width)
        val gapRight = (rightBox.left - 1).coerceIn(0, image.width)
        val gapWidth = gapRight - gapLeft
        if (gapWidth < 4) return false

        val spanTop = maxOf(leftBox.top, rightBox.top).coerceIn(0, image.height)
        val spanBottom = minOf(leftBox.bottom, rightBox.bottom).coerceIn(0, image.height)
        val spanHeight = spanBottom - spanTop
        if (spanHeight < 12) return false

        val bgLeft = estimateLocalBgRgb(image, leftBox)
        val bgRight = estimateLocalBgRgb(image, rightBox)
        if (maxChannelDelta(bgLeft, bgRight) > 22) return false

        val refR = ((bgLeft ushr 16 and 0xFF) + (bgRight ushr 16 and 0xFF)) / 2
        val refG = ((bgLeft ushr 8 and 0xFF) + (bgRight ushr 8 and 0xFF)) / 2
        val refB = ((bgLeft and 0xFF) + (bgRight and 0xFF)) / 2

        val stepX = (gapWidth / 16).coerceAtLeast(1)
        val stepY = (spanHeight / 20).coerceAtLeast(1)
        var total = 0
        var matching = 0
        var y = spanTop
        while (y < spanBottom) {
            var x = gapLeft
            while (x < gapRight) {
                val p = image.getPixel(x, y)
                val dr = abs((p ushr 16 and 0xFF) - refR)
                val dg = abs((p ushr 8 and 0xFF) - refG)
                val db = abs((p and 0xFF) - refB)
                total++
                if (maxOf(dr, dg, db) <= 24) matching++
                x += stepX
            }
            y += stepY
        }
        return total >= 24 && matching.toDouble() / total >= 0.88
    }

    private fun estimateLocalBgRgb(image: ArgbImage, box: PixelBox): Int {
        val clipped = box.intersect(PixelBox(0, 0, image.width, image.height)) ?: return 0xFFFFFFFF.toInt()
        val ring = clipped.expand(4, 4).intersect(PixelBox(0, 0, image.width, image.height)) ?: clipped
        val samples = IntArray(64)
        var count = 0
        val stepX = (ring.width / 8).coerceAtLeast(1)
        val stepY = (ring.height / 8).coerceAtLeast(1)
        var x = ring.left
        while (x < ring.right && count < samples.size) {
            samples[count++] = image.getPixel(x, ring.top)
            if (count < samples.size) samples[count++] = image.getPixel(x, (ring.bottom - 1).coerceAtLeast(ring.top))
            x += stepX
        }
        var y = ring.top
        while (y < ring.bottom && count < samples.size) {
            samples[count++] = image.getPixel(ring.left, y)
            if (count < samples.size) samples[count++] = image.getPixel((ring.right - 1).coerceAtLeast(ring.left), y)
            y += stepY
        }
        if (count == 0) return 0xFFFFFFFF.toInt()
        // 取高亮度/低梯度中位像素（过滤少量边界笔画）
        val lumas = IntArray(count) { pixelLuma(samples[it]) }
        val sortedIdx = (0 until count).sortedBy { lumas[it] }
        val medianLuma = lumas[sortedIdx[count / 2]]
        // 亮底取 75% 分位避开黑字，暗底取 25% 分位避开白字
        val pickIdx = if (medianLuma >= 120) sortedIdx[(count * 3) / 4] else sortedIdx[count / 4]
        return samples[pickIdx]
    }

    private fun maxChannelDelta(argbA: Int, argbB: Int): Int {
        val dr = abs((argbA ushr 16 and 0xFF) - (argbB ushr 16 and 0xFF))
        val dg = abs((argbA ushr 8 and 0xFF) - (argbB ushr 8 and 0xFF))
        val db = abs((argbA and 0xFF) - (argbB and 0xFF))
        return maxOf(dr, dg, db)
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

    // 韩文行间通常有词界。只在紧邻行出现断词迹象时连写，避免把整段对白粘成一个词。
    private val koreanSuffixes = setOf(
        "은", "는", "이", "가", "을", "를", "의", "에", "에서", "에게", "으로", "로",
        "도", "만", "다", "요", "세요", "니다", "습니다", "입니다", "합니다", "하세요"
    )

    private fun continuesKoreanWord(previous: String, next: String, a: PixelBox?, b: PixelBox?): Boolean {
        if (a != null && b != null && b.top - a.bottom > 0.30 * minOf(a.height, b.height)) return false
        val tail = previous.takeLastWhile { it in '가'..'힣' }
        val head = next.takeWhile { it in '가'..'힣' }
        if (tail.isEmpty() || head.isEmpty()) return false
        if (head in koreanSuffixes) return true
        // 单音节残片紧随满行，例如 학 / 교에 간다。独立代词仍与下一词分开。
        if (a == null || b == null || tail.length != 1 || tail[0] in "나너저그이내네왜또더잘안못") return false
        return previous.length > 1 || head.length == 1 || head.last() in "은는이가을를에의"
    }

    internal fun joinReadingOrderText(parts: List<String>, boxes: List<PixelBox?> = emptyList()): String {
        val lines = parts.flatMap { it.lines() }.map { it.trim() }.filter { it.isNotEmpty() }
        val aligned = boxes.size == lines.size
        return buildString {
            for ((index, line) in lines.withIndex()) {
                if (isNotEmpty()) {
                    val before = codePointBefore(length)
                    val after = line.codePointAt(0)
                    val korean = UnicodeScript.of(before) == UnicodeScript.HANGUL ||
                        UnicodeScript.of(after) == UnicodeScript.HANGUL
                    val insertSpace = when {
                        korean && Character.isLetterOrDigit(before) && Character.isLetterOrDigit(after) ->
                            !continuesKoreanWord(
                                lines[index - 1], line,
                                if (aligned) boxes[index - 1] else null,
                                if (aligned) boxes[index] else null
                            )
                        KoreanSfxPreprocessor.containsHangul(line) && last() in ".!?," -> true
                        else -> !isCjk(before) && !isCjk(after)
                    }
                    if (insertSpace) append(' ')
                }
                append(line)
            }
        }
    }

    private fun averageConfidence(values: List<Float>): Float? {
        val valid = values.filter { it.isFinite() && it > 0f }.map { it.coerceIn(0f, 1f) }
        return if (valid.isEmpty()) null else valid.average().toFloat()
    }

    internal fun isCjk(codePoint: Int): Boolean = when (UnicodeScript.of(codePoint)) {
        UnicodeScript.HAN, UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA, UnicodeScript.HANGUL -> true
        else -> codePoint in 0x3001..0x303F || codePoint == 0x30FC || codePoint == 0xFF70 ||
            codePoint in 0xFE10..0xFE19 || codePoint in 0xFE30..0xFE4F ||
            codePoint in 0xFF01..0xFF0F || codePoint in 0xFF1A..0xFF20 ||
            codePoint in 0xFF3B..0xFF40 || codePoint in 0xFF5B..0xFF65
    }
}
