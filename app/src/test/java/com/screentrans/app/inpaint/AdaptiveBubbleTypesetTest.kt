package com.screentrans.app.inpaint

import com.screentrans.app.model.Mask2D
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.TextRegion
import com.screentrans.app.ocr.TextOrientation
import kotlin.math.ceil
import kotlin.math.floor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveBubbleTypesetTest {
    private val density = 3.25f
    private val shortDialogue = "从明天起我可就帮不了你了。"
    private val longDialogue = "我会作为“勇者”……打倒魔王再回来。"

    private fun mask(w: Int, h: Int, inside: (Int, Int) -> Boolean = { _, _ -> true }) =
        Mask2D(17, 31, w, h, ByteArray(w * h) { i -> if (inside(i % w, i / w)) 0xFF.toByte() else 0 })

    private fun layout(
        text: String,
        mask: Mask2D,
        preferVertical: Boolean = false,
        compact: Boolean = true,
        scaleX: Float = 1f,
        scaleY: Float = 1f,
        sourcePx: Float = 7.5f * density
    ) = BubbleTypesetter.typeset(
        text, mask, -1, density, { s, size -> s.length * size }, { it * 1.25f },
        scaleX, scaleY, sourceGlyphSizePx = sourcePx,
        preferVertical = preferVertical, allowCompactAdaptiveMin = compact
    )

    private fun assertInside(result: BubbleTypesetResult, mask: Mask2D, scaleX: Float = 1f) {
        assertTrue(result.reason, result.fit)
        assertTrue(result.lines.isNotEmpty())
        val bounds = requireNotNull(result.typesetBoundsInFrame)
        assertEquals(bounds, bounds.intersect(mask.bounds))
        for (line in result.lines) {
            if (line.text.isEmpty()) continue
            val left = floor(line.xInFrame).toInt()
            val right = ceil(line.xInFrame + line.widthPx / scaleX).toInt()
            val top = floor(line.topInFrame).toInt()
            val bottom = ceil(line.bottomInFrame).toInt()
            assertTrue(left < right && top < bottom)
            assertTrue(line.baselineYInFrame in line.topInFrame..line.bottomInFrame)
            if (line.isVertical) {
                assertTrue(line.charStepInFrame > 0f)
                val lastBaseline = line.baselineYInFrame + line.text.lastIndex * line.charStepInFrame
                assertTrue(lastBaseline < line.bottomInFrame)
            }
            for (y in top until bottom) for (x in left until right) {
                if (!mask.isInside(x, y)) throw AssertionError("($x,$y) 越过安全轮廓")
            }
        }
    }

    @Test fun highDensityNarrowBubblesFitBothDialoguesOnlyAfterStandardRangeFails() {
        val safe = mask(96, 220)
        for (text in listOf(shortDialogue, longDialogue)) {
            val standard = layout(text, safe, compact = false)
            assertFalse(standard.fit)
            assertEquals(11.5f * density, standard.minFontSizePx, 0.001f)

            val result = layout(text, safe)
            assertInside(result, safe)
            assertTrue(result.fontSizePx >= result.minFontSizePx)
            assertTrue(result.minFontSizePx >= 6.5f * density)
            assertTrue(result.fontSizePx < 11.5f * density)
            assertTrue(result.lines.all { it.isVertical })
            assertEquals(BubbleTypesetter.mapVerticalPunctuation(text), result.lines.joinToString("") { it.text })
            assertFalse(result.hasTrailingOrphan)
            for (line in result.lines) {
                assertFalse(line.text.first() in "﹂︙”，。！？")
                assertFalse(line.text.last() in "﹁“")
            }
        }
    }

    @Test fun verticalColumnCentersAndEndPaddingRemainSafeAtHighDensity() {
        val safe = mask(96, 220)
        for (text in listOf("你一个人快逃！", "从明天起我可帮不了你了", shortDialogue, longDialogue)) {
            val result = layout(text, safe, preferVertical = true)
            assertInside(result, safe)
            assertEquals(BubbleTypesetter.mapVerticalPunctuation(text), result.lines.joinToString("") { it.text })
            assertVerticalSpacing(result, safe, 1.24f)
        }
    }

    @Test fun tightColumnsKeepPunctuationClearOfBothEndsEvenAtCompactSpacing() {
        val safe = mask(50, 150)
        val result = layout("快逃！\n小心？", safe, preferVertical = true)
        assertInside(result, safe)
        assertEquals(listOf("快逃！", "小心？"), result.lines.map { it.text })
        assertVerticalSpacing(result, safe, 1.15f)
    }

    @Test fun automaticVerticalBreaksBalanceEveryColumnAndPreserveExplicitSingles() {
        for ((text, height) in listOf("至少你一个人快逃！" to 150, "咕啊啊……！" to 125)) {
            val safe = mask(72, height)
            val result = layout(text, safe, preferVertical = true)
            assertInside(result, safe)
            val columns = result.lines.map { it.text }
            assertTrue("$text $columns", columns.size >= 2 && result.lines.all { it.isVertical })
            assertEquals(BubbleTypesetter.mapVerticalPunctuation(text), columns.joinToString(""))
            val counts = columns.map { BubbleTypesetter.graphemes(it).size }
            assertTrue("$text $counts", counts.all { it >= 2 })
            assertTrue("$text $counts", counts.max() - counts.min() <= 2)
            assertFalse(result.hasTrailingOrphan)
        }
        val explicit = layout("你\n快逃\n啊", mask(144, 260), preferVertical = true)
        assertTrue(explicit.fit && explicit.lines.all { it.isVertical })
        assertEquals(listOf("你", "快逃", "啊"), explicit.lines.map { it.text })
        assertFalse(explicit.hasTrailingOrphan)
    }

    @Test fun verticalMiddleSingleCanReflowAcrossHanWordBoundaries() {
        // 每列只有三个字格。整词分列为「谢谢，」「我」「知道！」，中列要通过重选断点消除。
        val safe = mask(72, 84)
        val text = "谢谢，我知道！"
        val result = layout(text, safe, preferVertical = true)
        assertInside(result, safe)
        assertTrue(result.lines.all { it.isVertical })
        assertEquals(text, result.lines.joinToString("") { it.text })
        assertEquals(listOf(2, 2, 3), result.lines.map { it.text.length }.sorted())
        assertTrue(result.lines.none { it.text.first() in "，！" })
        assertFalse(result.hasTrailingOrphan)
    }

    @Test fun narrowThreeColumnBubbleUsesLastSpacingOnlyWhenWiderStepsCannotFit() {
        // 最小字号 21.125px，三列连同左右留白依次需要 77.74、73.94、71.83px。
        val text = "为了倒下的同伴和等待我们归来的人们"
        for ((width, step) in listOf(72 to 1.10f, 75 to 1.15f, 79 to 1.24f)) {
            val safe = mask(width, 148)
            val result = layout(text, safe, preferVertical = true)
            assertInside(result, safe)
            assertEquals(3, result.lines.size)
            assertTrue(result.lines.all { it.isVertical })
            assertEquals(text, result.lines.joinToString("") { it.text })
            assertEquals(step, result.lineSpacingFactor, 0.001f)
            for ((right, left) in result.lines.zipWithNext()) {
                assertEquals(step * result.fontSizePx, right.xInFrame - left.xInFrame, 0.001f)
            }
        }
    }

    @Test fun verticalFontMetricsCenterFirstAndLastGlyphsWithUnequalScales() {
        val result = layout("快逃！\n等等…", mask(48, 176), preferVertical = true, scaleX = 2f, scaleY = 1.25f)
        assertTrue(result.fit && result.lines.size == 2 && result.lines.all { it.isVertical })
        assertEquals("等等︙", result.lines.last().text)
        val ascent = -0.94f * result.fontSizePx
        val descent = 0.20f * result.fontSizePx
        for (line in result.lines) {
            val step = line.charStepInFrame * 1.25f
            val first = BubbleTypesetter.centeredVerticalBaseline(line.baselineYInFrame * 1.25f, step, ascent, descent)
            val last = first + (BubbleTypesetter.graphemes(line.text).size - 1) * step
            assertEquals(line.topInFrame * 1.25f + step / 2f, first + (ascent + descent) / 2f, 0.001f)
            assertEquals(line.bottomInFrame * 1.25f - step / 2f, last + (ascent + descent) / 2f, 0.001f)
        }
    }

    private fun assertVerticalSpacing(result: BubbleTypesetResult, safe: Mask2D, minStep: Float) {
        val lines = result.lines
        assertTrue(lines.size >= 2 && lines.all { it.isVertical })
        fun centerX(line: FrameTypesetLine) = line.xInFrame + line.widthPx / 2f
        assertEquals(safe.originX + safe.width / 2f, (centerX(lines.first()) + centerX(lines.last())) / 2f, 0.01f)
        for ((right, left) in lines.zipWithNext()) {
            val step = centerX(right) - centerX(left)
            assertTrue(step >= 1.14f * result.fontSizePx)
            assertTrue(step + 0.001f >= minStep * result.fontSizePx)
        }
        val pad = maxOf(2f, result.fontSizePx * 0.16f)
        for (line in lines) {
            val end = line.topInFrame + BubbleTypesetter.graphemes(line.text).size * line.charStepInFrame
            assertEquals(line.bottomInFrame, end, 0.001f)
            assertTrue(line.topInFrame - safe.bounds.top >= pad - 0.001f)
            assertTrue(safe.bounds.bottom - end >= pad - 0.001f)
            assertEquals(safe.originY + safe.height / 2f, (line.topInFrame + end) / 2f, 0.01f)
        }
    }

    @Test fun verticalColumnsReadRightToLeftAndKeepMappedPunctuationAndBlankParagraphs() {
        val safe = mask(144, 330)
        val result = layout("「勇者」\r\n\r\n明天…", safe, preferVertical = true)
        assertInside(result, safe)
        assertEquals(listOf("﹁勇者﹂", "", "明天︙"), result.lines.map { it.text })
        assertTrue(result.lines.all { it.isVertical })
        assertTrue(result.lines.zipWithNext().all { (a, b) -> a.xInFrame > b.xInFrame })
        assertFalse(result.hasTrailingOrphan)
        assertTrue(result.fontSizePx >= 11.5f * density)
    }

    @Test fun ovalChecksFullColumnWidthAndRespectsUnequalAxisScales() {
        val safe = mask(48, 176) { x, y ->
            val dx = (x + 0.5f - 24f) / 24f
            val dy = (y + 0.5f - 88f) / 88f
            dx * dx + dy * dy <= 1f
        }
        val result = layout(shortDialogue, safe, scaleX = 2f, scaleY = 1.25f)
        assertInside(result, safe, scaleX = 2f)
        assertTrue(result.lines.size >= 2)
        assertTrue(result.lines.all { it.isVertical })
        assertEquals(shortDialogue, result.lines.joinToString("") { it.text })
        for (line in result.lines) {
            assertTrue(line.charStepInFrame * 1.25f >= result.fontSizePx)
        }
    }

    @Test fun verticalSpansRespectHolesThresholdAndGlobalOrigin() {
        val safe = mask(3, 10) { x, y -> x == 1 && y !in 3..4 }
        assertNull(safe.widestVerticalSpanAt(16))
        assertNull(safe.widestVerticalSpanAt(17))
        assertEquals(36..40, safe.widestVerticalSpanAt(18))
        safe.alpha[7 * safe.width + 1] = 127
        assertEquals(31..33, safe.widestVerticalSpanAt(18))
        assertEquals(36..40, safe.widestVerticalSpanAt(18, threshold = 127))
    }

    @Test fun inflatedSourceEstimateRetriesWithinTheExistingReadableFloor() {
        val safe = mask(116, 156)
        val text = "请把这句话完整地放进气泡里面并且保持清晰可读"
        val result = layout(text, safe, preferVertical = true, sourcePx = 55f)
        assertFalse(layout(text, safe, compact = false, sourcePx = 55f).fit)
        assertInside(result, safe)
        assertEquals(6.5f * density, result.minFontSizePx, 0.001f)
        assertTrue(result.fontSizePx >= result.minFontSizePx)
        assertEquals(text, result.lines.joinToString("") { it.text })
    }

    @Test fun tooSmallForEvenCompactTextNeverReturnsPartialLines() {
        val result = layout(longDialogue.repeat(4), mask(45, 68), preferVertical = true)
        assertFalse(result.fit)
        assertEquals(6.5f * density, result.minFontSizePx, 0.001f)
        assertTrue(result.fontSizePx >= result.minFontSizePx)
        assertTrue(result.lines.isEmpty())
        assertNull(result.typesetBoundsInFrame)
        assertTrue(result.perLineAvailableWidthsPx.isNotEmpty())
    }

    @Test fun originalGlyphSizeGuidesBothFontLimitsOnTheSameSmallBubble() {
        val safe = mask(96, 220)
        val small = 6.5f * density
        val larger = 10f * density
        val smallCap = layout("好", safe, sourcePx = small)
        val largerCap = layout("好", safe, sourcePx = larger)
        assertTrue(smallCap.fit && largerCap.fit)
        assertTrue(smallCap.fontSizePx >= 11.5f * density)
        assertTrue(smallCap.fontSizePx < largerCap.fontSizePx)

        val smallFloor = layout(shortDialogue, safe, sourcePx = small)
        val largerFloor = layout(shortDialogue, safe, sourcePx = larger)
        assertTrue(smallFloor.fit && largerFloor.fit)
        assertTrue(smallFloor.minFontSizePx < largerFloor.minFontSizePx)
    }

    @Test fun largeWideBubbleKeepsComfortableHorizontalCapEvenWithSmallSource() {
        val safe = mask(640, 360)
        val result = layout("让我们休息一下", safe, preferVertical = true)
        assertInside(result, safe)
        assertEquals(20f * density, result.fontSizePx, 0.001f)
        assertEquals(11.5f * density, result.minFontSizePx, 0.001f)
        assertFalse(result.lines.single().isVertical)
        assertEquals(0f, result.lines.single().charStepInFrame, 0f)
    }

    @Test fun latinWordsAndNumbersStayHorizontalInTallBubbles() {
        val safe = mask(285, 480)
        val result = layout("API-Key\n12.50", safe, preferVertical = true)
        assertInside(result, safe)
        assertTrue(result.lines.none { it.isVertical })
        assertEquals(listOf("API-Key", "12.50"), result.lines.map { it.text })
    }

    @Test fun sourceSizeUsesMedianOfActualColumnsOrRowsBeforeMergedBounds() {
        val bounds = PixelBox(0, 0, 90, 130)
        val vertical = TextRegion(
            "v", 1L, "原文", "原文", sourceBoundsInFrame = bounds, orientation = TextOrientation.VERTICAL,
            columnBoxesInOrder = listOf(PixelBox(60, 5, 72, 120), PixelBox(50, 3, 52, 10), PixelBox(1, 5, 48, 120))
        )
        assertEquals(24f, MangaInPlaceEngine.estimateSourceGlyphPx(vertical, 2f, 1.5f), 0.001f)
        val horizontal = vertical.copy(
            orientation = TextOrientation.HORIZONTAL, columnBoxesInOrder = emptyList(),
            sourceLineBoxesInFrame = listOf(PixelBox(1, 2, 85, 18), PixelBox(1, 28, 85, 48))
        )
        assertEquals(27f, MangaInPlaceEngine.estimateSourceGlyphPx(horizontal, 2f, 1.5f), 0.001f)
        val merged = horizontal.copy(sourceLineBoxesInFrame = emptyList())
        assertEquals(195f, MangaInPlaceEngine.estimateSourceGlyphPx(merged, 2f, 1.5f), 0.001f)
    }

    @Test fun adjacentBubbleReservesItsInkBeforeFinalLayout() {
        val m = mask(200, 120)
        fun render(occupied: List<PixelBox>) = BubbleTypesetter.typeset(
            "明天", m, -1, 1.5f, { text, size -> text.length * size },
            occupiedText = occupied
        )
        val ready = render(emptyList())
        assertInside(ready, m)
        val used = requireNotNull(ready.typesetBoundsInFrame)
        val again = render(listOf(used))
        assertTrue(!again.fit || requireNotNull(again.typesetBoundsInFrame).intersect(used) == null)
        assertFalse(render(listOf(m.bounds)).fit)
        assertEquals(ready, render(listOf(PixelBox(250, 0, 270, 200))))
    }
}
