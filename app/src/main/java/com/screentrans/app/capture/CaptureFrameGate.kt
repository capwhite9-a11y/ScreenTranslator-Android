package com.screentrans.app.capture

import com.screentrans.app.ocr.GrayscaleSample
import com.screentrans.app.ocr.sampleLumaGrid
import java.nio.ByteBuffer

internal enum class FrameContent { TRANSPARENT, BLACK, VISIBLE }

/** Capture-thread state. Image sequence numbers keep increasing when the reader is replaced. */
internal class CaptureFrameGate {
    private var awaitingFirstCleanFrame = true
    private var hasVisibleFrame = false
    private var resumeAfterSequence = 0L
    private var resumeAfterImageTimestamp = 0L

    fun onReaderChanged() {
        awaitingFirstCleanFrame = true
        hasVisibleFrame = false
    }

    fun onImage(content: FrameContent) {
        if (content == FrameContent.VISIBLE) hasVisibleFrame = true
    }

    fun canFinishCleanCapture(content: FrameContent, timedOut: Boolean): Boolean = when (content) {
        FrameContent.TRANSPARENT -> false
        FrameContent.BLACK -> !awaitingFirstCleanFrame || timedOut
        FrameContent.VISIBLE -> true
    }

    // Keep the normal wait on a new reader. Its first nonblank buffer can
    // still be a startup surface while the projection is settling.
    // Only the frame acquired while the UI was hidden is eligible. A missing
    // or unrelated producer clock must take the ordinary fresh-frame path.
    fun usableDuringHide(
        hiddenAt: Long, imageTime: Long, now: Long, sequence: Long,
        lastConsumed: Long, content: FrameContent
    ): Boolean = !awaitingFirstCleanFrame && hiddenAt > 0L && imageTime > hiddenAt && imageTime <= now &&
        sequence > lastConsumed && canFinishCleanCapture(content, timedOut = false)

    fun onCleanFrameCaptured() {
        awaitingFirstCleanFrame = false
    }

    fun discardFastSamplesThrough(sequence: Long, imageTimestamp: Long) {
        resumeAfterSequence = maxOf(resumeAfterSequence, sequence)
        resumeAfterImageTimestamp = maxOf(resumeAfterImageTimestamp, imageTimestamp)
    }

    fun canDispatchFastSample(sequence: Long, imageTimestamp: Long, content: FrameContent): Boolean =
        sequence > resumeAfterSequence &&
            (imageTimestamp <= 0 || imageTimestamp > resumeAfterImageTimestamp) &&
            (content == FrameContent.VISIBLE ||
                content == FrameContent.BLACK && (hasVisibleFrame || !awaitingFirstCleanFrame))
}

internal class RgbaPlane private constructor(
    private val buffer: ByteBuffer,
    private val width: Int,
    private val height: Int,
    private val pixelStride: Int,
    private val rowStride: Int
) {
    private val start = buffer.position()

    private fun offset(x: Int, y: Int) = start + y * rowStride + x * pixelStride

    private fun channel(at: Int) = buffer.get(at).toInt() and 255

    fun sample(): GrayscaleSample = sampleLumaGrid(width, height) { x, y ->
        val i = offset(x, y)
        (77 * channel(i) + 150 * channel(i + 1) + 29 * channel(i + 2) + 128) shr 8
    }

    fun content(): FrameContent {
        var hasAlpha = false
        fun visible(i: Int): Boolean {
            if (channel(i + 3) == 0) return false
            hasAlpha = true
            return (channel(i) or channel(i + 1) or channel(i + 2)) != 0
        }

        // Check widely spaced pixels first so letterboxing doesn't make us scan whole black rows.
        for (gy in 0 until 8) {
            for (gx in 0 until 8) {
                val x = ((2L * gx + 1) * width / 16).toInt()
                val y = ((2L * gy + 1) * height / 16).toInt()
                if (visible(offset(x, y))) return FrameContent.VISIBLE
            }
        }
        // A dark page can have tiny details. Check visible pixels only, including the unpadded last row.
        for (y in 0 until height) {
            for (x in 0 until width) {
                if (visible(offset(x, y))) return FrameContent.VISIBLE
            }
        }
        return if (hasAlpha) FrameContent.BLACK else FrameContent.TRANSPARENT
    }

    companion object {
        fun wrap(buffer: ByteBuffer, width: Int, height: Int, pixelStride: Int, rowStride: Int): RgbaPlane? {
            if (width <= 0 || height <= 0 || pixelStride < 4) return null
            val visibleBytes = (width - 1L) * pixelStride + 4L
            if (rowStride < visibleBytes || (height - 1L) * rowStride + visibleBytes > buffer.remaining()) {
                return null
            }
            return RgbaPlane(buffer, width, height, pixelStride, rowStride)
        }
    }
}

internal fun sampleRgbaPlane(
    buffer: ByteBuffer,
    width: Int,
    height: Int,
    pixelStride: Int,
    rowStride: Int
): GrayscaleSample? = RgbaPlane.wrap(buffer, width, height, pixelStride, rowStride)?.sample()
