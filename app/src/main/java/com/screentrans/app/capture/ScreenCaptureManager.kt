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
import android.view.WindowManager
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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

    private data class Geometry(val size: Size, val rotation: Int, val densityDpi: Int)

    // Only the capture thread touches these fields, including during shutdown.
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var readerGeometry: Geometry? = null
    private var reportedContent: Pair<Geometry, Size>? = null
    private var latestImage: Image? = null
    private var pending: CancellableContinuation<Bitmap?>? = null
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

    suspend fun captureOnce(): Bitmap? = captureFrame(waitForFreshFrame = true)

    suspend fun captureFrame(waitForFreshFrame: Boolean = true): Bitmap? = captureLock.withLock {
        if (released.get()) return@withLock null
        suspendCancellableCoroutine { request ->
            request.invokeOnCancellation {
                handler.post { if (pending === request) finish(null) }
            }
            val posted = handler.post {
                if (!request.isActive) return@post
                if (released.get()) {
                    request.resume(null)
                    return@post
                }
                pending = request
                try {
                    val screen = screenGeometry()
                    // Rotation may happen before the new captured-content size is reported.
                    val size = reportedContent?.takeIf { it.first == screen }?.second ?: screen.size
                    val source = ensureReader(screen.copy(size = size))

                    // Drain queued buffers. For a clean capture this frame is only a timeout fallback.
                    cacheLatest(source)
                    if (!waitForFreshFrame && latestImage != null) {
                        finishFromLatest()
                        return@post
                    }

                    val timeout = Runnable {
                        if (pending === request) {
                            try {
                                reader?.let { cacheLatest(it) }
                                finishFromLatest()
                            } catch (_: RuntimeException) {
                                finish(null)
                            }
                        }
                    }
                    pendingTimeout = timeout
                    val timeoutMs = if (waitForFreshFrame) FRESH_FRAME_TIMEOUT_MS else PROBE_TIMEOUT_MS
                    if (!handler.postDelayed(timeout, timeoutMs)) finish(null)
                } catch (_: RuntimeException) {
                    finish(null)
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
                    if (cacheLatest(source) && pending != null) finishFromLatest()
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
        previous?.let(::closeReader)
        return next
    }

    private fun cacheLatest(source: ImageReader): Boolean {
        val image = source.acquireLatestImage() ?: return false
        clearLatest()
        latestImage = image
        return true
    }

    private fun clearLatest() {
        latestImage?.let { runCatching { it.close() } }
        latestImage = null
    }

    private fun finishFromLatest() {
        val bitmap = if (pending?.isActive == true && !released.get()) {
            latestImage?.let(::copyPixels)
        } else {
            null
        }
        finish(bitmap)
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

    private fun finish(bitmap: Bitmap?) {
        val request = pending
        pending = null
        pendingTimeout?.let { handler.removeCallbacks(it) }
        pendingTimeout = null
        if (request != null && request.isActive && !released.get()) {
            // Cancellation may win after resume, before the service receives the bitmap.
            request.resume(bitmap) { _, dropped, _ -> dropped?.recycle() }
        } else {
            bitmap?.recycle()
            if (request != null && request.isActive) request.resume(null)
        }
    }

    private fun closeReader(source: ImageReader) {
        runCatching { source.setOnImageAvailableListener(null, null) }
        runCatching { source.close() }
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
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
