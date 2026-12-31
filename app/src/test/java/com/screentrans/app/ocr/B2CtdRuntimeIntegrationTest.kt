package com.screentrans.app.ocr

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.PixelBox
import com.screentrans.app.ocr.comic.ComicPackConfig
import com.screentrans.app.ocr.comic.ComicRuntimeFactory
import com.screentrans.app.ocr.comic.DetectorTensorOutput
import com.screentrans.app.ocr.comic.DetectorTensorRunner
import com.screentrans.app.ocr.comic.OrtFloatTensorResult
import com.screentrans.app.ocr.comic.SlidingWindowComicDetector
import com.screentrans.app.ocr.model.ModelLease
import com.screentrans.app.ocr.model.ModelPackEntry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class B2CtdRuntimeIntegrationTest {
    private val ctd = ComicPackConfig(
        detectorOutputMode = "ctd",
        detectorInputSize = 1024,
        detectorNormalization = "unit",
        detectorLetterboxMode = "top_left",
        detectorChannelOrder = "rgb",
        detectorFixedInputSize = true
    )

    private fun detect(
        config: ComicPackConfig = ctd,
        bounds: PixelBox = PixelBox(10, 20, 522, 404),
        infer: (FloatArray, Int) -> DetectorTensorOutput
    ) = runBlocking {
        val script = OcrScript.JAPANESE
        val entry = ModelPackEntry("test", "1", "ocr.bin", "0".repeat(64), 1L, "", setOf(script))
        val image = ArgbImage(bounds.right, bounds.bottom, IntArray(bounds.right * bounds.bottom) {
            0xff8040ff.toInt()
        })
        val runner = object : DetectorTensorRunner {
            override fun run(inputNchw: FloatArray, inputSize: Int, threads: Int, lease: ModelLease) =
                infer(inputNchw, inputSize)
        }
        ModelLease(entry, File(entry.fileName)) {}.use { lease ->
            SlidingWindowComicDetector(runner, { config }).use { detector ->
                detector.detect(image, bounds, script, lease) { true }
            }
        }
    }

    private fun hints(score: Float = 0.9f) = DetectorTensorOutput(
        lefts = floatArrayOf(64f, 128f), tops = floatArrayOf(32f, 64f),
        rights = floatArrayOf(384f, 256f), bottoms = floatArrayOf(256f, 128f),
        scores = floatArrayOf(score, score), classIds = intArrayOf(1, 0), count = 2,
        textMaskProb = FloatArray(16 * 16).apply {
            this[16 + 2] = 1f
            this[16 + 3] = 0.5f
        },
        maskWidth = 16, maskHeight = 16
    )

    @Test fun ctdFeedsUnitRgbAndBlackPaddingAt1024() {
        var calls = 0
        detect { input, size ->
            calls++
            assertEquals(1024, size)
            val plane = size * size
            assertEquals(3 * plane, input.size)
            assertTrue(input.all { it in 0f..1f })
            assertEquals(128f / 255f, input[0], 1e-6f)
            assertEquals(64f / 255f, input[plane], 1e-6f)
            assertEquals(1f, input[2 * plane], 1e-6f)
            for (channel in 1..3) assertEquals(0f, input[channel * plane - 1], 0f)
            hints()
        }
        assertEquals(1, calls)
    }

    @Test fun defaultWorkspaceAccepts1280AndConfiguredBgrOrder() {
        val config = ctd.copy(detectorInputSize = 1280, detectorChannelOrder = "bgr")
        val result = detect(config) { input, size ->
            assertEquals(1280, size)
            assertEquals(1f, input[0], 1e-6f)
            assertEquals(128f / 255f, input[2 * size * size], 1e-6f)
            hints()
        }
        assertEquals(1, result.lines.size)
    }

    @Test fun topLeftProjectionPreservesCropOffsetAndGlyphCells() {
        val result = detect { _, _ -> hints() }
        assertEquals(PixelBox(42, 36, 202, 148), result.bubbles.single().bounds)
        val line = result.lines.single()
        assertEquals(PixelBox(74, 52, 138, 84), line.bounds)
        val mask = requireNotNull(line.glyphMask)
        assertEquals(line.bounds, mask.bounds)
        assertArrayEquals(ByteArray(64 * 32) { if (it % 64 < 32) (-1).toByte() else 128.toByte() }, mask.alpha)
    }

    @Test fun lowerBlockThresholdOnlyAdmitsBubble() {
        val config = ctd.copy(scoreThreshold = 0.55f, ctdBlockScoreThreshold = 0.40f)
        val result = detect(config) { _, _ -> hints(0.42f) }
        assertEquals(0.42f, result.bubbles.single().confidence, 0f)
        assertTrue(result.lines.isEmpty())
    }

    private fun probabilityMap() = FloatArray(64 * 64) {
        if (it % 64 in 20..43 && it / 64 in 24..39) 0.9f else 0f
    }

    private fun ctdOutputs(): List<OrtFloatTensorResult> {
        val map = probabilityMap()
        return listOf(
            OrtFloatTensorResult(floatArrayOf(32f, 32f, 48f, 40f, 0.95f, 0.9f, 0.1f), longArrayOf(1, 1, 7)),
            OrtFloatTensorResult(map, longArrayOf(1, 1, 64, 64)),
            OrtFloatTensorResult(map + FloatArray(map.size), longArrayOf(1, 2, 64, 64))
        )
    }

    @Test fun explicitCtdDecodesBlocksLinesAndGlyphMap() {
        // Omit the line head so only explicit CTD mode can select the decoder.
        val output = ComicRuntimeFactory.decodeDetectorOutputs(
            ctdOutputs().take(2), 64, ctd.copy(detectorInputSize = 64)
        )
        val classes = output.classIds.take(output.count)
        assertTrue(1 in classes)
        assertTrue(0 in classes)
        assertEquals(64, output.maskWidth)
        assertEquals(64, output.maskHeight)
        assertArrayEquals(probabilityMap(), requireNotNull(output.textMaskProb), 1e-6f)
    }

    @Test fun ctdShapeTakesPrecedenceOverLeadingDbNetShapedMap() {
        val outputs = ctdOutputs()
        val output = ComicRuntimeFactory.decodeDetectorOutputs(
            listOf(outputs[1], outputs[0], outputs[2]), 64, ComicPackConfig(detectorInputSize = 64)
        )
        assertTrue(1 in output.classIds.take(output.count))
        assertTrue(0 in output.classIds.take(output.count))
        assertSame(outputs[1].data, output.textMaskProb)
    }

    @Test fun dbNetStillDecodesAndExpandsSingleMap() {
        val map = probabilityMap()
        val output = ComicRuntimeFactory.decodeDetectorOutputs(
            listOf(OrtFloatTensorResult(map, longArrayOf(1, 1, 64, 64))),
            64, ComicPackConfig(detectorOutputMode = "dbnet")
        )
        assertEquals(1, output.count)
        assertEquals(0, output.classIds[0])
        assertTrue(output.lefts[0] < 20f && output.rights[0] > 44f)
        assertSame(map, output.textMaskProb)
    }

    @Test fun legacyBoxesPreserveStrideAndOptionalMask() {
        val boxes = floatArrayOf(1f, 2f, 30f, 40f, 0.8f, 1f, 99f, 5f, 6f, 12f, 14f, 0.7f, 0f, 99f)
        val map = probabilityMap()
        val output = ComicRuntimeFactory.decodeDetectorOutputs(
            listOf(
                OrtFloatTensorResult(boxes, longArrayOf(1, 2, 7)),
                OrtFloatTensorResult(map, longArrayOf(1, 1, 64, 64))
            ), 64, ComicPackConfig(detectorOutputMode = "boxes")
        )
        assertEquals(2, output.count)
        assertArrayEquals(intArrayOf(1, 0), output.classIds)
        assertArrayEquals(floatArrayOf(1f, 5f), output.lefts, 0f)
        assertArrayEquals(floatArrayOf(0.8f, 0.7f), output.scores, 0f)
        assertSame(map, output.textMaskProb)
    }

    @Test fun tallWebtoonUsesTwoFixedCtdWindowsAndKeepsStrongerDuplicate() {
        val sizes = mutableListOf<Int>()
        val result = detect(ctd.copy(detectorFixedInputSize = false), PixelBox(0, 0, 1080, 2800)) { _, size ->
            // Two 1556px crops start at frame rows 0 and 1244. Both see the same line.
            val cropTop = if (sizes.isEmpty()) 0 else 1244
            val scale = 1024f / 1556
            sizes += size
            DetectorTensorOutput(
                floatArrayOf(200 * scale), floatArrayOf((1320 - cropTop) * scale),
                floatArrayOf(500 * scale), floatArrayOf((1400 - cropTop) * scale),
                floatArrayOf(if (cropTop == 0) 0.7f else 0.95f), intArrayOf(0), 1
            )
        }
        assertEquals(listOf(1024, 1024), sizes)
        assertEquals(PixelBox(200, 1320, 500, 1400), result.lines.single().bounds)
        assertEquals(0.95f, result.lines.single().confidence, 0f)
    }
}
