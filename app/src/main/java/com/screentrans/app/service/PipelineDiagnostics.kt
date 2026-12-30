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
 * 仅测量应用内时序。下一帧回调不代表合成器已将清除结果显示到屏幕。
 */
data class ClearLatencyReport(
    val frameToClearCallback: LatencyStatsMs,
    val internalDetectToRequest: LatencyStatsMs,
    val requestToClearCallback: LatencyStatsMs,
    val detectToClearCallback: LatencyStatsMs
) {
    fun formatSummary(): String {
        val frame = frameToClearCallback.format("首个变化帧→清层帧回调")
        val detect = internalDetectToRequest.format("检测→请求")
        val request = requestToClearCallback.format("请求→帧回调")
        val internalTotal = detectToClearCallback.format("检测→帧回调")
        return "清层耗时（中位/最大）：$frame\n内部计时：$detect · $request · $internalTotal\n屏幕实际消失时间需真机测量"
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
        computeStageLatencyInternal(startKind, endKind)

    @Synchronized
    fun computeClearLatencyReport(): ClearLatencyReport = ClearLatencyReport(
        frameToClearCallback = computeStageLatencyInternal(
            startKind = AutoTranslateCoordinator.EVT_FRAME_FIRST_CHANGED,
            endKind = AutoTranslateCoordinator.EVT_CLEAR_FRAME_CALLBACK
        ),
        internalDetectToRequest = computeStageLatencyInternal(
            startKind = AutoTranslateCoordinator.EVT_FAST_CHANGE_DETECTED,
            endKind = AutoTranslateCoordinator.EVT_CLEAR_REQUESTED
        ),
        requestToClearCallback = computeStageLatencyInternal(
            startKind = AutoTranslateCoordinator.EVT_CLEAR_REQUESTED,
            endKind = AutoTranslateCoordinator.EVT_CLEAR_FRAME_CALLBACK
        ),
        detectToClearCallback = computeStageLatencyInternal(
            startKind = AutoTranslateCoordinator.EVT_FAST_CHANGE_DETECTED,
            endKind = AutoTranslateCoordinator.EVT_CLEAR_FRAME_CALLBACK
        )
    )

    private fun computeStageLatencyInternal(
        startKind: String,
        endKind: String
    ): LatencyStatsMs {
        val clearCallback = endKind == AutoTranslateCoordinator.EVT_CLEAR_FRAME_CALLBACK
        val requireVisibleStart = clearCallback || endKind == AutoTranslateCoordinator.EVT_CLEAR_REQUESTED
        val startsByVersion = HashMap<Triple<Long, Long, Long>, Long>()
        val samples = mutableListOf<Double>()
        for (event in buffer) {
            if (event.kind != startKind && event.kind != endKind) continue
            val key = Triple(event.contentVersion, event.geometryVersion, event.frameId)
            when (event.kind) {
                startKind -> if (event.monotonicNanos > 0L && (!requireVisibleStart || event.overlayVisible)) {
                    startsByVersion.putIfAbsent(key, event.monotonicNanos)
                }
                endKind -> {
                    if (clearCallback && event.overlayVisible) continue
                    val startNs = startsByVersion.remove(key)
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
