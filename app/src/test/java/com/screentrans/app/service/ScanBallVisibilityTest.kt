package com.screentrans.app.service

import com.screentrans.app.model.PixelBox
import com.screentrans.app.ocr.FrameDiffEngine
import com.screentrans.app.ocr.GrayscaleSample
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ScanBallVisibilityTest {
    private val empty = PixelBox(0, 0, 0, 0)
    private val ball = PixelBox(20, 20, 27, 27)
    private val success = listOf(
        "BALL_HIDDEN", "CAPTURE_START", "CAPTURE_END(still hidden)",
        "OCR_DONE", "OVERLAY_SHOWN", "BALL_SHOWN"
    )

    private class Host(scope: CoroutineScope, smart: Boolean = false) : AutoTranslateHost<Int, Int> {
        val visibility = ScanBallVisibilityCoordinator()
        val coordinator = AutoTranslateCoordinator(this, diagnostics = PipelineDiagnostics(logToLogcat = false))
        var reader = false
        val scheduler = TranslationFrameScheduler(
            scope, coordinator, { reader }, { smart }, {}, { error("unexpected probe failure") }
        )
        val events = mutableListOf<String>()
        val shown = mutableListOf<Int>()
        var page = 10
        var capture: suspend () -> Int? = { page }
        var recognize: suspend (Int) -> List<Int> = { listOf(it) }
        private var overlay = false

        init {
            coordinator.setSmartIdleDelayMs(500L)
            if (smart) scheduler.schedule(1_000L)
        }

        private fun updateVisibility(change: () -> Unit) {
            val before = visibility.isBallEffectivelyHidden
            change()
            if (before != visibility.isBallEffectivelyHidden) {
                events += if (before) "BALL_SHOWN" else "BALL_HIDDEN"
            }
        }

        override fun setBusy(busy: Boolean) = updateVisibility {
            visibility.onBusyChanged(busy, System.nanoTime())
        }

        override fun isUserInteractingWithBall() = false
        override fun isOverlayShowing() = overlay
        override fun getContentBounds(frame: Int) = PixelBox(0, 0, 64, 64)
        override fun getExcludedOverlayBoxes() = emptyList<PixelBox>()
        override fun extractSample(frame: Int) = GrayscaleSample(64, 64, 64, IntArray(4096) { frame })
        override fun recycleFrame(frame: Int) = Unit

        override suspend fun captureProbeFrame(): Int {
            assertFalse(visibility.isBallEffectivelyHidden)
            events += "PROBE"
            return page
        }

        override suspend fun awaitSettleDelay(millis: Long) {
            assertFalse(visibility.isBallEffectivelyHidden)
            events += "COUNTDOWN"
            delay(millis)
        }

        override suspend fun captureCleanFrame(): Int? {
            assertTrue(visibility.shouldHideBallForScan)
            updateVisibility { visibility.onCleanCaptureChanged(true, System.nanoTime()) }
            events += "CAPTURE_START"
            try {
                return capture()
            } finally {
                updateVisibility { visibility.onCleanCaptureChanged(false, System.nanoTime()) }
                if (visibility.isBallEffectivelyHidden) events += "CAPTURE_END(still hidden)"
            }
        }

        override suspend fun runOcrAndTranslate(frame: Int, taskId: Long, generation: Long): OverlayRenderPayload<Int> {
            assertFalse(visibility.cleanCaptureInProgress)
            assertTrue(visibility.isBallEffectivelyHidden)
            val items = recognize(frame)
            events += "OCR_DONE"
            return OverlayRenderPayload(items, frame.toString(), "test")
        }

        override fun showOverlay(payload: OverlayRenderPayload<Int>) {
            assertTrue(visibility.isBallEffectivelyHidden)
            shown += payload.items.single()
            overlay = true
            events += "OVERLAY_SHOWN"
        }

        override fun hideOverlay() { overlay = false }
        override fun notifyEmpty(automatic: Boolean) { events += "EMPTY" }
        override fun notifyError(message: String, automatic: Boolean) { events += message }

        fun assertRestored() {
            assertFalse(scheduler.hasFrame)
            assertFalse(visibility.shouldHideBallForScan)
            assertFalse(visibility.isBallEffectivelyHidden)
            assertEquals("BALL_SHOWN", events.last())
        }
    }

    @Test fun manualTapHidesImmediatelyUntilOverlayCommit() = runTest {
        val h = Host(backgroundScope)
        h.recognize = { delay(100L); listOf(it) }
        h.scheduler.requestManual()
        assertEquals(listOf("BALL_HIDDEN"), h.events)
        runCurrent()
        assertEquals(success.take(3), h.events)
        assertTrue(h.visibility.isBallEffectivelyHidden)
        advanceTimeBy(101L)
        assertEquals(success, h.events)
        h.assertRestored()
    }

    @Test fun smartIdleKeepsBallVisibleThroughCountdownAndConfirmation() = runTest {
        val h = Host(backgroundScope, smart = true)
        advanceTimeBy(1_500L)
        assertEquals(listOf("PROBE", "COUNTDOWN"), h.events)
        assertFalse(h.visibility.isBallEffectivelyHidden)
        runCurrent()
        assertEquals(listOf("PROBE", "COUNTDOWN", "PROBE") + success, h.events)
        h.assertRestored()
    }

    @Test fun nullCaptureReportsFailureAndReleasesBall() = runTest {
        val h = Host(backgroundScope)
        h.capture = { null }
        h.scheduler.requestManual()
        runCurrent()
        assertEquals(success.take(3) + listOf(AutoTranslateCoordinator.CAPTURE_FAILED, "BALL_SHOWN"), h.events)
        h.assertRestored()
    }

    @Test fun ocrExceptionReleasesBothManualAndAutomaticBusyState() = runTest {
        for (smart in listOf(false, true)) {
            val h = Host(backgroundScope, smart)
            h.recognize = { error("OCR failed") }
            if (smart) advanceTimeBy(1_501L) else h.scheduler.requestManual()
            runCurrent()
            assertEquals(listOf("OCR failed", "BALL_SHOWN"), h.events.takeLast(2))
            h.assertRestored()
        }
    }

    @Test fun emptyResultReleasesBallWithoutShowingOverlay() = runTest {
        val h = Host(backgroundScope)
        h.recognize = { emptyList() }
        h.scheduler.requestManual()
        runCurrent()
        assertEquals(success.take(4) + listOf("EMPTY", "BALL_SHOWN"), h.events)
        h.assertRestored()
    }

    @Test fun pageTurnCancelsOcrAndRejectsLateCommit() = runTest {
        val h = Host(backgroundScope)
        h.recognize = { withContext(NonCancellable) { delay(100L); listOf(it) } }
        h.scheduler.requestManual()
        runCurrent()
        assertTrue(h.coordinator.onFastProbeSample(
            h.extractSample(220), h.getContentBounds(220), emptyList(), frameId = 1L, scheduleFollowUp = false
        ))
        h.scheduler.onPageChanged()
        advanceTimeBy(101L)
        assertTrue(h.shown.isEmpty())
        assertFalse(h.visibility.isBallEffectivelyHidden)
        assertEquals(1, h.events.count { it == "BALL_SHOWN" })
    }

    @Test fun dismissDuringCaptureStaysHiddenUntilCaptureFinally() = runTest {
        val h = Host(backgroundScope)
        h.capture = { awaitCancellation() }
        h.scheduler.requestManual()
        runCurrent()
        h.coordinator.onUserDismiss()
        h.scheduler.cancelFrame()
        assertFalse(h.visibility.scanBusy)
        assertTrue(h.visibility.isBallEffectivelyHidden)
        runCurrent()
        assertEquals(success.take(2) + "BALL_SHOWN", h.events)
        h.assertRestored()
    }

    @Test fun openingReaderCancelsAutomaticOcrAndReleasesBall() = runTest {
        val h = Host(backgroundScope, smart = true)
        h.recognize = { awaitCancellation() }
        advanceTimeBy(1_501L)
        assertTrue(h.visibility.isBallEffectivelyHidden)
        h.scheduler.pauseForReader()
        h.reader = true
        runCurrent()
        assertTrue(h.shown.isEmpty())
        h.assertRestored()
    }

    @Test fun secondTapInheritsBusyWhileFirstOcrFinishes() = runTest {
        val h = Host(backgroundScope)
        h.recognize = { withContext(NonCancellable) { delay(100L); listOf(it) } }
        h.scheduler.requestManual()
        runCurrent()
        h.page = 40
        h.scheduler.requestManual()
        advanceTimeBy(101L)
        assertTrue(h.visibility.isBallEffectivelyHidden)
        assertTrue(h.shown.isEmpty())
        advanceTimeBy(100L)
        assertEquals(listOf(40), h.shown)
        assertEquals(success.take(4) + success.drop(1), h.events)
        h.assertRestored()
    }

    @Test fun cancelBeforeWorkerStartsReleasesBall() = runTest {
        val h = Host(backgroundScope)
        h.scheduler.requestManual()
        h.scheduler.cancelFrame()
        runCurrent()
        assertEquals(listOf("BALL_HIDDEN", "BALL_SHOWN"), h.events)
        h.assertRestored()
    }

    @Test fun duplicateBusyAndNestedCaptureDoNotRestartVisibilityClock() {
        val state = ScanBallVisibilityCoordinator()
        assertEquals(0L, state.lastBallVisibilityChangeNanos)
        assertTrue(state.onBusyChanged(true, 10L))
        assertFalse(state.onBusyChanged(true, 20L))
        state.onCleanCaptureChanged(true, 30L)
        state.onCleanCaptureChanged(false, 40L)
        assertTrue(state.isBallEffectivelyHidden)
        assertEquals(10L, state.lastBallVisibilityChangeNanos)
        assertTrue(state.onBusyChanged(false, 50L))
        assertFalse(state.onBusyChanged(false, 60L))
        assertEquals(50L, state.lastBallVisibilityChangeNanos)
    }

    @Test fun resetClearsBothReasonsAndLateCleanupIsHarmless() {
        val state = ScanBallVisibilityCoordinator()
        state.onBusyChanged(true, 10L)
        state.onCleanCaptureChanged(true, 20L)
        state.reset(30L)
        state.onCleanCaptureChanged(false, 40L)
        state.reset(50L)
        assertFalse(state.isBallEffectivelyHidden)
        assertFalse(state.shouldHideBallForScan)
        assertEquals(30L, state.lastBallVisibilityChangeNanos)
    }

    @Test fun hiddenProbeUsesOldBoundsUntilInclusiveGraceBoundaryButOcrNeverDoes() {
        val state = ScanBallVisibilityCoordinator()
        state.onBusyChanged(true, 10L)
        assertEquals(ball, state.resolveProbeExcludedBallBox(empty, ball, 1_000_000_000L))
        assertNull(state.resolveProbeExcludedBallBox(empty, empty, 1_000_000_000L))
        assertNull(state.resolveOcrChromeFilterBallBox(empty))
        assertNull(state.resolveOcrChromeFilterBallBox(ball))
        val restored = 2_000_000_000L
        state.onBusyChanged(false, restored)
        assertEquals(ball, state.resolveProbeExcludedBallBox(empty, ball, restored))
        assertEquals(ball, state.resolveProbeExcludedBallBox(empty, ball, restored + 350_000_000L))
        assertNull(state.resolveOcrChromeFilterBallBox(empty))
        assertNull(state.resolveProbeExcludedBallBox(empty, ball, restored + 350_000_001L))
        assertNull(state.resolveProbeExcludedBallBox(empty, ball, restored - 1L))
    }

    @Test fun captureAloneHidesAndStartsGraceWhenItEnds() {
        val state = ScanBallVisibilityCoordinator()
        state.onCleanCaptureChanged(true, 10L)
        assertFalse(state.shouldHideBallForScan)
        assertEquals(ball, state.resolveProbeExcludedBallBox(empty, ball, 100L, graceNanos = 5L))
        assertNull(state.resolveOcrChromeFilterBallBox(empty))
        assertNull(state.resolveOcrChromeFilterBallBox(ball))
        state.onCleanCaptureChanged(false, 110L)
        assertEquals(ball, state.resolveProbeExcludedBallBox(empty, ball, 115L, graceNanos = 5L))
        assertNull(state.resolveProbeExcludedBallBox(empty, ball, 116L, graceNanos = 5L))
    }

    @Test fun visibleBoundsTakePriorityForBothFilters() {
        val state = ScanBallVisibilityCoordinator()
        val moved = PixelBox(32, 32, 39, 39)
        assertEquals(moved, state.resolveProbeExcludedBallBox(moved, ball, 1_000_000_000L))
        assertEquals(moved, state.resolveOcrChromeFilterBallBox(moved))
    }

    @Test fun probeMaskSuppressesBallPixelsButStillDetectsPageTurn() {
        val state = ScanBallVisibilityCoordinator()
        state.onBusyChanged(true, 10L)
        val engine = FrameDiffEngine()
        val screen = PixelBox(0, 0, 64, 64)
        val clean = GrayscaleSample(64, 64, 64, IntArray(4096) { 10 })
        val withBall = GrayscaleSample(64, 64, 64, IntArray(4096) {
            if (it % 64 in ball.left until ball.right && it / 64 in ball.top until ball.bottom) 235 else 10
        })
        val newPage = GrayscaleSample(64, 64, 64, IntArray(4096) { 220 })
        engine.commitBaseline(withBall)
        assertTrue(engine.probeAgainstBaseline(clean, screen, emptyList()).changed)
        val hidden = listOfNotNull(state.resolveProbeExcludedBallBox(empty, ball, 1_000_000_000L))
        assertFalse(engine.probeAgainstBaseline(clean, screen, hidden).changed)
        engine.commitBaseline(clean)
        state.onBusyChanged(false, 2_000_000_000L)
        val restored = listOfNotNull(state.resolveProbeExcludedBallBox(empty, ball, 2_100_000_000L))
        assertFalse(engine.probeAgainstBaseline(withBall, screen, restored).changed)
        assertTrue(engine.probeAgainstBaseline(newPage, screen, restored).changed)
    }
}
