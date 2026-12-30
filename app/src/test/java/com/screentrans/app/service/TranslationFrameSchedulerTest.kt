package com.screentrans.app.service

import com.screentrans.app.model.PixelBox
import com.screentrans.app.ocr.GrayscaleSample
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TranslationFrameSchedulerTest {
    private class Host(scope: CoroutineScope) : AutoTranslateHost<Int, Int> {
        val coordinator = AutoTranslateCoordinator(this, diagnostics = PipelineDiagnostics(logToLogcat = false))
        var smart = false
        var reader = false
        var monitoring = false
        var visible = false
        var page = 10
        var failures = 0
        var probeDelay = 0L
        var ocrDelay = 0L
        var captures = 0
        val recognized = mutableListOf<Int>()
        val shown = mutableListOf<Int>()
        val scheduler = TranslationFrameScheduler(
            scope, coordinator, { reader }, { smart }, { sync() }, { error("probe") }
        )
        init { coordinator.setSmartIdleDelayMs(1500) }
        fun sync() { monitoring = scheduler.shouldMonitor(visible) }
        fun mode(enabled: Boolean) {
            smart = enabled
            if (!enabled) scheduler.leaveSmartMode()
            scheduler.schedule(1800)
            sync()
        }
        fun turn() {
            page = 220
            if (monitoring && coordinator.onFastProbeSample(
                    extractSample(page), getContentBounds(page), emptyList(), 1, scheduleFollowUp = smart
                )
            ) scheduler.onPageChanged()
        }
        fun openReader(): Long {
            val version = scheduler.pauseForReader()
            reader = true
            visible = false
            sync()
            return version
        }
        override fun isUserInteractingWithBall() = false
        override fun isOverlayShowing() = visible
        override fun getContentBounds(frame: Int) = PixelBox(0, 0, 64, 64)
        override fun getExcludedOverlayBoxes() = emptyList<PixelBox>()
        override fun extractSample(frame: Int) = GrayscaleSample(64, 64, 64, IntArray(4096) { frame })
        override fun recycleFrame(frame: Int) {}
        override suspend fun captureProbeFrame(): Int? {
            captures++
            delay(probeDelay)
            if (failures > 0) { failures--; return null }
            return if (reader) 240 else page
        }
        override suspend fun captureCleanFrame(): Int {
            captures++
            check(monitoring)
            return if (reader) 240 else page
        }
        override suspend fun runOcrAndTranslate(frame: Int, taskId: Long, generation: Long): OverlayRenderPayload<Int> {
            recognized.add(frame)
            // 模拟无法立刻取消的识别回调，必须靠版本检查拒绝旧结果。
            withContext(NonCancellable) { delay(ocrDelay) }
            return OverlayRenderPayload(listOf(frame), frame.toString(), "mock")
        }
        override fun showOverlay(payload: OverlayRenderPayload<Int>) {
            shown.add(payload.items.single())
            visible = true
            sync()
        }
        override fun hideOverlay() { visible = false; sync() }
        override fun setBusy(busy: Boolean) {}
        override fun notifyEmpty(automatic: Boolean) {}
        override fun notifyError(message: String, automatic: Boolean) { error(message) }
        override suspend fun awaitSettleDelay(millis: Long) = delay(millis)
    }

    @Test fun readerPausesAllPathsAndResumesSmartMode() = runTest {
        val h = Host(backgroundScope)
        h.mode(true)
        h.scheduler.requestManual()
        runCurrent()
        h.ocrDelay = 2000
        h.scheduler.requestManual()
        runCurrent()
        val count = h.captures
        val version = h.openReader()
        h.scheduler.requestManual()
        h.scheduler.onPageChanged()
        advanceTimeBy(8000)
        assertFalse(h.monitoring)
        assertEquals(count, h.captures)
        assertEquals(listOf(10), h.shown)
        assertTrue(h.coordinator.isTaskValid(version))
        h.reader = false
        h.sync()
        h.turn()
        advanceTimeBy(5000)
        assertEquals(listOf(10, 220), h.shown)
    }

    @Test fun readerCancelsPendingSettleAndRotationInvalidatesSnapshot() = runTest {
        val h = Host(backgroundScope)
        h.mode(true)
        h.scheduler.requestManual()
        runCurrent()
        h.turn()
        advanceTimeBy(900)
        val geometry = h.coordinator.currentGeometryVersion()
        val version = h.openReader()
        val count = h.captures
        h.coordinator.onEnvironmentChanged()
        advanceTimeBy(6000)
        assertFalse(h.coordinator.isTaskValid(version, geometry))
        assertEquals(count, h.captures)
        assertFalse(h.coordinator.isIdleCountdownPending())
    }

    @Test fun firstTapMonitorsBeforeCaptureAndTurnDropsLateResult() = runTest {
        val h = Host(backgroundScope)
        h.ocrDelay = 2000
        h.scheduler.requestManual()
        assertTrue(h.monitoring)
        runCurrent()
        h.turn()
        advanceTimeBy(6000)
        assertEquals(listOf(10), h.recognized)
        assertTrue(h.shown.isEmpty())
        assertFalse(h.monitoring)
    }

    @Test fun leavingSmartModeCancelsDelayConfirmationAndOcr() = runTest {
        for (phase in listOf("delay", "confirm", "ocr")) {
            val h = Host(backgroundScope)
            h.mode(true)
            h.scheduler.requestManual()
            runCurrent()
            h.ocrDelay = 2000
            if (phase == "confirm") h.probeDelay = 2000
            h.turn()
            advanceTimeBy(if (phase == "delay") 900 else 1700)
            h.mode(false)
            advanceTimeBy(6000)
            assertEquals(phase, listOf(10), h.shown)
            assertEquals(phase, if (phase == "ocr") listOf(10, 220) else listOf(10), h.recognized)
            assertFalse(h.coordinator.isIdleCountdownPending())
            assertFalse(h.monitoring)
        }
    }

    @Test fun periodicTickRetriesNullConfirmationOnlyOnceForStablePage() = runTest {
        val h = Host(backgroundScope)
        h.mode(true)
        h.scheduler.requestManual()
        runCurrent()
        h.failures = 1
        h.turn()
        advanceTimeBy(1600)
        assertTrue(h.coordinator.isIdleCountdownPending())
        advanceTimeBy(30000)
        assertFalse(h.coordinator.isIdleCountdownPending())
        assertEquals(listOf(10, 220), h.shown)
        assertEquals(h.shown, h.recognized)
    }

    @Test fun repeatedNullConfirmationsAreRateLimited() = runTest {
        val h = Host(backgroundScope)
        h.mode(true)
        h.scheduler.requestManual()
        runCurrent()
        h.failures = 100
        h.turn()
        advanceTimeBy(30000)
        assertTrue(h.captures in 2..19)
        assertEquals(listOf(10), h.recognized)
    }
}
