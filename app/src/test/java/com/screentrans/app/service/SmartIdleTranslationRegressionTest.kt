package com.screentrans.app.service

import com.screentrans.app.model.*
import com.screentrans.app.ocr.FrameDiffEngine
import com.screentrans.app.ocr.GrayscaleSample
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SmartIdleTranslationRegressionTest {
    private fun defaultSession(): TranslatorSessionConfig = TranslatorSessionConfig()

    private fun TestScope.tick(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    @Test
    fun continuousScroll10Seconds_triggersZeroFullOcrAndClearsOldOverlayImmediately() = runTest {
        val h = Harness(this)
        repeat(67) { i ->
            h.turn(i + 2)
            if (i == 0) assertEquals(0L, currentTime)
            assertNull(h.visible)
            tick(if (i == 66) 100 else 150)
        }
        assertEquals(10_000L, currentTime)
        h.counts(0)
        h.stop()
    }

    @Test
    fun pause1SecondThenContinueScrolling_cancelsCountdownAndTriggersZeroAutoTranslation() = runTest {
        val h = Harness(this)
        h.turn(2)
        tick(1_000)
        h.turn(3)
        tick(1_000)
        h.turn(4)
        h.counts(0)
        h.event(AutoTranslateCoordinator.EVT_IDLE_COUNTDOWN_CANCELLED)
        h.event(AutoTranslateCoordinator.EVT_IDLE_COUNTDOWN_RESET)
        h.stop()
    }

    @Test
    fun idleFor1500msAfterScroll_triggersExactlyOneTranslation() = runTest {
        val h = Harness(this)
        h.turn(2)
        tick(1_400)
        h.counts(0)
        tick(100)
        h.event(AutoTranslateCoordinator.EVT_IDLE_TRIGGERED)
        tick(120)
        assertEquals(2, h.visible)
        tick(3_000)
        h.counts(1)
        assertEquals(1, h.draws)
    }

    @Test
    fun staticPage30SecondsWithChromeBallAndMinorNoise_zeroRedrawAndZeroRetranslate() = runTest {
        val h = Harness(this)
        h.turn(2)
        tick(1_620)
        h.counts(1)
        assertEquals(2, h.visible)
        val hides = h.hides
        val draws = h.draws
        repeat(150) {
            assertFalse(h.probe(2, noisy = it % 2 == 0))
            tick(200)
            assertEquals(2, h.visible)
        }
        assertEquals(hides, h.hides)
        assertEquals(draws, h.draws)
        h.counts(1)
    }

    @Test
    fun pageTurnClearsOldOverlayImmediatelyWithoutWaiting1500ms() = runTest {
        val h = Harness(this)
        tick(5_000)
        assertEquals(1, h.visible)
        h.turn(2)
        assertEquals(5_000L, currentTime)
        assertNull(h.visible)
        h.event(AutoTranslateCoordinator.EVT_CLEAR_REQUESTED)
        tick(1_499)
        assertNull(h.visible)
        h.counts(0)
        tick(121)
        assertEquals(2, h.visible)
        h.counts(1)
    }

    @Test
    fun manualDismissBlocksAutoRetranslateFor30SecondsUntilRealContentChangeOrManualTap() = runTest {
        val h = Harness(this)
        h.dismiss()
        repeat(150) {
            h.probe(1)
            tick(200)
            assertNull(h.visible)
        }
        h.counts(0)
        h.turn(2)
        tick(1_620)
        assertEquals(2, h.visible)
        h.counts(1)
        h.dismiss()
        assertNull(h.visible)
        h.tap()
        tick(120)
        assertEquals(2, h.visible)
        h.counts(2)
    }

    @Test
    fun manualTapDuringCountdown_translatesImmediatelyAndDoesNotDuplicate() = runTest {
        val h = Harness(this)
        h.turn(2)
        tick(800)
        h.counts(0)
        h.tap()
        tick(120)
        assertEquals(2, h.visible)
        h.counts(1)
        tick(4_080)
        assertEquals(5_000L, currentTime)
        h.counts(1)
        assertEquals(1, h.draws)
    }

    @Test
    fun rapidPageTurnsAndDelayedOutOfOrderTranslation_neverWritesBackOldPage() = runTest {
        val h = Harness(this)
        h.turn(2)
        tick(100)
        h.blockPageTwo = true
        h.tap()
        tick(120)
        h.counts(1)
        assertFalse(h.lateResult.isCompleted)
        h.turn(3)
        tick(1_620)
        assertEquals(3, h.visible)
        h.lateResult.complete(Unit)
        runCurrent()
        h.event(AutoTranslateCoordinator.EVT_COMMIT_REJECTED)
        assertEquals(3, h.visible)
        assertEquals(1, h.draws)
        h.counts(2)
    }

    @Test
    fun customIdleDelays500msTo5000ms_andManualModeConfigIntegrity() = runTest {
        assertEquals(1_500L, SmartIdleDelay.DEFAULT_MILLIS)
        assertEquals(listOf(500L, 1000L, 1500L, 2000L, 3000L, 5000L),
            SmartIdleDelay.entries.map { it.millis })
        assertEquals(1_500L, SmartIdleDelay.sanitizeMillis(-1L))
        for (delay in SmartIdleDelay.entries) {
            val h = Harness(this)
            val ms = delay.millis
            assertEquals(ms, SmartIdleDelay.sanitizeMillis(ms))
            h.coordinator.setSmartIdleDelayMs(ms)
            assertEquals(ms, h.coordinator.currentSmartIdleDelayMs())
            h.turn(2)
            tick(ms - 100)
            h.counts(0)
            assertTrue(h.coordinator.isIdleCountdownPending())
            assertFalse(h.triggered())
            tick(100)
            assertTrue(h.triggered())
            tick(120)
            h.counts(1)
            assertEquals(2, h.visible)
        }
        val manual = defaultSession().withTriggerMode(TranslationTriggerMode.MANUAL)
        assertFalse(manual.isSmartIdleMode)
        assertFalse(manual.autoTranslateEnabled)
        assertEquals(1_500L, manual.smartIdleDelayMs)
        val smart = manual.withTriggerMode(TranslationTriggerMode.SMART_IDLE)
        assertTrue(smart.isSmartIdleMode)
        assertTrue(smart.autoTranslateEnabled)
        assertEquals(1_500L, smart.smartIdleDelayMs)
        assertEquals(manual, smart.withTriggerMode(TranslationTriggerMode.MANUAL))
    }

    @Test
    fun manualModePageTurnClearsOldOverlayImmediatelyWithoutAutoRetranslating() = runTest {
        val h = Harness(this)
        assertEquals(1, h.visible)
        // 手动模式：仅调用轻量级探针检测换页并清旧层，不调度任何自动倒计时翻译任务
        val gray = IntArray(64 * 64) { index ->
            val x = index % 64
            val y = index / 64
            if (y < 5) 0 else (2 * 97 + x * 7 + y * 13) and 255
        }
        assertTrue(h.sample(2, gray, 64, 64, PixelBox(0, 5, 64, 64), listOf(PixelBox(54, 26, 64, 36))))
        assertNull("手动模式下翻页必须立即撤销旧译文与补丁", h.visible)
        h.event(AutoTranslateCoordinator.EVT_CLEAR_REQUESTED)
        // 静置 10 秒：手动模式下绝不自动重新翻译
        tick(10_000)
        h.counts(0)
        assertNull(h.visible)
    }

    @Test
    fun manualModeAppSwitchAndPageTurn_clearsCleanlyWithoutPendingCountdownOrStaleState() = runTest {
        val h = Harness(this)
        val initial = h.contentVersion
        assertTrue(h.probe(2, scheduleFollowUp = false))
        assertEquals(0L, testScheduler.currentTime)
        assertNull(h.visible)
        assertEquals(initial + 1, h.contentVersion)
        assertFalse(h.coordinator.isIdleCountdownPending())
        h.event(AutoTranslateCoordinator.EVT_FAST_CHANGE_DETECTED)
        h.event(AutoTranslateCoordinator.EVT_VERSION_INVALIDATED)
        h.event(AutoTranslateCoordinator.EVT_CLEAR_REQUESTED)
        h.event(AutoTranslateCoordinator.EVT_OVERLAY_HIDE)
        repeat(50) {
            assertFalse(h.probe(2, noisy = it % 2 == 0, scheduleFollowUp = false))
            tick(200)
        }
        assertNull(h.visible)
        assertEquals(1, h.hides)
        assertEquals(initial + 1, h.contentVersion)
        assertFalse(h.coordinator.isIdleCountdownPending())
        h.counts(0)
    }

    @Test
    fun manualModeStaticFramesWithVisibleOverlay_neverFalseClearsOrInvalidatesVersion() = runTest {
        val h = Harness(this)
        val initial = h.contentVersion
        repeat(50) {
            assertFalse(h.probe(1, noisy = it % 2 == 0, scheduleFollowUp = false))
            tick(200)
            assertEquals(1, h.visible)
            assertEquals(initial, h.contentVersion)
            assertFalse(h.coordinator.isIdleCountdownPending())
        }
        assertEquals(0, h.hides)
        h.counts(0)
    }

    @Test
    fun leftTargetAppDuringIdleCountdown_cancelsCountdownClearsOverlayAndBlocksAutoTranslate() = runTest {
        val h = Harness(this)
        h.turn(2)
        tick(900)
        h.counts(0)
        assertTrue(h.coordinator.isIdleCountdownPending())

        h.coordinator.onLeftTargetApp("home_or_recents")
        assertTrue(h.coordinator.isLeftTargetAppSuppressed())
        assertFalse(h.coordinator.isIdleCountdownPending())
        assertNull(h.visible)
        h.event(AutoTranslateCoordinator.EVT_LEFT_TARGET_APP)
        h.event(AutoTranslateCoordinator.EVT_IDLE_COUNTDOWN_CANCELLED)

        // 模拟停留在桌面 10 秒并不断产生画面采样：绝不把桌面当新页启动翻译
        repeat(20) {
            assertFalse(h.probe(3, noisy = it % 2 == 0))
            tick(500)
            assertNull(h.visible)
        }
        h.counts(0)

        // 主动点悬浮球后解除抑制并立即翻译当前页
        h.tap()
        tick(120)
        assertFalse(h.coordinator.isLeftTargetAppSuppressed())
        assertEquals(3, h.visible)
        h.counts(1)
    }

    @Test
    fun manualModeOrdinaryTapLikeChange_doesNotClearOverlayOrTriggerTranslation() = runTest {
        val h = Harness(this)
        val initial = h.contentVersion
        val baselineLike = IntArray(64 * 64) { index ->
            val x = index % 64
            val y = index / 64
            if (y < 5) 0 else (1 * 97 + x * 7 + y * 13) and 255
        }
        // 在正文区模拟小范围点按涟漪（5x5），不应误清旧译文
        for (y in 20..24) {
            for (x in 20..24) {
                baselineLike[y * 64 + x] = (baselineLike[y * 64 + x] + 220) and 255
            }
        }
        assertFalse(
            h.sample(
                page = 1,
                gray = baselineLike,
                width = 64,
                height = 64,
                content = PixelBox(0, 5, 64, 64),
                excluded = listOf(PixelBox(54, 26, 64, 36), PixelBox(0, 56, 64, 64)),
                scheduleFollowUp = false
            )
        )
        assertEquals(1, h.visible)
        assertEquals(initial, h.contentVersion)
        assertEquals(0, h.hides)
        h.counts(0)
    }

    private data class SimFrame(val page: Int, val sample: GrayscaleSample)

    private fun createDriver(scope: TestScope): Driver {
        val diagnostics = PipelineDiagnostics(
            logToLogcat = false,
            clockMs = { scope.testScheduler.currentTime },
            nanoClock = { scope.testScheduler.currentTime * 1_000_000L }
        )
        val diff = FrameDiffEngine()
        var currentPage = 1
        var visiblePage: Int? = 1
        var hides = 0
        var draws = 0
        var ocrCount = 0
        var translationCount = 0
        var blockPageTwo = false
        val lateResult = CompletableDeferred<Unit>()
        var frameSeq = 0L

        fun makePageSample(page: Int): GrayscaleSample {
            val luma = IntArray(64 * 64) { index ->
                val x = index % 64
                val y = index / 64
                if (y < 5) 0 else (page * 97 + x * 7 + y * 13) and 255
            }
            return GrayscaleSample(64, 64, 64, luma)
        }

        // Seed baseline for page 1 as if page 1 was already translated cleanly before the scenario starts.
        diff.commitBaseline(makePageSample(1))

        val host = object : AutoTranslateHost<SimFrame, Int> {
            override fun isUserInteractingWithBall() = false
            override fun isOverlayShowing() = visiblePage != null
            override fun getContentBounds(frame: SimFrame) = PixelBox(0, 5, 64, 64)
            override fun getExcludedOverlayBoxes() = listOf(PixelBox(54, 26, 64, 36), PixelBox(0, 56, 64, 64))
            override fun extractSample(frame: SimFrame) = frame.sample
            override fun recycleFrame(frame: SimFrame) = Unit
            override suspend fun captureProbeFrame() = SimFrame(currentPage, makePageSample(currentPage))
            override suspend fun captureCleanFrame(): SimFrame {
                delay(120L)
                return SimFrame(currentPage, makePageSample(currentPage))
            }

            override suspend fun runOcrAndTranslate(
                frame: SimFrame,
                taskId: Long,
                generation: Long
            ): OverlayRenderPayload<Int> {
                ocrCount++
                translationCount++
                if (frame.page == 2 && blockPageTwo) {
                    lateResult.await()
                }
                val sig = AutoTranslateCoordinator.computeSignature(listOf("p:${frame.page}"))
                return OverlayRenderPayload(listOf(frame.page), sig, "offline")
            }

            override fun showOverlay(payload: OverlayRenderPayload<Int>) {
                draws++
                visiblePage = payload.items.single()
            }

            override fun hideOverlay() {
                if (visiblePage != null) hides++
                visiblePage = null
            }

            override fun setBusy(busy: Boolean) = Unit
            override fun notifyError(message: String, automatic: Boolean) = Unit
            override fun notifyEmpty(automatic: Boolean) = Unit
            override suspend fun awaitSettleDelay(millis: Long) = delay(millis)
        }

        val coordinator = AutoTranslateCoordinator(
            host = host,
            diffEngine = diff,
            diagnostics = diagnostics,
            stabilizeDelayMs = SmartIdleDelay.DEFAULT_MILLIS
        )

        return object : Driver {
            override val coordinator: AutoTranslateCoordinator<*, *> = coordinator
            override val visible: Int? get() = visiblePage
            override val hides: Int get() = hides
            override val draws: Int get() = draws
            override val ocrCount: Int get() = ocrCount
            override val translationCount: Int get() = translationCount
            override val events: List<String> get() = diagnostics.snapshot().map { it.kind }
            override val contentVersion: Long get() = coordinator.currentContentVersion()
            override var blockPageTwo: Boolean
                get() = blockPageTwo
                set(value) {
                    blockPageTwo = value
                }
            override val lateResult: CompletableDeferred<Unit> = lateResult

            override fun sample(
                page: Int,
                gray: IntArray,
                width: Int,
                height: Int,
                content: PixelBox,
                excluded: List<PixelBox>,
                scheduleFollowUp: Boolean
            ): Boolean {
                currentPage = page
                val fid = ++frameSeq
                val sample = GrayscaleSample(width, height, 64, gray)
                return coordinator.onFastProbeSample(
                    sample = sample,
                    contentBounds = content,
                    excludedBoxes = excluded,
                    frameId = fid,
                    capturedNanos = scope.testScheduler.currentTime * 1_000_000L,
                    scheduleFollowUp = scheduleFollowUp
                )
            }
        }
    }

    private interface Driver {
        val coordinator: AutoTranslateCoordinator<*, *>
        val visible: Int?
        val hides: Int
        val draws: Int
        val ocrCount: Int
        val translationCount: Int
        val events: List<String>
        val contentVersion: Long
        var blockPageTwo: Boolean
        val lateResult: CompletableDeferred<Unit>
        fun sample(page: Int, gray: IntArray, width: Int, height: Int,
                   content: PixelBox, excluded: List<PixelBox>, scheduleFollowUp: Boolean = true): Boolean
    }

    private inner class Harness(
        private val scope: TestScope,
        private val driver: Driver = createDriver(scope)
    ) : Driver by driver {
        private var idleJob: Job? = null

        init {
            assertEquals(1, visible)
            counts(0)
            assertEquals(1_500L, coordinator.currentSmartIdleDelayMs())
        }

        fun probe(page: Int, noisy: Boolean = false, scheduleFollowUp: Boolean = true): Boolean {
            val gray = IntArray(64 * 64) { index ->
                val x = index % 64
                val y = index / 64
                val chrome = y < 5 || (x >= 54 && y in 26..35) || y >= 56
                val widget = x in 2..4 && y in 10..12
                when {
                    chrome || widget -> if (noisy) 255 else 0
                    else -> (page * 97 + x * 7 + y * 13) and 255
                }
            }
            val changed = sample(page, gray, 64, 64, PixelBox(0, 5, 64, 64),
                listOf(PixelBox(54, 26, 64, 36), PixelBox(0, 56, 64, 64)), scheduleFollowUp)
            if (changed && scheduleFollowUp) {
                val ver = contentVersion
                idleJob?.cancel()
                idleJob = scope.launch { coordinator.onFastChangeSettleAndTranslate(ver) }
            }
            return changed
        }

        fun turn(page: Int) {
            assertTrue(probe(page))
            assertNull(visible)
            scope.runCurrent()
            assertTrue(coordinator.isIdleCountdownPending())
        }

        fun stop() {
            idleJob?.cancel()
            scope.runCurrent()
        }

        fun dismiss() {
            stop()
            coordinator.onUserDismiss()
            assertNull(visible)
            event(AutoTranslateCoordinator.EVT_USER_DISMISS)
        }

        fun tap() {
            idleJob?.cancel()
            scope.launch { coordinator.onManualTrigger() }
            scope.runCurrent()
        }

        fun counts(expected: Int) {
            assertEquals("full OCR", expected, ocrCount)
            assertEquals("translations", expected, translationCount)
        }

        fun event(name: String) = assertTrue("Missing event $name", name in events)
        fun triggered() = AutoTranslateCoordinator.EVT_IDLE_TRIGGERED in events
    }
}
