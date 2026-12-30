package com.screentrans.app.translator

import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.TextRegion
import org.junit.Assert.*
import org.junit.Test

class VisionReadingAreaTest {
    private val meta = FrameCaptureMetadata(
        1, 0, 1080, 2400, PixelBox(0, 0, 1080, 2400),
        safeScreenBounds = PixelBox(0, 96, 1080, 2320)
    )
    private fun region(id: String, text: String, top: Int, bottom: Int) = TextRegion(
        regionId = id, frameId = 1, rawOcrText = text, mergedSourceText = text,
        sourceBoundsInFrame = PixelBox(140, top, 880, bottom)
    )
    private val address = region("top", "https://reader-demo.example/chapter/42", 130, 195)
    private val body = region("body", "はい", 1100, 1160)

    @Test fun onlyBodyPixelsRemainBetweenTwoBars() {
        val footer = region("footer", "https://example.org/read", 2190, 2250)
        val first = region("first", "Hello!", 245, 320)
        val last = region("last", "Goodbye!", 2000, 2140)
        val result = TranslationContentFilter.filterRegionsForTranslation(
            listOf(address, first, body, last, footer), meta
        )
        assertEquals(setOf("first", "body", "last"), result.translatableIds)
        val plan = VisionContextEncoder.computeCropAndScale(1080, 2400, result.visionReadingBoundsInFrame)
        assertTrue(plan.cropBox.top > address.sourceBoundsInFrame.bottom)
        assertTrue(plan.cropBox.bottom < footer.sourceBoundsInFrame.top)
        for (r in result.translatableRegions) {
            assertEquals(r.sourceBoundsInFrame, plan.cropBox.intersect(r.sourceBoundsInFrame))
        }
        assertEquals(1280, plan.targetHeight)
    }

    @Test fun missingUnsafeOrObstructedAreaNeverDefaultsToFullScreen() {
        val middle = region("middle", "https://example.org/read", 1270, 1350)
        val later = region("later", "Goodbye!", 1800, 1860)
        fun crop(m: FrameCaptureMetadata, vararg regions: TextRegion) =
            TranslationContentFilter.filterRegionsForTranslation(regions.toList(), m).visionReadingBoundsInFrame
        assertNull(crop(meta, body, middle, later))
        assertNull(crop(meta, address))
        assertNull(crop(meta.copy(screenHeight = 0), body))
        assertNull(crop(meta.copy(safeScreenBounds = PixelBox(0, 0, 1081, 2200)), body))
        assertNull(crop(meta.copy(contentBoundsInFrame = PixelBox(0, 0, 0, 0)), body))
        assertTrue(VisionContextEncoder.computeCropAndScale(1080, 2400, null).cropBox.isEmpty)
        assertTrue(VisionContextEncoder.computeCropAndScale(1080, 2400, PixelBox(-10, 0, -1, 10)).cropBox.isEmpty)
    }

    @Test fun adjacentToolbarWithNoPaddingFallsBackToTextOnly() {
        val near = region("near", "Hello!", 196, 270)
        val result = TranslationContentFilter.filterRegionsForTranslation(listOf(address, near, body), meta)
        assertEquals(setOf("near", "body"), result.translatableIds)
        assertNull(result.visionReadingBoundsInFrame)
    }

    @Test fun addressBarProbeAndScaledInsets() {
        val result = TranslationContentFilter.filterRegionsForTranslation(listOf(address, body), meta)
        val crop = requireNotNull(result.visionReadingBoundsInFrame)
        assertNull(address.sourceBoundsInFrame.intersect(crop))
        assertEquals(body.sourceBoundsInFrame, body.sourceBoundsInFrame.intersect(crop))
        val scaled = meta.copy(
            screenWidth = 2160, screenHeight = 4800,
            safeScreenBounds = PixelBox(1, 193, 2159, 4639)
        )
        val edges = listOf(region("a", "Hello", 100, 158), region("b", "Goodbye", 2200, 2319))
        assertEquals(PixelBox(1, 97, 1079, 2319),
            TranslationContentFilter.filterRegionsForTranslation(edges, scaled).visionReadingBoundsInFrame)
    }
}
