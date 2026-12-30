package com.screentrans.app.service

import android.util.Log
import java.util.Locale

/**
 * 脱敏管线诊断记录器。
 *
 * 严格约束：只记录状态、计数、任务编号、代际号与帧差数值，
 * 绝不记录截图像素、OCR 原文、译文内容或任何 API 密钥/请求头。
 */
data class PipelineEvent(
    val timestampMs: Long,
    val kind: String,
    val taskId: Long,
    val generation: Long,
    val reason: String,
    val mad: Double? = null,
    val blockCount: Int? = null,
    val overlayVisible: Boolean = false,
    val monotonicNanos: Long = 0L,
    val contentVersion: Long = generation,
    val frameId: Long = 0L,
    val geometryVersion: Long = 0L
)

data class LatencyStatsMs(
    val sampleCount: Int,
    val medianMs: Double,
    val maxMs: Double
) {
    /**
     * 严格格式化：n=0 时显示「暂无样本」，绝不伪造 0.0ms。
     */
    fun format(label: String): String = if (sampleCount <= 0) {
        "$label：暂无样本"
    } else {
        String.format(Locale.US, "%s：%.1f/%.1f ms (n=%d)", label, medianMs, maxMs, sampleCount)
    }
}

/**
 * 端到端清层耗时与内部阶段耗时分离报告。
 */
data class ClearLatencyReport(
    val e2eFrameToInvisible: LatencyStatsMs,
    val internalDetectToRequest: LatencyStatsMs,
    val internalRequestToClear: LatencyStatsMs,
    val internalDetectToClearCommit: LatencyStatsMs
) {
    fun formatSummary(): String {
        val e2e = e2eFrameToInvisible.format("端到端（底图首变→旧层不可见）")
        val detect = internalDetectToRequest.format("检测→请求")
        val request = internalRequestToClear.format("请求→清除提交")
        val internalTotal = internalDetectToClearCommit.format("检测→清除提交")
        return "清层耗时（中位/最大）：$e2e\n内部计时：$detect · $request · $internalTotal"
    }
}

class PipelineDiagnostics(
    private val maxEntries: Int = 300,
    private val logToLogcat: Boolean = true,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val nanoClock: () -> Long = { System.nanoTime() }
) {
    private val buffer = ArrayDeque<PipelineEvent>(maxEntries.coerceAtLeast(16))

    @Synchronized
    fun record(
        kind: String,
        taskId: Long = 0L,
        generation: Long = 0L,
        reason: String = "",
        mad: Double? = null,
        blockCount: Int? = null,
        overlayVisible: Boolean = false,
        contentVersion: Long = generation,
        frameId: Long = 0L,
        geometryVersion: Long = 0L,
        monotonicNanos: Long = nanoClock()
    ): PipelineEvent {
        val event = PipelineEvent(
            timestampMs = clockMs(),
            kind = kind,
            taskId = taskId,
            generation = generation,
            reason = reason,
            mad = mad,
            blockCount = blockCount,
            overlayVisible = overlayVisible,
            monotonicNanos = monotonicNanos,
            contentVersion = contentVersion,
            frameId = frameId,
            geometryVersion = geometryVersion
        )
        if (buffer.size >= maxEntries) buffer.removeFirst()
        buffer.addLast(event)
        if (logToLogcat) {
            val madText = mad?.let { String.format(Locale.US, " mad=%.4f", it) }.orEmpty()
            val blocksText = blockCount?.let { " blocks=$it" }.orEmpty()
            val reasonText = if (reason.isNotEmpty()) " reason=$reason" else ""
            val frameText = if (frameId > 0L) " frame=$frameId" else ""
            val geomText = if (geometryVersion > 0L) " geom=$geometryVersion" else ""
            runCatching {
                Log.d(
                    TAG,
                    "event=$kind task=$taskId ver=$contentVersion$geomText$frameText visible=$overlayVisible monoNs=$monotonicNanos$madText$blocksText$reasonText"
                )
            }
        }
        return event
    }

    @Synchronized
    fun computeStageLatencyMs(startKind: String, endKind: String): LatencyStatsMs =
        computeStageLatencyInternal(startKind, endKind, requireEndOverlayHidden = false)

    @Synchronized
    fun computeClearLatencyReport(): ClearLatencyReport = ClearLatencyReport(
        e2eFrameToInvisible = computeStageLatencyInternal(
            startKind = AutoTranslateCoordinator.EVT_FRAME_FIRST_CHANGED,
            endKind = AutoTranslateCoordinator.EVT_CLEAR_RENDERED,
            requireEndOverlayHidden = true
        ),
        internalDetectToRequest = computeStageLatencyInternal(
            startKind = AutoTranslateCoordinator.EVT_FAST_CHANGE_DETECTED,
            endKind = AutoTranslateCoordinator.EVT_CLEAR_REQUESTED,
            requireEndOverlayHidden = false
        ),
        internalRequestToClear = computeStageLatencyInternal(
            startKind = AutoTranslateCoordinator.EVT_CLEAR_REQUESTED,
            endKind = AutoTranslateCoordinator.EVT_CLEAR_RENDERED,
            requireEndOverlayHidden = true
        ),
        internalDetectToClearCommit = computeStageLatencyInternal(
            startKind = AutoTranslateCoordinator.EVT_FAST_CHANGE_DETECTED,
            endKind = AutoTranslateCoordinator.EVT_CLEAR_RENDERED,
            requireEndOverlayHidden = true
        )
    )

    private fun computeStageLatencyInternal(
        startKind: String,
        endKind: String,
        requireEndOverlayHidden: Boolean
    ): LatencyStatsMs {
        val startsByVersion = HashMap<Long, Long>()
        val samples = mutableListOf<Double>()
        for (event in buffer) {
            when (event.kind) {
                startKind -> if (event.monotonicNanos > 0L) {
                    startsByVersion.putIfAbsent(event.contentVersion, event.monotonicNanos)
                }
                endKind -> {
                    if (requireEndOverlayHidden && event.overlayVisible) continue
                    val startNs = startsByVersion.remove(event.contentVersion)
                    if (startNs != null && event.monotonicNanos >= startNs) {
                        samples.add((event.monotonicNanos - startNs) / 1_000_000.0)
                    }
                }
            }
        }
        if (samples.isEmpty()) return LatencyStatsMs(0, 0.0, 0.0)
        samples.sort()
        val mid = samples.size / 2
        val median = if (samples.size % 2 == 1) {
            samples[mid]
        } else {
            (samples[mid - 1] + samples[mid]) / 2.0
        }
        return LatencyStatsMs(
            sampleCount = samples.size,
            medianMs = median,
            maxMs = samples.last()
        )
    }

    @Synchronized
    fun snapshot(): List<PipelineEvent> = buffer.toList()

    @Synchronized
    fun countOf(kind: String): Int = buffer.count { it.kind == kind }

    @Synchronized
    fun clear() {
        buffer.clear()
    }

    companion object {
        private const val TAG = "ScreenTransDiag"
    }
}
