package com.screentrans.app.service

import com.screentrans.app.model.PixelBox
import com.screentrans.app.ocr.FrameDiffEngine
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
    @Volatile
    private var generation: Long = 0L
    @Volatile
    private var dismissedCurrentPage: Boolean = false
    private var lastCommittedSignature: String? = null
    private var lastAutoError: String? = null
    @Volatile
    private var activeTaskId: Long = 0L

    fun currentGeneration(): Long = generation

    fun isCurrentPageDismissed(): Boolean = dismissedCurrentPage

    /**
     * 用户主动点击关闭译文：
     * 立即递增代际号使在途任务全部作废，并锁定当前基准帧避免同一静态页再次弹窗。
     */
    fun onUserDismiss() {
        generation++
        dismissedCurrentPage = true
        lastCommittedSignature = null
        diffEngine.clearPendingProbe()
        host.hideOverlay()
        diagnostics.record(
            kind = EVT_USER_DISMISS,
            taskId = activeTaskId,
            generation = generation,
            reason = "user_dismissed",
            overlayVisible = false
        )
    }

    /**
     * 语系/语言/API 配置变更时重置状态与基准。
     */
    fun onConfigChanged(clearOverlay: Boolean) {
        generation++
        dismissedCurrentPage = false
        lastCommittedSignature = null
        lastAutoError = null
        diffEngine.reset()
        if (clearOverlay) {
            host.hideOverlay()
            diagnostics.record(
                kind = EVT_OVERLAY_HIDE,
                generation = generation,
                reason = "config_changed",
                overlayVisible = false
            )
        }
    }

    /**
     * 屏幕旋转、窗口尺寸变化、显示模式切换或捕获失效时，立即作废在途任务、重置基准并撤下旧补丁。
     */
    fun onEnvironmentChanged(reason: String = "environment_changed") {
        generation++
        dismissedCurrentPage = false
        lastCommittedSignature = null
        lastAutoError = null
        diffEngine.reset()
        host.hideOverlay()
        diagnostics.record(
            kind = EVT_OVERLAY_HIDE,
            taskId = activeTaskId,
            generation = generation,
            reason = reason,
            overlayVisible = false
        )
    }

    /**
     * 自动连翻定时 tick：先无侵入探测，不隐藏任何悬浮窗；仅当确认真实且稳定的内容变化时才进入干净抓帧。
     */
    suspend fun onAutoTick() {
        if (host.isUserInteractingWithBall()) {
            diagnostics.record(
                kind = EVT_PROBE_SKIP,
                generation = generation,
                reason = "ball_interacting",
                overlayVisible = host.isOverlayShowing()
            )
            return
        }

        // 首次尚无基准（且用户未主动关闭）：直接跑一次干净采集建立基准。
        if (!diffEngine.hasBaseline()) {
            if (dismissedCurrentPage) {
                diagnostics.record(
                    kind = EVT_PROBE_SKIP,
                    generation = generation,
                    reason = "dismissed_without_baseline",
                    overlayVisible = host.isOverlayShowing()
                )
                return
            }
            executeCleanPipeline(automatic = true, triggerReason = "initial_auto_baseline")
            return
        }

        val probeGen = generation
        val probeFrame = host.captureProbeFrame()
        if (probeFrame == null) {
            diagnostics.record(
                kind = EVT_PROBE_SKIP,
                generation = probeGen,
                reason = "probe_capture_null",
                overlayVisible = host.isOverlayShowing()
            )
            return
        }

        val contentBounds: PixelBox
        val excluded: List<PixelBox>
        val sample: GrayscaleSample
        try {
            contentBounds = host.getContentBounds(probeFrame)
            excluded = host.getExcludedOverlayBoxes()
            sample = host.extractSample(probeFrame)
        } finally {
            host.recycleFrame(probeFrame)
        }

        if (probeGen != generation) {
            diagnostics.record(
                kind = EVT_COMMIT_REJECTED,
                generation = probeGen,
                reason = "generation_changed_during_probe",
                overlayVisible = host.isOverlayShowing()
            )
            return
        }

        val probeResult = diffEngine.probeAgainstBaseline(
            sample = sample,
            contentBounds = contentBounds,
            excludedBoxes = excluded,
            changeThreshold = changeThreshold
        )
        if (!probeResult.changed) {
            diagnostics.record(
                kind = EVT_PROBE_SKIP,
                generation = probeGen,
                reason = probeResult.reason,
                mad = probeResult.mad,
                overlayVisible = host.isOverlayShowing()
            )
            return
        }

        // 页面开始滚动或翻页：递增代际作废旧页在途任务，并立刻撤下旧嵌字补丁防止滚动残影。
        val activeProbeGen = ++generation
        diagnostics.record(
            kind = EVT_PROBE_CHANGE,
            generation = activeProbeGen,
            reason = probeResult.reason,
            mad = probeResult.mad,
            overlayVisible = host.isOverlayShowing()
        )
        if (host.isOverlayShowing()) {
            lastCommittedSignature = null
            host.hideOverlay()
            diagnostics.record(
                kind = EVT_OVERLAY_HIDE,
                generation = activeProbeGen,
                reason = "scroll_or_page_change",
                overlayVisible = false
            )
        }

        // 真实变化发生：先做一次短延迟稳定判定，避免翻页/滚动半途误触发和反复重绘。
        diffEngine.evaluateStability(sample, contentBounds, excluded, stabilityThreshold)
        host.awaitSettleDelay(stabilizeDelayMs)
        if (activeProbeGen != generation) {
            diagnostics.record(
                kind = EVT_COMMIT_REJECTED,
                generation = activeProbeGen,
                reason = "generation_changed_during_stabilize",
                overlayVisible = host.isOverlayShowing()
            )
            return
        }

        val confirmFrame = host.captureProbeFrame()
        if (confirmFrame == null) {
            diffEngine.clearPendingProbe()
            diagnostics.record(
                kind = EVT_PROBE_SKIP,
                generation = activeProbeGen,
                reason = "confirm_capture_null",
                overlayVisible = host.isOverlayShowing()
            )
            return
        }
        val confirmSample: GrayscaleSample
        val confirmBounds: PixelBox
        val confirmExcluded: List<PixelBox>
        try {
            confirmBounds = host.getContentBounds(confirmFrame)
            confirmExcluded = host.getExcludedOverlayBoxes()
            confirmSample = host.extractSample(confirmFrame)
        } finally {
            host.recycleFrame(confirmFrame)
        }

        if (activeProbeGen != generation) {
            diffEngine.clearPendingProbe()
            diagnostics.record(
                kind = EVT_COMMIT_REJECTED,
                generation = activeProbeGen,
                reason = "generation_changed_during_stabilize",
                overlayVisible = host.isOverlayShowing()
            )
            return
        }

        // 再次确认相对旧基准仍存在变化（过滤一闪而过的弹窗或抖动）
        val stillChanged = diffEngine.probeAgainstBaseline(
            sample = confirmSample,
            contentBounds = confirmBounds,
            excludedBoxes = confirmExcluded,
            changeThreshold = changeThreshold
        )
        if (!stillChanged.changed) {
            diffEngine.clearPendingProbe()
            diagnostics.record(
                kind = EVT_PROBE_SKIP,
                generation = activeProbeGen,
                reason = "transient_change_reverted",
                mad = stillChanged.mad,
                overlayVisible = host.isOverlayShowing()
            )
            return
        }

        // 合并撤下前后的覆盖层掩码，避免刚撤下旧补丁导致的局部像素差异误判为仍在滚动。
        val stabilityExcluded = if (excluded.isEmpty()) confirmExcluded else confirmExcluded + excluded
        val stability = diffEngine.evaluateStability(
            sample = confirmSample,
            contentBounds = confirmBounds,
            excludedBoxes = stabilityExcluded,
            stabilityThreshold = stabilityThreshold
        )
        if (!stability.changed) {
            diagnostics.record(
                kind = EVT_PROBE_STABILIZING,
                generation = activeProbeGen,
                reason = stability.reason,
                mad = stability.mad,
                overlayVisible = host.isOverlayShowing()
            )
            return
        }

        // 确认是新页面且已稳定：解除旧页 dismiss 锁定，执行一次干净采集与翻译。
        dismissedCurrentPage = false
        executeCleanPipeline(automatic = true, triggerReason = "stable_page_change")
    }

    /**
     * 用户手动轻点悬浮球：强制解除当前页关闭状态，递增代际号并执行干净抓帧翻译。
     */
    suspend fun onManualTrigger() {
        dismissedCurrentPage = false
        executeCleanPipeline(automatic = false, triggerReason = "manual_tap")
    }

    private suspend fun executeCleanPipeline(automatic: Boolean, triggerReason: String) {
        val taskId = taskSeq.incrementAndGet()
        val myGen = ++generation
        activeTaskId = taskId
        val hadVisibleOverlay = host.isOverlayShowing()

        diagnostics.record(
            kind = EVT_CLEAN_CAPTURE_START,
            taskId = taskId,
            generation = myGen,
            reason = triggerReason,
            overlayVisible = hadVisibleOverlay
        )

        var cleanCommitted = false
        try {
            host.setBusy(true)
            val cleanFrame = host.captureCleanFrame()
            if (cleanFrame == null) {
                reportError("截屏失败，请稍后重试", automatic, taskId, myGen)
                return
            }

            val payload = try {
                val cleanSample = host.extractSample(cleanFrame)
                // 在途代际已被更新（例如用户此时点击了关闭或再次手动触发），直接丢弃过期任务
                if (myGen != generation || dismissedCurrentPage) {
                    diagnostics.record(
                        kind = EVT_COMMIT_REJECTED,
                        taskId = taskId,
                        generation = myGen,
                        reason = "stale_after_clean_capture",
                        overlayVisible = host.isOverlayShowing()
                    )
                    return
                }
                diffEngine.commitBaseline(cleanSample)
                cleanCommitted = true
                host.runOcrAndTranslate(cleanFrame, taskId, myGen)
            } finally {
                host.recycleFrame(cleanFrame)
            }

            // 过期任务或用户已主动关闭译文，严禁提交结果或重新打开悬浮层！
            if (myGen != generation || dismissedCurrentPage) {
                diagnostics.record(
                    kind = EVT_COMMIT_REJECTED,
                    taskId = taskId,
                    generation = myGen,
                    reason = if (dismissedCurrentPage) "user_dismissed_in_flight" else "stale_generation",
                    overlayVisible = host.isOverlayShowing()
                )
                return
            }

            if (payload == null || payload.items.isEmpty()) {
                if (host.isOverlayShowing()) {
                    host.hideOverlay()
                    diagnostics.record(
                        kind = EVT_OVERLAY_HIDE,
                        taskId = taskId,
                        generation = myGen,
                        reason = "empty_ocr_result",
                        blockCount = 0,
                        overlayVisible = false
                    )
                }
                lastCommittedSignature = null
                lastAutoError = null
                host.notifyEmpty(automatic)
                return
            }

            if (payload.contentSignature == lastCommittedSignature && host.isOverlayShowing()) {
                diagnostics.record(
                    kind = EVT_OVERLAY_SKIP_SAME,
                    taskId = taskId,
                    generation = myGen,
                    reason = "identical_result",
                    blockCount = payload.items.size,
                    overlayVisible = true
                )
                lastAutoError = null
                return
            }

            host.showOverlay(payload)
            lastCommittedSignature = payload.contentSignature
            lastAutoError = null
            diagnostics.record(
                kind = EVT_OVERLAY_SHOW,
                taskId = taskId,
                generation = myGen,
                reason = triggerReason,
                blockCount = payload.items.size,
                overlayVisible = true
            )
        } catch (cancelled: CancellationException) {
            diagnostics.record(
                kind = EVT_TASK_CANCELLED,
                taskId = taskId,
                generation = myGen,
                reason = "cancelled",
                overlayVisible = host.isOverlayShowing()
            )
            throw cancelled
        } catch (error: Exception) {
            // 不清零已建立的有效 baseline，防止静置页面因单次异常陷入无限重试闪烁。
            if (!cleanCommitted && !diffEngine.hasBaseline()) {
                diffEngine.clearPendingProbe()
            }
            val msg = error.message ?: "识别或翻译失败，请稍后重试"
            reportError(msg, automatic, taskId, myGen)
        } finally {
            host.setBusy(false)
        }
    }

    private fun reportError(message: String, automatic: Boolean, taskId: Long, myGen: Long) {
        diagnostics.record(
            kind = EVT_PIPELINE_ERROR,
            taskId = taskId,
            generation = myGen,
            reason = if (automatic) "auto_error" else "manual_error",
            overlayVisible = host.isOverlayShowing()
        )
        if (!automatic || lastAutoError != message) {
            host.notifyError(message, automatic)
        }
        if (automatic) lastAutoError = message
    }

    companion object {
        const val DEFAULT_STABILIZE_DELAY_MS = 350L

        const val EVT_PROBE_SKIP = "PROBE_SKIP"
        const val EVT_PROBE_CHANGE = "PROBE_CHANGE"
        const val EVT_PROBE_STABILIZING = "PROBE_STABILIZING"
        const val EVT_CLEAN_CAPTURE_START = "CLEAN_CAPTURE_START"
        const val EVT_OVERLAY_SHOW = "OVERLAY_SHOW"
        const val EVT_OVERLAY_HIDE = "OVERLAY_HIDE"
        const val EVT_OVERLAY_SKIP_SAME = "OVERLAY_SKIP_SAME"
        const val EVT_COMMIT_REJECTED = "COMMIT_REJECTED_STALE"
        const val EVT_USER_DISMISS = "USER_DISMISS"
        const val EVT_TASK_CANCELLED = "TASK_CANCELLED"
        const val EVT_PIPELINE_ERROR = "PIPELINE_ERROR"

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
