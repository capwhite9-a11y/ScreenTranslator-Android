package com.screentrans.app.service

import com.screentrans.app.model.PixelBox
import com.screentrans.app.ocr.FrameDiffEngine
import com.screentrans.app.ocr.FrameProbeResult
import com.screentrans.app.ocr.GrayscaleSample
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException

/**
 * 渲染到悬浮层的结构化结果（抽象模型，便于协调器在纯 JVM 下做完整回归测试）。
 */
data class OverlayRenderPayload<T>(
    val items: List<T>,
    val contentSignature: String,
    val engineLabel: String
)

/**
 * 协调器对外部宿主（Service 或单元测试替身）的最小依赖抽象。
 */
interface AutoTranslateHost<Frame, Item> {
    fun isUserInteractingWithBall(): Boolean
    fun isOverlayShowing(): Boolean
    fun getContentBounds(frame: Frame): PixelBox
    fun getExcludedOverlayBoxes(): List<PixelBox>
    fun extractSample(frame: Frame): GrayscaleSample
    fun recycleFrame(frame: Frame)

    /** 无侵入探测截屏：绝不隐藏悬浮球和译文层。 */
    suspend fun captureProbeFrame(): Frame?

    /** 干净内容截屏：先隐藏自有覆盖层并等待合成稳定，再采集纯净底图并恢复悬浮球。 */
    suspend fun captureCleanFrame(): Frame?

    suspend fun runOcrAndTranslate(frame: Frame, taskId: Long, generation: Long): OverlayRenderPayload<Item>?

    /** Always release uncommitted previews, including same-signature skips and cancellation. */
    fun onPipelineFinished(taskId: Long) {}
    fun showOverlay(payload: OverlayRenderPayload<Item>)
    fun hideOverlay()
    fun setBusy(busy: Boolean)
    fun notifyError(message: String, automatic: Boolean)
    fun notifyEmpty(automatic: Boolean)
    suspend fun awaitSettleDelay(millis: Long)
}

/**
 * P0 核心状态机协调器：
 * - 自动连翻探测阶段不隐藏译文层与悬浮球，且用合法内容区 + 自有覆盖层掩码过滤变化，静置 30 秒 0 闪烁；
 * - 真实翻页需经过稳定帧判定后再做一次干净抓帧；
 * - 单调 taskId + generation 防止过期异步结果覆盖新页面；
 * - 用户主动关闭译文后锁定当前基准帧，同一帧与迟到任务均不得重新打开译文；
 * - 相同结果签名跳过重绘；瞬时异常不清空已建立的基准帧，避免无限抖动重试。
 */
class AutoTranslateCoordinator<Frame, Item>(
    private val host: AutoTranslateHost<Frame, Item>,
    private val diffEngine: FrameDiffEngine = FrameDiffEngine(),
    val diagnostics: PipelineDiagnostics = PipelineDiagnostics(),
    private val changeThreshold: Double = FrameDiffEngine.DEFAULT_CHANGE_THRESHOLD,
    private val stabilityThreshold: Double = FrameDiffEngine.DEFAULT_STABILITY_THRESHOLD,
    private val stabilizeDelayMs: Long = DEFAULT_STABILIZE_DELAY_MS
) {
    private val taskSeq = AtomicLong(0L)
    private val contentVersion = AtomicLong(0L)
    private val geometryVersion = AtomicLong(0L)
    private val latestFrameId = AtomicLong(0L)

    @Volatile
    private var dismissedCurrentPage = false

    @Volatile
    private var leftTargetAppSuppressed = false

    @Volatile
    private var idleDelayMs: Long = stabilizeDelayMs.coerceAtLeast(100L)

    // Serialize short state transitions and overlay commits only. No suspension or OCR under this lock.
    private val stateLock = Any()
    private var lastCommittedSignature: String? = null
    private var lastAutoError: String? = null
    private var activeTaskId = 0L
    private var pendingChange: PageChange? = null
    private var pendingClearCallback: Version? = null
    private var dismissedProbe: Probe? = null
    private var settlingVersion: Long? = null
    private var manualRequest: ManualRequest? = null

    internal class ManualRequest(val generation: Long, val taskId: Long) {
        var captured = false
    }

    private data class Version(val content: Long, val geometry: Long, val frame: Long)
    private data class Probe(val sample: GrayscaleSample, val bounds: PixelBox, val excluded: List<PixelBox>)
    private data class PageChange(
        val version: Version,
        val probe: Probe,
        val fast: Boolean,
        val previousDismissed: Boolean
    )

    fun currentGeneration(): Long = contentVersion.get()
    fun currentContentVersion(): Long = contentVersion.get()
    fun currentGeometryVersion(): Long = geometryVersion.get()
    fun currentFrameId(): Long = latestFrameId.get()
    fun isCurrentPageDismissed(): Boolean = dismissedCurrentPage
    fun isLeftTargetAppSuppressed(): Boolean = leftTargetAppSuppressed

    fun setSmartIdleDelayMs(millis: Long) {
        idleDelayMs = millis.coerceAtLeast(100L)
    }

    fun currentSmartIdleDelayMs(): Long = idleDelayMs
    fun isIdleCountdownPending(): Boolean = synchronized(stateLock) { pendingChange != null }

    internal fun invalidatePendingWork(reason: String): Long = synchronized(stateLock) {
        pendingChange?.let { record(EVT_IDLE_COUNTDOWN_CANCELLED, it.version, reason) }
        pendingChange = null
        diffEngine.clearPendingProbe()
        contentVersion.incrementAndGet()
    }

    fun isTaskValid(contentVersion: Long, geometryVersion: Long = currentGeometryVersion()): Boolean =
        contentVersion == this.contentVersion.get() && geometryVersion == this.geometryVersion.get() &&
            !dismissedCurrentPage && !leftTargetAppSuppressed

    private fun version() = Version(currentContentVersion(), currentGeometryVersion(), currentFrameId())

    private fun record(
        kind: String,
        version: Version,
        reason: String,
        taskId: Long = 0L,
        mad: Double? = null,
        blockCount: Int? = null,
        overlayVisible: Boolean = host.isOverlayShowing()
    ) {
        diagnostics.record(
            kind = kind, taskId = taskId, generation = version.content, reason = reason,
            mad = mad, blockCount = blockCount, overlayVisible = overlayVisible,
            contentVersion = version.content, frameId = version.frame, geometryVersion = version.geometry
        )
    }

    private fun validate(expected: Version, reason: String, taskId: Long = 0L): Boolean {
        if (isTaskValid(expected.content, expected.geometry)) return true
        record(EVT_COMMIT_REJECTED, expected, reason, taskId)
        return false
    }

    fun onUserDismiss() {
        synchronized(stateLock) {
            contentVersion.incrementAndGet()
            dismissedCurrentPage = true
            lastCommittedSignature = null
            // A dismissal during settling belongs to the candidate, even before clean capture.
            dismissedProbe = pendingChange?.probe ?: dismissedProbe
            pendingChange?.let { record(EVT_IDLE_COUNTDOWN_CANCELLED, it.version, "user_dismissed") }
            pendingChange = null
            diffEngine.clearPendingProbe()
            val visible = host.isOverlayShowing()
            host.hideOverlay()
            if (visible) record(EVT_CLEAR_REQUESTED, version(), "user_dismissed", activeTaskId, overlayVisible = false)
            record(EVT_USER_DISMISS, version(), "user_dismissed", activeTaskId, overlayVisible = false)
        }
    }

    /**
     * 离开目标阅读器（Home / 最近任务 / 切到其他 App / 失去窗口焦点）：
     * - 立即递增 contentVersion 与 geometryVersion，使所有在途任务和「返回原位覆盖」校验失效；
     * - 取消智能停留倒计时，立即撤下旧译文与修复补丁；
     * - 抑制自动翻译，避免把桌面/最近任务/其他 App 当作新漫画页启动翻译；
     * - 完全幂等：重复调用或与延迟回调竞态均安全。
     */
    fun onLeftTargetApp(reason: String = "left_target_app") {
        synchronized(stateLock) {
            val wasVisible = host.isOverlayShowing()
            val hadPending = pendingChange != null
            if (leftTargetAppSuppressed && !wasVisible && !hadPending) {
                host.hideOverlay()
                return
            }
            geometryVersion.incrementAndGet()
            contentVersion.incrementAndGet()
            dismissedCurrentPage = true
            leftTargetAppSuppressed = true
            lastCommittedSignature = null
            lastAutoError = null
            pendingChange?.let { record(EVT_IDLE_COUNTDOWN_CANCELLED, it.version, reason) }
            pendingChange = null
            dismissedProbe = null
            diffEngine.reset()
            val current = version()
            record(EVT_VERSION_INVALIDATED, current, reason, activeTaskId, overlayVisible = false)
            record(EVT_LEFT_TARGET_APP, current, reason, activeTaskId, overlayVisible = false)
            host.hideOverlay()
            if (wasVisible) {
                record(EVT_CLEAR_REQUESTED, current, reason, activeTaskId, overlayVisible = false)
            }
            record(EVT_OVERLAY_HIDE, current, reason, activeTaskId, overlayVisible = false)
        }
    }

    fun onWindowFocusLost(reason: String = "window_focus_lost") {
        onLeftTargetApp(reason)
    }

    fun onConfigChanged(clearOverlay: Boolean) {
        synchronized(stateLock) {
            leftTargetAppSuppressed = false
            resetPage()
            if (clearOverlay) {
                host.hideOverlay()
                record(EVT_OVERLAY_HIDE, version(), "config_changed", overlayVisible = false)
            }
        }
    }

    private fun resetPage() {
        contentVersion.incrementAndGet()
        dismissedCurrentPage = false
        lastCommittedSignature = null
        lastAutoError = null
        pendingChange = null
        dismissedProbe = null
        diffEngine.reset()
    }

    fun onEnvironmentChanged(reason: String = "environment_changed") {
        synchronized(stateLock) {
            geometryVersion.incrementAndGet()
            resetPage()
            if (leftTargetAppSuppressed) {
                // Keep launcher auto-translate suppressed if rotation happens after leaving the reader.
                dismissedCurrentPage = true
            }
            val current = version()
            val visible = host.isOverlayShowing()
            record(EVT_VERSION_INVALIDATED, current, reason, activeTaskId)
            // Also clear any layout temporarily hidden for a clean capture.
            host.hideOverlay()
            if (visible) record(EVT_CLEAR_REQUESTED, current, reason, activeTaskId, overlayVisible = false)
            record(EVT_OVERLAY_HIDE, current, reason, activeTaskId, overlayVisible = false)
        }
    }

    fun notifyClearRendered(
        contentVersion: Long = currentContentVersion(),
        frameId: Long = currentFrameId(),
        geometryVersion: Long = currentGeometryVersion()
    ) {
        synchronized(stateLock) {
            val trigger = Version(contentVersion, geometryVersion, frameId)
            if (trigger != pendingClearCallback || trigger != version()) return
            pendingClearCallback = null
            if (host.isOverlayShowing()) return
            record(EVT_CLEAR_FRAME_CALLBACK, trigger, "clear_frame_callback", overlayVisible = false)
        }
    }

    /** Call from a thread on which the host can read and update its overlay. */
    fun onFastProbeSample(
        sample: GrayscaleSample,
        contentBounds: PixelBox,
        excludedBoxes: List<PixelBox>,
        frameId: Long = 0L,
        capturedNanos: Long = System.nanoTime(),
        scheduleFollowUp: Boolean = true
    ): Boolean = synchronized(stateLock) {
        if (leftTargetAppSuppressed || host.isUserInteractingWithBall()) {
            return false
        }
        if (frameId > 0 && frameId <= currentFrameId()) return false
        val manual = manualRequest?.takeIf { it.generation == currentContentVersion() }
        if (manual != null && !host.isOverlayShowing()) {
            // 排队或抓帧时还没有本次基准。抓帧后只让正文的大幅变化打断首译，
            // 忽略共享胶囊、局部动画与轻微抖动。已有译文仍按原阈值立即清层。
            if (!manual.captured) return false
            val core = computeCoreReadingBounds(sample.width, sample.height, contentBounds)
            val coreDiff = diffEngine.probeAgainstBaseline(sample, core, excludedBoxes, changeThreshold)
            if (!coreDiff.changed || coreDiff.mad < changeThreshold * 2) return false
        }
        val probe = Probe(sample, contentBounds, excludedBoxes)
        // During settling the clean baseline is still the previous page. Repeated samples of
        // the candidate must not restart the delay. A return to the clean baseline still changes it.
        val previous = pendingChange?.probe
        // A manual clear removes the baseline. Ignore queued frames until the next capture.
        if (!scheduleFollowUp && previous == null && dismissedProbe == null && !diffEngine.hasBaseline()) return false
        val result = if (previous != null) compare(previous, probe) else probeForChange(probe)
        if (!result.changed) return false
        latestFrameId.set(frameId)
        beginChange(probe, result, capturedNanos, scheduleFollowUp)
        true
    }

    private fun compare(previous: Probe, probe: Probe): FrameProbeResult = diffEngine.probeAgainst(
        previous.sample, probe.sample, probe.bounds, previous.excluded + probe.excluded, changeThreshold
    )

    private fun probeForChange(probe: Probe): FrameProbeResult {
        dismissedProbe?.let { return compare(it, probe) }
        if (diffEngine.hasBaseline()) {
            return diffEngine.probeAgainstBaseline(probe.sample, probe.bounds, probe.excluded, changeThreshold)
        }
        if (dismissedCurrentPage) {
            // Dismissal preceded even the first sample. Anchor it without triggering OCR.
            dismissedProbe = probe
            return FrameProbeResult(false, 0.0, 0.0, "dismissed_without_baseline")
        }
        return FrameProbeResult(true, 1.0, 1.0, "initial_idle_candidate")
    }

    private fun beginChange(
        probe: Probe,
        result: FrameProbeResult,
        capturedNanos: Long?,
        scheduleFollowUp: Boolean = true
    ): PageChange {
        val fast = capturedNanos != null
        contentVersion.incrementAndGet()
        val current = version()
        val wasDismissed = pendingChange?.previousDismissed ?: dismissedCurrentPage
        val change = PageChange(current, probe, fast, wasDismissed)
        pendingChange?.let { record(EVT_IDLE_COUNTDOWN_RESET, it.version, "page_changed") }
        pendingChange = change.takeIf { scheduleFollowUp }
        if (!scheduleFollowUp) {
            dismissedProbe = null
            diffEngine.reset()
        }
        dismissedCurrentPage = false
        lastCommittedSignature = null
        val visible = host.isOverlayShowing()
        if (capturedNanos != null) {
            diagnostics.record(
                kind = EVT_FRAME_FIRST_CHANGED, generation = current.content,
                contentVersion = current.content, frameId = current.frame, geometryVersion = current.geometry,
                mad = result.mad, reason = result.reason, monotonicNanos = capturedNanos, overlayVisible = visible
            )
            diagnostics.record(
                kind = EVT_FAST_CHANGE_DETECTED, generation = current.content,
                contentVersion = current.content, frameId = current.frame, geometryVersion = current.geometry,
                mad = result.mad, reason = result.reason, overlayVisible = visible
            )
            record(EVT_VERSION_INVALIDATED, current, "fast_page_change")
        } else {
            record(EVT_PROBE_CHANGE, current, result.reason, mad = result.mad)
        }
        pendingClearCallback = current.takeIf { visible }
        if (visible) {
            val reason = if (fast) "fast_invalidation" else "scroll_or_page_change"
            record(EVT_CLEAR_REQUESTED, current, reason, overlayVisible = true)
            host.hideOverlay()
            record(EVT_OVERLAY_HIDE, current, reason, overlayVisible = false)
        } else if (fast) {
            // Clean capture can temporarily hide retained content. Invalidate it without timing a clear.
            host.hideOverlay()
        }
        if (!scheduleFollowUp) return change
        diffEngine.clearPendingProbe()
        diffEngine.evaluateStability(probe.sample, probe.bounds, probe.excluded, stabilityThreshold)
        return change
    }

    private suspend fun captureProbe(): Probe? {
        val frame = host.captureProbeFrame() ?: return null
        return try {
            Probe(host.extractSample(frame), host.getContentBounds(frame), host.getExcludedOverlayBoxes())
        } finally {
            host.recycleFrame(frame)
        }
    }

    suspend fun onAutoTick() {
        val start: Version
        val pending: PageChange?
        val initial: Boolean
        synchronized(stateLock) {
            if (leftTargetAppSuppressed) {
                record(EVT_PROBE_SKIP, version(), "left_target_app_suppressed")
                return
            }
            if (host.isUserInteractingWithBall()) {
                record(EVT_PROBE_SKIP, version(), "ball_interacting")
                return
            }
            val manual = manualRequest?.takeIf { it.generation == currentContentVersion() }
            if (manual != null && (!manual.captured || !host.isOverlayShowing())) return
            pending = pendingChange
            // Preserve immediate legacy startup. Smart Idle presets start at 500 ms.
            initial = pending == null && !dismissedCurrentPage && !diffEngine.hasBaseline() && idleDelayMs < 500L
            if (initial) contentVersion.incrementAndGet()
            start = version()
        }
        if (initial) {
            executeCleanPipeline(true, "initial_auto_baseline", start)
            return
        }
        if (pending != null) {
            settleAndTranslate(pending)
            return
        }

        val probe = captureProbe()
        val change = synchronized(stateLock) {
            // Dismissed pages still need passive probes to discover a different page.
            // A dismissal during capture advances the version and rejects this probe.
            if (start.content != currentContentVersion() || start.geometry != currentGeometryVersion()) {
                record(EVT_COMMIT_REJECTED, start, "generation_changed_during_probe")
                return
            }
            if (probe == null || host.isUserInteractingWithBall()) {
                record(EVT_PROBE_SKIP, start, if (probe == null) "probe_capture_null" else "ball_interacting")
                return
            }
            val result = probeForChange(probe)
            if (!result.changed) {
                record(EVT_PROBE_SKIP, start, result.reason, mad = result.mad)
                return
            }
            beginChange(probe, result, capturedNanos = null)
        }
        settleAndTranslate(change)
    }

    suspend fun onFastChangeSettleAndTranslate(triggerContentVersion: Long) {
        val change = synchronized(stateLock) {
            pendingChange?.takeIf { it.fast && it.version.content == triggerContentVersion }
        } ?: return
        settleAndTranslate(change)
    }

    private suspend fun settleAndTranslate(change: PageChange) {
        val expected = change.version
        synchronized(stateLock) {
            if (pendingChange !== change || settlingVersion == expected.content ||
                !isTaskValid(expected.content, expected.geometry) || host.isUserInteractingWithBall()
            ) return
            settlingVersion = expected.content
        }
        try {
            val waitMs = idleDelayMs
            val confirmAttempts = if (change.fast && waitMs < 500L) 2 else 1
            var previous = change.probe
            repeat(confirmAttempts) { attempt ->
                record(EVT_IDLE_COUNTDOWN_START, expected, "await_stability")
                try {
                    host.awaitSettleDelay(waitMs)
                } catch (_: CancellationException) {
                    record(EVT_IDLE_COUNTDOWN_CANCELLED, expected, "delay_cancelled")
                    return
                }
                if (!validate(expected, "generation_changed_during_stabilize") || host.isUserInteractingWithBall()) {
                    record(EVT_IDLE_COUNTDOWN_CANCELLED, expected, "interrupted_during_delay")
                    return
                }
                val confirm = captureProbe()
                val canTranslate = synchronized(stateLock) {
                    if (!validate(expected, "generation_changed_during_stabilize") ||
                        host.isUserInteractingWithBall()
                    ) {
                        record(EVT_IDLE_COUNTDOWN_CANCELLED, expected, "interrupted_during_confirm")
                        return
                    }
                    if (confirm == null) {
                        record(EVT_PROBE_SKIP, expected, "confirm_capture_null")
                        return
                    }
                    val result = probeForChange(confirm)
                    if (result.reason == "insufficient_unmasked_area") {
                        record(EVT_PROBE_SKIP, expected, result.reason, mad = result.mad)
                        return
                    }
                    if (!result.changed && (change.previousDismissed || !change.fast)) {
                        pendingChange = null
                        dismissedCurrentPage = change.previousDismissed
                        diffEngine.clearPendingProbe()
                        record(EVT_PROBE_SKIP, expected, "transient_change_reverted", mad = result.mad)
                        return
                    }
                    // Either sample can contain an overlay. Compare the same unmasked area in both.
                    val stability = diffEngine.evaluateStability(
                        confirm.sample, confirm.bounds, previous.excluded + confirm.excluded, stabilityThreshold
                    )
                    previous = confirm
                    if (!stability.changed) {
                        record(EVT_PROBE_STABILIZING, expected, stability.reason, mad = stability.mad)
                        if (!change.fast && waitMs < 500L) {
                            pendingChange = null
                            dismissedCurrentPage = change.previousDismissed
                        } else if (attempt == confirmAttempts - 1) {
                            // Retain the latest sample and retry on the next periodic tick.
                            pendingChange = change.copy(probe = confirm)
                        }
                    }
                    if (stability.changed) record(EVT_IDLE_TRIGGERED, expected, "stable_page")
                    stability.changed
                }
                if (canTranslate) {
                    val reason = if (change.fast) "fast_path_stable_page_change" else "stable_page_change"
                    executeCleanPipeline(true, reason, expected)
                    return
                }
            }
        } finally {
            synchronized(stateLock) {
                if (settlingVersion == expected.content) settlingVersion = null
            }
        }
    }

    // 点击时就换代并占有忙态。即使上一帧仍在释放位图，也不能提交旧结果或关闭新忙态。
    internal fun prepareManualTrigger(): ManualRequest = synchronized(stateLock) {
        pendingChange?.let { record(EVT_IDLE_COUNTDOWN_CANCELLED, it.version, "manual_override") }
        val request = ManualRequest(contentVersion.incrementAndGet(), taskSeq.incrementAndGet())
        manualRequest = request
        activeTaskId = request.taskId
        dismissedCurrentPage = false
        leftTargetAppSuppressed = false
        pendingChange = null
        dismissedProbe = null
        diffEngine.clearPendingProbe()
        host.setBusy(true)
        request
    }

    internal fun finishManualTrigger(request: ManualRequest) {
        synchronized(stateLock) {
            if (manualRequest !== request) return
            manualRequest = null
            if (activeTaskId == request.taskId) {
                activeTaskId = 0L
                host.setBusy(false)
            }
        }
    }

    suspend fun onManualTrigger() {
        val request = prepareManualTrigger()
        try {
            runManualTrigger(request)
        } finally {
            finishManualTrigger(request)
        }
    }

    internal suspend fun runManualTrigger(request: ManualRequest) {
        val expected = synchronized(stateLock) {
            if (manualRequest !== request || request.generation != currentContentVersion()) return
            version()
        }
        executeCleanPipeline(false, "manual_tap", expected)
    }

    private suspend fun executeCleanPipeline(automatic: Boolean, triggerReason: String, expected: Version) {
        val taskId = synchronized(stateLock) {
            if (!validate(expected, "stale_before_clean_capture")) return
            if (automatic && host.isUserInteractingWithBall()) return
            if (automatic) {
                activeTaskId = taskSeq.incrementAndGet()
                host.setBusy(true)
            }
            val id = activeTaskId
            record(EVT_CLEAN_CAPTURE_START, expected, triggerReason, id)
            id
        }
        try {
            val cleanFrame = host.captureCleanFrame()
            if (cleanFrame == null) {
                synchronized(stateLock) {
                    if (validate(expected, "stale_after_clean_capture", taskId)) {
                        reportError(CAPTURE_FAILED, automatic, taskId, expected)
                    }
                }
                return
            }

            val payload = try {
                if (!validate(expected, "stale_after_clean_capture", taskId)) return
                val cleanSample = host.extractSample(cleanFrame)
                val cleanBounds = host.getContentBounds(cleanFrame)
                synchronized(stateLock) {
                    if (!validate(expected, "stale_after_clean_capture", taskId)) return
                    if (diffEngine.hasBaseline() && host.isOverlayShowing() && diffEngine.probeAgainstBaseline(
                            cleanSample, cleanBounds, emptyList(), changeThreshold
                        ).changed
                    ) {
                        // A turn during clean capture can be visible here before fast callbacks resume.
                        host.hideOverlay()
                        lastCommittedSignature = null
                        record(EVT_OVERLAY_HIDE, expected, "clean_capture_page_change", taskId, overlayVisible = false)
                    }
                    diffEngine.commitBaseline(cleanSample)
                    if (!automatic) manualRequest?.captured = true
                    pendingChange = null
                    dismissedProbe = null
                }
                host.runOcrAndTranslate(cleanFrame, taskId, expected.content)
            } finally {
                host.recycleFrame(cleanFrame)
            }

            // Cache hits and delayed results take the same checked commit path.
            synchronized(stateLock) {
                val rejectReason = when {
                    leftTargetAppSuppressed -> "left_target_app"
                    dismissedCurrentPage -> "user_dismissed_in_flight"
                    else -> "stale_generation"
                }
                if (!validate(expected, rejectReason, taskId)) return
                commitPayload(payload, automatic, triggerReason, taskId, expected)
            }
        } catch (cancelled: CancellationException) {
            record(EVT_TASK_CANCELLED, expected, "cancelled", taskId)
            throw cancelled
        } catch (error: Exception) {
            synchronized(stateLock) {
                if (validate(expected, "stale_pipeline_failure", taskId)) {
                    reportError(error.message ?: "识别或翻译失败，请稍后重试", automatic, taskId, expected)
                }
            }
        } finally {
            host.onPipelineFinished(taskId)
            synchronized(stateLock) {
                if (automatic && activeTaskId == taskId) {
                    activeTaskId = 0L
                    host.setBusy(false)
                }
            }
        }
    }

    private fun commitPayload(
        payload: OverlayRenderPayload<Item>?,
        automatic: Boolean,
        triggerReason: String,
        taskId: Long,
        expected: Version
    ) {
        if (payload == null || payload.items.isEmpty()) {
            if (host.isOverlayShowing()) {
                host.hideOverlay()
                record(EVT_OVERLAY_HIDE, expected, "empty_ocr_result", taskId, blockCount = 0, overlayVisible = false)
            }
            lastCommittedSignature = null
            lastAutoError = null
            host.notifyEmpty(automatic)
            return
        }

        if (payload.contentSignature == lastCommittedSignature && host.isOverlayShowing()) {
            record(EVT_OVERLAY_SKIP_SAME, expected, "identical_result", taskId, blockCount = payload.items.size)
            lastAutoError = null
            return
        }

        host.showOverlay(payload)
        lastCommittedSignature = payload.contentSignature
        lastAutoError = null
        record(EVT_OVERLAY_SHOW, expected, triggerReason, taskId, blockCount = payload.items.size, overlayVisible = true)
    }

    private fun reportError(message: String, automatic: Boolean, taskId: Long, expected: Version) {
        record(EVT_PIPELINE_ERROR, expected, if (automatic) "auto_error" else "manual_error", taskId)
        if (!automatic || lastAutoError != message) host.notifyError(message, automatic)
        if (automatic) lastAutoError = message
    }

    companion object {
        internal const val CAPTURE_FAILED = "截屏失败，请稍后重试"
        const val DEFAULT_STABILIZE_DELAY_MS = 350L
        const val DEFAULT_SMART_IDLE_DELAY_MS = 1_500L
        const val EVT_IDLE_COUNTDOWN_START = "IDLE_COUNTDOWN_START"
        const val EVT_IDLE_COUNTDOWN_RESET = "IDLE_COUNTDOWN_RESET"
        const val EVT_IDLE_COUNTDOWN_CANCELLED = "IDLE_COUNTDOWN_CANCELLED"
        const val EVT_IDLE_TRIGGERED = "IDLE_TRIGGERED"

        const val EVT_PROBE_SKIP = "PROBE_SKIP"
        const val EVT_PROBE_CHANGE = "PROBE_CHANGE"
        const val EVT_PROBE_STABILIZING = "PROBE_STABILIZING"
        const val EVT_CLEAN_CAPTURE_START = "CLEAN_CAPTURE_START"
        const val EVT_OVERLAY_SHOW = "OVERLAY_SHOW"
        const val EVT_OVERLAY_HIDE = "OVERLAY_HIDE"
        const val EVT_OVERLAY_SKIP_SAME = "OVERLAY_SKIP_SAME"
        const val EVT_COMMIT_REJECTED = "COMMIT_REJECTED_STALE"
        const val EVT_USER_DISMISS = "USER_DISMISS"
        const val EVT_LEFT_TARGET_APP = "LEFT_TARGET_APP"
        const val EVT_TASK_CANCELLED = "TASK_CANCELLED"
        const val EVT_PIPELINE_ERROR = "PIPELINE_ERROR"
        const val EVT_FRAME_FIRST_CHANGED = "FRAME_FIRST_CHANGED"
        const val EVT_FAST_CHANGE_DETECTED = "FAST_CHANGE_DETECTED"
        const val EVT_VERSION_INVALIDATED = "VERSION_INVALIDATED"
        const val EVT_CLEAR_REQUESTED = "CLEAR_REQUESTED"
        const val EVT_CLEAR_FRAME_CALLBACK = "CLEAR_FRAME_CALLBACK"

        /**
         * 为渲染结果计算单向 SHA-256 指纹（不保存、不打印明文内容）。
         */
        fun computeSignature(parts: Iterable<String>): String {
            val md = MessageDigest.getInstance("SHA-256")
            for (part in parts) {
                md.update(part.toByteArray(Charsets.UTF_8))
                md.update(0)
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
