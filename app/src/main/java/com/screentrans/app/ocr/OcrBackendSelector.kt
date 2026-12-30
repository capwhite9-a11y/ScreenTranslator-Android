package com.screentrans.app.ocr

import android.graphics.Bitmap
import android.util.Log
import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.OcrScript
import com.screentrans.app.ocr.comic.ComicModelNotReadyException
import com.screentrans.app.ocr.model.ModelPackManager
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

    private var failures = 0
    private var retryAt = Long.MIN_VALUE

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
            synchronized(this) { clockMs() < retryAt } -> B2FallbackReason.CIRCUIT_OPEN
            !packs.isReady(script) -> B2FallbackReason.MODEL_NOT_READY
            else -> null
        }
        if (preFallback != null) {
            return useFallback(preFallback, isStillValid, runBackend)
        }

        val result = try {
            runBackend(comic)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            checkOcrFrame(isStillValid)
            val reason = when {
                error is ComicModelNotReadyException && error.message?.contains("thermal", ignoreCase = true) == true -> {
                    synchronized(this) { failures = 0 }
                    B2FallbackReason.THERMAL_CRITICAL
                }
                error is ComicModelNotReadyException && error.message?.contains("runtime", ignoreCase = true) == true -> {
                    synchronized(this) { failures = 0 }
                    B2FallbackReason.RUNTIME_NOT_BUNDLED
                }
                error is ComicModelNotReadyException -> {
                    synchronized(this) { failures = 0 }
                    B2FallbackReason.MODEL_NOT_READY
                }
                else -> {
                    val tripped = synchronized(this) {
                        if (++failures >= 3) {
                            retryAt = clockMs() + 60_000L
                            failures = 0
                            true
                        } else {
                            false
                        }
                    }
                    if (tripped) B2FallbackReason.CIRCUIT_OPEN else B2FallbackReason.INFERENCE_ERROR
                }
            }
            runCatching {
                Log.w("ScreenTransDiag", "event=B2_FALLBACK reason=${reason.code} err=${error.javaClass.simpleName}: ${error.message}")
            }
            return useFallback(reason, isStillValid, runBackend)
        }
        checkOcrFrame(isStillValid)
        synchronized(this) { failures = 0 }
        lastFrameStats = comic.lastFrameStats
        return result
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
