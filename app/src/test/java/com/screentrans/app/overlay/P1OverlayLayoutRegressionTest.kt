package com.screentrans.app.overlay

import com.screentrans.app.model.PixelBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class P1OverlayLayoutRegressionTest {
    private val density = 2f
    private val minFont = 12f * density
    private val safe = PixelBox(12, 72, 612, 850)

    @Test
    fun narrowVerticalAnchorExpandsAndKeepsEnglishWordsIntact() {
        val text = "检查Translator Status。Checking API-Key，Don't retry，Model12已启动。"
        val anchor = PixelBox(190, 190, 238, 450)
        val layout = plan(listOf(block(1, text, anchor))).single()

        assertFalse(layout.overflowed)
        assertTrue(layout.fontSizePx >= minFont)
        assertTrue(layout.box.width > anchor.width)
        assertContained(layout.box)
        assertLinesFit(layout)
        for (word in listOf("Translator", "Status", "Checking", "API-Key", "Don't", "retry", "Model12")) {
            assertEquals(1, layout.lines.count { word in it })
        }
        assertEquals(withoutSpaces(text), layout.lines.joinToString("") { withoutSpaces(it) })
    }

    @Test
    fun expandsLeftRightAndBottomAnchorsInsideOffsetSafeBounds() {
        val anchors = listOf(
            PixelBox(safe.left - 5, 200, safe.left + 40, 224),
            PixelBox(safe.right - 40, 350, safe.right + 5, 374),
            PixelBox(220, safe.bottom - 20, 270, safe.bottom + 4)
        )
        val text = "当前设备正在检查 Translator Service Status，完成后将自动刷新所有译文。".repeat(4)
        val layouts = plan(anchors.mapIndexed { index, anchor -> block(index, text, anchor) })

        assertEquals(3, layouts.size)
        for ((index, layout) in layouts.withIndex()) {
            assertContained(layout.box)
            assertFalse(layout.overflowed)
            assertTrue(layout.box.width > anchors[index].width)
            assertLinesFit(layout)
        }
    }

    @Test
    fun adjacentVerticalColumnsMoveApartDeterministicallyAfterExpanding() {
        val blocks = (0..2).map { index ->
            val left = 260 + 48 * index
            val anchor = PixelBox(left, 280, left + 40, 540)
            block(index, "当前 Translator Status 检查完成，请等待更新。".repeat(3), anchor)
        }
        val individuallyPlanned = blocks.map { plan(listOf(it)).single() }
        val together = plan(blocks)
        val originalOverlap = totalOverlap(individuallyPlanned)
        val remainingOverlap = totalOverlap(together)

        assertTrue(originalOverlap > 0)
        assertTrue("Expected overlap to fall by more than two thirds", remainingOverlap * 3 < originalOverlap)
        assertEquals(together, plan(blocks))
        assertEquals(individuallyPlanned.map { it.lines }, together.map { it.lines })
        together.forEach { assertContained(it.box) }
    }

    @Test
    fun extremeTextKeepsFullTranslationAndReservesSpaceForReaderBadge() {
        val viewport = PixelBox(24, 32, 204, 192)
        val text = "Translator 正在检查 Status，Don't reset API-Key。".repeat(100)
        val layout = plan(listOf(block(8, text, PixelBox(28, 60, 76, 75))), viewport).single()

        assertEquals(minFont, layout.fontSizePx, 0f)
        assertTrue(layout.overflowed)
        assertEquals(text, layout.translatedText)
        assertTrue(layout.lines.isNotEmpty())
        assertTrue(layout.lines.joinToString("").length < text.length)
        assertTrue(layout.lines.size * layout.fontSizePx * 1.25f + 2 * layout.paddingPx +
            OverlayLayoutPlanner.overflowFooterHeightPx(density) <= layout.box.height)
        assertContained(layout.box, viewport)
        assertLinesFit(layout)
    }

    @Test
    fun tokenWiderThanEntireViewportCanWrapWithoutDroppingCharacters() {
        val viewport = PixelBox(40, 80, 160, 420)
        val word = "API-Key".repeat(5)
        val layout = plan(listOf(block(2, word, PixelBox(72, 130, 104, 330))), viewport).single()

        assertFalse(layout.overflowed)
        assertEquals(viewport.width, layout.box.width)
        assertTrue(layout.lines.size > 1)
        assertEquals(word, layout.lines.joinToString(""))
        assertLinesFit(layout)
    }

    @Test
    fun wrapUsesCjkAndPunctuationBoundariesAndRespectsExplicitLineBreaks() {
        val text = "状态Status、Checking\nDon't API-Key"
        val lines = OverlayLayoutPlanner.wrapTextNoMidWordBreak(text, 100f) { measure(it, 20f) }

        assertEquals(listOf("状态", "Status、", "Checking", "Don't", "API-Key"), lines)
    }

    @Test
    fun fittingAnchorStaysInPlaceAndUsesUpToMaximumFont() {
        val anchor = PixelBox(70, 190, 340, 264)
        val layout = plan(listOf(block(0, "Status", anchor))).single()

        assertEquals(anchor, layout.box)
        assertEquals(22f * density, layout.fontSizePx, 0f)
        assertEquals(listOf("Status"), layout.lines)
        assertFalse(layout.overflowed)
    }

    @Test
    fun fontSizeHasAnAbsolutePixelFloorEvenAtLowDensity() {
        val anchor = PixelBox(24, 80, 72, 97)
        val layout = OverlayLayoutPlanner.plan(listOf(block(0, "Status", anchor)), safe, 0.5f, ::measure).single()

        assertEquals(12f, layout.fontSizePx, 0f)
    }

    private fun plan(blocks: List<LayoutBlockInput>, bounds: PixelBox = safe): List<PlannedBlockLayout> =
        OverlayLayoutPlanner.plan(blocks, bounds, density, ::measure)

    private fun block(id: Int, text: String, anchor: PixelBox) =
        LayoutBlockInput(id, "测试源文", text, anchor, 0xFF202020.toInt(), 0xFFFFFFFF.toInt())

    private fun measure(text: String, fontSize: Float): Float = text.sumOf { c ->
        when {
            c.isWhitespace() -> 0.32
            c.code < 128 -> 0.54
            else -> 1.0
        }
    }.toFloat() * fontSize

    private fun withoutSpaces(text: String): String = text.filterNot(Char::isWhitespace)

    private fun assertContained(box: PixelBox, bounds: PixelBox = safe) {
        assertEquals(box, box.intersect(bounds))
    }

    private fun assertLinesFit(layout: PlannedBlockLayout) {
        assertTrue(layout.lines.all { measure(it, layout.fontSizePx) <= layout.box.width - 2 * layout.paddingPx })
    }

    private fun totalOverlap(layouts: List<PlannedBlockLayout>): Int {
        var area = 0
        for (i in layouts.indices) for (j in i + 1 until layouts.size) {
            val intersection = layouts[i].box.intersect(layouts[j].box) ?: continue
            area += intersection.width * intersection.height
        }
        return area
    }
}
