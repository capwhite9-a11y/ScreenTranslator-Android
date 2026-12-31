package com.screentrans.app.ocr

import android.graphics.Bitmap
import android.util.Log
import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.OcrScript
import com.screentrans.app.ocr.comic.ComicModelNotReadyException
import com.screentrans.app.ocr.comic.ComicOcrEngine
import com.screentrans.app.ocr.model.ModelHealthTracker
import com.screentrans.app.ocr.model.ModelPackManager
import com.screentrans.app.ocr.model.ModelSource
import java.util.EnumMap
import kotlinx.coroutines.CancellationException

class OcrBackendSelector(
    private val packs: ModelPackManager,
    private val comic: OcrBackend,
    private val fallback: OcrBackend,
    private val enabledProvider: () -> Boolean = { true },
    private val runtimeAvailableProvider: () -> Boolean = { true },
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L }
) : OcrBackend {
    override val backendId = "selector"
    @Volatile
    override var lastFrameStats: OcrFrameStats? = null
        private set

    private enum class ScriptFamily {
        JP_ZH,
        KO,
        OTHER;

        companion object {
            fun from(script: OcrScript): ScriptFamily = when (script) {
                OcrScript.JAPANESE, OcrScript.CHINESE -> JP_ZH
                OcrScript.KOREAN -> KO
                OcrScript.LATIN -> OTHER
            }
        }
    }

    private class CircuitState {
        var failures: Int = 0
        var retryAt: Long = Long.MIN_VALUE
    }

    private data class PackIdentity(
        val id: String,
        val version: String,
        val source: ModelSource,
        val filePath: String
    )

    private val circuits = EnumMap<ScriptFamily, CircuitState>(ScriptFamily::class.java)

    private fun circuitFor(script: OcrScript): CircuitState =
        circuits.getOrPut(ScriptFamily.from(script)) { CircuitState() }

    private fun currentPackIdentity(script: OcrScript): PackIdentity? =
        packs.acquire(script)?.use { lease ->
            PackIdentity(
                id = lease.entry.id,
                version = lease.entry.version,
                source = lease.source,
                filePath = lease.file.absolutePath
            )
        }

    override suspend fun recognize(bitmap: Bitmap, script: OcrScript) =
        route(script) { it.recognize(bitmap, script) }

    override suspend fun recognizeStructured(
        bitmap: Bitmap, meta: FrameCaptureMetadata, script: OcrScript,
        preExtractedArgb: ArgbImage?, isStillValid: () -> Boolean
    ) = route(script, isStillValid) {
        it.recognizeStructured(bitmap, meta, script, preExtractedArgb, isStillValid)
    }

    internal suspend fun <T> route(
        script: OcrScript, isStillValid: () -> Boolean = { true },
        runBackend: suspend (OcrBackend) -> T
    ): T {
        checkOcrFrame(isStillValid)
        val preFallback = when {
            !enabledProvider() -> B2FallbackReason.DISABLED_BY_USER
            script == OcrScript.LATIN -> B2FallbackReason.LATIN_SCRIPT
            !runtimeAvailableProvider() -> B2FallbackReason.RUNTIME_NOT_BUNDLED
            synchronized(this) { clockMs() < circuitFor(script).retryAt } -> B2FallbackReason.CIRCUIT_OPEN
            !packs.isReady(script) -> B2FallbackReason.MODEL_NOT_READY
            else -> null
        }
        if (preFallback != null) {
            return useFallback(preFallback, isStillValid, runBackend)
        }

        var retriedAfterQuarantine = false
        while (true) {
            checkOcrFrame(isStillValid)
            val beforePack = currentPackIdentity(script)
            try {
                val result = runBackend(comic)
                checkOcrFrame(isStillValid)
                synchronized(this) { circuitFor(script).failures = 0 }
                lastFrameStats = comic.lastFrameStats
                return result
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                checkOcrFrame(isStillValid)
                if (error !is ComicModelNotReadyException && !retriedAfterQuarantine && beforePack != null) {
                    val quarantined = ModelHealthTracker.isQuarantined(beforePack.id, beforePack.version)
                    val afterPack = if (quarantined && packs.isReady(script)) currentPackIdentity(script) else null
                    if (quarantined && afterPack != null && afterPack != beforePack) {
                        retriedAfterQuarantine = true
                        runCatching {
                            Log.w(
                                "ScreenTransDiag",
                                "event=B2_QUARANTINE_ROLLBACK script=${script.name} " +
                                    "from=${beforePack.id}@${beforePack.version}(${beforePack.source.code}) " +
                                    "to=${afterPack.id}@${afterPack.version}(${afterPack.source.code})"
                            )
                        }
                        continue
                    }
                }
                val reason = when {
                    error is ComicModelNotReadyException && error.message?.contains("thermal", ignoreCase = true) == true -> {
                        synchronized(this) { circuitFor(script).failures = 0 }
                        B2FallbackReason.THERMAL_CRITICAL
                    }
                    error is ComicModelNotReadyException && error.message?.contains("runtime", ignoreCase = true) == true -> {
                        synchronized(this) { circuitFor(script).failures = 0 }
                        B2FallbackReason.RUNTIME_NOT_BUNDLED
                    }
                    error is ComicModelNotReadyException -> {
                        synchronized(this) { circuitFor(script).failures = 0 }
                        B2FallbackReason.MODEL_NOT_READY
                    }
                    else -> {
                        val tripped = synchronized(this) {
                            val state = circuitFor(script)
                            if (++state.failures >= 3) {
                                state.retryAt = clockMs() + 60_000L
                                state.failures = 0
                                true
                            } else {
                                false
                            }
                        }
                        if (tripped) B2FallbackReason.CIRCUIT_OPEN else B2FallbackReason.INFERENCE_ERROR
                    }
                }
                runCatching {
                    Log.w(
                        "ScreenTransDiag",
                        "event=B2_FALLBACK script=${script.name} reason=${reason.code} err=${error.javaClass.simpleName}: ${error.message}"
                    )
                }
                return useFallback(reason, isStillValid, runBackend)
            }
        }
    }

    fun trimMemory(level: Int) {
        (comic as? ComicOcrEngine)?.trimMemory(level)
    }

    fun releaseIdleSessions() {
        (comic as? ComicOcrEngine)?.releaseIdleSessions()
    }

    private suspend fun <T> useFallback(
        reason: B2FallbackReason,
        valid: () -> Boolean,
        runBackend: suspend (OcrBackend) -> T
    ): T {
        checkOcrFrame(valid)
        val result = runBackend(fallback)
        checkOcrFrame(valid)
        val base = fallback.lastFrameStats
        lastFrameStats = (base ?: OcrFrameStats(backendName = fallback.backendId)).copy(
            backendName = base?.backendName?.ifBlank { fallback.backendId } ?: fallback.backendId,
            telemetry = B2FrameTelemetry(
                backendName = fallback.backendId,
                fallbackReason = reason
            )
        )
        return result
    }

    override fun close() {
        try {
            comic.close()
        } finally {
            if (comic !== fallback) fallback.close()
        }
    }
}
