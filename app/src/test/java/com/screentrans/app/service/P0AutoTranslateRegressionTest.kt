package com.screentrans.app.service

import com.screentrans.app.capture.CaptureFrameGate
import com.screentrans.app.capture.FrameContent
import com.screentrans.app.capture.sampleRgbaPlane
import com.screentrans.app.model.PixelBox
import com.screentrans.app.ocr.FrameDiffEngine
import com.screentrans.app.ocr.GrayscaleSample
import com.screentrans.app.service.AutoTranslateCoordinator.Companion.EVT_CLEAN_CAPTURE_START
import com.screentrans.app.service.AutoTranslateCoordinator.Companion.EVT_CLEAR_FRAME_CALLBACK
import com.screentrans.app.service.AutoTranslateCoordinator.Companion.EVT_CLEAR_REQUESTED
import com.screentrans.app.service.AutoTranslateCoordinator.Companion.EVT_COMMIT_REJECTED
import com.screentrans.app.service.AutoTranslateCoordinator.Companion.EVT_FAST_CHANGE_DETECTED
import com.screentrans.app.service.AutoTranslateCoordinator.Companion.EVT_FRAME_FIRST_CHANGED
import com.screentrans.app.service.AutoTranslateCoordinator.Companion.EVT_LEFT_TARGET_APP
import com.screentrans.app.service.AutoTranslateCoordinator.Companion.EVT_OVERLAY_HIDE
import com.screentrans.app.service.AutoTranslateCoordinator.Companion.EVT_OVERLAY_SHOW
import com.screentrans.app.service.AutoTranslateCoordinator.Companion.EVT_OVERLAY_SKIP_SAME
import com.screentrans.app.service.AutoTranslateCoordinator.Companion.EVT_PROBE_CHANGE
import com.screentrans.app.service.AutoTranslateCoordinator.Companion.EVT_PROBE_SKIP
import com.screentrans.app.service.AutoTranslateCoordinator.Companion.EVT_PROBE_STABILIZING
import com.screentrans.app.service.AutoTranslateCoordinator.Companion.EVT_USER_DISMISS
import com.screentrans.app.service.AutoTranslateCoordinator.Companion.EVT_VERSION_INVALIDATED
import java.nio.ByteBuffer
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class P0AutoTranslateRegressionTest {
    @Test
    fun testStaticPageAutoOff30Seconds_zeroFlickerAndZeroDispatch() = runTest {
        val fixture = fixture()
        fixture.coordinator.onManualTrigger()
        assertEquals(PAGE_1.translation, fixture.host.visibleTranslation)
        val before = fixture.host.counts
        fixture.diagnostics.clear()

        val timer = backgroundScope.launchAutoTicks(enabled = false, intervalMillis = INTERVAL_MS) {
            fixture.coordinator.onAutoTick()
        }
        advanceTimeBy(30_000)
        runCurrent()

        assertEquals(null, timer)
        assertEquals(before, fixture.host.counts)
        assertTrue(fixture.diagnostics.snapshot().isEmpty())
        assertEquals(PAGE_1.translation, fixture.host.visibleTranslation)
        assertTrue(fixture.host.ballVisible)
    }

    @Test
    fun testStaticPageAutoOn30Seconds_statusBarAndOverlayExcluded_zeroFlicker() = runTest {
        val fixture = fixture()
        val (host, coordinator, diagnostics) = fixture
        coordinator.onManualTrigger()
        val before = host.counts
        diagnostics.clear()

        // Verify the noisy frame actually exceeds the threshold without the screen exclusions.
        val control = FrameDiffEngine().apply { commitBaseline(host.makeSample()) }
        host.chromeLevel = 255
        val noisyFrame = host.makeSample(withOverlays = true)
        assertTrue(control.probeAgainstBaseline(noisyFrame, FULL_SCREEN, emptyList()).changed)
        assertTrue(control.probeAgainstBaseline(noisyFrame, CONTENT, emptyList()).changed)
        assertTrue(control.probeAgainstBaseline(noisyFrame, FULL_SCREEN, listOf(BALL, OVERLAY)).changed)

        backgroundScope.launchAutoTicks(enabled = true, intervalMillis = INTERVAL_MS) {
            host.chromeLevel = if (host.chromeLevel == 255) 100 else 255
            coordinator.onAutoTick()
        }
        advanceTimeBy(30_000)
        runCurrent()

        val ticks = (30_000L / INTERVAL_MS).toInt()
        assertEquals(before.copy(probes = before.probes + ticks), host.counts)
        assertEquals(ticks, diagnostics.countOf(EVT_PROBE_SKIP))
        assertEquals(0, diagnostics.countOf(EVT_PROBE_CHANGE))
        assertEquals(0, diagnostics.countOf(EVT_CLEAN_CAPTURE_START))
        assertEquals(0, diagnostics.countOf(EVT_OVERLAY_HIDE))
        assertEquals(0, diagnostics.countOf(EVT_OVERLAY_SHOW))
        assertTrue(diagnostics.snapshot().all { it.reason == "below_threshold" && it.overlayVisible })
        assertEquals(PAGE_1.translation, host.visibleTranslation)
        assertTrue(host.ballVisible)
    }

    @Test
    fun testUserDismiss_blocksSameFrameAndLateAsyncResult() = runTest {
        val (host, coordinator, diagnostics) = fixture()
        coordinator.onManualTrigger()
        val late = host.holdNextTranslation()
        val oldTask = launch { coordinator.onManualTrigger() }
        advanceTimeBy(CLEAN_SETTLE_MS)
        runCurrent()
        assertTrue(late.isWaiting)
        assertEquals(PAGE_1.translation, host.visibleTranslation)
        val oldCapture = diagnostics.snapshot().last { it.kind == EVT_CLEAN_CAPTURE_START }

        coordinator.onUserDismiss()
        oldTask.cancel()
        late.deliver()
        oldTask.join()
        val rejected = diagnostics.snapshot().single { it.kind == EVT_COMMIT_REJECTED }
        assertEquals(oldCapture.taskId, rejected.taskId)
        assertEquals(oldCapture.generation, rejected.generation)
        assertEquals("user_dismissed_in_flight", rejected.reason)
        assertEquals(1, diagnostics.countOf(EVT_USER_DISMISS))
        assertEquals(1, diagnostics.countOf(EVT_OVERLAY_SHOW))
        assertEquals(null, host.visibleTranslation)

        val before = host.counts
        backgroundScope.launchAutoTicks(enabled = true, intervalMillis = INTERVAL_MS) {
            coordinator.onAutoTick()
        }
        advanceTimeBy(30_000)
        runCurrent()

        assertEquals(before.copy(probes = before.probes + (30_000L / INTERVAL_MS).toInt()), host.counts)
        assertTrue(coordinator.isCurrentPageDismissed())
        assertEquals(null, host.visibleTranslation)
        assertTrue(host.ballVisible)
    }

    @Test
    fun testRealPageTurn_waitsForStability_andRejectsStaleOldPageResult() = runTest {
        val (host, coordinator, diagnostics) = fixture()
        coordinator.onManualTrigger()
        val late = host.holdNextTranslation()
        val oldTask = launch { coordinator.onManualTrigger() }
        advanceTimeBy(CLEAN_SETTLE_MS)
        runCurrent()
        assertTrue(late.isWaiting)
        val oldCapture = diagnostics.snapshot().last { it.kind == EVT_CLEAN_CAPTURE_START }
        val beforeTurn = host.counts

        host.page = ANIMATING
        val turningTick = launch { coordinator.onAutoTick() }
        runCurrent()
        assertEquals(beforeTurn.cleanCaptures, host.counts.cleanCaptures)
        // WebToon 滚动/翻页刚开始（PROBE_CHANGE）就必须立刻撤下旧嵌字补丁，杜绝滚动残影。
        assertEquals(null, host.visibleTranslation)
        host.page = PAGE_2
        advanceTimeBy(AutoTranslateCoordinator.DEFAULT_STABILIZE_DELAY_MS)
        runCurrent()
        turningTick.join()
        assertEquals(1, diagnostics.countOf(EVT_PROBE_STABILIZING))
        assertEquals(1, diagnostics.countOf(EVT_OVERLAY_HIDE))
        assertEquals(
            "scroll_or_page_change",
            diagnostics.snapshot().single { it.kind == EVT_OVERLAY_HIDE }.reason
        )
        assertEquals(
            beforeTurn.copy(probes = beforeTurn.probes + 2, overlayHides = beforeTurn.overlayHides + 1),
            host.counts
        )
        assertEquals(null, host.visibleTranslation)

        val stableTick = launch { coordinator.onAutoTick() }
        runCurrent()
        assertEquals(beforeTurn.cleanCaptures, host.counts.cleanCaptures)
        assertEquals(null, host.visibleTranslation)
        stableTick.join()
        assertEquals(PAGE_2.translation, host.visibleTranslation)
        assertEquals(beforeTurn.cleanCaptures + 1, host.counts.cleanCaptures)
        assertEquals(beforeTurn.ocrDispatches + 1, host.counts.ocrDispatches)
        assertEquals(beforeTurn.translationDispatches + 1, host.counts.translationDispatches)
        assertEquals(listOf(PAGE_1, PAGE_1, PAGE_2), host.recognizedPages)
        val accepted = diagnostics.snapshot().last { it.kind == EVT_OVERLAY_SHOW }
        assertEquals("stable_page_change", accepted.reason)
        assertTrue(accepted.generation > oldCapture.generation)

        val afterTurn = host.counts
        late.deliver()
        oldTask.join()
        val rejected = diagnostics.snapshot().single { it.kind == EVT_COMMIT_REJECTED }
        assertEquals(oldCapture.taskId, rejected.taskId)
        assertEquals("stale_generation", rejected.reason)
        assertEquals(afterTurn, host.counts)
        assertEquals(PAGE_2.translation, host.visibleTranslation)
    }

    @Test
    fun testEnvironmentChange_immediatelyClearsPatchesAndInvalidatesInFlightTask() = runTest {
        val (host, coordinator, diagnostics) = fixture()
        coordinator.onManualTrigger()
        assertEquals(PAGE_1.translation, host.visibleTranslation)

        val late = host.holdNextTranslation()
        val oldTask = launch { coordinator.onManualTrigger() }
        advanceTimeBy(CLEAN_SETTLE_MS)
        runCurrent()
        assertTrue(late.isWaiting)
        val oldCapture = diagnostics.snapshot().last { it.kind == EVT_CLEAN_CAPTURE_START }
        val genBeforeEnvChange = coordinator.currentGeneration()
        val geometryBeforeEnvChange = coordinator.currentGeometryVersion()

        coordinator.onEnvironmentChanged("screen_rotated")
        assertTrue(coordinator.currentGeneration() > genBeforeEnvChange)
        assertEquals(geometryBeforeEnvChange + 1, coordinator.currentGeometryVersion())
        assertFalse(coordinator.isTaskValid(genBeforeEnvChange, geometryBeforeEnvChange))
        assertFalse(coordinator.isTaskValid(coordinator.currentContentVersion(), geometryBeforeEnvChange))
        assertEquals(1, diagnostics.countOf(EVT_VERSION_INVALIDATED))
        assertEquals(1, diagnostics.countOf(EVT_CLEAR_REQUESTED))
        assertEquals(null, host.visibleTranslation)
        val hideEvent = diagnostics.snapshot().last { it.kind == EVT_OVERLAY_HIDE }
        assertEquals("screen_rotated", hideEvent.reason)
        assertFalse(hideEvent.overlayVisible)

        val countsAfterEnvChange = host.counts
        late.deliver()
        oldTask.join()
        val rejected = diagnostics.snapshot().single { it.kind == EVT_COMMIT_REJECTED }
        assertEquals(oldCapture.taskId, rejected.taskId)
        assertEquals(oldCapture.generation, rejected.generation)
        assertEquals("stale_generation", rejected.reason)
        assertEquals(countsAfterEnvChange, host.counts)
        assertEquals(null, host.visibleTranslation)

        // 基准已被清空，下一次自动 tick 应干净重建新环境基线并显示新页译文。
        host.page = PAGE_2
        coordinator.onAutoTick()
        assertEquals(PAGE_2.translation, host.visibleTranslation)
        val rebuilt = diagnostics.snapshot().last { it.kind == EVT_OVERLAY_SHOW }
        assertEquals("initial_auto_baseline", rebuilt.reason)
        assertTrue(rebuilt.generation > oldCapture.generation)
    }

    @Test
    fun testImmediatePageJump_hidesOldPatchAndStabilizesInSingleTick() = runTest {
        val (host, coordinator, diagnostics) = fixture()
        coordinator.onManualTrigger()
        assertEquals(PAGE_1.translation, host.visibleTranslation)
        diagnostics.clear()

        host.page = PAGE_2
        val jumpTick = launch { coordinator.onAutoTick() }
        runCurrent()
        assertEquals(null, host.visibleTranslation)
        advanceTimeBy(AutoTranslateCoordinator.DEFAULT_STABILIZE_DELAY_MS + CLEAN_SETTLE_MS)
        runCurrent()
        jumpTick.join()

        assertEquals(PAGE_2.translation, host.visibleTranslation)
        assertEquals(0, diagnostics.countOf(EVT_PROBE_STABILIZING))
        assertEquals(1, diagnostics.countOf(EVT_OVERLAY_HIDE))
        assertEquals("scroll_or_page_change", diagnostics.snapshot().single { it.kind == EVT_OVERLAY_HIDE }.reason)
        assertEquals("stable_page_change", diagnostics.snapshot().single { it.kind == EVT_OVERLAY_SHOW }.reason)
    }

    @Test
    fun testIdenticalResult_skipsRedraw_andLogsContainNoSensitiveText() = runTest {
        val (host, coordinator, diagnostics) = fixture()
        coordinator.onManualTrigger()
        val before = host.counts
        coordinator.onManualTrigger()

        assertEquals(before.redraws, host.counts.redraws)
        assertEquals(before.translationDispatches + 1, host.counts.translationDispatches)
        assertEquals(PAGE_1.translation, host.visibleTranslation)
        assertEquals(1, diagnostics.countOf(EVT_OVERLAY_SHOW))
        assertEquals(1, diagnostics.countOf(EVT_OVERLAY_SKIP_SAME))
        assertEquals(0, diagnostics.countOf(EVT_OVERLAY_HIDE))

        val events = diagnostics.snapshot()
        assertTrue(events.isNotEmpty())
        for (sensitive in listOf(PAGE_1.ocrText, PAGE_1.translation, host.fixtureApiKey)) {
            assertFalse(events.any { sensitive in it.toString() })
        }
    }

    @Test
    fun cleanCaptureResumeKeepsFirstManualTranslationOnTheSamePage() = runTest {
        val (host, coordinator, diagnostics) = fixture()
        host.page = PAGE_1.copy(level = 169)
        val gate = CaptureFrameGate()
        assertFalse(gate.canFinishCleanCapture(FrameContent.TRANSPARENT, timedOut = false))
        assertFalse(gate.canFinishCleanCapture(FrameContent.BLACK, timedOut = false))
        gate.onImage(FrameContent.VISIBLE)
        assertTrue(gate.canFinishCleanCapture(FrameContent.VISIBLE, timedOut = false))
        val late = host.holdNextTranslation()
        val firstTranslation = launch { coordinator.onManualTrigger() }
        advanceTimeBy(CLEAN_SETTLE_MS)
        runCurrent()
        assertTrue(late.isWaiting)
        val version = coordinator.currentContentVersion()
        gate.onCleanFrameCaptured()
        gate.discardFastSamplesThrough(sequence = 3, imageTimestamp = 100)

        fun report(sequence: Long, timestamp: Long, content: FrameContent, sample: GrayscaleSample) {
            if (!gate.canDispatchFastSample(sequence, timestamp, content)) return
            coordinator.onFastProbeSample(
                sample, CONTENT, host.getExcludedOverlayBoxes(), sequence, timestamp, scheduleFollowUp = false
            )
        }

        val black = GrayscaleSample(GRID, GRID, GRID, IntArray(GRID * GRID))
        report(3, 99, FrameContent.BLACK, black) // Acquired while draining the queue.
        report(4, 100, FrameContent.BLACK, black) // Acquired later, but produced before resume.
        report(5, 101, FrameContent.VISIBLE, host.makeSample(withOverlays = true))

        late.deliver()
        firstTranslation.join()
        assertEquals(version, coordinator.currentContentVersion())
        assertEquals(0, diagnostics.countOf(EVT_FAST_CHANGE_DETECTED))
        assertEquals(1, host.counts.translationDispatches)
        assertEquals(PAGE_1.translation, host.visibleTranslation)
    }

    @Test
    fun fastProbeClearsImmediatelyWhileOldTranslationIsStillPending() = runTest {
        val fixture = fixture()
        val (host, coordinator, diagnostics) = fixture
        coordinator.onManualTrigger()
        val late = host.holdNextTranslation()
        val oldTask = launch { coordinator.onManualTrigger() }
        advanceTimeBy(CLEAN_SETTLE_MS + 500L)
        assertTrue(late.isWaiting)
        val oldVersion = coordinator.currentContentVersion()
        val geometry = coordinator.currentGeometryVersion()
        val before = host.counts
        val turnedAt = testScheduler.currentTime
        host.page = PAGE_2

        assertTrue(fixture.fastProbe(frameId = 41L, capturedNanos = turnedAt * 1_000_000L))
        assertEquals(turnedAt, testScheduler.currentTime)
        assertTrue(late.isWaiting)
        assertEquals(null, host.visibleTranslation)
        assertEquals(before.copy(overlayHides = before.overlayHides + 1), host.counts)
        assertEquals(oldVersion + 1, coordinator.currentContentVersion())
        assertEquals(geometry, coordinator.currentGeometryVersion())
        assertEquals(41L, coordinator.currentFrameId())
        assertFalse(coordinator.isTaskValid(oldVersion, geometry))
        for (kind in listOf(EVT_FAST_CHANGE_DETECTED, EVT_VERSION_INVALIDATED, EVT_CLEAR_REQUESTED)) {
            val event = diagnostics.snapshot().single { it.kind == kind }
            assertEquals(oldVersion + 1, event.contentVersion)
            assertEquals(geometry, event.geometryVersion)
            assertEquals(41L, event.frameId)
        }

        late.deliver()
        oldTask.join()
        assertEquals(1, diagnostics.countOf(EVT_COMMIT_REJECTED))
        assertEquals(1, diagnostics.countOf(EVT_OVERLAY_SHOW))
        assertEquals(null, host.visibleTranslation)

        // The periodic path can also settle the fast probe, without allocating another version.
        coordinator.onAutoTick()
        assertEquals(oldVersion + 1, coordinator.currentContentVersion())
        assertEquals(PAGE_2.translation, host.visibleTranslation)
        assertEquals("fast_path_stable_page_change", diagnostics.snapshot().last { it.kind == EVT_OVERLAY_SHOW }.reason)
    }

    @Test
    fun rapidPageTurnsRejectIntermediateCallbackAndDuplicateProbes() = runTest {
        val fixture = fixture()
        val (host, coordinator, diagnostics) = fixture
        coordinator.onManualTrigger()
        host.page = PAGE_2
        assertTrue(fixture.fastProbe(1L))
        val intermediateVersion = coordinator.currentContentVersion()
        assertFalse(fixture.fastProbe(2L))
        assertEquals(intermediateVersion, coordinator.currentContentVersion())

        val late = host.holdNextTranslation()
        val intermediate = launch { coordinator.onFastChangeSettleAndTranslate(intermediateVersion) }
        advanceTimeBy(AutoTranslateCoordinator.DEFAULT_STABILIZE_DELAY_MS + CLEAN_SETTLE_MS)
        runCurrent()
        assertTrue(late.isWaiting)
        host.page = PAGE_3
        assertTrue(fixture.fastProbe(3L))
        coordinator.onFastChangeSettleAndTranslate(coordinator.currentContentVersion())
        assertEquals(PAGE_3.translation, host.visibleTranslation)

        late.deliver()
        intermediate.join()
        assertEquals(PAGE_3.translation, host.visibleTranslation)
        assertEquals(2, diagnostics.countOf(EVT_FAST_CHANGE_DETECTED))
        assertEquals(intermediateVersion, diagnostics.snapshot().single { it.kind == EVT_COMMIT_REJECTED }.contentVersion)
        assertEquals(listOf(PAGE_1, PAGE_2, PAGE_3), host.recognizedPages)
    }

    @Test
    fun fastReturnToPreviousPageRedrawsEvenWithSameTranslationSignature() = runTest {
        val fixture = fixture()
        val (host, coordinator, diagnostics) = fixture
        coordinator.onManualTrigger()
        // The two pages intentionally have the same render signature.
        host.page = PAGE_2.copy(translation = PAGE_1.translation)
        assertTrue(fixture.fastProbe(1L))
        assertEquals(null, host.visibleTranslation)
        coordinator.onFastChangeSettleAndTranslate(coordinator.currentContentVersion())
        assertEquals(PAGE_1.translation, host.visibleTranslation)

        host.page = PAGE_1
        assertTrue(fixture.fastProbe(2L))
        assertEquals(null, host.visibleTranslation)
        coordinator.onFastChangeSettleAndTranslate(coordinator.currentContentVersion())
        assertEquals(PAGE_1.translation, host.visibleTranslation)
        assertEquals(3, host.counts.redraws)
        assertEquals(2, diagnostics.countOf(EVT_CLEAR_REQUESTED))
        assertEquals(0, diagnostics.countOf(EVT_OVERLAY_SKIP_SAME))
    }

    @Test
    fun returnToBaselineBeforeCleanCaptureStillRestoresOverlay() = runTest {
        val fixture = fixture()
        val (host, coordinator) = fixture
        coordinator.onManualTrigger()
        host.page = PAGE_2
        assertTrue(fixture.fastProbe(1L))
        val intermediateVersion = coordinator.currentContentVersion()
        host.page = PAGE_1
        assertTrue(fixture.fastProbe(2L))
        coordinator.onFastChangeSettleAndTranslate(intermediateVersion)
        assertEquals(null, host.visibleTranslation)
        coordinator.onFastChangeSettleAndTranslate(coordinator.currentContentVersion())
        assertEquals(PAGE_1.translation, host.visibleTranslation)
        assertEquals(listOf(PAGE_1, PAGE_1), host.recognizedPages)
    }

    @Test
    fun staticFastProbesLeaveVisibleOverlayAndInFlightWorkAlone() = runTest {
        val fixture = fixture()
        val (host, coordinator, diagnostics) = fixture
        coordinator.onManualTrigger()
        val late = host.holdNextTranslation()
        val task = launch { coordinator.onManualTrigger() }
        advanceTimeBy(CLEAN_SETTLE_MS)
        runCurrent()
        assertTrue(late.isWaiting)
        val version = coordinator.currentContentVersion()
        val before = host.counts
        repeat(20) { index ->
            host.chromeLevel = if (index % 2 == 0) 255 else 100
            assertFalse(fixture.fastProbe(index + 1L))
        }
        assertEquals(before, host.counts)
        assertEquals(PAGE_1.translation, host.visibleTranslation)
        assertEquals(version, coordinator.currentContentVersion())
        assertEquals(0, diagnostics.countOf(EVT_CLEAR_REQUESTED))
        assertEquals(0, diagnostics.countOf(EVT_VERSION_INVALIDATED))
        late.deliver()
        task.join()
        assertEquals(0, diagnostics.countOf(EVT_COMMIT_REJECTED))
        assertEquals(1, diagnostics.countOf(EVT_OVERLAY_SKIP_SAME))
    }

    @Test
    fun zonedDiffFindsLocalizedBubbleAndExcludesChromeAndOverlay() {
        val engine = FrameDiffEngine()
        val baseline = IntArray(GRID * GRID) { 255 }
        engine.commitBaseline(GrayscaleSample(GRID, GRID, GRID, baseline))
        val noisy = baseline.copyOf()
        for (index in noisy.indices) {
            val x = index % GRID
            val y = index / GRID
            if (!CONTENT.contains(x, y) || BALL.contains(x, y) || OVERLAY.contains(x, y)) noisy[index] = 0
        }
        val masks = listOf(BALL, OVERLAY)
        fun probe(luma: IntArray) = engine.probeAgainstBaseline(GrayscaleSample(GRID, GRID, GRID, luma), CONTENT, masks)

        val chrome = probe(noisy)
        assertFalse(chrome.changed)
        assertEquals(0.0, chrome.mad, 0.0)
        assertEquals(0.0, chrome.maxTileMad, 0.0)
        noisy[50 * GRID + 2] = 0
        assertFalse(probe(noisy).changed)
        for (y in 50..55) {
            for (x in 2..7) noisy[y * GRID + x] = 0
        }
        val bubble = probe(noisy)
        assertTrue(bubble.changed)
        assertTrue(bubble.mad < FrameDiffEngine.DEFAULT_CHANGE_THRESHOLD)
        assertTrue(bubble.maxTileMad >= 0.11)
        assertEquals("local_content_changed", bubble.reason)
    }

    @Test
    fun fastStaticProbesKeepDismissalAndNewPageUnlocksIt() = runTest {
        val fixture = fixture()
        val (host, coordinator, diagnostics) = fixture
        coordinator.onManualTrigger()
        val late = host.holdNextTranslation()
        val task = launch { coordinator.onManualTrigger() }
        advanceTimeBy(CLEAN_SETTLE_MS)
        runCurrent()
        assertTrue(late.isWaiting)
        coordinator.onUserDismiss()
        late.deliver()
        task.join()

        repeat(10) { assertFalse(fixture.fastProbe(it + 1L)) }
        assertTrue(coordinator.isCurrentPageDismissed())
        assertEquals(null, host.visibleTranslation)
        assertEquals("user_dismissed_in_flight", diagnostics.snapshot().single { it.kind == EVT_COMMIT_REJECTED }.reason)
        host.page = PAGE_2
        assertTrue(fixture.fastProbe(11L))
        coordinator.onFastChangeSettleAndTranslate(coordinator.currentContentVersion())
        assertFalse(coordinator.isCurrentPageDismissed())
        assertEquals(PAGE_2.translation, host.visibleTranslation)
    }

    @Test
    fun firstProbeWithNoVisibleLayerRecordsNoClearLatency() = runTest {
        val fixture = fixture()
        val (_, coordinator, diagnostics) = fixture
        assertTrue(fixture.fastProbe(8L))
        coordinator.notifyClearRendered(coordinator.currentContentVersion(), 8L)
        assertEquals(0, diagnostics.countOf(EVT_CLEAR_REQUESTED))
        assertEquals(0, diagnostics.countOf(EVT_CLEAR_FRAME_CALLBACK))
        val report = diagnostics.computeClearLatencyReport()
        assertEquals(0, report.frameToClearCallback.sampleCount)
        assertEquals(0, report.detectToClearCallback.sampleCount)
        assertEquals(0, report.internalDetectToRequest.sampleCount)
        assertEquals(0, report.requestToClearCallback.sampleCount)
    }

    @Test
    fun clearCallbackRequiresExactTriggerAndCanOnlyBeConsumedOnce() = runTest {
        val fixture = fixture()
        val (host, coordinator, diagnostics) = fixture
        coordinator.onManualTrigger()
        host.page = PAGE_2
        assertTrue(fixture.fastProbe(9L))
        val version = coordinator.currentContentVersion()
        val geometry = coordinator.currentGeometryVersion()
        coordinator.notifyClearRendered(version - 1, 9L, geometry)
        coordinator.notifyClearRendered(version, 8L, geometry)
        coordinator.notifyClearRendered(version, 9L, geometry + 1)
        assertEquals(0, diagnostics.countOf(EVT_CLEAR_FRAME_CALLBACK))
        repeat(2) { coordinator.notifyClearRendered(version, 9L, geometry) }
        assertEquals(1, diagnostics.countOf(EVT_CLEAR_FRAME_CALLBACK))
        assertEquals(1, diagnostics.computeClearLatencyReport().frameToClearCallback.sampleCount)
    }

    @Test
    fun invalidatedGeometryDropsOutstandingClearCallback() = runTest {
        val fixture = fixture()
        val (host, coordinator, diagnostics) = fixture
        coordinator.onManualTrigger()
        host.page = PAGE_2
        assertTrue(fixture.fastProbe(9L))
        val version = coordinator.currentContentVersion()
        val geometry = coordinator.currentGeometryVersion()
        coordinator.onEnvironmentChanged()
        coordinator.notifyClearRendered(version, 9L, geometry)
        assertEquals(0, diagnostics.countOf(EVT_CLEAR_FRAME_CALLBACK))
        assertEquals(0, diagnostics.computeClearLatencyReport().frameToClearCallback.sampleCount)
    }

    @Test
    fun clearReportRejectsHiddenStartsAndMismatchedFrameOrGeometry() {
        val diagnostics = PipelineDiagnostics(logToLogcat = false)
        fun event(kind: String, frame: Long, geom: Long, visible: Boolean) {
            diagnostics.record(kind, contentVersion = 4L, frameId = frame, geometryVersion = geom,
                overlayVisible = visible)
        }
        event(EVT_FRAME_FIRST_CHANGED, 1, 1, false)
        event(EVT_CLEAR_FRAME_CALLBACK, 1, 1, false)
        event(EVT_FRAME_FIRST_CHANGED, 2, 1, true)
        event(EVT_CLEAR_FRAME_CALLBACK, 2, 2, false)
        event(EVT_CLEAR_FRAME_CALLBACK, 3, 1, false)
        event(EVT_CLEAR_FRAME_CALLBACK, 2, 1, true)
        assertEquals(0, diagnostics.computeClearLatencyReport().frameToClearCallback.sampleCount)
        event(EVT_CLEAR_FRAME_CALLBACK, 2, 1, false)
        assertEquals(1, diagnostics.computeClearLatencyReport().frameToClearCallback.sampleCount)
    }

    @Test
    fun clearCallbackUsesMonotonicClockAndTheTriggerVersion() = runTest {
        var nanos = 100_000_000L
        var wall = 500L
        val diagnostics = PipelineDiagnostics(logToLogcat = false, clockMs = { wall }, nanoClock = { nanos })
        val fixture = fixture(diagnostics)
        val (host, coordinator) = fixture
        coordinator.onManualTrigger()
        host.page = PAGE_2
        assertTrue(fixture.fastProbe(24L, capturedNanos = nanos))
        val version = coordinator.currentContentVersion()
        nanos += 16_000_000L
        wall -= 50L
        coordinator.notifyClearRendered(version, 24L)

        val event = diagnostics.snapshot().single { it.kind == EVT_CLEAR_FRAME_CALLBACK }
        assertEquals(version, event.contentVersion)
        assertEquals(24L, event.frameId)
        assertFalse(event.overlayVisible)
        val latency = diagnostics.computeStageLatencyMs(EVT_FAST_CHANGE_DETECTED, EVT_CLEAR_FRAME_CALLBACK)
        assertEquals(LatencyStatsMs(1, 16.0, 16.0), latency)
    }

    @Test
    fun clearLatencyReportNamesFrameCallbackAndFormatsZeroSamplesExplicitly() = runTest {
        var nanos = 200_000_000L
        val diagnostics = PipelineDiagnostics(logToLogcat = false, clockMs = { 1000L }, nanoClock = { nanos })
        val emptyReport = diagnostics.computeClearLatencyReport()
        assertEquals(0, emptyReport.frameToClearCallback.sampleCount)
        assertEquals(0, emptyReport.internalDetectToRequest.sampleCount)
        val emptySummary = emptyReport.formatSummary()
        assertTrue(emptySummary.contains("暂无样本"))
        assertFalse(emptySummary.contains("0.0"))

        val fixture = fixture(diagnostics)
        val (host, coordinator) = fixture
        coordinator.onManualTrigger()

        // 模拟底图首变时间早于主线程检测时间 5ms，清层帧回调再晚 16ms
        val frameCapturedAt = nanos
        nanos += 5_000_000L
        host.page = PAGE_2
        assertTrue(fixture.fastProbe(99L, capturedNanos = frameCapturedAt))
        val version = coordinator.currentContentVersion()
        assertEquals(1, diagnostics.countOf(EVT_FRAME_FIRST_CHANGED))
        nanos += 16_000_000L
        coordinator.notifyClearRendered(version, 99L)

        val report = diagnostics.computeClearLatencyReport()
        assertEquals(LatencyStatsMs(1, 21.0, 21.0), report.frameToClearCallback)
        assertEquals(LatencyStatsMs(1, 16.0, 16.0), report.detectToClearCallback)
        assertEquals(LatencyStatsMs(1, 0.0, 0.0), report.internalDetectToRequest)
        assertEquals(LatencyStatsMs(1, 16.0, 16.0), report.requestToClearCallback)
        val summary = report.formatSummary()
        assertTrue(summary.contains("清层帧回调"))
        assertTrue(summary.contains("需真机测量"))
        assertTrue(summary.contains("21.0/21.0 ms (n=1)"))
        assertTrue(summary.contains("内部计时"))
        assertTrue(summary.contains("16.0/16.0 ms (n=1)"))
    }

    @Test
    fun onLeftTargetApp_clearsImmediately_dropsLateResult_andSuppressesLauncherAutoTranslate() = runTest {
        val fixture = fixture()
        val (host, coordinator, diagnostics) = fixture
        coordinator.onManualTrigger()
        assertEquals(PAGE_1.translation, host.visibleTranslation)

        val late = host.holdNextTranslation()
        val oldTask = launch { coordinator.onManualTrigger() }
        advanceTimeBy(CLEAN_SETTLE_MS)
        runCurrent()
        assertTrue(late.isWaiting)
        val oldContent = coordinator.currentContentVersion()
        val oldGeometry = coordinator.currentGeometryVersion()

        coordinator.onLeftTargetApp("home_pressed")
        assertTrue(coordinator.isLeftTargetAppSuppressed())
        assertTrue(coordinator.isCurrentPageDismissed())
        assertFalse(coordinator.isTaskValid(oldContent, oldGeometry))
        assertNull(host.visibleTranslation)
        assertEquals(1, diagnostics.countOf(EVT_LEFT_TARGET_APP))
        assertEquals(1, diagnostics.countOf(EVT_CLEAR_REQUESTED))

        // 幂等重复调用（如 onUserLeaveHint + onStop + onDestroy）不产生重复版本变更或异常
        val verAfterLeave = coordinator.currentContentVersion()
        val geomAfterLeave = coordinator.currentGeometryVersion()
        coordinator.onWindowFocusLost("activity_stopped")
        assertEquals(verAfterLeave, coordinator.currentContentVersion())
        assertEquals(geomAfterLeave, coordinator.currentGeometryVersion())

        // 迟到结果必须被丢弃
        late.deliver()
        oldTask.join()
        val rejected = diagnostics.snapshot().single { it.kind == EVT_COMMIT_REJECTED }
        assertEquals("left_target_app", rejected.reason)
        assertNull(host.visibleTranslation)

        // 切换到桌面画面并静置 30 秒，绝不把桌面当新漫画页自动翻译
        host.page = PAGE_2
        val countsBeforeLauncher = host.counts
        assertFalse(fixture.fastProbe(77L))
        repeat(10) { coordinator.onAutoTick() }
        coordinator.onEnvironmentChanged("launcher_rotated")
        assertTrue(coordinator.isLeftTargetAppSuppressed())
        coordinator.onAutoTick()
        assertEquals(countsBeforeLauncher, host.counts)
        assertNull(host.visibleTranslation)

        // 用户主动点悬浮球后恢复翻译入口
        coordinator.onManualTrigger()
        assertFalse(coordinator.isLeftTargetAppSuppressed())
        assertEquals(PAGE_2.translation, host.visibleTranslation)
    }

    @Test
    fun ordinaryTapLikeNoiseAndFaintGlobalScrim_doNotFalseClear() {
        val engine = FrameDiffEngine()
        val baseline = IntArray(GRID * GRID) { 200 }
        engine.commitBaseline(GrayscaleSample(GRID, GRID, GRID, baseline))

        // 轻微全局变暗（例如点按半透明蒙层 delta=10）：MAD=0.039 > 0.035 但无显著对比度像素变化，不误清层
        val faintScrim = IntArray(GRID * GRID) { 190 }
        val scrimResult = engine.probeAgainstBaseline(GrayscaleSample(GRID, GRID, GRID, faintScrim), CONTENT, listOf(BALL))
        assertFalse(scrimResult.changed)
        assertEquals("minor_global_noise", scrimResult.reason)

        // 局部小圆点/点按涟漪（单个 tile 内 5x5 区域，maxTileMad ≈ 0.098 < 0.11）：不误清层
        val rippleBaseline = IntArray(GRID * GRID) { 255 }
        engine.commitBaseline(GrayscaleSample(GRID, GRID, GRID, rippleBaseline))
        val tapRipple = rippleBaseline.copyOf()
        for (y in 20..24) {
            for (x in 20..24) tapRipple[y * GRID + x] = 0
        }
        val rippleResult = engine.probeAgainstBaseline(GrayscaleSample(GRID, GRID, GRID, tapRipple), CONTENT, listOf(BALL))
        assertFalse(rippleResult.changed)
        assertEquals("minor_local_noise", rippleResult.reason)
    }

    @Test
    fun rgbaSamplerReadsPaddedPlanesAndRejectsTruncatedBuffers() {
        val buffer = ByteBuffer.allocate(25)
        buffer.position(3)
        for (offset in listOf(3, 9, 15, 21)) buffer.put(offset, 0xff.toByte())
        val sample = requireNotNull(sampleRgbaPlane(buffer, width = 2, height = 2, pixelStride = 6, rowStride = 12))
        assertEquals(3, buffer.position())
        assertEquals(GRID * GRID, sample.luma.size)
        assertTrue(sample.luma.all { it == 77 })
        buffer.limit(24)
        assertEquals(null, sampleRgbaPlane(buffer, width = 2, height = 2, pixelStride = 6, rowStride = 12))
        assertEquals(null, sampleRgbaPlane(buffer, width = 2, height = 2, pixelStride = 6, rowStride = 9))
    }

    private fun Fixture.fastProbe(frameId: Long, capturedNanos: Long = System.nanoTime()): Boolean =
        coordinator.onFastProbeSample(host.makeSample(true), CONTENT, host.getExcludedOverlayBoxes(), frameId, capturedNanos)

    private fun TestScope.fixture(
        diagnostics: PipelineDiagnostics = PipelineDiagnostics(logToLogcat = false, clockMs = { testScheduler.currentTime })
    ): Fixture {
        val host = FakeHost()
        return Fixture(host, AutoTranslateCoordinator(host, FrameDiffEngine(), diagnostics), diagnostics)
    }

    private data class Fixture(
        val host: FakeHost,
        val coordinator: AutoTranslateCoordinator<Frame, String>,
        val diagnostics: PipelineDiagnostics
    )

    private data class Page(val level: Int, val ocrText: String, val translation: String)

    private data class Frame(val page: Page, val sample: GrayscaleSample) {
        var recycled = false
    }

    private data class Counts(
        val probes: Int = 0,
        val cleanCaptures: Int = 0,
        val ballHides: Int = 0,
        val overlayHides: Int = 0,
        val redraws: Int = 0,
        val busyStarts: Int = 0,
        val ocrDispatches: Int = 0,
        val translationDispatches: Int = 0
    )

    private class LateTranslation {
        private var continuation: Continuation<Unit>? = null
        val isWaiting: Boolean get() = continuation != null

        // Model a callback whose underlying work cannot be stopped by cancelling the Job.
        suspend fun awaitDelivery(): Unit = suspendCoroutine { continuation = it }

        fun deliver() {
            val waiting = continuation
            assertNotNull(waiting)
            continuation = null
            waiting?.resume(Unit)
        }
    }

    private class FakeHost : AutoTranslateHost<Frame, String> {
        var page = PAGE_1
        var chromeLevel = 0
        var counts = Counts()
            private set
        val recognizedPages = mutableListOf<Page>()
        val fixtureApiKey = "synthetic-test-credential-68a1"
        var visibleTranslation: String? = null
            private set
        var ballVisible = true
            private set
        private var retainedTranslation: String? = null
        private var nextLate: LateTranslation? = null

        fun holdNextTranslation() = LateTranslation().also { nextLate = it }

        fun makeSample(withOverlays: Boolean = false): GrayscaleSample {
            val luma = IntArray(GRID * GRID) { index ->
                val x = index % GRID
                val y = index / GRID
                when {
                    !CONTENT.contains(x, y) -> chromeLevel
                    withOverlays && ballVisible && BALL.contains(x, y) -> 255
                    withOverlays && isOverlayShowing() && OVERLAY.contains(x, y) -> 250
                    else -> page.level
                }
            }
            return GrayscaleSample(GRID, GRID, GRID, luma)
        }

        override fun isUserInteractingWithBall() = false
        override fun isOverlayShowing() = visibleTranslation != null
        override fun getContentBounds(frame: Frame) = CONTENT
        override fun getExcludedOverlayBoxes() = buildList {
            if (ballVisible) add(BALL)
            if (isOverlayShowing()) add(OVERLAY)
        }

        override fun extractSample(frame: Frame): GrayscaleSample {
            check(!frame.recycled)
            return frame.sample
        }

        override fun recycleFrame(frame: Frame) {
            check(!frame.recycled)
            frame.recycled = true
        }

        override suspend fun captureProbeFrame(): Frame {
            counts = counts.copy(probes = counts.probes + 1)
            return Frame(page, makeSample(withOverlays = true))
        }

        override suspend fun captureCleanFrame(): Frame {
            counts = counts.copy(cleanCaptures = counts.cleanCaptures + 1, ballHides = counts.ballHides + 1)
            ballVisible = false
            if (isOverlayShowing()) {
                counts = counts.copy(overlayHides = counts.overlayHides + 1)
                visibleTranslation = null
            }
            return try {
                delay(CLEAN_SETTLE_MS)
                Frame(page, makeSample())
            } finally {
                ballVisible = true
                visibleTranslation = retainedTranslation
            }
        }

        override suspend fun runOcrAndTranslate(
            frame: Frame,
            taskId: Long,
            generation: Long
        ): OverlayRenderPayload<String> {
            check(!frame.recycled)
            counts = counts.copy(
                ocrDispatches = counts.ocrDispatches + 1,
                translationDispatches = counts.translationDispatches + 1
            )
            recognizedPages += frame.page
            val late = nextLate
            nextLate = null
            late?.awaitDelivery()
            val translated = frame.page.translation
            val signature = AutoTranslateCoordinator.computeSignature(listOf(ENGINE_LABEL, translated))
            return OverlayRenderPayload(listOf(translated), signature, ENGINE_LABEL)
        }

        override fun showOverlay(payload: OverlayRenderPayload<String>) {
            counts = counts.copy(redraws = counts.redraws + 1)
            retainedTranslation = payload.items.single()
            visibleTranslation = retainedTranslation
        }

        override fun hideOverlay() {
            if (isOverlayShowing()) counts = counts.copy(overlayHides = counts.overlayHides + 1)
            retainedTranslation = null
            visibleTranslation = null
        }

        override fun setBusy(busy: Boolean) {
            if (busy) counts = counts.copy(busyStarts = counts.busyStarts + 1)
        }

        override fun notifyError(message: String, automatic: Boolean) = error("Unexpected pipeline error")
        override fun notifyEmpty(automatic: Boolean) = error("Unexpected empty response")
        override suspend fun awaitSettleDelay(millis: Long) = delay(millis)
    }

    private companion object {
        const val GRID = FrameDiffEngine.DEFAULT_GRID_SIZE
        const val INTERVAL_MS = 1_800L
        const val CLEAN_SETTLE_MS = 120L
        const val ENGINE_LABEL = "离线机翻 · ML Kit"
        val FULL_SCREEN = PixelBox(0, 0, GRID, GRID)
        val CONTENT = PixelBox(0, 5, GRID, 60)
        val BALL = PixelBox(53, 12, 63, 22)
        val OVERLAY = PixelBox(8, 18, 45, 46)
        val PAGE_1 = Page(20, "source-page-one-73ef", "translated-page-one-4956")
        val ANIMATING = Page(100, "source-animating-309c", "translated-animating-b260")
        val PAGE_2 = Page(200, "source-page-two-17ba", "translated-page-two-4a24")
        val PAGE_3 = Page(245, "source-page-three-1b32", "translated-page-three-97db")

        fun PixelBox.contains(x: Int, y: Int) = x in left until right && y in top until bottom
    }
}
