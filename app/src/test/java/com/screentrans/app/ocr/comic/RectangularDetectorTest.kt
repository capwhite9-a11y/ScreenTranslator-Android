package com.screentrans.app.ocr.comic

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.LangCode
import com.screentrans.app.ocr.b3.B3LanguageClassifier
import com.screentrans.app.ocr.b3.PageScriptContext
import com.screentrans.app.ocr.b3.RegionTranslationDecision
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.PixelBox
import com.screentrans.app.ocr.model.ModelLease
import com.screentrans.app.ocr.model.ModelPackEntry
import com.screentrans.app.ocr.model.ModelSource
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

class RectangularDetectorTest {
    private val bounds = PixelBox(0, 0, 900, 1600)
    private val image = ArgbImage(900, 1600, IntArray(900 * 1600) { 0xffeeeeee.toInt() })

    @Test fun compactOnlyDropsAlignedPaddingAndPreservesCoordinates() {
        val small = ArgbImage(91, 167, IntArray(91 * 167) { (it * 257) or 0xff000000.toInt() })
        for (box in listOf(PixelBox(8, 4, 82, 152), PixelBox(6, 36, 84, 76))) {
            for (topLeft in listOf(true, false)) {
                val square = DetectionWindow(box, 384, 384f / maxOf(box.width, box.height),
                    if (topLeft) 0f else (384f - box.width * (384f / maxOf(box.width, box.height))) / 2,
                    if (topLeft) 0f else (384f - box.height * (384f / maxOf(box.width, box.height))) / 2)
                val rect = square.compact()
                assertEquals(0, rect.inputWidth % 32)
                assertEquals(0, rect.inputHeight % 32)
                assertTrue(rect.inputHeight * rect.inputWidth < 384 * 384)
                assertEquals(rect, rect.compact())
                val left = (square.padX - rect.padX).toInt()
                val top = (square.padY - rect.padY).toInt()
                val full = fillLetterboxNchw(small, square, DetectorWorkspace(), true)
                val slim = fillLetterboxNchw(small, rect, DetectorWorkspace(), true)
                for (c in 0..2) for (y in 0 until rect.inputHeight) {
                    val from = (c * 384 + y + top) * 384 + left
                    val row = (c * rect.inputHeight + y) * rect.inputWidth
                    assertArrayEquals(full.copyOfRange(from, from + rect.inputWidth),
                        slim.copyOfRange(row, row + rect.inputWidth), 0.0001f)
                }
                assertEquals(mapInputBoxToFrame(135f, 124f, 278f, 251f, square, box),
                    mapInputBoxToFrame(135f - left, 124f - top, 278f - left, 251f - top, rect, box))
            }
        }
    }

    @Test fun neighboringDenseRowsAreReadWithoutTrimmingTheirLayout() {
        val line = PixelBox(110, 300, 530, 330)
        val above = PixelBox(106, 280, 536, 310)
        val below = PixelBox(120, 320, 388, 350)
        assertEquals(PixelBox(110, 304, 530, 326), denseRowCrop(line, listOf(line, above, below)))
        val short = PixelBox(111, 280, 176, 310)
        val column = PixelBox(542, 280, 855, 310)
        assertEquals(line, denseRowCrop(line, listOf(short, column, line)))
        assertEquals(short, denseRowCrop(short, listOf(line)))
    }

    @Test fun shortMixedLabelsOnKanaPageAreNotAssumedToBeTranslated() {
        fun assess(s: String, kana: Boolean) = B3LanguageClassifier.classifyRegion(s,
            PageScriptContext(pageHasKana = kana), LangCode.ZH_CN).decision
        assertEquals(RegionTranslationDecision.TRANSLATE, assess("你好AA2", true))
        assertEquals(RegionTranslationDecision.SKIP_ALREADY_TARGET, assess("你好AA2", false))
        assertEquals(RegionTranslationDecision.SKIP_ALREADY_TARGET, assess("你好", true))
        assertEquals(RegionTranslationDecision.SKIP_ALREADY_TARGET, assess("你们好3", true))
    }

    @Test fun externalFixedAndLowMemoryStayOnSquarePath() = runBlocking {
        val seen = mutableListOf<Pair<Int,Int>>()
        val runner = object : RectangularDetectorRunner {
            override fun run(inputNchw: FloatArray, inputSize: Int, threads: Int, lease: ModelLease) =
                runRect(inputNchw, inputSize, inputSize, threads, lease)
            override fun runRect(inputNchw: FloatArray, width: Int, height: Int, threads: Int,
                                 lease: ModelLease): DetectorTensorOutput {
                assertEquals(3 * width * height, inputNchw.size)
                seen.add(width to height)
                return DetectorTensorOutput(FloatArray(0), FloatArray(0), FloatArray(0), FloatArray(0),
                    FloatArray(0), IntArray(0), 0)
            }
        }
        val entry = ModelPackEntry("test", "1", "test", "0".repeat(64), 1L, "", setOf(OcrScript.JAPANESE))
        var config = ComicPackConfig(detectorOutputMode = "dbnet", recognizerOutputIsProbabilities = true,
            detectorNormalization = "imagenet")
        val detector = SlidingWindowComicDetector(runner, { config })
        for ((source, lowMemory, fixed) in listOf(Triple(ModelSource.EXTERNAL, false, false),
            Triple(ModelSource.BUNDLED, true, false), Triple(ModelSource.BUNDLED, false, true),
            Triple(ModelSource.BUNDLED, false, false))) {
            config = config.copy(detectorFixedInputSize = fixed)
            val lease = ModelLease(entry, File("test"), source) {}
            withContext(ComicRetryFrame(bounds).apply { allowSmallPrint = !lowMemory }) {
                detector.detect(image, bounds, OcrScript.JAPANESE, lease) { true }
            }
        }
        assertEquals(listOf(640 to 640, 640 to 640, 640 to 640, 640 to 1024), seen)
    }
}
