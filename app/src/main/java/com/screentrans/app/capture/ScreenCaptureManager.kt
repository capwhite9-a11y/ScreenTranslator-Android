package com.screentrans.app.capture

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.util.Size
import android.view.Surface
import android.view.WindowManager
import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.PixelBox
import com.screentrans.app.ocr.GrayscaleSample
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 带全链路帧元数据的截屏结果。
 *
 * 注意：MediaProjection 的 VirtualDisplay(AUTO_MIRROR) 已按当前物理屏幕方向输出正向画面，
 * 因此 [meta.rotationDegrees] 为 0（与 OCR 输入相对无额外旋转），而当前显示器的物理旋转角
 * （0/90/180/270）记录在 [displayRotationDegrees]，供服务层检测屏幕旋转事件。
 */
data class CapturedFrame(
    val bitmap: Bitmap,
    val meta: FrameCaptureMetadata,
    val displayRotationDegrees: Int = 0,
    internal val captureSample: GrayscaleSample,
    val capturedDuringHide: Boolean = false,
    val waitedForTimeout: Boolean = false
)

data class FastFrameSample(
    val frameId: Long,
    val capturedNanos: Long,
    val sample: GrayscaleSample,
    val frameWidth: Int,
    val frameHeight: Int,
    val displayRotationDegrees: Int
)

/** One consent token owns one projection and at most one virtual display. */
class ScreenCaptureManager(
    private val context: Context,
    resultCode: Int,
    resultData: Intent
) {
    private val projection = requireNotNull(
        requireNotNull(context.getSystemService(MediaProjectionManager::class.java))
            .getMediaProjection(resultCode, resultData)
    ) { "屏幕共享授权已失效" }

    private val thread = HandlerThread("ScreenTranslator-Capture").apply { start() }
    private val handler = Handler(thread.looper)
    private val released = AtomicBoolean(false)
    private val stopped = CompletableDeferred<Unit>()
    private val captureLock = Mutex()
    private val frameIdSeq = AtomicLong(0L)
    private val cleanCapturePause = AtomicReference<Any?>(null)

    private class FastSubscription(
        val intervalNanos: Long,
        val listener: (FastFrameSample) -> Unit
    ) {
        // Only accessed on the capture thread.
        var lastSampleNanos: Long? = null
        var deferredProbe: Runnable? = null
    }

    @Volatile
    private var fastSubscription: FastSubscription? = null

    private data class Geometry(val size: Size, val rotation: Int, val densityDpi: Int)

    private data class PendingCapture(
        val continuation: CancellableContinuation<CapturedFrame?>,
        val waitForFreshFrame: Boolean,
        val safeScreenBounds: PixelBox?,
        val screenSize: Size,
        val displayRotationDegrees: Int
    )

    // Only the capture thread touches these fields, including during shutdown.
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var readerGeometry: Geometry? = null
    private var reportedContent: Pair<Geometry, Size>? = null
    private val frameGate = CaptureFrameGate()
    private var latestImage: Image? = null
    private var latestContent = FrameContent.TRANSPARENT
    private var latestImageSeq = 0L
    private var lastCleanConsumedSeq = 0L
    private var pending: PendingCapture? = null
    private var pendingTimeout: Runnable? = null

    private val callback = object : MediaProjection.Callback() {
        override fun onStop() {
            release()
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            if (released.get() || width <= 0 || height <= 0) return
            try {
                val screen = screenGeometry()
                val size = Size(width, height)
                reportedContent = screen to size
                if (display != null) ensureReader(screen.copy(size = size))
            } catch (_: RuntimeException) {
                finish(null)
            }
        }
    }

    init {
        try {
            projection.registerCallback(callback, handler)
        } catch (e: RuntimeException) {
            release()
            throw e
        }
    }

    internal suspend fun awaitStop() = stopped.await()

    /** Callbacks run on the capture thread. Only the small luma grid leaves this thread. */
    fun setFastFrameListener(minIntervalMs: Long = 65L, listener: ((FastFrameSample) -> Unit)?) {
        fastSubscription = listener?.let {
            FastSubscription(TimeUnit.MILLISECONDS.toNanos(minIntervalMs.coerceAtLeast(0L)), it)
        }
    }

    fun setCleanCapturePaused(paused: Boolean) {
        if (paused) {
            cleanCapturePause.set(Any())
            return
        }
        val pause = cleanCapturePause.get() ?: return
        handler.post {
            if (released.get() || cleanCapturePause.get() !== pause) return@post
            // VirtualDisplay queues RGBA buffers on the monotonic clock. Keep the timestamp
            // cutoff as well as the sequence cutoff for buffers delivered after the drain.
            val resumedAfterNanos = System.nanoTime()
            try {
                // Drain buffers already queued, even if their image callbacks haven't run yet.
                reader?.let { cacheLatest(it) }
            } catch (_: RuntimeException) {
                clearLatest()
            } finally {
                frameGate.discardFastSamplesThrough(
                    maxOf(latestImageSeq, lastCleanConsumedSeq), resumedAfterNanos
                )
                fastSubscription?.lastSampleNanos = null
                // An old resume cannot unpause a newer capture.
                cleanCapturePause.compareAndSet(pause, null)
            }
        }
    }

    fun warmUpReader() {
        handler.post {
            if (released.get()) return@post
            try {
                val screen = screenGeometry()
                val size = reportedContent?.takeIf { it.first == screen }?.second ?: screen.size
                ensureReader(screen.copy(size = size))
            } catch (_: RuntimeException) {
                // A subsequent explicit capture can retry if the projection is still usable.
            }
        }
    }

    suspend fun captureOnce(): Bitmap? = captureFrame(waitForFreshFrame = true)

    suspend fun captureFrame(waitForFreshFrame: Boolean = true): Bitmap? =
        captureFrameWithMeta(waitForFreshFrame = waitForFreshFrame)?.bitmap

    suspend fun captureFrameWithMeta(
        waitForFreshFrame: Boolean = true,
        safeScreenBounds: PixelBox? = null,
        hiddenAtNanos: Long = 0L
    ): CapturedFrame? = captureLock.withLock {
        if (released.get()) return@withLock null
        suspendCancellableCoroutine { request ->
            request.invokeOnCancellation {
                handler.post { if (pending?.continuation === request) finish(null) }
            }
            val posted = handler.post {
                if (!request.isActive) return@post
                if (released.get()) {
                    request.resume(null)
                    return@post
                }
                try {
                    val screen = screenGeometry()
                    // Rotation may happen before the new captured-content size is reported.
                    val size = reportedContent?.takeIf { it.first == screen }?.second ?: screen.size
                    pending = PendingCapture(
                        continuation = request,
                        waitForFreshFrame = waitForFreshFrame,
                        safeScreenBounds = safeScreenBounds,
                        screenSize = screen.size,
                        displayRotationDegrees = surfaceRotationToDegrees(screen.rotation)
                    )
                    val source = ensureReader(screen.copy(size = size))

                    cacheLatest(source)
                    val ready = waitForFreshFrame && cleanCapturePause.get() != null &&
                        frameGate.usableDuringHide(
                            hiddenAtNanos, latestImage?.timestamp ?: 0L, System.nanoTime(),
                            latestImageSeq, lastCleanConsumedSeq, latestContent
                        )
                    if (ready || (!waitForFreshFrame && latestImage != null)) {
                        finishFromLatest(capturedDuringHide = ready)
                        return@post
                    }

                    val timeout = Runnable {
                        if (pending?.continuation === request) {
                            try {
                                reader?.let { cacheLatest(it) }
                                finishFromLatest(timedOut = true)
                            } catch (_: RuntimeException) {
                                finish(null)
                            }
                        }
                    }
                    pendingTimeout = timeout
                    val timeoutMs = if (waitForFreshFrame) FRESH_FRAME_TIMEOUT_MS else PROBE_TIMEOUT_MS
                    if (!handler.postDelayed(timeout, timeoutMs)) finish(null)
                } catch (_: RuntimeException) {
                    if (pending?.continuation === request) {
                        finish(null)
                    } else if (request.isActive) {
                        request.resume(null)
                    }
                }
            }
            if (!posted) request.resume(null)
        }
    }

    @Suppress("DEPRECATION")
    private fun screenGeometry(): Geometry {
        val wm = requireNotNull(context.getSystemService(WindowManager::class.java))
        val screen = wm.defaultDisplay
        val size = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            Size(bounds.width(), bounds.height())
        } else {
            val metrics = DisplayMetrics()
            screen.getRealMetrics(metrics)
            Size(metrics.widthPixels, metrics.heightPixels)
        }
        return Geometry(size, screen.rotation, context.resources.configuration.densityDpi)
    }

    private fun ensureReader(geometry: Geometry): ImageReader {
        val previous = reader
        val oldGeometry = readerGeometry
        val (size, rotation, dpi) = geometry
        if (previous != null && oldGeometry?.size == size && oldGeometry.rotation == rotation) {
            if (oldGeometry.densityDpi != dpi) {
                display?.resize(size.width, size.height, dpi)
                readerGeometry = geometry
            }
            return previous
        }

        // One held image leaves two slots for acquireLatestImage() to discard older buffers.
        val next = ImageReader.newInstance(size.width, size.height, PixelFormat.RGBA_8888, 3)
        try {
            next.setOnImageAvailableListener({ source ->
                if (source !== reader || released.get()) return@setOnImageAvailableListener
                try {
                    if (!cacheLatest(source)) return@setOnImageAvailableListener
                    if (pending != null) finishFromLatest() else dispatchFastSample()
                } catch (_: RuntimeException) {
                    finish(null)
                }
            }, handler)

            val current = display
            if (current == null) {
                display = checkNotNull(
                    projection.createVirtualDisplay(
                        "ScreenTranslator", size.width, size.height, dpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        next.surface, null, handler
                    )
                )
            } else {
                if (oldGeometry?.size != size || oldGeometry.densityDpi != dpi) {
                    current.resize(size.width, size.height, dpi)
                }
                current.setSurface(next.surface)
            }
        } catch (error: RuntimeException) {
            closeReader(next)
            // A failed first creation may already have consumed the consent token.
            if (display == null || error is SecurityException) release()
            throw error
        }

        reader = next
        readerGeometry = geometry
        clearLatest()
        frameGate.onReaderChanged()
        previous?.let(::closeReader)
        return next
    }

    private fun cacheLatest(source: ImageReader): Boolean {
        val image = source.acquireLatestImage() ?: return false
        val content = try {
            image.rgbaPlane()?.content() ?: FrameContent.TRANSPARENT
        } catch (error: RuntimeException) {
            image.close()
            throw error
        }
        if (content == FrameContent.TRANSPARENT) {
            // Keep any usable fallback. An uninitialized surface isn't a black page.
            image.close()
            return false
        }
        clearLatest()
        latestImage = image
        latestContent = content
        latestImageSeq++
        frameGate.onImage(content)
        return true
    }

    private fun Image.rgbaPlane(): RgbaPlane? = planes.firstOrNull()?.let { plane ->
        RgbaPlane.wrap(plane.buffer, width, height, plane.pixelStride, plane.rowStride)
    }

    // A static reader may emit just one buffer after a turn. Coalesce the
    // throttled tail instead of losing it forever when there is no next buffer.
    private fun dispatchFastSample() {
        val subscription = fastSubscription ?: return
        if (cleanCapturePause.get() != null) return
        val capturedNanos = System.nanoTime()
        val last = subscription.lastSampleNanos
        if (last != null && capturedNanos - last < subscription.intervalNanos) {
            if (subscription.deferredProbe == null) {
                val remaining = subscription.intervalNanos - (capturedNanos - last)
                val tail = Runnable {
                    subscription.deferredProbe = null
                    if (fastSubscription === subscription && pending == null && !released.get()) {
                        dispatchFastSample()
                    }
                }
                if (handler.postDelayed(tail, 1 + remaining / 1_000_000L)) subscription.deferredProbe = tail
            }
            return
        }
        subscription.deferredProbe?.let { handler.removeCallbacks(it) }
        subscription.deferredProbe = null
        val image = latestImage ?: return
        if (!frameGate.canDispatchFastSample(latestImageSeq, image.timestamp, latestContent)) return
        val geometry = readerGeometry ?: return
        val sample = image.rgbaPlane()?.sample() ?: return
        if (released.get() || cleanCapturePause.get() != null || fastSubscription !== subscription) return
        subscription.lastSampleNanos = capturedNanos
        val frame = FastFrameSample(
            frameIdSeq.incrementAndGet(), capturedNanos, sample, image.width, image.height,
            surfaceRotationToDegrees(geometry.rotation)
        )
        runCatching { subscription.listener(frame) }
    }

    private fun clearLatest() {
        latestImage?.let { runCatching { it.close() } }
        latestImage = null
    }

    private fun finishFromLatest(timedOut: Boolean = false, capturedDuringHide: Boolean = false) {
        val current = pending
        val frame = if (current != null && current.continuation.isActive && !released.get()) {
            latestImage?.let { image ->
                if (current.waitForFreshFrame && !frameGate.canFinishCleanCapture(latestContent, timedOut)) return
                val sample = requireNotNull(image.rgbaPlane()).sample()
                val bitmap = copyPixels(image)
                try {
                    buildCapturedFrame(bitmap, current, sample).copy(
                        capturedDuringHide = capturedDuringHide, waitedForTimeout = timedOut
                    ).also {
                        if (current.waitForFreshFrame) {
                            lastCleanConsumedSeq = latestImageSeq
                            frameGate.onCleanFrameCaptured()
                        }
                    }
                } catch (error: RuntimeException) {
                    bitmap.recycle()
                    throw error
                }
            }
        } else {
            null
        }
        finish(frame)
    }

    private fun buildCapturedFrame(
        bitmap: Bitmap,
        request: PendingCapture,
        sample: GrayscaleSample
    ): CapturedFrame {
        val frameId = frameIdSeq.incrementAndGet()
        val timestampMs = System.currentTimeMillis()
        val captureWidth = bitmap.width
        val captureHeight = bitmap.height
        val contentBounds = if (request.waitForFreshFrame) {
            FrameCoordinateMapper.detectContentBounds(captureWidth, captureHeight, bitmap::getPixel)
        } else {
            PixelBox(0, 0, captureWidth, captureHeight)
        }
        val latestGeometry = runCatching { screenGeometry() }.getOrNull()
            ?.takeIf { readerGeometry == null || it.rotation == readerGeometry?.rotation }
        val screenSize = latestGeometry?.size ?: request.screenSize
        val screenWidth = screenSize.width.coerceAtLeast(1)
        val screenHeight = screenSize.height.coerceAtLeast(1)
        val fullScreen = PixelBox(0, 0, screenWidth, screenHeight)
        val safeBounds = request.safeScreenBounds
            ?.intersect(fullScreen)
            ?.takeUnless { it.isEmpty }
            ?: fullScreen
        val displayRotationDegrees = latestGeometry?.let { surfaceRotationToDegrees(it.rotation) }
            ?: request.displayRotationDegrees
        val meta = FrameCaptureMetadata(
            frameId = frameId,
            timestampMs = timestampMs,
            captureWidth = captureWidth,
            captureHeight = captureHeight,
            contentBoundsInFrame = contentBounds,
            ocrInputWidth = captureWidth,
            ocrInputHeight = captureHeight,
            cropLeft = 0,
            cropTop = 0,
            scaleX = 1f,
            scaleY = 1f,
            rotationDegrees = 0,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            safeScreenBounds = safeBounds
        )
        return CapturedFrame(
            bitmap = bitmap,
            meta = meta,
            displayRotationDegrees = displayRotationDegrees,
            captureSample = sample
        )
    }

    private fun surfaceRotationToDegrees(rotation: Int): Int = when (rotation) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }

    private fun copyPixels(image: Image): Bitmap {
        val plane = image.planes.first()
        val buffer = plane.buffer
        val source = buffer.duplicate().order(buffer.order())
        val stride = plane.pixelStride
        val rowStride = plane.rowStride
        val width = image.width
        val height = image.height
        val rowBytes = width * 4
        val start = source.position()
        require(stride >= 4 && rowStride >= (width - 1) * stride + 4)
        require(source.remaining() >= (height - 1) * rowStride + (width - 1) * stride + 4)

        val pixels = if (stride == 4 && rowStride == rowBytes) {
            source
        } else {
            // The last row need only contain its visible pixels, not the trailing padding.
            val packed = ByteBuffer.allocate(rowBytes * height).order(source.order())
            for (y in 0 until height) {
                val row = start + y * rowStride
                if (stride == 4) {
                    source.position(row)
                    source.get(packed.array(), y * rowBytes, rowBytes)
                } else {
                    for (x in 0 until width) {
                        packed.putInt(y * rowBytes + x * 4, source.getInt(row + x * stride))
                    }
                }
            }
            packed
        }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.copyPixelsFromBuffer(pixels)
            return bitmap
        } catch (error: RuntimeException) {
            bitmap.recycle()
            throw error
        }
    }

    private fun finish(frame: CapturedFrame?) {
        val current = pending
        pending = null
        pendingTimeout?.let { handler.removeCallbacks(it) }
        pendingTimeout = null
        val request = current?.continuation
        if (request != null && request.isActive && !released.get()) {
            // Cancellation may win after resume, before the service receives the frame.
            request.resume(frame) { _, dropped, _ -> dropped?.bitmap?.recycle() }
        } else {
            frame?.bitmap?.recycle()
            if (request != null && request.isActive) request.resume(null)
        }
    }

    private fun closeReader(source: ImageReader) {
        runCatching { source.setOnImageAvailableListener(null, null) }
        runCatching { source.close() }
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        fastSubscription = null
        handler.post {
            finish(null)
            runCatching { display?.release() }
            display = null
            clearLatest()
            reader?.let(::closeReader)
            reader = null
            runCatching { projection.unregisterCallback(callback) }
            runCatching { projection.stop() }
            stopped.complete(Unit)
            thread.quitSafely()
        }
    }

    private companion object {
        const val PROBE_TIMEOUT_MS = 600L
        const val FRESH_FRAME_TIMEOUT_MS = 450L
    }
}
