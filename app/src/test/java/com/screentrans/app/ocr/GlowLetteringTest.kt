package com.screentrans.app.ocr

import com.screentrans.app.model.*
import com.screentrans.app.ocr.comic.GlowLettering
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

internal fun letteringPage(rule: Boolean): ArgbImage {
    val page = ArgbImage(300, 300, IntArray(90000) { 0xffaa7788.toInt() })
    if (rule) for (x in 0 until 300) page.setPixel(x, 120, 0xff000000.toInt())
    repeat(4) { i ->
        for (y in 0 until 37) for (x in 0 until 13) {
            if (x < 3 || y < 3) page.setPixel(80 + i * 17 + x, 100 + y, -1)
        }
    }
    return page
}

class GlowLetteringTest {
    private val bounds = PixelBox(0, 0, 300, 300)
    private val box = PixelBox(98, 105, 124, 135)
    private val hint = DetectorLineHint(box, glyphMask = Mask2D(box.left, box.top, box.width, box.height,
        ByteArray(box.width * box.height) { -1 }))

    @Test fun dividerRecoversRidgesWithoutMutatingMaskedLine() = runBlocking {
        val image = letteringPage(true)
        val original = image.pixels.copyOf()
        val line = GlowLettering.refine(image, bounds, listOf(hint)) { true }.single()
        assertTrue(line.joinedFragments)
        assertNotNull(line.glowInput)
        assertSame(hint.glyphMask, line.glyphMask)
        assertEquals(box, line.bounds)
        assertEquals(line.glowBounds, bounds.intersect(line.glowBounds!!))
        assertEquals(box, line.glowBounds!!.intersect(box))
        assertArrayEquals(original, image.pixels)
        assertSame(line, GlowLettering.resolvedLines(listOf(line), listOf("2")).single())
        val recovered = GlowLettering.resolvedLines(listOf(line), listOf("두근")).single()
        assertEquals(line.glowBounds, recovered.bounds)
        assertNull(recovered.glyphMask)
    }

    @Test fun noDividerOrInsideBubbleOrMultipleAnchorsKeepsEveryLine() = runBlocking {
        val raw = listOf(hint)
        val bubble = listOf(hint.copy(bubbleId = 5))
        val multi = listOf(hint, DetectorLineHint(PixelBox(126, 100, 143, 134)))
        assertEquals(raw, GlowLettering.refine(letteringPage(false), bounds, raw) { true })
        assertEquals(bubble, GlowLettering.refine(letteringPage(true), bounds, bubble) { true })
        assertEquals(multi, GlowLettering.refine(letteringPage(true), bounds, multi) { true })
        assertEquals(raw, GlowLettering.refine(letteringPage(true), bounds.copy(top = 145), raw) { true })
    }

    @Test fun recoveredLineIsAppendedOnlyForIsolatedThinDivider() = runBlocking {
        val other = DetectorLineHint(PixelBox(185, 180, 230, 227))
        val raw = listOf(other)
        val image = letteringPage(true)
        val lines = GlowLettering.refine(image, bounds, raw) { true }
        assertEquals(2, lines.size)
        assertSame(other, lines.first())
        assertTrue(lines.last().supplementalGlow)
        assertNotNull(lines.last().glowInput)
        for (y in 110..130) for (x in 0 until 300) image.setPixel(x,y,0xff000000.toInt())
        assertEquals(raw, GlowLettering.refine(image, bounds, raw) { true })
    }

    @Test fun onlySymmetricDarkGuttersNarrowThePage() {
        val wide = PixelBox(0, 0, 600, 300)
        val image = ArgbImage(600, 300, IntArray(180000) {
            if (it % 600 in 150 until 450) -1 else 0xff161616.toInt()
        })
        assertEquals(PixelBox(150,0,450,300), GlowLettering.pageBounds(image, wide))
        for (y in 0 until 300) image.setPixel(500, y, -1)
        assertEquals(wide, GlowLettering.pageBounds(image, wide))
    }

    @Test fun staleFrameStopsScan() {
        try {
            runBlocking { GlowLettering.refine(letteringPage(true), bounds, listOf(hint)) { false } }
            fail("stale frame")
        } catch (_: CancellationException) { }
    }

    @Test fun onlyTwoSeparatedArmsOnContinuousStemQualify() {
        fun detect(arms: Set<Int>, gap: Boolean = false): Boolean {
            val points = (0 until 60).flatMap { y ->
                if (gap && y == 28) emptyList()
                else (0..(if (y in arms) 18 else 3)).map { x -> y * 24 + x }
            }
            return GlowLettering.doubleArm(points.toIntArray(), 24, PixelBox(0, 0, 19, 60))
        }
        val two = (12..18).toSet() + (32..38)
        assertTrue(detect(two))
        assertFalse(detect((12..18).toSet()))
        assertFalse(detect(two, true))
        assertFalse(detect(two + (19..31)))
    }

    @Test fun vowelChangeIsRestrictedToSupportedSyllables() {
        assertEquals("갸웃?", GlowLettering.restoreVowel("가웃?", true))
        assertEquals("냐옹", GlowLettering.restoreVowel("나옹", true))
        assertEquals("가웃?", GlowLettering.restoreVowel("가웃?", false))
        for (text in listOf("", "각도", "두근", "가", "가O", "가a웃", "かな", "가나다", "갸웃?")) {
            assertEquals(text, GlowLettering.restoreVowel(text, true))
        }
    }

    @Test fun recoveredNeighborCannotTurnOversizedEffectIntoDialogue() {
        val boxes = listOf(PixelBox(60, 530, 280, 694), PixelBox(378, 688, 555, 825))
        val blocks = boxes.mapIndexed { i, box ->
            OcrBlockInfo(i, "두근", box, lines = listOf(OcrLineInfo("두근", box)))
        }
        val hints = ComicDetectorHints(lines = listOf(
            DetectorLineHint(boxes[0], glowBounds = boxes[0], joinedFragments = true),
            DetectorLineHint(boxes[1])))
        val groups = TextBlockMerger.groupStructuredBlocks(blocks, 1, 680, 870,
            OcrScript.KOREAN, detectorHints = hints)
        assertEquals(2, groups.size)
        assertTrue(groups.all { it.role == RegionRole.SFX_OR_DISPLAY })
    }
}
