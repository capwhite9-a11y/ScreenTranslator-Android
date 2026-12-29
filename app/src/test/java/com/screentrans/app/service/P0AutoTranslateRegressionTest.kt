package com.screentrans.app.service

import com.screentrans.app.model.PixelBox
import com.screentrans.app.ocr.FrameDiffEngine
import com.screentrans.app.ocr.GrayscaleSample
import com.screentrans.app.service.AutoTranslateCoordinator.Companion.EVT_CLEAN_CAPTURE_START
import com.screentrans.app.service.AutoTranslateCoordinator.Companion.EVT_COMMIT_REJECTED
import com.screentrans.app.service.AutoTranslateCoordinator.Companion.EVT_OVERLAY_HIDE
import com.screentrans.app.service.AutoTranslateCoordinator.Companion.EVT_OVERLAY_SHOW
import com.screentrans.app.service.AutoTranslateCoordinator.Companion.EVT_OVERLAY_SKIP_SAME
import com.screentrans.app.service.AutoTranslateCoordinator.Companion.EVT_PROBE_CHANGE
import com.screentrans.app.service.AutoTranslateCoordinator.Companion.EVT_PROBE_SKIP
import com.screentrans.app.service.AutoTranslateCoordinator.Companion.EVT_PROBE_STABILIZING
import com.screentrans.app.service.AutoTranslateCoordinator.Companion.EVT_USER_DISMISS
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

        coordinator.onEnvironmentChanged("screen_rotated")
        assertTrue(coordinator.currentGeneration() > genBeforeEnvChange)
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

    private fun TestScope.fixture(): Fixture {
        val diagnostics = PipelineDiagnostics(logToLogcat = false, clockMs = { testScheduler.currentTime })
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

        fun PixelBox.contains(x: Int, y: Int) = x in left until right && y in top until bottom
    }
}
