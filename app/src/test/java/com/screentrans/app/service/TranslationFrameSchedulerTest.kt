package com.screentrans.app.service

import com.screentrans.app.model.PixelBox
import com.screentrans.app.ocr.FrameDiffEngine
import com.screentrans.app.ocr.GrayscaleSample
import com.screentrans.app.translator.TranslationFeedback
import com.screentrans.app.translator.prepareOfflineModels
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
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
        var failCleanCapture = false
        var onError: (String) -> Unit = { error(it) }
        var beforeTranslation: suspend () -> Unit = {}
        val busyEvents = mutableListOf<Boolean>()
        val recognized = mutableListOf<Int>()
        val shown = mutableListOf<Int>()
        var partial = false
        var pipelineFinishes = 0
        val scheduler = TranslationFrameScheduler(
            scope, coordinator, { reader }, { smart }, { sync() }, { error("probe") },
            cancelPreview = { partial = false }
        )
        override fun onPipelineFinished(taskId: Long) {
            pipelineFinishes++
            partial = false
        }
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
        override fun isOverlayShowing() = visible || partial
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
        override suspend fun captureCleanFrame(): Int? {
            captures++
            check(monitoring)
            if (failCleanCapture) return null
            return if (reader) 240 else page
        }
        override suspend fun runOcrAndTranslate(frame: Int, taskId: Long, generation: Long): OverlayRenderPayload<Int> {
            recognized.add(frame)
            beforeTranslation()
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
        override fun setBusy(busy: Boolean) { busyEvents.add(busy) }
        override fun notifyEmpty(automatic: Boolean) {}
        override fun notifyError(message: String, automatic: Boolean) { onError(message) }
        override suspend fun awaitSettleDelay(millis: Long) = delay(millis)
    }

    @Test fun pageTurnClearsPartialBeforeNonCancellableWorkReturns() = runTest {
        val host = Host(backgroundScope)
        host.ocrDelay = 2500
        host.beforeTranslation = { host.partial = true }
        host.scheduler.requestManual()
        runCurrent()
        assertTrue(host.partial)
        host.turn()
        assertFalse(host.partial)
        assertEquals(0, host.pipelineFinishes)
        advanceTimeBy(2600)
        assertEquals(1, host.pipelineFinishes)
        assertTrue(host.shown.isEmpty())
    }

    @Test fun sameSignatureAndErrorAlwaysReleaseProvisionalWindows() = runTest {
        val host = Host(backgroundScope)
        host.beforeTranslation = { host.partial = true }
        repeat(2) {
            host.scheduler.requestManual()
            runCurrent()
            assertFalse(host.partial)
        }
        assertEquals(listOf(10), host.shown)
        host.onError = { host.failures++ }
        host.beforeTranslation = { host.partial = true; error("synthetic failure") }
        host.scheduler.requestManual()
        runCurrent()
        assertEquals(1, host.failures)
        assertEquals(3, host.pipelineFinishes)
        assertFalse(host.partial)
        assertTrue(host.visible)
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

    @Test fun manualWithoutOverlaySurvivesChromeLocalMotionAndSmallGlobalShift() = runTest {
        for (smart in listOf(false, true)) {
            val h = Host(backgroundScope)
            h.smart = smart
            h.ocrDelay = 2000
            h.scheduler.requestManual()
            assertTrue(h.busyEvents.last())
            runCurrent()
            val version = h.coordinator.currentContentVersion()
            val bounds = h.getContentBounds(h.page)
            val control = FrameDiffEngine().apply { commitBaseline(h.extractSample(h.page)) }
            val samples = listOf(
                IntArray(4096) { if (it / 64 < 6) 235 else h.page },
                IntArray(4096) { if (it / 64 in 20..26 && it % 64 in 20..26) 235 else h.page },
                IntArray(4096) { h.page + 17 }
            )
            samples.forEachIndexed { index, luma ->
                val sample = GrayscaleSample(64, 64, 64, luma)
                assertTrue(control.probeAgainstBaseline(sample, bounds, emptyList()).changed)
                assertFalse(h.coordinator.onFastProbeSample(
                    sample, bounds, emptyList(), index + 1L, scheduleFollowUp = smart
                ))
            }
            assertEquals(version, h.coordinator.currentContentVersion())
            assertFalse(h.coordinator.isIdleCountdownPending())
            advanceTimeBy(2001)
            assertEquals(listOf(10), h.shown)
            assertFalse(h.busyEvents.last())
        }
    }

    @Test fun turnDuringManualRefreshClearsVisibleOverlayAndRejectsLateResult() = runTest {
        val h = Host(backgroundScope)
        h.scheduler.requestManual()
        runCurrent()
        h.ocrDelay = 2000
        h.scheduler.requestManual()
        runCurrent()
        assertTrue(h.visible)
        val version = h.coordinator.currentContentVersion()
        h.turn()
        assertFalse(h.visible)
        assertFalse(h.busyEvents.last())
        assertFalse(h.coordinator.isTaskValid(version))
        advanceTimeBy(2001)
        assertEquals(listOf(10), h.shown)
        assertFalse(h.monitoring)
    }

    @Test fun queuedManualOwnsBusyImmediatelyAndOldCallbackCannotClearIt() = runTest {
        val h = Host(backgroundScope)
        h.ocrDelay = 2000
        h.scheduler.requestManual()
        runCurrent()
        val previous = h.coordinator.currentContentVersion()
        h.page = 40
        h.scheduler.requestManual()
        assertFalse(h.coordinator.isTaskValid(previous))
        assertTrue(h.busyEvents.last())
        runCurrent()
        assertEquals(listOf(10), h.recognized)
        advanceTimeBy(2001)
        assertEquals(listOf(10, 40), h.recognized)
        assertTrue(h.shown.isEmpty())
        assertFalse(false in h.busyEvents)
        advanceTimeBy(2001)
        assertEquals(listOf(40), h.shown)
        assertFalse(h.busyEvents.last())
    }

    @Test fun cancelledBeforeStartAndWhileWaitingBothReleaseBusy() = runTest {
        val h = Host(backgroundScope)
        h.scheduler.requestManual()
        h.scheduler.cancelFrame()
        assertEquals(listOf(true, false), h.busyEvents)
        h.ocrDelay = 2000
        h.scheduler.requestManual()
        runCurrent()
        h.scheduler.requestManual()
        runCurrent()
        h.scheduler.cancelFrame()
        assertFalse(h.busyEvents.last())
        advanceTimeBy(3000)
        assertTrue(h.shown.isEmpty())
        assertEquals(1, h.captures)
        assertFalse(h.scheduler.hasFrame)
    }

    @Test fun nullCleanFrameReportsCaptureFailureThenAcceptsAnotherTap() = runTest {
        val h = Host(backgroundScope)
        val messages = mutableListOf<String>()
        h.onError = { messages.add(it) }
        h.failCleanCapture = true
        h.scheduler.requestManual()
        runCurrent()
        assertEquals(listOf("截屏失败，请稍后重试"), messages)
        assertFalse(h.busyEvents.last())
        assertFalse(h.scheduler.hasFrame)
        h.failCleanCapture = false
        h.scheduler.requestManual()
        runCurrent()
        assertEquals(listOf(10), h.shown)
    }

    @Test fun modelDownloadTimeoutReleasesPipelineForNextTap() = runTest {
        val h = Host(backgroundScope)
        val messages = mutableListOf<String>()
        h.onError = { messages.add(it) }
        h.beforeTranslation = { prepareOfflineModels({ false }) { awaitCancellation() } }
        h.scheduler.requestManual()
        advanceTimeBy(7999)
        assertTrue(h.scheduler.hasFrame)
        assertTrue(h.busyEvents.last())
        advanceTimeBy(2)
        assertEquals(listOf(TranslationFeedback.MODEL_DOWNLOAD_TIMEOUT), messages)
        assertFalse(h.scheduler.hasFrame)
        assertFalse(h.busyEvents.last())
        h.beforeTranslation = {}
        h.scheduler.requestManual()
        runCurrent()
        assertEquals(listOf(10), h.shown)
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
