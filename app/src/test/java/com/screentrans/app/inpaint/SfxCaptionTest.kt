package com.screentrans.app.inpaint

import com.screentrans.app.model.*
import org.junit.Assert.*
import org.junit.Test

class SfxCaptionTest {
    private val box = PixelBox(70, 70, 180, 150)
    private val region = TextRegion("x", 1, "두근", "두근", "扑通", sourceBoundsInFrame = box, role = RegionRole.SFX_OR_DISPLAY)
    private val image = ArgbImage(260, 220, IntArray(260 * 220) { -1 })
    private val meta = FrameCaptureMetadata(1, 0, 260, 220, PixelBox(0, 0, 260, 220))
    private fun render(r: TextRegion = region, m: FrameCaptureMetadata = meta) =
        MangaInPlaceEngine.buildRenderFrameFromArgb(image, m, listOf(r), "test", DisplayMode.MANGA_INPLACE,
            false, 1f, { text, size -> text.length * size }, { it * 1.25f }).items.single()

    @Test fun captionLeavesArtAndSourceUntouched() {
        val original = image.pixels.copyOf()
        val item = render()
        assertEquals(RegionStatus.SFX_CAPTION, item.region.status)
        assertEquals("扑通", item.lines.single().text)
        assertNull(item.patchArgb)
        assertNull(item.patchScreenBox)
        assertNull(item.screenTypesetBox!!.intersect(box))
        assertArrayEquals(original, image.pixels)
    }

    @Test fun cardFrameRetainsCaptionWhenSwitchedWithoutNewOcr() {
        val frame = MangaInPlaceEngine.buildRenderFrameFromArgb(image, meta, listOf(region),
            "test", DisplayMode.COMPAT_CARD, false, 1.5f, { text, size -> text.length * size }, { it * 1.6f })
        val item = frame.copy(displayMode = DisplayMode.MANGA_INPLACE).items.single()
        assertEquals(RegionStatus.SFX_CAPTION, item.region.status)
        assertEquals("扑通", item.lines.single().text)
        assertNull(item.patchArgb)
    }

    @Test fun noCaptionAcrossUnsafeBoundsOrBusyArt() {
        assertTrue(render(m = meta.copy(safeScreenBounds = box)).lines.isEmpty())
        image.pixels.indices.forEach { image.pixels[it] = if (it % 2 == 0) -1 else 0xff000000.toInt() }
        assertTrue(render().lines.isEmpty())
    }

    @Test fun filteredFailedAndLowConfidenceDoNotProduceCaptions() {
        for (r in listOf(region.copy(status = RegionStatus.FILTERED_NON_BODY),
                region.copy(status = RegionStatus.FALLBACK_TRANSLATION_FAILED), region.copy(confidence = 0.1f),
                region.copy(mergedSourceText = "가O"), region.copy(translatedText = "두근"), region.copy(translatedText = ""))) {
            assertTrue(render(r).lines.isEmpty())
        }
    }

    @Test fun mappedCaptionAvoidsAllOccupiedBoxes() {
        val item = render(m = meta.copy(screenWidth = 520, screenHeight = 440,
            safeScreenBounds = PixelBox(0, 0, 520, 440)))
        assertNull(item.screenTypesetBox!!.intersect(item.screenSourceBox))
        assertNull(SfxCaption.place(item, image, meta.contentBoundsInFrame, meta,
            listOf(meta.safeScreenBounds), 1f, { _, _ -> 40f }, { 20f }))
    }
}
