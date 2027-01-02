package com.screentrans.app.ocr.b3

import com.screentrans.app.model.*
import com.screentrans.app.ocr.comic.ComicRetryFrame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import kotlin.coroutines.coroutineContext

class PrimaryPreviewTest {
    private val frame = PixelBox(0, 0, 640, 960)
    private val image = ArgbImage(640, 960, IntArray(640 * 960) { -1 })
    private val meta = FrameCaptureMetadata(1L, 0L, 640, 960, frame)
    private val body = listOf(220, 450, 680).map { DetectorLineHint(PixelBox(240, it, 460, it + 42)) }
    private val far = DetectorLineHint(PixelBox(88, 850, 150, 870))
    private val near = DetectorLineHint(PixelBox(250, 265, 312, 285))
    private val source = "おはよう"
    private val other = "ありがとう"

    private inner class Driver(
        val detail: DetectorLineHint? = far, val changed: Boolean = false
    ) : B3ModelDriver {
        val calls = mutableListOf<String>()
        var frameState: ComicRetryFrame? = null
        override fun isB2Enabled() = true
        override fun availableFamilies() = setOf(OcrModelFamily.JP_ZH_EN)
        override fun sharesDetector(a: OcrModelFamily, b: OcrModelFamily) = true
        override suspend fun detect(
            image: ArgbImage, bounds: PixelBox, family: OcrModelFamily, isStillValid: () -> Boolean
        ): B3DetectionOutput {
            val state = coroutineContext[ComicRetryFrame]!!
            frameState = state
            if (state.allowSmallPrint) state.smallPrint = listOfNotNull(detail)
            return B3DetectionOutput(ComicDetectorHints(lines = body), body)
        }
        override suspend fun recognizeLines(
            image: ArgbImage, lines: List<DetectorLineHint>, family: OcrModelFamily, isStillValid: () -> Boolean
        ): B3RecognitionOutput {
            if (lines == body) {
                calls += "primary"
                frameState!!.onBucket?.invoke(lines, OcrScript.JAPANESE, mapOf(0 to source))
                calls += "primary_end"
                return B3RecognitionOutput(listOf(if (changed) other else source, other, other))
            }
            assertNull(frameState!!.onBucket)
            calls += "detail"
            return B3RecognitionOutput(listOf(other))
        }
        override suspend fun recognizeWithBaseFallback(
            image: ArgbImage, meta: FrameCaptureMetadata, script: OcrScript, isStillValid: () -> Boolean
        ): List<TextRegion> = error("Unexpected fallback")
    }

    private suspend fun Driver.simulate(lowMemory: Boolean = false, action: (Int) -> Boolean = { it == 2 }) {
        var offered = 0
        val listener = EarlyOcrRead { regions, _, family ->
            assertEquals(OcrModelFamily.JP_ZH_EN, family)
            assertEquals(listOf(source), regions.map { it.mergedSourceText })
            calls += "offer"
            action(++offered)
        }
        withContext(listener) {
            B3AutoOcrRouter(this@simulate).routeFrame(
                image, meta, SourceScriptChoice.AUTO, LangCode.ZH_CN, B3RouterConfig(lowMemoryMode = lowMemory)
            )
        }
        assertNull(frameState!!.onBucket)
    }

    @Test fun onlyStableUnchangedLinesBeforeAdditionalWork() = runBlocking {
        val d = Driver()
        d.simulate()
        assertEquals(listOf("primary", "offer", "primary_end", "offer", "detail"), d.calls)
    }
    @Test fun successfulOrFailedListenerNeverStartsAnotherRequest() = runBlocking {
        for (throws in listOf(true, false)) {
            val d = Driver()
            d.simulate { if (throws) error("ignore") else true }
            assertEquals(listOf("primary", "offer", "primary_end", "detail"), d.calls)
        }
    }
    @Test fun noSecondOfferWithoutWorkOrWhenPrimaryReadingChanged() = runBlocking {
        for (d in listOf(Driver(detail = null), Driver(changed = true))) {
            d.simulate()
            assertEquals(1, d.calls.count { it == "offer" })
        }
    }
    @Test fun noOfferNearDetailOrWhenLowOnMemory() = runBlocking {
        for (low in listOf(false, true)) {
            val d = Driver(if (low) far else near)
            d.simulate(low)
            assertFalse("offer" in d.calls)
        }
    }
    @Test fun cancellationDuringSecondOfferStopsAllWork() = runBlocking {
        val d = Driver()
        try {
            d.simulate { if (it == 2) throw CancellationException("expired") else false }
            fail("Expected cancellation")
        } catch (_: CancellationException) {
            assertEquals(listOf("primary", "offer", "primary_end", "offer"), d.calls)
            assertNull(d.frameState!!.onBucket)
        }
    }
}
