package com.screentrans.app.ocr.comic

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.DetectorLineHint
import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.LangCode
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.TextRegion
import com.screentrans.app.ocr.b3.B3AutoOcrRouter
import com.screentrans.app.ocr.b3.B3DetectionOutput
import com.screentrans.app.ocr.b3.B3ModelDriver
import com.screentrans.app.ocr.b3.B3RecognitionOutput
import com.screentrans.app.ocr.b3.B3RouterConfig
import com.screentrans.app.ocr.b3.OcrModelFamily
import com.screentrans.app.ocr.b3.SourceScriptChoice
import com.screentrans.app.ocr.model.ModelLease
import com.screentrans.app.ocr.model.ModelPackEntry
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SmallPrintTest {
    private val frame = PixelBox(0, 0, 960, 1280)
    private val image = ArgbImage(frame.width, frame.height, IntArray(frame.width * frame.height) { -1 })
    private val jp = OcrModelFamily.JP_ZH_EN
    private var config = ComicPackConfig(detectorOutputMode = "dbnet", alphabet = listOf("よ", "し", "ね"),
        recognizerOutputIsProbabilities = true)
    private var tier = ThermalTier.NORMAL
    private var cancelOnDetail = false
    private var valid = true
    private var detailConfidence = .97f
    private val windows = mutableListOf<Int>()
    private val batches = mutableListOf<Int>()

    private fun detectorOutput(size: Int): DetectorTensorOutput {
        val primary = listOf(PixelBox(160, 160, 176, 222), PixelBox(195, 165, 211, 222))
        // The first detail box duplicates an original, and the last duplicates
        // its neighbor. Only one additional line may reach the recognizer.
        val boxes = if (size == 640) primary else listOf(PixelBox(224, 224, 246, 311),
            PixelBox(490, 490, 600, 514), PixelBox(494, 490, 600, 514))
        val prob = FloatArray(size * size)
        for (box in boxes) for (y in box.top until box.bottom) prob.fill(1f, y * size + box.left, y * size + box.right)
        return DetectorTensorOutput(
            FloatArray(boxes.size) { boxes[it].left.toFloat() }, FloatArray(boxes.size) { boxes[it].top.toFloat() },
            FloatArray(boxes.size) { boxes[it].right.toFloat() }, FloatArray(boxes.size) { boxes[it].bottom.toFloat() },
            FloatArray(boxes.size) { .98f }, IntArray(boxes.size), boxes.size, prob, size, size)
    }

    @Test fun requiresBothUncoveredFragmentsAndExistingSmallText() {
        val first = detectorOutput(640)
        assertFalse(SmallPrint.needsDetail(first, 640))
        val prob = first.textMaskProb!!
        prob.fill(.99f, 640 * 240, 640 * 240 + 20)
        assertTrue(SmallPrint.needsDetail(first, 640))
        assertFalse(SmallPrint.needsDetail(first.copy(count = 1), 640))
        assertFalse(SmallPrint.needsDetail(first.copy(maskWidth = 1), 640))
        assertFalse(SmallPrint.needsDetail(first.copy(textMaskProb = null), 640))
    }

    @Test fun acceptsOnlyConfidentNativeDetail() {
        fun valid(s: String, c: Float = .91f) = SmallPrint.confident(CtcDecodeResult(s, emptyList(), c, false))
        assertTrue(valid("やあ！"))
        assertTrue(valid("書店"))
        for (bad in listOf("スNSC", "かな□", "一", "！！！", "1/12", "ををを", "")) assertFalse(bad, valid(bad))
        assertFalse(valid("やあ", .70f))
        assertFalse(valid("やあ", Float.NaN))
    }

    private fun replay(lowMemory: Boolean = false): List<String> = runBlocking {
        val entry = ModelPackEntry("test", "1", "ocr.bin", "0".repeat(64), 1L, "", setOf(OcrScript.JAPANESE))
        val thermal = ThermalTierProvider { tier }
        val det = SlidingWindowComicDetector(object : DetectorTensorRunner {
            override fun run(inputNchw: FloatArray, inputSize: Int, threads: Int, lease: ModelLease): DetectorTensorOutput {
                windows.add(inputSize)
                if (cancelOnDetail && inputSize != 640) valid = false
                return detectorOutput(inputSize).also { it.textMaskProb!!.fill(.95f, 640 * 240, 640 * 240 + 24) }
            }
        }, { config }, thermal)
        val rec = BatchedCtcComicRecognizer(object : RecognizerTensorRunner {
            override fun run(inputNchw: FloatArray, batchSize: Int, height: Int, width: Int,
                             threads: Int, lease: ModelLease): RecognizerTensorOutput {
                batches.add(batchSize)
                val values = FloatArray(batchSize * 8)
                for (i in 0 until batchSize) {
                    val score = if (batches.size == 1) .99f else detailConfidence
                    values[8 * i] = 1 - score
                    values[8 * i + 1] = score
                    values[8 * i + 4] = 1 - score
                    values[8 * i + if (batches.size == 1) 6 else 7] = score
                }
                return RecognizerTensorOutput(values, batchSize, 2, 4)
            }
        }, { config }, thermal)
        ModelLease(entry, File(entry.fileName)) {}.use { lease ->
            val driver = object : B3ModelDriver {
                override fun isB2Enabled() = true
                override fun availableFamilies() = setOf(jp)
                override fun sharesDetector(a: OcrModelFamily, b: OcrModelFamily) = false
                override suspend fun detect(image: ArgbImage, bounds: PixelBox, family: OcrModelFamily,
                                            isStillValid: () -> Boolean): B3DetectionOutput {
                    val hints = det.detect(image, bounds, OcrScript.JAPANESE, lease, isStillValid)
                    assertEquals(2, hints.lines.size)
                    assertEquals(windows.size, det.lastTelemetry!!.windowCount)
                    return B3DetectionOutput(hints, hints.lines)
                }
                override suspend fun recognizeLines(image: ArgbImage, lines: List<DetectorLineHint>, family: OcrModelFamily,
                                                    isStillValid: () -> Boolean): B3RecognitionOutput {
                    val result = rec.recognizeBatch(image, lines, OcrScript.JAPANESE, lease, isStillValid)
                    assertEquals(0, rec.lastTelemetry!!.edgeReOcrCount)
                    return B3RecognitionOutput(result)
                }
                override suspend fun recognizeWithBaseFallback(image: ArgbImage, meta: FrameCaptureMetadata,
                                                               script: OcrScript, isStillValid: () -> Boolean): List<TextRegion> =
                    error("unexpected fallback")
            }
            val meta = FrameCaptureMetadata(1L, 0L, frame.width, frame.height, frame)
            B3AutoOcrRouter(driver).routeFrame(image, meta, SourceScriptChoice.AUTO, LangCode.ZH_CN,
                B3RouterConfig(lowMemoryMode = lowMemory)) { valid }.regions.map { it.mergedSourceText }
        }
    }

    @Test fun appendsOnlyNovelLinesAfterThePrimaryRead() {
        val result = replay()
        assertEquals(listOf(640, 896), windows)
        assertEquals(listOf(2, 1), batches)
        assertTrue(result.any { "よし" in it })
        assertEquals(1, result.count { "よね" in it })
    }

    @Test fun weakDetailDoesNotConsumeRetriesOrReachDisplay() {
        detailConfidence = .60f
        val result = replay()
        assertEquals(listOf(2, 1), batches)
        assertFalse(result.any { "よね" in it })
    }

    @Test fun lowMemorySkipsDetail() {
        replay(lowMemory = true)
        assertEquals(listOf(640), windows)
    }

    @Test fun hotDeviceSkipsDetail() {
        tier = ThermalTier.MODERATE
        replay()
        assertEquals(listOf(640), windows)
    }

    @Test fun fixedSizeModelSkipsDetail() {
        config = config.copy(detectorFixedInputSize = true)
        replay()
        assertEquals(listOf(640), windows)
    }

    @Test fun cancellationDuringDetailNeverPublishesStaleText() {
        cancelOnDetail = true
        assertThrows(CancellationException::class.java) { replay() }
        assertTrue(batches.isEmpty())
    }
}
