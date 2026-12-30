package com.screentrans.app.ocr

import android.graphics.Bitmap
import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.TextRegion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class OcrFrameStats(
    val rawBlockCount: Int = 0,
    val rawLineCount: Int = 0,
    val koreanSfxCandidates: Int = 0,
    val koreanSfxRecovered: Int = 0,
    val backendName: String = "",
    val telemetry: B2FrameTelemetry? = null
)

interface OcrBackend : OcrEngine {
    val backendId: String
    val lastFrameStats: OcrFrameStats?

    suspend fun recognizeStructured(
        bitmap: Bitmap,
        meta: FrameCaptureMetadata,
        script: OcrScript,
        preExtractedArgb: ArgbImage? = null,
        isStillValid: () -> Boolean = { true }
    ): List<TextRegion>
}

internal suspend fun checkOcrFrame(isStillValid: () -> Boolean) {
    currentCoroutineContext().ensureActive()
    if (!isStillValid()) throw CancellationException("Stale OCR frame")
}

class MlKitBackendAdapter(private val engine: MlKitOcrEngine = MlKitOcrEngine()) : OcrBackend {
    override val backendId = "mlkit"
    @Volatile
    override var lastFrameStats: OcrFrameStats? = null
        private set

    override suspend fun recognize(bitmap: Bitmap, script: OcrScript) =
        engine.recognize(bitmap, script).also { blocks ->
            lastFrameStats = OcrFrameStats(blocks.size, blocks.sumOf { it.lineCount }, backendName = backendId)
        }

    override suspend fun recognizeStructured(
        bitmap: Bitmap, meta: FrameCaptureMetadata, script: OcrScript,
        preExtractedArgb: ArgbImage?, isStillValid: () -> Boolean
    ): List<TextRegion> {
        checkOcrFrame(isStillValid)
        val regions = engine.recognizeStructured(bitmap, meta, script, preExtractedArgb, isStillValid)
        checkOcrFrame(isStillValid)
        lastFrameStats = engine.lastFrameStats?.let {
            OcrFrameStats(it.rawBlockCount, it.rawLineCount, it.koreanSfxCandidates, it.koreanSfxRecovered, backendId)
        }
        return regions
    }

    override fun close() = engine.close()
}
