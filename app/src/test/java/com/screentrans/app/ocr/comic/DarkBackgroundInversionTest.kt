package com.screentrans.app.ocr.comic

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.DetectorLineHint
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.PixelBox
import com.screentrans.app.ocr.model.ModelLease
import com.screentrans.app.ocr.model.ModelPackEntry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DarkBackgroundInversionTest {
    private val black = 0xff000000.toInt()
    private val bounds = PixelBox(0, 0, 64, 16)
    private val dark = ArgbImage(64, 16, IntArray(64 * 16) { i ->
        val x = i % 64
        val y = i / 64
        if (y in 3..12 && (x % 16 in 4..6 || y == 7 && x % 16 in 3..12)) -1 else black
    })

    @Test fun detectsLightStrokesAndInvertsRgbWithoutChangingSource() {
        dark.pixels[0] = 0x40123456
        val original = dark.pixels.copyOf()
        assertTrue(isDarkBackgroundLightTextCrop(dark))
        val light = invertCropToLightBackground(dark)
        assertEquals(0xffedcba9.toInt(), light.pixels[0])
        assertEquals(-1, light.pixels[1])
        assertEquals(black, light.pixels[3 * 64 + 4])
        assertArrayEquals(original, dark.pixels)
        assertFalse(isDarkBackgroundLightTextCrop(light))
    }

    @Test fun rejectsEmptyBlackPanelsLowContrastAndBrightFills() {
        assertFalse(isDarkBackgroundLightTextCrop(ArgbImage(64, 16, IntArray(1024) { black })))
        assertFalse(isDarkBackgroundLightTextCrop(ArgbImage(64, 16, IntArray(1024) {
            if (dark.pixels[it] == -1) 0xff777777.toInt() else 0xff444444.toInt()
        })))
        assertFalse(isDarkBackgroundLightTextCrop(ArgbImage(64, 16, IntArray(1024) {
            if (it % 64 in 2..61 && it / 64 in 2..13) -1 else black
        })))
    }

    @Test fun smoothHighlightHasNoSharpStrokeEvenWhenCoverageMatches() {
        val gradient = ArgbImage(64, 16, IntArray(1024) {
            val x = it % 64
            val y = it / 64
            val level = minOf(x, 63 - x, y, 15 - y) * 32
            black or (level * 0x010101)
        })
        assertFalse(isDarkBackgroundLightTextCrop(gradient))
    }

    @Test fun oneRetryRestoresWholeNarrationFromWeakGlyphInsideOffsetCrop() {
        val page = ArgbImage(80, 28, IntArray(80 * 28) { -1 })
        for (y in 0 until dark.height) {
            dark.pixels.copyInto(page.pixels, (y + 6) * 80 + 8, y * 64, (y + 1) * 64)
        }
        val hint = DetectorLineHint(PixelBox(8, 6, 72, 22))
        assertEquals("しかしー", read(page, hint, expectedBackgrounds = listOf(-1f, 1f)))
    }

    @Test fun blankAndCorruptReadsCanRecoverButGoodTextSkipsInversion() {
        for (first in listOf("", "□し")) {
            assertEquals("しかしー", read(first = first, confidence = .90f, expectedBackgrounds = listOf(-1f, 1f)))
        }
        assertEquals("しかし", read(first = "しかし", confidence = .95f))
    }

    @Test fun lightPaperAndPreparedGlowDoNotSpendAnInversionRetry() {
        val paper = invertCropToLightBackground(dark)
        assertEquals("办", read(paper, expectedBackgrounds = listOf(1f)))
        assertEquals("しかしー", read(paper, first = "しかしー", confidence = .96f, expectedBackgrounds = listOf(1f)))
        assertEquals("办", read(hint = DetectorLineHint(bounds, glowInput = dark)))
        assertEquals("办", read(budget = 0))
    }

    @Test fun rejectedPreparedKoreanReadDoesNotTriggerInversionWithBudgetLeft() {
        assertEquals("办", read(hint = DetectorLineHint(bounds, glowInput = dark),
            script = OcrScript.KOREAN, second = "두근", retryConfidence = .62f,
            budget = 2, expectedBackgrounds = listOf(-1f, -1f)))
    }

    @Test fun rejectsWeakOrUnnaturalReplacementsAndProtectsConfidentShortWords() {
        val both = listOf(-1f, 1f)
        assertEquals("办", read(second = "しかしー", retryConfidence = .59f, expectedBackgrounds = both))
        assertEquals("办", read(second = "□□", expectedBackgrounds = both))
        assertEquals("光", read(first = "光", confidence = .86f, expectedBackgrounds = both))
    }

    private fun read(
        image: ArgbImage = dark,
        hint: DetectorLineHint = DetectorLineHint(bounds),
        script: OcrScript = OcrScript.JAPANESE,
        first: String = "办", confidence: Float = .55f,
        second: String = "しかしー", retryConfidence: Float = .96f,
        budget: Int = 1, expectedBackgrounds: List<Float> = listOf(-1f)
    ): String = runBlocking {
        val entry = ModelPackEntry("test", "1", "ocr.bin", "0".repeat(64), 1L, "", setOf(script))
        val alphabet = "办しかー光□두근".map { it.toString() }
        val config = ComicPackConfig(recognizerHeight = 16, alphabet = alphabet,
            recognizerOutputIsProbabilities = true, maxEdgeReOcrPerFrame = budget)
        val samples = mutableListOf<Float>()
        val runner = object : RecognizerTensorRunner {
            override fun run(
                inputNchw: FloatArray, batchSize: Int, height: Int, width: Int, threads: Int, lease: ModelLease
            ): RecognizerTensorOutput {
                assertEquals(1, batchSize)
                val text = if (samples.isEmpty()) first else second
                val score = if (samples.isEmpty()) confidence else retryConfidence
                samples += inputNchw[0]
                val vocab = alphabet.size + 1
                val steps = maxOf(text.length, 1)
                val values = FloatArray(steps * vocab)
                if (text.isEmpty()) values[0] = 1f
                text.forEachIndexed { i, c ->
                    val id = alphabet.indexOf(c.toString()) + 1
                    require(id > 0)
                    values[i * vocab] = 1f - score
                    values[i * vocab + id] = score
                }
                return RecognizerTensorOutput(values, batchSize, steps, vocab)
            }
        }
        ModelLease(entry, File(entry.fileName)) {}.use { lease ->
            BatchedCtcComicRecognizer(runner, { config }).use { reader ->
                val result = reader.recognizeLine(image, hint, script, lease) { true }
                assertEquals(expectedBackgrounds, samples)
                assertEquals(samples.size - 1, reader.lastTelemetry?.edgeReOcrCount)
                result
            }
        }
    }
}
