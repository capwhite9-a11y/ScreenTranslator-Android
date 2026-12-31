package com.screentrans.app.ocr.comic

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.DetectorLineHint
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.PixelBox
import com.screentrans.app.ocr.model.ModelLease
import com.screentrans.app.ocr.model.ModelPackEntry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class ComicPreprocessorPaddingTest {
    private val frame = PixelBox(0, 0, 32, 36)
    private val top = PixelBox(8, 0, 20, 18)
    private val bottom = PixelBox(8, 18, 20, 36)

    private fun retry(box: PixelBox, vararg neighbors: PixelBox) =
        CtcPostProcessor.retryCrop(box, neighbors.toList(), frame, preserveVerticalEnds = true)

    @Test fun oneBlockedEndDoesNotDiscardTheOtherOrChangeOrientation() {
        assertEquals(PixelBox(8, 0, 20, 20), retry(top))
        assertEquals(PixelBox(8, 16, 20, 36), retry(bottom))
        assertEquals(top, CtcPostProcessor.retryCrop(top, emptyList(), frame))
        val free = PixelBox(8, 8, 20, 26)
        assertEquals(PixelBox(7, 6, 21, 28), retry(free))
    }

    @Test fun extraPixelsStayInsideRowMidpointsAndNeverOverrideAnOverlap() {
        val box = PixelBox(8, 8, 20, 26)
        val above = PixelBox(8, 0, 20, 7)
        val below = PixelBox(8, 30, 20, 36)
        assertEquals(PixelBox(8, 8, 20, 28), retry(box, above, below))
        assertEquals(box, retry(box, above, below.copy(top = 27)))
        assertEquals(box, retry(box, PixelBox(18, 6, 28, 22)))
    }

    @Test fun rotated48pxInputKeepsTheOutsideStrokeAndPaperOnEitherEnd() {
        val pool = FloatArrayPool()
        fun checkEnd(box: PixelBox, strokeY: Int, strokeXAfterRotation: Int, paperX: Int) {
            val image = ArgbImage(32, 36, IntArray(32 * 36) { -1 })
            image.setPixel(box.right - 1, strokeY, 0xff000000.toInt())
            val (width, data) = cropAndNormalizeLine(image, retry(box), 48, true, pool)
            try {
                assertEquals(80, width) // 20 source rows at 48 / 12 scale
                for (channel in 0..2) {
                    val row = channel * width * 48
                    assertEquals(-0.75f, data[row + strokeXAfterRotation], 0.0001f)
                    assertEquals(1f, data[row + paperX], 0f)
                }
            } finally {
                pool.release(data)
            }
        }
        checkEnd(top, strokeY = 18, strokeXAfterRotation = 74, paperX = 79)
        checkEnd(bottom, strokeY = 17, strokeXAfterRotation = 5, paperX = 0)
    }

    @Test fun weakJapaneseTailGetsOneChangedInputInTheSameBucket() = runBlocking<Unit> {
        val image = ArgbImage(32, 36, IntArray(32 * 36) { -1 })
        image.setPixel(19, 18, 0xff000000.toInt())
        val config = ComicPackConfig(recognizerHeight = 48, alphabet = listOf("ち", "ょ"),
            recognizerOutputIsProbabilities = true, maxEdgeReOcrPerFrame = 1)
        val samples = mutableListOf<Float>()
        val runner = object : RecognizerTensorRunner {
            override fun run(
                inputNchw: FloatArray, batchSize: Int, height: Int, width: Int, threads: Int, lease: ModelLease
            ): RecognizerTensorOutput {
                assertEquals(1, batchSize)
                assertEquals(48, height)
                assertEquals(96, width)
                // Column 74 is bucket padding on the first pass, then part of the image.
                samples += inputNchw[74]
                return if (inputNchw[74] < 0f) {
                    RecognizerTensorOutput(floatArrayOf(.04f, .96f, 0f, .04f, 0f, .96f), 1, 2, 3)
                } else RecognizerTensorOutput(floatArrayOf(.45f, .55f, 0f), 1, 1, 3)
            }
        }
        val script = OcrScript.JAPANESE
        val entry = ModelPackEntry("test", "1", "ocr.bin", "0".repeat(64), 1L, "", setOf(script))
        ModelLease(entry, File(entry.fileName)) {}.use { lease ->
            BatchedCtcComicRecognizer(runner, { config }).use { reader ->
                assertEquals("ちょ", reader.recognizeLine(image, DetectorLineHint(top), script, lease) { true })
                assertEquals(listOf(0f, -0.75f), samples)
                assertEquals(1, reader.lastTelemetry?.edgeReOcrCount)
            }
        }
    }
}
