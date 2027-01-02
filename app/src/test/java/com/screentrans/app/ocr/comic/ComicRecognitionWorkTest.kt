package com.screentrans.app.ocr.comic

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.DetectorLineHint
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.PixelBox
import com.screentrans.app.ocr.RecognitionWork
import com.screentrans.app.ocr.model.ModelLease
import com.screentrans.app.ocr.model.ModelPackEntry
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ComicRecognitionWorkTest {
    private val jp = OcrScript.JAPANESE
    private val pack = ComicPackConfig(
        recognizerHeight = 48, recognizerOutputIsProbabilities = true,
        maxEdgeReOcrPerFrame = 4, alphabet = listOf("ち", "ょ")
    )
    private val entry = ModelPackEntry("test", "1", "rec.bin", "0".repeat(64), 1L, "", setOf(jp))
    private val lease = ModelLease(entry, File(entry.fileName)) {}
    private val columns = listOf(8, 36).map { DetectorLineHint(PixelBox(it, 0, it + 12, 18)) }
    private val image = ArgbImage(64, 36, IntArray(64 * 36) { -1 }).apply {
        // The left stroke is only present after extending the column. The right
        // column has a different retry input, but both still fit the 96px bucket.
        setPixel(19, 18, 0xff000000.toInt())
    }

    @After fun close() = lease.close()

    private val batchSizes = mutableListOf<Int>()
    private fun reader(after: (Int) -> Unit = {}) = BatchedCtcComicRecognizer(
        object : RecognizerTensorRunner {
            override fun run(inputNchw: FloatArray, batchSize: Int, height: Int, width: Int,
                             threads: Int, lease: ModelLease): RecognizerTensorOutput {
                assertEquals(96, width)
                batchSizes.add(batchSize)
                val out = FloatArray(batchSize * 6)
                for (i in 0 until batchSize) {
                    val x = inputNchw[i * 3 * height * width + 74]
                    val row = when {
                        x == 0f -> floatArrayOf(.45f, .55f, 0f, 1f, 0f, 0f)
                        x < 0f -> floatArrayOf(.04f, .96f, 0f, .04f, 0f, .96f)
                        else -> floatArrayOf(.04f, 0f, .96f, 1f, 0f, 0f)
                    }
                    row.copyInto(out, i * 6)
                }
                after(batchSizes.size)
                return RecognizerTensorOutput(out, batchSize, 2, 3)
            }
        }, { pack }
    )

    @Test fun twoWeakColumnsShareOneRetryAndKeepTheirOwnAnswers() = runBlocking<Unit> {
        reader().use { session ->
            val result = session.recognizeBatch(image, columns, jp, lease) { true }
            assertEquals(listOf("ちょ", "ょ"), result)
            assertEquals(listOf(2, 2), batchSizes)
            val telemetry = session.lastTelemetry!!
            assertEquals(2, telemetry.edgeReOcrCount)
            assertEquals(2, telemetry.recognition.runs)
            assertEquals(1, telemetry.recognition.retryRuns)
            assertEquals(4, telemetry.recognition.inputs)
            assertEquals(80, telemetry.recognition.maxWidth)
        }
    }

    @Test fun exactDuplicateKeepsBothSlotsAndDoesNotEscapeBatch() = runBlocking<Unit> {
        reader().use { session ->
            val duplicate = listOf(columns.first(), columns.first())
            assertEquals(listOf("ちょ", "ちょ"), session.recognizeBatch(image, duplicate, jp, lease) { true })
            assertEquals(listOf(1, 1), batchSizes)
            assertEquals(2, session.lastTelemetry!!.recognition.reused)
            image.setPixel(19, 18, -1)
            assertEquals(listOf("ょ", "ょ"), session.recognizeBatch(image, duplicate, jp, lease) { true })
            assertEquals(listOf(1, 1, 1, 1), batchSizes)
        }
    }

    @Test fun staleRetryCancelsBeforePublishingAnyResults() = runBlocking<Unit> {
        var valid = true
        reader { if (it == 2) valid = false }.use { session ->
            try {
                session.recognizeBatch(image, columns, jp, lease) { valid }
                fail("stale retry must be discarded")
            } catch (_: CancellationException) {
                assertNull(session.lastTelemetry)
                assertEquals(listOf(2, 2), batchSizes)
            }
            assertEquals(listOf("ちょ", "ょ"), session.recognizeBatch(image, columns, jp, lease) { true })
        }
    }

    private fun stableReader() = BatchedCtcComicRecognizer(object : RecognizerTensorRunner {
        override fun run(inputNchw: FloatArray, batchSize: Int, height: Int, width: Int,
                         threads: Int, lease: ModelLease): RecognizerTensorOutput {
            batchSizes += batchSize
            val row = floatArrayOf(.04f, .96f, 0f, .04f, 0f, .96f)
            return RecognizerTensorOutput(FloatArray(batchSize * row.size) { row[it % row.size] }, batchSize, 2, 3)
        }
    }, { pack })

    private val longLine = DetectorLineHint(PixelBox(0, 20, 45, 35))
    private val lines = listOf(longLine, columns.first(), columns.last(), columns.first())

    @Test fun firstPassEmitsStableDeltasInOriginalSlotsIncludingFinalBucket() = runBlocking<Unit> {
        val frame = ComicRetryFrame(PixelBox(0, 0, image.width, image.height))
        frame.smallPrint = listOf(columns.last())
        val events = mutableListOf<Map<Int, String>>()
        frame.onBucket = { hints, script, delta ->
            assertTrue(hints === lines)
            assertEquals(jp, script)
            events += delta
            assertEquals(batchSizes.size, events.size)
        }
        stableReader().use { session ->
            val result = withContext(frame) { session.recognizeBatch(image, lines, jp, lease) { true } }
            assertEquals(listOf(mapOf(1 to "ちょ", 3 to "ちょ"), mapOf(0 to "ちょ")), events)
            events.forEach { it.forEach { (i, text) -> assertEquals(text, result[i]) } }
            assertEquals(listOf(2, 1), batchSizes)
        }
    }

    @Test fun weakReadsAndRetriesDoNotPublishProvisionalText() = runBlocking<Unit> {
        val frame = ComicRetryFrame(PixelBox(0, 0, image.width, image.height))
        val events = mutableListOf<Map<Int, String>>()
        frame.onBucket = { _, _, delta -> events += delta }
        reader().use { session ->
            withContext(frame) { session.recognizeBatch(image, columns, jp, lease) { true } }
            assertEquals(listOf(emptyMap<Int, String>()), events)
            assertEquals(listOf(2, 2), batchSizes)
        }
    }

    @Test fun listenerCanStopBetweenBucketsWithoutCancellingTheFinalRead() = runBlocking<Unit> {
        val frame = ComicRetryFrame(PixelBox(0, 0, image.width, image.height))
        var seen = 0
        frame.onBucket = { _, _, _ -> seen++; frame.onBucket = null }
        stableReader().use { session ->
            val result = withContext(frame) { session.recognizeBatch(image, lines, jp, lease) { true } }
            assertEquals(1, seen)
            assertEquals(List(lines.size) { "ちょ" }, result)
            assertEquals(listOf(2, 1), batchSizes)
        }
    }

    @Test fun pageChangeInListenerCancelsBeforeNextInference() = runBlocking<Unit> {
        val frame = ComicRetryFrame(PixelBox(0, 0, image.width, image.height))
        var valid = true
        frame.onBucket = { _, _, _ -> valid = false }
        stableReader().use { session ->
            try {
                withContext(frame) { session.recognizeBatch(image, lines, jp, lease) { valid } }
                fail("stale page")
            } catch (_: CancellationException) {
                assertEquals(listOf(2), batchSizes)
                assertNull(session.lastTelemetry)
            }
        }
    }

    @Test fun dominantBlankEndsRepeatedRunWithoutChangingConfidenceOrTies() {
        val values = floatArrayOf(
            .9f, .1f, 0f, .8f, .2f, 0f, 0f, 1f, 0f, .1f, .8f, .1f, .5f, .5f, 0f
        )
        val result = CtcPostProcessor.decodeGreedy(values, 5, 3, pack.alphabet,
            blankIndex = 1, isProbabilities = true)
        assertEquals("ちち", result.text)
        assertEquals(listOf(0, 4), result.glyphs.map { it.startStep })
        assertEquals(listOf(1, 4), result.glyphs.map { it.endStep })
        assertEquals(.85f, result.glyphs.first().confidence, .0001f)
        assertEquals(.5f, result.glyphs.last().confidence, .0001f)
        assertTrue(result.needsEdgeReOcr)
        assertEquals("ょ", CtcPostProcessor.decodeGreedy(floatArrayOf(.9f, .1f, 2f), 1, 3,
            pack.alphabet, isProbabilities = false).text)
    }

    @Test fun telemetrySumsSubmillisecondRunsButKeepsMaxima() {
        val first = RecognitionWork(runs = 2, inputs = 3, maxWidth = 760, inferenceNs = 890_000,
            slowestRunNs = 630_000)
        val second = RecognitionWork(runs = 1, inputs = 1, maxWidth = 90, inferenceNs = 400_000,
            slowestRunNs = 400_000, retryNs = 400_000, retryRuns = 1)
        val both = first + second
        assertEquals(760, both.maxWidth)
        assertEquals(630_000L, both.slowestRunNs)
        assertEquals(3, both.runs)
        assertEquals(4, both.inputs)
        assertTrue(both.diagnosticFields().contains(",recInferMs=1,"))
        assertEquals("", RecognitionWork().diagnosticFields())
    }
}
