package com.screentrans.app.ocr

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.OcrBlockInfo
import com.screentrans.app.model.OcrElementInfo
import com.screentrans.app.model.OcrLineInfo
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.RegionRole
import com.screentrans.app.model.TextRegion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrAuditRegressionTest {
    private fun block(
        id: Int, text: String, box: PixelBox, confidence: Float = 0.99f,
        elements: List<OcrElementInfo> = emptyList()
    ) = OcrBlockInfo(
        id, text, box, confidence = confidence,
        lines = listOf(OcrLineInfo(text, box, confidence = confidence, elements = elements))
    )

    private fun group(
        blocks: List<OcrBlockInfo>, script: OcrScript = OcrScript.JAPANESE, image: ArgbImage? = null
    ) = TextBlockMerger.groupStructuredBlocks(blocks, 1L, 1080, 1920, script, image)

    @Test
    fun reOcrKeepsBoundaryButCanRecoverMissingTextInsideBubble() {
        val upper = block(1, "来て", PixelBox(500, 100, 532, 186))
        val lower = block(2, "先", PixelBox(505, 191, 527, 222))
        val original = group(listOf(upper)).single()
        val image = ArgbImage(1080, 1920, IntArray(1080 * 1920) { -1 })
        val engine = MlKitOcrEngine()
        fun pick(groups: List<TextRegion>) =
            engine.selectBestReGroupedCluster(original, groups, OcrScript.JAPANESE)

        val sameBubble = group(listOf(upper, lower), image = image)
        assertEquals("来て先", pick(sameBubble)?.mergedSourceText)
        image.pixels.fill(0xFF000000.toInt(), 188 * 1080 + 460, 188 * 1080 + 580)
        val divided = group(listOf(upper, lower), image = image)
        assertEquals(2, divided.size)
        assertEquals("来て", pick(divided.reversed())?.mergedSourceText)
        assertNull(pick(group(listOf(lower))))
    }

    @Test
    fun horizontalGlyphsOnOneBaselineAreNotReversed() {
        val line = block(1, "明天", PixelBox(500, 100, 544, 130), elements = listOf(
            OcrElementInfo("明", PixelBox(500, 100, 520, 130)),
            OcrElementInfo("天", PixelBox(524, 100, 544, 130))
        ))
        val region = group(listOf(line), OcrScript.CHINESE).single()
        assertEquals(TextOrientation.HORIZONTAL, region.orientation)
        assertEquals("明天", region.rawOcrText)
        assertEquals("明天", region.mergedSourceText)
    }

    @Test
    fun shortVerticalColumnsAreReorderedOnlyForReading() {
        val line = block(1, "见面明天", PixelBox(500, 100, 548, 144), elements = listOf(
            OcrElementInfo("见面", PixelBox(500, 100, 520, 144)),
            OcrElementInfo("明天", PixelBox(528, 100, 548, 144))
        ))
        val region = group(listOf(line), OcrScript.CHINESE).single()
        assertEquals(TextOrientation.VERTICAL, region.orientation)
        assertEquals("见面明天", region.rawOcrText)
        assertEquals("明天见面", region.mergedSourceText)
    }

    @Test
    fun partiallyMaskedNoiseCannotHideOrConfirmAnIndependentChange() {
        for (portrait in listOf(false, true)) {
            val width = if (portrait) 1080 else 640
            val height = if (portrait) 1920 else 640
            val content = if (portrait) PixelBox(0, 90, width, 1830) else PixelBox(0, 0, width, height)
            val mask = listOf(if (portrait) PixelBox(0, 480, 219, 930) else PixelBox(0, 0, 130, 160))
            val baseline = GrayscaleSample(width, height, 64, IntArray(4096))
            val engine = FrameDiffEngine()
            for (size in listOf(0, 6, 8)) for (noise in listOf(false, true)) {
                val pixels = IntArray(4096)
                for (y in 32..35) for (x in 32 until 32 + size) pixels[64 * y + x] = 255
                val start = if (portrait) 16 else 0
                if (noise) for (y in start until start + 4) for (x in 14..15) pixels[64 * y + x] = 255
                val sample = GrayscaleSample(width, height, 64, pixels)
                engine.commitBaseline(baseline)
                val change = engine.probeAgainstBaseline(sample, content, mask)
                assertEquals(size == 8, change.changed)
                if (noise) assertEquals(0.25, change.maxTileMad, 0.0001)
                if (size == 8) assertEquals("local_content_changed", change.reason)
                engine.evaluateStability(baseline, content, mask)
                val stability = engine.evaluateStability(sample, content, mask)
                assertEquals(size != 8, stability.changed)
                if (size == 8) assertEquals("still_animating", stability.reason)
            }
        }
    }

    @Test
    fun highConfidenceLetterSurvivesButLowConfidenceEdgeNoiseDoesNot() {
        val main = block(1, "計画は", PixelBox(520, 100, 550, 220))
        val box = PixelBox(480, 100, 510, 130)
        val real = group(listOf(main, block(2, "A", box))).single()
        assertEquals("計画はA", real.mergedSourceText)
        val noise = group(listOf(main, block(2, "T", box, 0.41f))).single()
        assertEquals("計画は", noise.mergedSourceText)
    }

    @Test
    fun redAndBlueStrokesSurviveAtBothSamplingScales() {
        val red = 0xFFFF0000.toInt()
        val blue = 0xFF0000FF.toInt()
        for (scale in listOf(1, 3)) for (second in listOf(red, blue)) {
            val w = 360 * scale
            val h = if (scale == 1) 400 else 1920
            val image = ArgbImage(w, h, IntArray(w * h) { -1 })
            val pitch = if (scale == 1) 8 else 7
            for (y in 100 * scale until 122 * scale) for (x in 0 until (3 * pitch + 4) * scale) {
                if (x / scale % pitch < 4) {
                    image.pixels[w * y + 100 * scale + x] = if (x < 14 * scale) red else second
                }
            }
            val candidate = KoreanSfxPreprocessor.detectCandidates(image, emptyList()).single()
            val variants = KoreanSfxPreprocessor.buildPreprocessedVariants(image, candidate)
            assertFalse(variants.isEmpty())
            for (variant in variants) {
                val output = variant.image
                assertTrue(output.pixels.count { (it and 255) < 100 } > 500 * scale * scale)
                assertEquals(-1, output.getPixel(2, 2))
            }
            val plain = variants.first()
            fun gray(x: Int): Int = plain.image.getPixel(
                (x * scale - plain.cropBox.left) * 2, (110 * scale - plain.cropBox.top) * 2
            ) and 255
            assertTrue(gray(102) < 100)
            assertTrue(gray(102 + pitch * 3) < 100)
            assertEquals(255, gray(105))
        }
    }

    @Test
    fun nearlyBlankHueSelectionRetriesOnlySaturatedPixels() {
        val image = ArgbImage(4, 1, intArrayOf(0xFFFF0000.toInt(), 0xFF0000FF.toInt(), -1, 0xFF888888.toInt()))
        val out = KoreanSfxPreprocessor.separateChromaToDarkOnWhite(image, 300f)
        assertTrue((out.pixels[0] and 255) < 100)
        assertTrue((out.pixels[1] and 255) < 100)
        assertEquals(-1, out.pixels[2])
        assertEquals(-1, out.pixels[3])
    }

    @Test
    fun koreanWordSpacingAndWrappedWordsUseLineGeometry() {
        val a = PixelBox(520, 100, 600, 130)
        val b = PixelBox(500, 135, 620, 165)
        fun join(first: String, second: String): String =
            group(listOf(block(1, first, a), block(2, second, b)), OcrScript.KOREAN).single().mergedSourceText
        assertEquals("나는 학교에 간다", join("나는", "학교에 간다"))
        assertEquals("나는 학교에 간다", join("나는 학", "교에 간다"))
        assertEquals("안녕하세요", join("안녕하", "세요"))
        assertEquals("나는 학교에 간다", TextBlockMerger.joinReadingOrderText(listOf("나는\n학교에 간다")))
        assertEquals("나는 학 교에 간다", TextBlockMerger.joinReadingOrderText(
            listOf("나는 학", "교에 간다"), listOf(a, PixelBox(500, 151, 620, 181))
        ))
    }

    @Test
    fun koreanRecoveredEffectsUsePageOrderAndKeepTheirOriginalIds() {
        fun region(index: Int, y: Int, role: RegionRole) = TextRegion(
            regionId = "f5_r$index", frameId = 5L, rawOcrText = "글$index", mergedSourceText = "글$index",
            sourceBoundsInFrame = PixelBox(100, y, 220, y + 32), role = role
        )
        val existing = listOf(region(0, 200, RegionRole.DIALOGUE), region(1, 400, RegionRole.DIALOGUE))
        val effects = listOf(
            region(2, 500, RegionRole.SFX_OR_DISPLAY), region(3, 100, RegionRole.SFX_OR_DISPLAY),
            region(4, 300, RegionRole.SFX_OR_DISPLAY)
        )
        val sorted = MlKitOcrEngine.orderKoreanRegions(existing, effects)
        assertEquals(listOf("f5_r3", "f5_r0", "f5_r4", "f5_r1", "f5_r2"), sorted.map { it.regionId })
        assertEquals(listOf("글3", "글0", "글4", "글1", "글2"), sorted.map { it.mergedSourceText })
    }
}
