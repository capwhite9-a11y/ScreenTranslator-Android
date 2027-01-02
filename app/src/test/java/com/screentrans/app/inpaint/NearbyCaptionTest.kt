package com.screentrans.app.inpaint

import com.screentrans.app.model.*
import org.junit.Assert.*
import org.junit.Test

class NearbyCaptionTest {
    private val screen = PixelBox(0, 0, 360, 500)
    private val meta = FrameCaptureMetadata(11, 0, 360, 500, screen)
    private val box = PixelBox(130, 170, 230, 300)
    private val body = TextRegion("body", 11, "また明日", "また明日", "明天再见",
        sourceBoundsInFrame = box, confidence = .95f, translationEngineId = "offline")

    private fun art(full: Boolean = false): ArgbImage {
        val image = ArgbImage(360, 500, IntArray(360 * 500) { -1 })
        val area = if (full) screen else box
        for (y in area.top until area.bottom) for (x in area.left until area.right) {
            if ((x + y) % 2 == 0) image.setPixel(x, y, 0xff111111.toInt())
        }
        return image
    }

    private fun render(image: ArgbImage, data: List<TextRegion> = listOf(body), frame: FrameCaptureMetadata = meta) =
        MangaInPlaceEngine.buildRenderFrameFromArgb(image, frame, data, "local", DisplayMode.MANGA_INPLACE,
            false, 1.5f, { text, size -> text.length * size }, { it * 1.25f }).items

    @Test fun bodyCaptionLeavesInkIntactAndAvoidsOtherSources() {
        val art = art()
        val pixels = art.pixels.copyOf()
        val other = body.copy(regionId = "banner", sourceBoundsInFrame = PixelBox(90, 300, 260, 365),
            translatedText = "", status = RegionStatus.FILTERED_NON_BODY)
        val item = render(art, listOf(body, other)).first()
        assertEquals(RegionStatus.BODY_CAPTION, item.region.status)
        assertNull(item.screenTypesetBox!!.intersect(box))
        assertNull(item.screenTypesetBox!!.intersect(other.sourceBoundsInFrame))
        assertNull(item.patchArgb)
        assertNull(item.patchScreenBox)
        assertEquals(body.translatedText, item.lines.joinToString("") { it.text })
        assertArrayEquals(pixels, art.pixels)
        assertTrue(item.region.status.drawsTextIn(DisplayMode.MANGA_INPLACE))
        assertFalse(item.region.status.drawsTextIn(DisplayMode.COMPAT_CARD))
    }

    @Test fun japaneseEffectUsesClearMarginUnderScreenScaling() {
        val sfx = body.copy(rawOcrText = "ドッ", mergedSourceText = "ドッ", translatedText = "咚",
            role = RegionRole.SFX_OR_DISPLAY)
        val scaled = meta.copy(screenWidth = 720, screenHeight = 1000, safeScreenBounds = PixelBox(20, 30, 700, 940))
        val item = render(art(), listOf(sfx), scaled).single()
        assertEquals(RegionStatus.SFX_CAPTION, item.region.status)
        assertTrue(item.region.status.drawsTextIn(DisplayMode.COMPAT_CARD))
        val note = requireNotNull(item.screenTypesetBox)
        assertNull(note.intersect(item.screenSourceBox))
        assertEquals(note, note.intersect(scaled.safeScreenBounds))
        assertNull(item.patchArgb)
    }

    @Test fun busyPageGetsOutlinedTextWithoutAnyPatchOrClipping() {
        val image = art(true)
        val pixels = image.pixels.copyOf()
        val longer = body.copy(translatedText = "请明天下午再来图书馆")
        val item = render(image, listOf(longer), meta.copy(safeScreenBounds = box)).single()
        assertEquals(RegionStatus.OUTLINED_TRANSLATION, item.region.status)
        assertTrue(item.textStrokeWidthPx > 0f)
        assertEquals(item.screenTypesetBox, item.screenTypesetBox!!.intersect(box))
        assertNull(item.patchArgb)
        assertNull(item.patchScreenBox)
        assertTrue(item.lines.size > 1)
        assertEquals(longer.translatedText, item.lines.joinToString("") { it.text })
        assertArrayEquals(pixels, image.pixels)
        assertTrue(item.region.status.drawsTextIn(DisplayMode.MANGA_INPLACE))
        assertFalse(item.region.status.drawsTextIn(DisplayMode.COMPAT_CARD))
    }

    @Test fun outlineNeverPaintsOverAnotherRegionOrOutsideTheSafeArea() {
        val image = art(true)
        val neighbor = body.copy(regionId = "other", status = RegionStatus.FILTERED_NON_BODY, translatedText = "")
        val adjacent = render(image, listOf(body, neighbor))
        assertEquals(RegionStatus.OUTLINED_TRANSLATION, adjacent.first().region.status)
        assertNull(requireNotNull(adjacent.first().screenTypesetBox).intersect(neighbor.sourceBoundsInFrame))
        assertTrue(adjacent.last().lines.isEmpty() && adjacent.all { it.patchArgb == null })
        val blocked = render(image, listOf(body, neighbor), meta.copy(safeScreenBounds = box))
        assertTrue(blocked.all { it.lines.isEmpty() && it.patchArgb == null })
        assertEquals(RegionStatus.FALLBACK_TEXT_OVERFLOW, blocked.first().region.status)
        val tiny = meta.copy(safeScreenBounds = PixelBox(140, 185, 148, 193))
        assertTrue(render(image, frame = tiny).single().lines.isEmpty())
    }

    @Test fun failureNoiseAndWeakRecognitionCannotCreateTextOrErasePixels() {
        for (r in listOf(body.copy(status = RegionStatus.FILTERED_NON_BODY),
            body.copy(status = RegionStatus.FALLBACK_TRANSLATION_FAILED),
            body.copy(translatedText = " "), body.copy(translatedText = body.mergedSourceText),
            body.copy(confidence = 0.24f), body.copy(translatedText = "你好".repeat(15)),
            body.copy(mergedSourceText = "mc", confidence = .1f), body.copy(translationEngineId = null))) {
            val item = render(art(), listOf(r)).single()
            assertTrue(item.lines.isEmpty())
            assertNull(item.patchArgb)
        }
    }

    @Test fun sameTextInSeparateBubblesKeepsBothTranslations() {
        val second = body.copy(regionId = "right", sourceBoundsInFrame = PixelBox(245, 175, 345, 300))
        val items = render(art(true), listOf(body, second))
        assertTrue(items.all { it.lines.isNotEmpty() && it.patchArgb == null })
        assertNull(items.first().screenTypesetBox!!.intersect(items.last().screenTypesetBox!!))
    }

    @Test fun outlinedTextFitsTheExactGapBetweenTwoProtectedNeighbors() {
        fun obstacle(id: String, y: Int, end: Int) = body.copy(
            regionId = id, translatedText = "", status = RegionStatus.FILTERED_NON_BODY,
            sourceBoundsInFrame = PixelBox(box.left, y, box.right, end))
        val above = obstacle("above", 170, 211)
        val below = obstacle("below", 242, 300)
        val item = render(art(true), listOf(body, above, below), meta.copy(safeScreenBounds = box)).first()
        assertEquals(RegionStatus.OUTLINED_TRANSLATION, item.region.status)
        val slot = requireNotNull(item.screenTypesetBox)
        assertTrue(slot.top >= above.sourceBoundsInFrame.bottom && slot.bottom <= below.sourceBoundsInFrame.top)
        assertEquals(body.translatedText, item.lines.joinToString("") { it.text })
        assertNull(item.patchArgb)
    }

    @Test fun rejectedMaskTokensNeverReplaceInkOrEnterCards() {
        for (text in listOf("* * * ? * * * * Yes? * *", "＊ ＊ ＊ ＊ ＊ ＊", "<unk>")) {
            for (image in listOf(art(true), ArgbImage(360, 500, IntArray(360 * 500) { -1 }))) {
                val data = listOf(body.copy(translatedText = text, rawTranslatedText = text))
                val frame = MangaInPlaceEngine.buildRenderFrameFromArgb(image, meta, data, "local",
                    DisplayMode.MANGA_INPLACE, false, 1.5f, { line, size -> line.length * size }, { it * 1.25f })
                val item = frame.items.single()
                assertEquals(RegionStatus.FALLBACK_UNRELIABLE_TEXT, item.region.status)
                assertEquals("translation_placeholder", item.region.diagnostics?.protectionReason)
                assertEquals(text, item.region.rawTranslatedText)
                assertTrue(item.lines.isEmpty() && frame.compatBlocks.isEmpty())
                assertNull(item.patchArgb)
            }
        }
    }

    @Test fun normalShortEffectsAndLatinTranslationsAreNotMaskTokens() {
        for (text in listOf("咚！", "Bang!", "***YES***", "真的？！")) {
            val item = render(art(), listOf(body.copy(translatedText = text))).single()
            assertEquals(text, item.lines.joinToString("") { it.text })
            assertNull(item.patchArgb)
        }
    }

    private fun automatic(
        data: List<TextRegion>, frame: FrameCaptureMetadata = meta, mode: DisplayMode = DisplayMode.MANGA_INPLACE,
        debug: Boolean = false, preview: Boolean = false, image: ArgbImage = art(true)
    ) = MangaInPlaceEngine.finalizeRenderFrameFromPrepared(image, frame, data, emptyMap(),
        "local", mode, debug, 1.5f, { line, size -> line.length * size }, { it * 1.25f }, streamingPreview = preview)

    private val fragment = body.copy(rawOcrText = "OK", mergedSourceText = "OK", translatedText = "好的")

    @Test fun automaticOutlinePreservesPixelsAndPreviouslyPlacedText() {
        val other = body.copy(regionId = "next", sourceBoundsInFrame = PixelBox(230, 170, 340, 300))
        val base = render(art(true), listOf(fragment.copy(translatedText = ""), other))
        val image = art(true)
        val pixels = image.pixels.copyOf()
        val result = automatic(listOf(fragment, other), image = image)
        val added = result.items.first()
        assertEquals(RegionStatus.OUTLINED_TRANSLATION, added.region.status)
        assertEquals("好的", added.lines.joinToString("") { it.text })
        assertNull(added.region.fallbackReason)
        assertTrue(added.textStrokeWidthPx > 0)
        assertNull(added.patchArgb)
        assertNull(added.patchScreenBox)
        assertNull(added.screenTypesetBox!!.intersect(other.sourceBoundsInFrame))
        assertArrayEquals(pixels, image.pixels)
        assertEquals(base.last().lines, result.items.last().lines)
        assertSame(result, SupplementalTranslation.layout(result, 1.5f, { _, _ -> error("already present") }, { it }))
    }

    @Test fun mixedAndShortEffectsUseCachedOrFreshTranslationsEvenOnHalftone() {
        val mixed = body.copy(rawOcrText = "ドX", mergedSourceText = "ドX", translatedText = "咚",
            role = RegionRole.SFX_OR_DISPLAY, translationEngineId = null)
        for (region in listOf(mixed.copy(translationFromCache = true), mixed.copy(sentToTranslatorText = "ドX"),
                fragment.copy(confidence = .51f), fragment.copy(rawOcrText = "mc", mergedSourceText = "mc"))) {
            val item = render(art(true), listOf(region)).single()
            assertEquals(RegionStatus.OUTLINED_TRANSLATION, item.region.status)
            assertEquals(region.translatedText, item.lines.joinToString("") { it.text })
            assertNull(item.patchArgb)
        }
    }

    @Test fun qualityRejectionOnBusyArtHasAnAccurateReason() {
        for (region in listOf(body.copy(translatedText = body.mergedSourceText),
            body.copy(translatedText = "请等等".repeat(6)), fragment.copy(confidence = .2f))) {
            val item = automatic(listOf(region)).items.single()
            assertEquals(RegionStatus.FALLBACK_UNRELIABLE_TEXT, item.region.status)
            assertFalse(item.region.fallbackReason.orEmpty().contains("复杂背景"))
            assertTrue(item.lines.isEmpty() && item.patchArgb == null)
        }
    }

    @Test fun supplementalPlacementCannotResurrectFailuresOrFilteredRegions() {
        val f = body.copy(rawOcrText = "OK", mergedSourceText = "OK", translatedText = "好的")
        for (r in listOf(f.copy(status = RegionStatus.FILTERED_NON_BODY),
                f.copy(status = RegionStatus.FALLBACK_TRANSLATION_FAILED),
                f.copy(translatedText = "* * * * * * * ??"), f.copy(translatedText = "去吧".repeat(10)),
                f.copy(translationEngineId = null), f.copy(translatedText = ""), f.copy(confidence = .2f))) {
            val item = automatic(listOf(r)).items.single()
            assertTrue(item.lines.isEmpty() && item.patchArgb == null)
        }
        val blocked = f.copy(regionId = "protected", status = RegionStatus.FILTERED_NON_BODY, translatedText = "")
        assertTrue(automatic(listOf(f, blocked), meta.copy(safeScreenBounds = box)).items.all { it.lines.isEmpty() })
    }

    @Test fun incompleteOrStaleFramesNeverGainNewTextOnlyWindows() {
        for (r in listOf(body, fragment)) {
            for (f in listOf(automatic(listOf(r), preview = true),
                    automatic(listOf(r.copy(frameId = 12))),
                    automatic(listOf(r, body.copy(regionId = "stale", frameId = 12))))) {
                assertTrue(f.items.all { it.lines.isEmpty() && it.patchArgb == null })
            }
        }
        val preview = automatic(listOf(fragment), preview = true).copy(frameId = 12)
        assertSame(preview, SupplementalTranslation.layout(preview, 1.5f, { _, _ -> error("stale") }, { it }))
    }

    @Test fun cardAndDebugFramesAreReadyToSwitchBackWithoutRecomputing() {
        val original = automatic(listOf(fragment)).items.single()
        for (f in listOf(automatic(listOf(fragment), mode = DisplayMode.COMPAT_CARD),
                automatic(listOf(fragment), debug = true))) {
            val item = f.items.single()
            assertEquals(RegionStatus.OUTLINED_TRANSLATION, item.region.status)
            assertEquals(original.lines, item.lines)
            assertEquals(fragment.translatedText, f.compatBlocks.single().translatedText)
            assertFalse(item.region.status.drawsTextIn(DisplayMode.COMPAT_CARD))
            assertTrue(item.region.status.drawsTextIn(DisplayMode.MANGA_INPLACE))
        }
    }

    @Test fun wideNarrationCanUseMoreThanSixteenCharactersPerLineWithoutShrinkingBelowTheFloor() {
        val bounds = PixelBox(5, 158, 355, 315)
        val source = "また明日".repeat(36)
        val text = (0 until 187).joinToString("") { (0x4e00 + it).toChar().toString() }
        val data = body.copy(rawOcrText = source, mergedSourceText = source, translatedText = text,
            sourceBoundsInFrame = bounds)
        val item = automatic(listOf(data), meta.copy(safeScreenBounds = bounds)).items.single()
        assertEquals(RegionStatus.OUTLINED_TRANSLATION, item.region.status)
        assertEquals(text, item.lines.joinToString("") { it.text })
        assertTrue(item.fontSizePx >= 13.5f && item.lines.any { it.text.length > 16 })
        assertEquals(item.screenTypesetBox, requireNotNull(item.screenTypesetBox).intersect(bounds))
        assertNull(item.patchArgb)
    }
}
