package com.screentrans.app.inpaint

import com.screentrans.app.model.*
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class ParallelInpaintPrepTest {
    private val mode = DisplayMode.MANGA_INPLACE
    private val width: (String, Float) -> Float = { text, size -> text.length * size }
    private val height: (Float) -> Float = { it * 1.25f }
    private val box = PixelBox(100, 100, 230, 126)
    private fun image(w: Int = 360, h: Int = 260) = ArgbImage(w, h, IntArray(w * h) { -1 })
    private fun meta(img: ArgbImage) = FrameCaptureMetadata(
        1, 0, img.width, img.height, PixelBox(0, 0, img.width, img.height)
    )
    private fun region(id: String = "r", lines: List<PixelBox> = listOf(box)) =
        TextRegion(id, 1, "source", "source", "好啊",
            sourceBoundsInFrame = lines.reduce { a, b -> a.union(b) }, sourceLineBoxesInFrame = lines)

    private fun draw(img: ArgbImage, line: PixelBox = box, ink: Int = 0xff141418.toInt()) {
        for (left in line.left + 4..line.right - 16 step 20) {
            for (y in line.top + 4 until line.bottom - 4) for (x in left until left + 14) {
                if (x - left in 0..2 || x - left in 6..8 || y < line.top + 7 || y >= line.bottom - 7 ||
                    y - (line.top + line.bottom) / 2 in -1..1
                ) img.setPixel(x, y, ink)
            }
        }
    }

    private fun assertImage(a: ArgbImage?, b: ArgbImage?) {
        assertEquals(a?.width, b?.width)
        assertEquals(a?.height, b?.height)
        assertArrayEquals(a?.pixels, b?.pixels)
    }

    private fun assertMask(a: Mask2D?, b: Mask2D?) {
        assertEquals(a?.bounds, b?.bounds)
        assertArrayEquals(a?.alpha, b?.alpha)
    }

    // Android Rect and pixel containers do not implement structural equality on the JVM.
    private fun assertFrame(a: InPlaceRenderFrame, b: InPlaceRenderFrame) {
        assertEquals(a, b.copy(items = a.items, compatBlocks = a.compatBlocks))
        assertEquals(a.compatBlocks.size, b.compatBlocks.size)
        for ((left, right) in a.compatBlocks.zip(b.compatBlocks)) {
            assertEquals(left.id, right.id)
            assertEquals(left.originalText, right.originalText)
            assertEquals(left.translatedText, right.translatedText)
            assertEquals(left.backgroundColor, right.backgroundColor)
            assertEquals(left.textColor, right.textColor)
            val x = left.boundingBox
            val y = right.boundingBox
            assertEquals(listOf(x.left, x.top, x.right, x.bottom), listOf(y.left, y.top, y.right, y.bottom))
        }
        assertEquals(a.items.size, b.items.size)
        for ((left, right) in a.items.zip(b.items)) {
            assertMask(left.region.bubbleMask, right.region.bubbleMask)
            assertMask(left.region.glyphMask, right.region.glyphMask)
            assertImage(left.patchArgb, right.patchArgb)
            assertImage(left.debugOriginalRoiArgb, right.debugOriginalRoiArgb)
            assertImage(left.debugGlyphMaskArgb, right.debugGlyphMaskArgb)
            assertEquals(left, right.copy(
                region = right.region.copy(bubbleMask = left.region.bubbleMask, glyphMask = left.region.glyphMask),
                patchArgb = left.patchArgb, debugOriginalRoiArgb = left.debugOriginalRoiArgb,
                debugGlyphMaskArgb = left.debugGlyphMaskArgb
            ))
        }
    }

    private fun compare(
        img: ArgbImage, regions: List<TextRegion>, budget: Long = Long.MAX_VALUE, debug: Boolean = true
    ): InPlaceRenderFrame = runBlocking {
        val original = img.pixels.copyOf()
        val meta = meta(img)
        val expected = MangaInPlaceEngine.buildRenderFrameFromArgb(
            img, meta, regions, "test", mode, debug, 1f, width, height
        )
        val prepared = MangaInPlaceEngine.prepareRegionsParallel(
            img, meta, regions.map { it.copy(translatedText = "") }, debug, 1f, concurrency = 2, maxPreparedBytes = budget
        )
        assertEquals(regions.map { it.regionId }, prepared.keys.toList())
        assertTrue(prepared.values.sumOf { it.retainedBytes() } <= budget)
        if (budget == 1L) assertTrue(prepared.values.any { it.deferred })
        for ((id, item) in prepared) {
            assertEquals(id, item.regionId)
            if (item.skipped || !debug) {
                assertNull(item.debugOriginalRoiArgb)
                assertNull(item.debugGlyphMaskArgb)
            }
            if (item.skipped) assertEquals(0L, item.retainedBytes())
        }
        val result = MangaInPlaceEngine.finalizeRenderFrameFromPrepared(
            img, meta, regions, prepared, "test", mode, debug, 1f, width, height
        )
        assertFrame(expected, result)
        assertArrayEquals(original, img.pixels)
        result
    }

    @Test fun whiteBubbleMatchesIncludingPatchAndDebugPixels() {
        val img = image().also { draw(it) }
        val item = compare(img, listOf(region())).items.single()
        assertEquals(RegionStatus.TYPESET_READY, item.region.status)
        assertNotNull(item.patchArgb)
        assertNotNull(item.debugGlyphMaskArgb)
    }

    @Test fun gradientBubbleMatchesWithStrokeAndCoverage() {
        val img = image(420, 340)
        for (y in 0 until img.height) for (x in 0 until img.width) {
            val t = ((y - 82) / 176.0).coerceIn(0.0, 1.0)
            val dx = (x - 210) / 118.0
            val dy = (y - 170) / 88.0
            img.setPixel(x, y, if (dx * dx + dy * dy > 1) 0xff000000.toInt() else packArgb(
                255, (248 - 44 * t).roundToInt(), (250 - 34 * t).roundToInt(), (255 - 20 * t).roundToInt()
            ))
        }
        val lines = listOf(PixelBox(145, 118, 275, 142), PixelBox(145, 198, 275, 222))
        lines.forEach { draw(img, it) }
        val item = compare(img, listOf(region(lines = lines))).items.single()
        assertEquals(BackgroundKind.LIGHT_GRADIENT, item.region.backgroundKind)
        assertEquals(RegionStatus.TYPESET_READY, item.region.status)
    }

    @Test fun checkerboardProtectsComplexArt() {
        val img = image()
        for (i in img.pixels.indices) if ((i + i / img.width) % 2 == 0) img.pixels[i] = 0xff222222.toInt()
        val item = compare(img, listOf(region())).items.single()
        assertEquals(BackgroundKind.COMPLEX_OR_UNSAFE, item.region.backgroundKind)
        assertNull(item.patchArgb)
    }

    @Test fun darkOpenPanelKeepsVoronoiProtectionAndFilteredNeighbor() {
        val img = image(360, 300)
        for (y in 0 until img.height) {
            val gray = (104 + (y - 135) / 4).coerceIn(80, 132)
            img.pixels.fill(packArgb(255, gray, gray, gray), y * img.width, (y + 1) * img.width)
        }
        val source = PixelBox(100, 130, 198, 184)
        draw(img, source, -1)
        val neighbor = region("n", listOf(PixelBox(202, 125, 240, 184)))
            .copy(status = RegionStatus.FILTERED_NON_BODY, translatedText = "")
        val item = compare(img, listOf(region(lines = listOf(source)), neighbor)).items.first()
        assertTrue(item.region.diagnostics!!.protectionReason.contains("open_neutral_gray_panel"))
        assertNull(item.patchArgb)
    }

    @Test fun crossPanelPatchPreservesGapAndBothColors() {
        val img = image(420, 280)
        img.pixels.fill(0xfffafafa.toInt())
        img.pixels.fill(0xffbdd7f8.toInt(), 140 * img.width)
        val lines = listOf(PixelBox(100, 100, 320, 128), PixelBox(110, 152, 310, 180))
        lines.forEach { draw(img, it) }
        val item = compare(img, listOf(region(lines = lines))).items.single()
        assertEquals(RegionStatus.TYPESET_READY, item.region.status)
        assertEquals(0, item.region.glyphMask!!.alphaAt(105, 147))
        val p = item.patchScreenBox!!
        for (y in listOf(107, 159)) {
            assertEquals(if (y < 140) 0xfffafafa.toInt() else 0xffbdd7f8.toInt(),
                item.patchArgb!!.getPixel((if (y < 140) 105 else 115) - p.left, y - p.top))
        }
    }

    @Test fun koreanCaptionAvoidsSourceAndOtherCaption() {
        val regions = listOf(70, 290).map { x ->
            region("s$x", listOf(PixelBox(x, 70, x + 110, 150))).copy(
                rawOcrText = "두근", mergedSourceText = "두근", translatedText = "扑通", role = RegionRole.SFX_OR_DISPLAY
            )
        }
        val items = compare(image(500, 220), regions).items
        for (item in items) {
            assertEquals(RegionStatus.SFX_CAPTION, item.region.status)
            assertNull(item.patchArgb)
            for (other in items) assertNull(item.screenTypesetBox!!.intersect(other.screenSourceBox))
        }
        assertNull(items.first().screenTypesetBox!!.intersect(items.last().screenTypesetBox!!))
    }

    @Test fun parallelResultsStayInInputOrderAcrossRuns() {
        val img = image(720, 300)
        val regions = listOf("z", "a", "m", "b").mapIndexed { i, id ->
            val line = PixelBox(40 + i * 170, 100, 152 + i * 170, 126)
            draw(img, line)
            region(id, listOf(line))
        }
        val first = compare(img, regions, debug = false)
        repeat(3) { assertFrame(first, compare(img, regions, debug = false)) }
    }

    @Test fun tinyBudgetDefersToSerialPreparationWithoutChangingPixels() {
        compare(image().also { draw(it) }, listOf(region()), budget = 1L)
    }

    @Test fun filteredRegionNeverAllocatesCandidateOrDebugPixels() = runBlocking {
        val img = image()
        val r = region().copy(status = RegionStatus.FILTERED_NON_BODY)
        val p = MangaInPlaceEngine.prepareRegionsParallel(img, meta(img), listOf(r), true, 1f).getValue(r.regionId)
        assertTrue(p.skipped)
        assertNull(p.bubble)
        assertNull(p.patchResult)
        assertEquals(0L, p.retainedBytes())
    }

    @Test fun lateRejectionsNeverAttachAnAlreadyPreparedPatch() = runBlocking {
        val img = image().also { draw(it) }
        val r = region().copy(mergedSourceText = "X", rawOcrText = "X")
        val prepared = MangaInPlaceEngine.prepareRegionsParallel(img, meta(img), listOf(r), true, 1f)
        assertNotNull(prepared.getValue("r").patchResult)
        for ((translated, status) in listOf(
            r.copy(translatedText = "x!") to RegionStatus.FALLBACK_UNRELIABLE_TEXT,
            r.copy(translatedText = "") to RegionStatus.FALLBACK_TRANSLATION_FAILED,
            r.copy(status = RegionStatus.FILTERED_NON_BODY, translatedText = "") to RegionStatus.FILTERED_NON_BODY,
            r.copy(translatedText = (0..399).map { (0x4e00 + it).toChar() }.joinToString("")) to RegionStatus.FALLBACK_TEXT_OVERFLOW
        )) {
            val item = MangaInPlaceEngine.finalizeRenderFrameFromPrepared(
                img, meta(img), listOf(translated), prepared, "test", mode, true, 1f, width, height
            ).items.single()
            assertEquals(status, item.region.status)
            if (translated.translatedText == "x!") assertEquals("unchanged_short_fragment", item.region.diagnostics!!.protectionReason)
            assertNull(item.patchArgb)
            assertNull(item.patchScreenBox)
            assertTrue(item.lines.isEmpty())
        }
    }

    @Test fun cancellationStopsQueuedRegions() = runBlocking {
        val img = image().also { draw(it) }
        val started = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val regions = List(80) { region(it.toString()) }
        val work = async {
            MangaInPlaceEngine.prepareRegionsParallel(img, meta(img), regions, false, 1f, concurrency = 2,
                isStillValid = {
                    if (calls.incrementAndGet() == 2) started.complete(Unit)
                    true
                })
        }
        withTimeout(5000) { started.await() }
        work.cancel()
        try {
            work.await()
            fail("Expected cancellation")
        } catch (_: CancellationException) {
            assertTrue(calls.get() < regions.size)
        }
    }
}
