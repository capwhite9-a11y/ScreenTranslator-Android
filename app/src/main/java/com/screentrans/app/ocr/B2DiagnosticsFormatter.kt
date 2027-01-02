package com.screentrans.app.ocr

import com.screentrans.app.model.OcrScript
import java.util.Locale

enum class B2FallbackReason(val code: String, val label: String) {
    NONE("none", ""),
    DISABLED_BY_USER("disabled", "已停用 B2"),
    LATIN_SCRIPT("latin_script", "拉丁语系直走 ML Kit"),
    RUNTIME_NOT_BUNDLED("runtime_missing", "未内置 ORT 运行时"),
    MODEL_NOT_READY("model_missing", "当前语种未装模型包"),
    THERMAL_CRITICAL("thermal_critical", "设备过热保护降级"),
    CIRCUIT_OPEN("circuit_open", "连续异常熔断降级"),
    INFERENCE_ERROR("inference_error", "单帧异常回落")
}

data class B2EngineOverview(
    val enabled: Boolean,
    val runtimeAvailable: Boolean,
    val runtimeVersion: String?,
    val installedPackCount: Int,
    val installedScripts: Set<OcrScript>,
    val totalBytes: Long,
    val currentScript: OcrScript,
    val bundledScripts: Set<OcrScript> = emptySet(),
    val isAutoSourceMode: Boolean = false,
    val activeRouteStatus: String = ""
)

data class B2FrameTelemetry(
    val backendName: String,
    val fallbackReason: B2FallbackReason = B2FallbackReason.NONE,
    val detectorMs: Long = 0L,
    val recognizerMs: Long = 0L,
    val bucketCount: Int = 0,
    val paddingSavingsPercent: Int = 0,
    val edgeReOcrCount: Int = 0,
    val thermalLabel: String = "",
    val recognition: RecognitionWork = RecognitionWork()
)

/** Aggregate only. Never put recognized text, positions or image fingerprints in diagnostics. */
data class RecognitionWork(
    val runs: Int = 0,
    val inputs: Int = 0,
    val reused: Int = 0,
    val maxWidth: Int = 0,
    val windows: Int = 0,
    val inferenceNs: Long = 0,
    val decodeNs: Long = 0,
    val retryNs: Long = 0,
    val retryRuns: Int = 0,
    val slowestRunNs: Long = 0
) {
    operator fun plus(other: RecognitionWork) = RecognitionWork(
        runs + other.runs, inputs + other.inputs, reused + other.reused,
        maxOf(maxWidth, other.maxWidth), windows + other.windows,
        inferenceNs + other.inferenceNs, decodeNs + other.decodeNs,
        retryNs + other.retryNs, retryRuns + other.retryRuns, maxOf(slowestRunNs, other.slowestRunNs)
    )

    // Retry is a subset of inference, not an additive stage.
    fun diagnosticFields(): String = if (runs == 0) "" else
        ",recRuns=$runs,recInputs=$inputs,recReuse=$reused,recMaxW=$maxWidth,recWindows=$windows" +
            ",recInferMs=${inferenceNs / 1_000_000},recDecodeMs=${decodeNs / 1_000_000}" +
            ",recRetryMs=${retryNs / 1_000_000},recRetryRuns=$retryRuns,recSlowMs=${slowestRunNs / 1_000_000}"
}

object B2DiagnosticsFormatter {
    private const val KB = 1024L
    private const val MIB = KB * KB

    fun formatByteSize(bytes: Long): String = when {
        bytes < KB -> "${bytes.coerceAtLeast(0L)} B"
        bytes < MIB && bytes % KB == 0L -> "${bytes / KB} KB"
        bytes < MIB -> String.format(Locale.ROOT, "%.1f KB", bytes.toDouble() / KB)
        else -> String.format(Locale.ROOT, "%.1f MiB", bytes.toDouble() / MIB)
    }

    private enum class Status(val badge: String) {
        DISABLED("已停用"),
        NO_RUNTIME("待装运行时"),
        NO_MODEL("待下模型"),
        READY("已就绪")
    }

    private fun availableScripts(overview: B2EngineOverview): Set<OcrScript> =
        overview.installedScripts + overview.bundledScripts

    private fun status(overview: B2EngineOverview): Status {
        val available = availableScripts(overview)
        return when {
            !overview.enabled -> Status.DISABLED
            !overview.runtimeAvailable -> Status.NO_RUNTIME
            overview.isAutoSourceMode -> if (available.isNotEmpty()) Status.READY else Status.NO_MODEL
            overview.currentScript !in available -> Status.NO_MODEL
            else -> Status.READY
        }
    }

    fun formatStatusBadge(overview: B2EngineOverview): String = status(overview).badge

    fun formatStatusSummary(overview: B2EngineOverview): String = with(overview) {
        val available = availableScripts(overview)
        val externalOnly = installedScripts - bundledScripts
        val routeText = activeRouteStatus.trim()

        when (status(overview)) {
            Status.DISABLED -> "已停用 B2，使用 ML Kit"
            Status.NO_RUNTIME -> "未内置 ORT 运行时，使用 ML Kit"
            Status.NO_MODEL -> {
                if (isAutoSourceMode) {
                    "自动识别模式 · 未安装离线模型包（将使用基础 OCR）"
                } else {
                    buildString {
                        append("${currentScript.displayName}未安装模型包")
                        if (bundledScripts.isNotEmpty()) {
                            append(" · 已内置")
                            append(bundledScripts.sortedBy { it.ordinal }.joinToString("、") { it.displayName })
                        }
                        if (externalOnly.isNotEmpty()) {
                            append(" · 已安装")
                            append(externalOnly.sortedBy { it.ordinal }.joinToString("、") { it.displayName })
                        }
                    }
                }
            }
            Status.READY -> buildString {
                if (isAutoSourceMode) {
                    append("B2 已就绪 · 自动识别")
                    if (routeText.isNotEmpty()) append(" · $routeText")
                } else {
                    append("B2 已就绪 · ${currentScript.displayName}")
                    if (bundledScripts.isNotEmpty()) {
                        val currentSourceLabel = if (currentScript in bundledScripts) "已内置" else "已安装"
                        append("（$currentSourceLabel）")
                    }
                }

                when {
                    bundledScripts.isEmpty() -> {
                        append(" · 已安装 ${installedPackCount} 个模型包，共 ${formatByteSize(totalBytes)}")
                    }
                    externalOnly.isEmpty() -> {
                        if (installedPackCount > 0) {
                            append(" · 已内置 ${installedPackCount} 个模型包")
                            if (totalBytes > 0L) append("，共 ${formatByteSize(totalBytes)}")
                        } else {
                            append(" · 已内置")
                            append(available.sortedBy { it.ordinal }.joinToString("、") { it.displayName })
                            if (totalBytes > 0L) append("，共 ${formatByteSize(totalBytes)}")
                        }
                    }
                    else -> {
                        val bundledNames = bundledScripts.sortedBy { it.ordinal }.joinToString("、") { it.displayName }
                        val externalNames = externalOnly.sortedBy { it.ordinal }.joinToString("、") { it.displayName }
                        append(" · 已内置$bundledNames / 已安装$externalNames")
                        if (installedPackCount > 0) {
                            append("（共 ${installedPackCount} 个模型包")
                            if (totalBytes > 0L) append("，${formatByteSize(totalBytes)}")
                            append("）")
                        } else if (totalBytes > 0L) {
                            append("（${formatByteSize(totalBytes)}）")
                        }
                    }
                }

                if (!runtimeVersion.isNullOrBlank()) append(" · ORT $runtimeVersion")
                if (!isAutoSourceMode && routeText.isNotEmpty()) append(" · $routeText")
            }
        }
    }

    fun formatFrameTelemetry(telemetry: B2FrameTelemetry): String = with(telemetry) {
        when (backendName) {
            "mlkit" -> if (fallbackReason == B2FallbackReason.NONE) {
                "引擎=ML Kit"
            } else {
                "引擎=ML Kit（${fallbackReason.label}）"
            }
            "comic" -> buildList {
                add("引擎=B2漫画OCR")
                val timings = buildList {
                    if (detectorMs > 0) add("检测 ${detectorMs}ms")
                    if (recognizerMs > 0) add("识别 ${recognizerMs}ms")
                }
                if (timings.isNotEmpty()) add(timings.joinToString(" / "))
                val savings = if (paddingSavingsPercent > 0) "省填充${paddingSavingsPercent}%" else ""
                if (bucketCount > 0) {
                    add(if (savings.isEmpty()) "${bucketCount}桶" else "${bucketCount}桶($savings)")
                } else if (savings.isNotEmpty()) {
                    add(savings)
                }
                if (edgeReOcrCount > 0) add("边字复识$edgeReOcrCount")
                if (thermalLabel.isNotBlank()) add("温控${thermalLabel.trim().lineSequence().joinToString(" ")}")
            }.joinToString(" · ")
            else -> "引擎=${backendName.ifBlank { "未知" }}"
        }
    }
}
