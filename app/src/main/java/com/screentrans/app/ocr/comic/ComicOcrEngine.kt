package com.screentrans.app.ocr.comic

import android.graphics.Bitmap
import android.graphics.Rect
import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.ComicDetectorHints
import com.screentrans.app.model.DetectorLineHint
import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.OcrBlockInfo
import com.screentrans.app.model.OcrLineInfo
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.OcrTextBlock
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.TextRegion
import com.screentrans.app.ocr.B2FallbackReason
import com.screentrans.app.ocr.B2FrameTelemetry
import com.screentrans.app.ocr.BackgroundColorSampler
import com.screentrans.app.ocr.OcrBackend
import com.screentrans.app.ocr.OcrFrameStats
import com.screentrans.app.ocr.TextBlockMerger
import com.screentrans.app.ocr.checkOcrFrame
import com.screentrans.app.ocr.model.ModelLease
import com.screentrans.app.ocr.model.ModelPackManager
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class ComicModelNotReadyException(message: String = "Comic OCR model or session unavailable") :
    IllegalStateException(message)

/** All boxes and optional DetectorLineHint.glyphMask origins are in frame pixels.
 * The lease is borrowed for this invocation only. */
interface ComicDetectorSession : Closeable {
    suspend fun detect(
        image: ArgbImage, contentBounds: PixelBox, script: OcrScript,
        lease: ModelLease, isStillValid: () -> Boolean
    ): ComicDetectorHints

    override fun close() {}
}

interface ComicRecognizerSession : Closeable {
    /** Read the line ROI directly from the shared frame. */
    suspend fun recognizeLine(
        image: ArgbImage, line: DetectorLineHint, script: OcrScript,
        lease: ModelLease, isStillValid: () -> Boolean
    ): String

    /** Return one string per input, preserving blank results and order. */
    suspend fun recognizeBatch(
        image: ArgbImage, lines: List<DetectorLineHint>, script: OcrScript,
        lease: ModelLease, isStillValid: () -> Boolean
    ): List<String> = lines.map { line ->
        checkOcrFrame(isStillValid)
        recognizeLine(image, line, script, lease, isStillValid)
    }

    override fun close() {}
}

class ComicOcrEngine(
    private val packs: ModelPackManager,
    private val detector: ComicDetectorSession? = null,
    private val recognizer: ComicRecognizerSession? = null
) : OcrBackend {
    override val backendId = "comic"
    @Volatile
    override var lastFrameStats: OcrFrameStats? = null
        private set
    private val closed = AtomicBoolean()

    override suspend fun recognize(bitmap: Bitmap, script: OcrScript): List<OcrTextBlock> {
        val meta = FrameCaptureMetadata(0L, 0L, bitmap.width, bitmap.height, PixelBox(0, 0, bitmap.width, bitmap.height))
        return recognizeStructured(bitmap, meta, script).mapIndexed { id, region ->
            checkOcrFrame { true }
            val box = region.sourceBoundsInFrame
            val rect = Rect(box.left, box.top, box.right, box.bottom)
            val (bg, fg) = BackgroundColorSampler.sampleColors(bitmap, rect)
            OcrTextBlock(id, region.mergedSourceText, rect, region.sourceLineBoxesInFrame.size.coerceAtLeast(1), bg, fg)
        }
    }

    override suspend fun recognizeStructured(
        bitmap: Bitmap, meta: FrameCaptureMetadata, script: OcrScript,
        preExtractedArgb: ArgbImage?, isStillValid: () -> Boolean
    ): List<TextRegion> = withContext(Dispatchers.Default) {
        infer(meta, script, isStillValid) {
            preExtractedArgb?.takeIf { it.width == bitmap.width && it.height == bitmap.height }
                ?: ArgbImage.fromAndroidBitmap(bitmap)
        }
    }

    internal suspend fun infer(
        meta: FrameCaptureMetadata, script: OcrScript, isStillValid: () -> Boolean, readImage: () -> ArgbImage
    ): List<TextRegion> {
        checkOcrFrame(isStillValid)
        if (closed.get() || detector == null || recognizer == null) {
            throw ComicModelNotReadyException("runtime_missing")
        }
        val lease = packs.acquire(script) ?: throw ComicModelNotReadyException("model_missing")
        return lease.use {
            checkOcrFrame(isStillValid)
            val image = readImage()
            checkOcrFrame(isStillValid)
            val bounds = meta.contentBoundsInFrame.intersect(PixelBox(0, 0, image.width, image.height))
            val hints = if (bounds == null) ComicDetectorHints()
                else detector.detect(image, bounds, script, lease, isStillValid)
            checkOcrFrame(isStillValid)
            val lines = hints.lines.mapNotNull { line ->
                bounds?.intersect(line.bounds)?.let { line.copy(bounds = it) }
            }
            checkOcrFrame(isStillValid)
            val texts = if (lines.isEmpty()) emptyList()
                else recognizer.recognizeBatch(image, lines, script, lease, isStillValid)
            checkOcrFrame(isStillValid)
            check(texts.size == lines.size) { "Comic OCR batch length mismatch" }
            val blocks = lines.mapIndexedNotNull { id, line ->
                checkOcrFrame(isStillValid)
                val text = texts[id].trim()
                if (text.isBlank()) return@mapIndexedNotNull null
                val info = OcrLineInfo(text, line.bounds, confidence = line.confidence)
                OcrBlockInfo(id, text, line.bounds, lines = listOf(info), confidence = line.confidence)
            }
            checkOcrFrame(isStillValid)
            val regions = TextBlockMerger.groupStructuredBlocks(
                blocks, meta.frameId, image.width, image.height, script, image,
                rawRecognizerLineCount = texts.size, detectorHints = hints.copy(lines = lines)
            )
            checkOcrFrame(isStillValid)
            val detTel = (detector as? SlidingWindowComicDetector)?.lastTelemetry
            val recTel = (recognizer as? BatchedCtcComicRecognizer)?.lastTelemetry
            val telemetry = B2FrameTelemetry(
                backendName = backendId,
                fallbackReason = B2FallbackReason.NONE,
                detectorMs = detTel?.detectorMs ?: 0L,
                recognizerMs = recTel?.recognizerMs ?: 0L,
                bucketCount = recTel?.bucketCount ?: 0,
                paddingSavingsPercent = recTel?.paddingSavingsPercent ?: 0,
                edgeReOcrCount = recTel?.edgeReOcrCount ?: 0,
                thermalLabel = (recTel?.thermalTier ?: detTel?.thermalTier)?.name.orEmpty()
            )
            lastFrameStats = OcrFrameStats(hints.lines.size, texts.size, backendName = backendId, telemetry = telemetry)
            regions
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            detector?.close()
        } finally {
            recognizer?.close()
        }
    }
}
