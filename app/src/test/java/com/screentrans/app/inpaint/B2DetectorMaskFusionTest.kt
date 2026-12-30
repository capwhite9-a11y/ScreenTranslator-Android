package com.screentrans.app.inpaint

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.BackgroundKind
import com.screentrans.app.model.ComicDetectorHints
import com.screentrans.app.model.DetectorBubbleHint
import com.screentrans.app.model.DetectorLineHint
import com.screentrans.app.model.Mask2D
import com.screentrans.app.model.OcrBlockInfo
import com.screentrans.app.model.OcrLineInfo
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.TextRegion
import com.screentrans.app.ocr.TextBlockMerger
import com.screentrans.app.ocr.TextOrientation
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class B2DetectorMaskFusionTest {
    private val left = PixelBox(30, 40, 50, 160)
    private val right = PixelBox(270, 40, 290, 160)
    private val bubble = DetectorBubbleHint(7, PixelBox(20, 20, 300, 180))
    private val wide = listOf(block(1, "左列", left), block(2, "右列", right))
    private val quote = PixelBox(55, 50, 71, 76)
    private val short = listOf(wide.first(), block(3, "'", quote, 0.2f))

    private fun block(id: Int, text: String, box: PixelBox, confidence: Float = 0.9f) =
        OcrBlockInfo(id, text, box, lines = listOf(OcrLineInfo(text, box, confidence = confidence)))

    private fun group(
        blocks: List<OcrBlockInfo>,
        hints: ComicDetectorHints? = null,
        image: ArgbImage? = null
    ) = TextBlockMerger.groupStructuredBlocks(blocks, 1L, 320, 200, image = image, detectorHints = hints)

    private fun mask(box: PixelBox, alpha: (Int, Int) -> Int) = Mask2D(
        box.left, box.top, box.width, box.height,
        ByteArray(box.width * box.height) { i ->
            alpha(box.left + i % box.width, box.top + i / box.width).toByte()
        }
    )

    @Test
    fun sameBubbleAllowsWideColumnsInReadingOrder() {
        assertEquals(2, group(wide).size)
        val merged = group(wide, ComicDetectorHints(listOf(bubble))).single()
        assertEquals(TextOrientation.VERTICAL, merged.orientation)
        assertEquals(listOf(right, left), merged.columnBoxesInOrder)
        assertEquals("右列左列", merged.mergedSourceText)
    }

    @Test
    fun blackDividerOverridesSharedBubble() {
        val image = ArgbImage(320, 200, IntArray(320 * 200) { -1 })
        val hints = ComicDetectorHints(listOf(bubble))
        assertEquals(1, group(wide, hints, image).size)
        for (y in 0 until image.height) image.setPixel(155, y, 0xff000000.toInt())
        assertEquals(2, group(wide, hints, image).size)
    }

    @Test
    fun weakOrPartialBubbleDoesNotRelaxLimits() {
        for (hint in listOf(bubble.copy(confidence = 0.3f), bubble.copy(bounds = PixelBox(20, 20, 273, 180)))) {
            assertEquals(group(wide), group(wide, ComicDetectorHints(listOf(hint))))
        }
    }

    @Test
    fun maskRescuesLowConfidenceQuoteAndReachesRegion() {
        assertEquals(listOf(left), group(short).single().columnBoxesInOrder)
        val ink = mask(quote) { x, _ -> if (x == 60) 200 else 0 }
        val line = DetectorLineHint(quote, confidence = 0.2f, glyphMask = ink)
        val region = group(short, ComicDetectorHints(lines = listOf(line))).single()
        assertEquals(listOf(quote, left), region.columnBoxesInOrder)
        assertEquals(200, requireNotNull(region.detectorGlyphMask).alphaAt(60, 61))
        assertEquals(region, region.copy())
        val empty = line.copy(glyphMask = mask(quote) { _, _ -> 0 })
        assertEquals(group(short), group(short, ComicDetectorHints(lines = listOf(empty))))
    }

    @Test
    fun confidentLineAloneRescuesQuote() {
        val hints = ComicDetectorHints(lines = listOf(DetectorLineHint(quote)))
        val region = group(short, hints).single()
        assertEquals(listOf("'", "左列"), region.columnTextsInOrder)
        assertNull(region.detectorGlyphMask)
    }

    @Test
    fun overlappingLineMasksKeepUnsignedMaximumInFrameCoordinates() {
        val hints = ComicDetectorHints(listOf(bubble), listOf(
            DetectorLineHint(left, 7, glyphMask = mask(left) { _, _ -> 240 }),
            DetectorLineHint(left, 7, glyphMask = mask(left) { _, _ -> 90 }),
            DetectorLineHint(right, 7, glyphMask = mask(right) { _, _ -> 115 }),
            DetectorLineHint(right, 8, glyphMask = mask(right) { _, _ -> 255 })
        ))
        val merged = requireNotNull(group(wide, hints).single().detectorGlyphMask)
        assertEquals(240, merged.alphaAt(35, 70))
        assertEquals(0, merged.alphaAt(150, 70))
        assertEquals(115, merged.alphaAt(280, 70))
    }

    private val source = PixelBox(50, 40, 130, 100)
    private val region = TextRegion("r", 1L, "本文", "本文", sourceBoundsInFrame = source)
    private val bg = 0xfff0efe0.toInt()
    private fun canvas() = ArgbImage(180, 140, IntArray(180 * 140) { bg })

    @Test
    fun coloredDoubleOutlineDoesNotBiasSolidSeedOrVariance() {
        val image = canvas()
        val ink = mask(source) { x, y ->
            val edge = minOf(minOf(x - 50, 129 - x), minOf(y - 40, 99 - y))
            if (edge < 5) 0 else {
                image.setPixel(x, y, when {
                    edge < 7 -> 0xffe8e7d8.toInt()
                    edge < 9 -> 0xff3040dc.toInt()
                    else -> 0xffbe1050.toInt()
                })
                153
            }
        }
        val result = BubbleMaskDetector.detect(image, region.copy(detectorGlyphMask = ink))
        assertEquals(BackgroundKind.SOLID_BUBBLE, result.kind)
        assertEquals(bg, result.bgColor)
        assertEquals(0f, result.bgVariance, 0f)
        assertEquals(requireNotNull(result.interiorMask).activePixelCount() - ink.activePixelCount(),
            result.validBgSampleCount)
    }

    @Test
    fun strongSeedsTraceOnlyConnectedContrastingWeakPixelsInsideErosion() {
        val image = canvas()
        val safe = mask(PixelBox(55, 45, 125, 95)) { x, y -> if (x == 67 && y == 60) 0 else 255 }
        val analysis = BubbleAnalysis(BackgroundKind.SOLID_BUBBLE, safe.bounds, safe, safe, bg, false, "ok")
        val ink = mask(source) { x, y ->
            when {
                y == 60 && x in 50..70 -> 153
                y == 60 && x in 71..105 -> {
                    image.setPixel(x, y, 0xffedefe0.toInt())
                    if (x < 80) 64 else 152
                }
                y == 80 && x in 70..100 -> {
                    image.setPixel(x, y, 0xffd0efe0.toInt())
                    152
                }
                y == 60 && x > 105 -> 152
                else -> 0
            }
        }
        val out = requireNotNull(GlyphMaskExtractor.extract(image, region.copy(detectorGlyphMask = ink), analysis))
        assertEquals(255, out.alphaAt(55, 60))
        assertEquals(255, out.alphaAt(105, 60))
        assertEquals(0, out.alphaAt(115, 60))
        assertEquals(0, out.alphaAt(90, 80))
        for (y in 0 until image.height) for (x in 0 until image.width) {
            if (!safe.isInside(x, y)) assertEquals(0, out.alphaAt(x, y))
        }
    }

    @Test
    fun flatStrongSeedsWorkWithoutContrastButCannotReplaceMissingLine() {
        val image = canvas()
        val analysis = BubbleMaskDetector.detect(image, region)
        val ink = mask(source) { x, y -> if (x in 70..73 && y == 55) 153 else 0 }
        val hinted = region.copy(detectorGlyphMask = ink)
        assertNull(GlyphMaskExtractor.extract(image, region, analysis))
        assertEquals(255, requireNotNull(GlyphMaskExtractor.extract(image, hinted, analysis)).alphaAt(70, 55))
        val twoLines = hinted.copy(sourceLineBoxesInFrame = listOf(
            PixelBox(50, 40, 130, 65), PixelBox(50, 75, 130, 100)
        ))
        assertNull(GlyphMaskExtractor.extract(image, twoLines, analysis))
    }

    @Test
    fun nullHintsPreserveGroupingBackgroundAndExactGlyphPixels() {
        assertEquals(TextBlockMerger.groupStructuredBlocks(short, 1L, 320, 200), group(short))
        assertEquals(group(short), group(short, ComicDetectorHints()))
        val image = canvas()
        for (y in 60..79) for (x in 80..89) image.setPixel(x, y, 0xff000000.toInt())
        val original = BubbleMaskDetector.detect(image, region)
        val explicit = region.copy(detectorGlyphMask = null)
        val result = BubbleMaskDetector.detect(image, explicit)
        assertEquals(BackgroundKind.SOLID_BUBBLE, result.kind)
        assertEquals(bg, result.bgColor)
        assertEquals(original.validBgSampleCount, result.validBgSampleCount)
        assertArrayEquals(requireNotNull(original.erodedMask).alpha, requireNotNull(result.erodedMask).alpha)
        val expected = requireNotNull(GlyphMaskExtractor.extract(image, region, original))
        val actual = requireNotNull(GlyphMaskExtractor.extract(image, explicit, result))
        assertEquals(PixelBox(73, 53, 97, 87), actual.bounds)
        assertArrayEquals(expected.alpha, actual.alpha)
    }
}
