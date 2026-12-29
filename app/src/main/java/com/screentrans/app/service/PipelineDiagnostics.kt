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
    val overlayVisible: Boolean = false
)

class PipelineDiagnostics(
    private val maxEntries: Int = 200,
    private val logToLogcat: Boolean = true,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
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
        overlayVisible: Boolean = false
    ): PipelineEvent {
        val event = PipelineEvent(
            timestampMs = clockMs(),
            kind = kind,
            taskId = taskId,
            generation = generation,
            reason = reason,
            mad = mad,
            blockCount = blockCount,
            overlayVisible = overlayVisible
        )
        if (buffer.size >= maxEntries) buffer.removeFirst()
        buffer.addLast(event)
        if (logToLogcat) {
            val madText = mad?.let { String.format(Locale.US, " mad=%.4f", it) }.orEmpty()
            val blocksText = blockCount?.let { " blocks=$it" }.orEmpty()
            val reasonText = if (reason.isNotEmpty()) " reason=$reason" else ""
            runCatching {
                Log.d(
                    TAG,
                    "event=$kind task=$taskId gen=$generation visible=$overlayVisible$madText$blocksText$reasonText"
                )
            }
        }
        return event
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
