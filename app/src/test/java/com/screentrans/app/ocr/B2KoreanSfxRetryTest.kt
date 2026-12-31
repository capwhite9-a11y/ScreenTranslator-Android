package com.screentrans.app.ocr

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.DetectorLineHint
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.PixelBox
import com.screentrans.app.ocr.comic.BatchedCtcComicRecognizer
import com.screentrans.app.ocr.comic.ComicPackConfig
import com.screentrans.app.ocr.comic.ComicRetryFrame
import kotlinx.coroutines.withContext
import com.screentrans.app.ocr.comic.CtcDecodeResult
import com.screentrans.app.ocr.comic.FloatArrayPool
import com.screentrans.app.ocr.comic.RecognizerTensorOutput
import com.screentrans.app.ocr.comic.RecognizerTensorRunner
import com.screentrans.app.ocr.comic.isBetterKoreanSfxResult
import com.screentrans.app.ocr.comic.looksLikeStylizedKoreanSfx
import com.screentrans.app.ocr.model.ModelLease
import com.screentrans.app.ocr.model.ModelPackEntry
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class B2KoreanSfxRetryTest {
    private val korean = OcrScript.KOREAN
    private val entry = ModelPackEntry("test", "1", "ocr.bin", "0".repeat(64), 1L, "",
        setOf(korean, OcrScript.JAPANESE))
    private val lease = ModelLease(entry, File(entry.fileName)) {}
    private val frame = PixelBox(0, 0, 64, 32)
    private val line = DetectorLineHint(frame)
    private val alphabet = "102두근안녕하세요".map { it.toString() }
    private val pool = FloatArrayPool()
    private val coloredInputs = mutableListOf<Boolean>()

    @After fun releaseLease() = lease.close()

    private fun outline(tilted: Boolean = false, color: Int = 0xffff4080.toInt()) =
        ArgbImage(64, 32, IntArray(64 * 32) { i ->
            val x = i % 64
            val y = i / 64 - if (tilted) (x - 32) / 4 else 0
            if (x in 8..55 && abs(y - 16) in 4..6) color else -1
        })

    private fun reader(vararg answers: Pair<String, Float>, budget: Int = 4): BatchedCtcComicRecognizer {
        val pack = ComicPackConfig(recognizerHeight = 16, alphabet = alphabet,
            maxEdgeReOcrPerFrame = budget, recognizerOutputIsProbabilities = true)
        return BatchedCtcComicRecognizer(object : RecognizerTensorRunner {
            override fun run(
                inputNchw: FloatArray, batchSize: Int, height: Int, width: Int, threads: Int, lease: ModelLease
            ): RecognizerTensorOutput {
                val plane = height * width
                val vocab = alphabet.size + 1
                val steps = answers.maxOf { it.first.length }.coerceAtLeast(1)
                val values = FloatArray(batchSize * steps * vocab) { if (it % vocab == 0) 1f else 0f }
                repeat(batchSize) { index ->
                    val (text, confidence) = answers[coloredInputs.size]
                    val start = index * 3 * plane
                    coloredInputs += (start until start + plane).any { inputNchw[it] != inputNchw[plane + it] }
                    text.forEachIndexed { step, char ->
                        val label = alphabet.indexOf(char.toString()) + 1
                        require(label > 0)
                        val offset = (index * steps + step) * vocab
                        values[offset] = 1f - confidence
                        values[offset + label] = confidence
                    }
                }
                return RecognizerTensorOutput(values, batchSize, steps, vocab)
            }
        }, { pack }, pool = pool)
    }

    @Test fun rejectsGrayscaleAndRecognizesColorAndThinHalos() {
        assertFalse(looksLikeStylizedKoreanSfx(outline(color = 0xff000000.toInt()), frame))
        assertTrue(looksLikeStylizedKoreanSfx(outline(tilted = true), frame))
        val halo = ArgbImage(40, 40, IntArray(1600) { if (it / 40 == 20) 0xffff8800.toInt() else -1 })
        assertTrue(looksLikeStylizedKoreanSfx(halo, PixelBox(0, 0, 40, 40)))
    }

    @Test fun confidentDialogueSkipsRetriesEvenOnColor() = runBlocking {
        val reader = reader("안녕하세요" to 0.90f)
        assertEquals("안녕하세요", reader.recognizeLine(outline(), line, korean, lease) { true })
        assertEquals(0, reader.lastTelemetry!!.edgeReOcrCount)
    }

    @Test fun tiltedDigitsRecoverHangulOnRawDeskewAfterChromaMiss() = runBlocking {
        val reader = reader("102" to 0.76f, "" to 1f, "두근" to 0.92f)
        assertEquals("두근", reader.recognizeLine(outline(tilted = true), line, korean, lease) { true })
        assertEquals(listOf(true, false, true), coloredInputs)
        assertEquals(2, reader.lastTelemetry!!.edgeReOcrCount)
    }

    @Test fun confidentUprightChromaHitSkipsFallbackTilt() = runBlocking {
        val reader = reader("" to 1f, "두근" to 0.90f)
        assertEquals("두근", reader.recognizeLine(outline(), line, korean, lease) { true })
        assertEquals(listOf(true, false), coloredInputs)
        assertEquals(1, reader.lastTelemetry!!.edgeReOcrCount)
    }

    @Test fun japaneseSkipsColoredBlank() = runBlocking {
        val reader = reader("" to 1f)
        assertEquals("", reader.recognizeLine(outline(), line, OcrScript.JAPANESE, lease) { true })
        assertEquals(0, reader.lastTelemetry!!.edgeReOcrCount)
    }

    @Test fun singleRetryBudgetPreventsSecondVariant() = runBlocking {
        val reader = reader("102" to 0.76f, "" to 1f, budget = 1)
        assertEquals("102", reader.recognizeLine(outline(tilted = true), line, korean, lease) { true })
        assertEquals(listOf(true, false), coloredInputs)
        assertEquals(1, reader.lastTelemetry!!.edgeReOcrCount)
    }

    @Test fun twoLowestConfidencesGetTheOnlyRetriesAcrossThreeLines() = runBlocking {
        val pixels = outline().pixels
        val page = ArgbImage(64, 96, IntArray(64 * 96) { pixels[it % pixels.size] })
        val lines = List(3) { DetectorLineHint(PixelBox(0, it * 32, 64, it * 32 + 32)) }
        val reader = reader("102" to 0.83f, "102" to 0.78f, "" to 1f, "두근" to 0.91f, "근" to 0.88f)
        val result = reader.recognizeBatch(page, lines, korean, lease) { true }
        assertEquals(listOf("102", "근", "두근"), result)
        assertEquals(2, reader.lastTelemetry!!.edgeReOcrCount)
    }

    @Test fun edgeRetrySpendsSharedBudgetFirst() = runBlocking {
        val reader = reader("102" to 0.56f, "102" to 0.76f, budget = 1)
        val inset = DetectorLineHint(PixelBox(6, 3, 58, 29))
        assertEquals("102", reader.recognizeLine(outline(), inset, korean, lease) { true })
        assertEquals(listOf(true, true), coloredInputs)
        assertEquals(1, reader.lastTelemetry!!.edgeReOcrCount)
    }

    @Test fun highConfidenceTightBoxAndGlowHintDoNotAllocateARetry() = runBlocking {
        val hint = DetectorLineHint(PixelBox(6, 3, 58, 29), glowInput = outline())
        val reader = reader("102" to 0.98f)
        assertEquals("102", reader.recognizeLine(outline(), hint, korean, lease) { true })
        assertEquals(0, reader.lastTelemetry!!.edgeReOcrCount)
        assertEquals(1, coloredInputs.size)
    }

    @Test fun weakTightLineAcceptsRestoredCharactersWithinOneSharedFrameBudget() = runBlocking {
        val first = DetectorLineHint(PixelBox(6, 3, 58, 29))
        val image = outline(color = 0xff000000.toInt())
        val session = reader("안녕" to 0.55f, "안녕하" to 0.95f, "안녕" to 0.55f,
            "안녕" to 0.55f, "안녕하" to 0.95f, budget = 1)
        withContext(ComicRetryFrame(frame)) {
            assertEquals("안녕하", session.recognizeLine(image, first, korean, lease) { true })
            assertEquals(1, session.lastTelemetry!!.edgeReOcrCount)
            assertEquals("안녕", session.recognizeLine(image, first, OcrScript.JAPANESE, lease) { true })
            assertEquals(0, session.lastTelemetry!!.edgeReOcrCount)
        }
        withContext(ComicRetryFrame(frame)) {
            assertEquals("안녕하", session.recognizeLine(image, first, korean, lease) { true })
            assertEquals(1, session.lastTelemetry!!.edgeReOcrCount)
        }
        assertEquals(5, coloredInputs.size)
    }

    @Test fun onlyHangulUpgradesAndMeaningfulImprovementsWin() {
        fun result(text: String, score: Float) = CtcDecodeResult(text, emptyList(), score, false)
        val current = result("두", 0.70f)
        assertTrue(isBetterKoreanSfxResult(result("102", 0.80f), current))
        assertFalse(isBetterKoreanSfxResult(current, result("102", 0.99f)))
        assertFalse(isBetterKoreanSfxResult(current, result("근", 0.73f)))
        assertTrue(isBetterKoreanSfxResult(current, result("근", 0.75f)))
        assertTrue(isBetterKoreanSfxResult(current, result("두근", 0.67f)))
        assertFalse(isBetterKoreanSfxResult(current, result("두근", 0.65f)))
    }

    @Test fun staleFrameDuringRetryReturnsBothCropsAndPackedTensor() = runBlocking {
        // The upright crop and its chroma variant both normalize to 32 x 16.
        val crops = setOf(FloatArray(3 * 16 * 32), FloatArray(3 * 16 * 32))
        val tensor = FloatArray(3 * 16 * 96)
        crops.forEach { pool.release(it) }
        pool.release(tensor)
        val reader = reader("" to 1f, "두근" to 0.91f)
        try {
            reader.recognizeLine(outline(), line, korean, lease) { coloredInputs.size < 2 }
            fail("Expected stale frame cancellation after retry inference")
        } catch (_: CancellationException) {
            assertEquals(listOf(true, false), coloredInputs)
            assertSame(tensor, pool.acquire(tensor.size))
            assertEquals(crops, setOf(pool.acquire(3 * 16 * 32), pool.acquire(3 * 16 * 32)))
        }
    }

    @Test fun supplementalLineUsesOnlyPreparedKoreanAndRejectsWeakOrNumericText() = runBlocking {
        val hint = line.copy(glowInput = outline(color = 0xff000000.toInt()), supplementalGlow = true)
        for ((text, score, expected) in listOf(Triple("두근", 0.92f, "두근"), Triple("두근", 0.66f, ""),
            Triple("102", 0.95f, ""), Triple("두", 0.98f, ""))) {
            coloredInputs.clear()
            val reader = reader(text to score)
            assertEquals(expected, reader.recognizeLine(outline(), hint, korean, lease) { true })
            assertEquals("", reader.recognizeLine(outline(), hint, OcrScript.JAPANESE, lease) { true })
            assertEquals(listOf(false), coloredInputs)
        }
    }

    @Test fun glowRetryUsesSharedBudgetAndRejectsWeakCandidates() = runBlocking {
        val hint = line.copy(glowInput = outline(color = 0xff000000.toInt()))
        for ((score, expected) in listOf(0.9f to "두근", 0.60f to "102")) {
            coloredInputs.clear()
            val reader = reader("102" to 0.76f, "두근" to score, budget = 1)
            assertEquals(expected, reader.recognizeLine(outline(), hint, korean, lease) { true })
            assertEquals(listOf(true, false), coloredInputs)
            assertEquals(1, reader.lastTelemetry!!.edgeReOcrCount)
        }
    }

    @Test fun glowSkipsJapaneseConfidentHangulAndZeroBudget() = runBlocking {
        val hint = line.copy(glowInput = outline())
        for ((script, text, budget) in listOf(Triple(korean, "두근", 2),
            Triple(OcrScript.JAPANESE, "102", 2), Triple(korean, "102", 0))) {
            coloredInputs.clear()
            val reader = reader(text to 0.93f, budget = budget)
            assertEquals(text, reader.recognizeLine(outline(), hint, script, lease) { true })
            assertEquals(0, reader.lastTelemetry!!.edgeReOcrCount)
        }
    }
}
