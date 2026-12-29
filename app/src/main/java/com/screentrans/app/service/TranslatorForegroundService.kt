package com.screentrans.app.service

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Paint
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Display
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import com.screentrans.app.MainActivity
import com.screentrans.app.R
import com.screentrans.app.capture.CapturedFrame
import com.screentrans.app.capture.ScreenCaptureManager
import com.screentrans.app.inpaint.MangaInPlaceEngine
import com.screentrans.app.model.DisplayMode
import com.screentrans.app.model.InPlaceRenderFrame
import com.screentrans.app.model.LangCode
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.RegionStatus
import com.screentrans.app.model.TranslationItem
import com.screentrans.app.model.TranslatorSessionConfig
import com.screentrans.app.ocr.FrameChangeDetector
import com.screentrans.app.ocr.GrayscaleSample
import com.screentrans.app.ocr.MlKitOcrEngine
import com.screentrans.app.overlay.FloatingBallView
import com.screentrans.app.overlay.TranslationOverlayView
import com.screentrans.app.translator.TranslationException
import com.screentrans.app.translator.TranslatorRegistry
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class TranslatorForegroundService : Service(), AutoTranslateHost<CapturedFrame, InPlaceRenderFrame> {
    companion object {
        const val ACTION_START = "com.screentrans.app.action.START"
        const val ACTION_STOP = "com.screentrans.app.action.STOP"
        const val ACTION_UPDATE_CONFIG = "com.screentrans.app.action.UPDATE_CONFIG"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_OCR_SCRIPT = "extra_ocr_script"
        const val EXTRA_SOURCE_LANG = "extra_source_lang"
        const val EXTRA_TARGET_LANG = "extra_target_lang"
        const val EXTRA_PROVIDER_ID = "extra_provider_id"
        const val EXTRA_AUTO_ENABLED = "extra_auto_enabled"
        const val EXTRA_DISPLAY_MODE = "extra_display_mode"
        const val EXTRA_DEBUG_OVERLAY = "extra_debug_overlay"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _lastActiveEngineLabel = MutableStateFlow("")
        val lastActiveEngineLabel: StateFlow<String> = _lastActiveEngineLabel.asStateFlow()

        private const val CHANNEL_ID = "screen_translation"
        private const val NOTIFICATION_ID = 1001
        private const val CAPTURE_FAILED = "截屏失败，请稍后重试"
        private const val TRANSLATION_FAILED = "翻译失败，请检查翻译接口"
        private const val PIPELINE_FAILED = "识别或翻译失败，请稍后重试"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val detector = FrameChangeDetector()
    private val diagnostics = PipelineDiagnostics()
    private val coordinator = AutoTranslateCoordinator(this, diagnostics = diagnostics)
    private val pipelineLock = Mutex()
    private val ocr = MlKitOcrEngine()
    private lateinit var displayContext: Context
    private lateinit var capture: ScreenCaptureManager
    private lateinit var windows: WindowManager
    private lateinit var overlay: TranslationOverlayView
    private lateinit var ball: FloatingBallView
    private var session = TranslatorSessionConfig()
    private var lastRenderFrame: InPlaceRenderFrame? = null
    private var lastCapturedMeta: com.screentrans.app.model.FrameCaptureMetadata? = null
    private var autoJob: Job? = null
    private var frameJob: Job? = null
    private var restoreOverlayAfterCapture = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            when (intent?.action) {
                ACTION_START -> if (!::capture.isInitialized) startSession(intent)
                ACTION_UPDATE_CONFIG -> if (_isRunning.value) {
                    updateSession(readSession(intent), refreshUnchangedConfig = true)
                } else {
                    stopSelf()
                }
                ACTION_STOP -> stopSession()
                else -> if (!_isRunning.value) stopSelf()
            }
        } catch (_: RuntimeException) {
            toast(getString(R.string.service_failed))
            stopSession()
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!_isRunning.value) return
        lastRenderFrame = null
        coordinator.onEnvironmentChanged("configuration_changed")
        frameJob?.cancel()
    }

    private fun startSession(intent: Intent) {
        promoteToForeground()
        val code = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val data = IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)
        if (code != Activity.RESULT_OK || data == null) {
            toast(getString(R.string.capture_cancelled))
            stopSelf()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            toast(getString(R.string.overlay_required))
            stopSelf()
            return
        }

        val context = overlayContext()
        displayContext = context
        windows = requireNotNull(context.getSystemService(WindowManager::class.java))
        capture = ScreenCaptureManager(context, code, data)
        // 先挂载全屏译文与顶部控制条，再挂载悬浮球，保证显示译文时仍能操作悬浮球。
        overlay = TranslationOverlayView(
            context = context,
            onDismiss = ::dismissOverlay,
            onToggleDisplayMode = ::onOverlayToggleDisplayMode,
            onToggleDebug = ::onOverlayToggleDebug
        )
        overlay.attachToWindow(windows)
        ball = FloatingBallView(
            context,
            onSingleTap = ::requestManualFrame,
            onToggleAuto = {
                updateSession(session.copy(autoTranslateEnabled = !session.autoTranslateEnabled))
            },
            onCloseRequest = ::stopSession
        )
        ball.attachToWindow(windows)
        updateSession(readSession(intent))
        _isRunning.value = true
        scope.launch {
            capture.awaitStop()
            toast("屏幕共享已结束")
            stopSession()
        }
    }

    private fun overlayContext(): Context {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return this
        val manager = requireNotNull(getSystemService(DisplayManager::class.java))
        val display = requireNotNull(manager.getDisplay(Display.DEFAULT_DISPLAY))
        return createDisplayContext(display).createWindowContext(
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null
        )
    }

    private fun promoteToForeground() {
        val name = getString(R.string.app_name)
        val manager = requireNotNull(getSystemService(NotificationManager::class.java))
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, name, NotificationManager.IMPORTANCE_LOW)
        )
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), flags
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, TranslatorForegroundService::class.java).setAction(ACTION_STOP), flags
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle(name)
            .setContentText("屏幕共享中，点按悬浮球翻译，长按切换自动连翻")
            .setContentIntent(open)
            .setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.stop_service), stop)
            .build()
        val foregroundType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, foregroundType)
    }

    private fun readSession(intent: Intent): TranslatorSessionConfig = session.copy(
        ocrScript = OcrScript.fromName(intent.getStringExtra(EXTRA_OCR_SCRIPT) ?: session.ocrScript.name),
        sourceLang = LangCode.fromCode(intent.getStringExtra(EXTRA_SOURCE_LANG) ?: session.sourceLang.code),
        targetLang = LangCode.fromCode(intent.getStringExtra(EXTRA_TARGET_LANG))
            .takeUnless { it == LangCode.AUTO } ?: session.targetLang,
        providerId = intent.getStringExtra(EXTRA_PROVIDER_ID) ?: session.providerId,
        autoTranslateEnabled = intent.getBooleanExtra(EXTRA_AUTO_ENABLED, session.autoTranslateEnabled),
        displayMode = DisplayMode.fromId(intent.getStringExtra(EXTRA_DISPLAY_MODE) ?: session.displayMode.id),
        debugOverlayEnabled = intent.getBooleanExtra(EXTRA_DEBUG_OVERLAY, session.debugOverlayEnabled)
    )

    private fun updateSession(next: TranslatorSessionConfig, refreshUnchangedConfig: Boolean = false) {
        val previous = session
        val translationSettingsChanged = previous.copy(
            autoTranslateEnabled = next.autoTranslateEnabled,
            autoIntervalMillis = next.autoIntervalMillis,
            displayMode = next.displayMode,
            debugOverlayEnabled = next.debugOverlayEnabled
        ) != next
        val presentationChanged = previous.displayMode != next.displayMode ||
            previous.debugOverlayEnabled != next.debugOverlayEnabled
        session = next
        // The API settings live on a separate screen and can change without changing the session fields.
        if (translationSettingsChanged || (refreshUnchangedConfig && previous == next)) {
            coordinator.onConfigChanged(clearOverlay = translationSettingsChanged)
            frameJob?.cancel()
        } else if (presentationChanged) {
            refreshDisplayedFramePresentation()
        }
        if (previous.autoTranslateEnabled != next.autoTranslateEnabled ||
            previous.autoIntervalMillis != next.autoIntervalMillis
        ) {
            ball.setAutoMode(next.autoTranslateEnabled)
            scheduleAuto()
        }
    }

    private fun onOverlayToggleDisplayMode(mode: DisplayMode) {
        if (session.displayMode != mode) {
            session = session.copy(displayMode = mode)
        }
        refreshDisplayedFramePresentation()
    }

    private fun onOverlayToggleDebug(enabled: Boolean) {
        if (session.debugOverlayEnabled != enabled) {
            session = session.copy(debugOverlayEnabled = enabled)
        }
        refreshDisplayedFramePresentation()
    }

    private fun refreshDisplayedFramePresentation() {
        val current = lastRenderFrame ?: return
        val updated = current.copy(
            displayMode = session.displayMode,
            debugEnabled = session.debugOverlayEnabled
        )
        lastRenderFrame = updated
        if (::overlay.isInitialized && overlay.isShowingOverlay()) {
            overlay.showInPlaceFrame(updated)
        }
    }

    private fun scheduleAuto() {
        autoJob?.cancel()
        autoJob = scope.launchAutoTicks(session.autoTranslateEnabled, session.autoIntervalMillis) {
            if (frameJob?.isCompleted != false) {
                val tick = launch(start = CoroutineStart.LAZY) {
                    pipelineLock.withLock {
                        try {
                            coordinator.onAutoTick()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: RuntimeException) {
                            diagnostics.record(
                                kind = AutoTranslateCoordinator.EVT_PROBE_SKIP,
                                generation = coordinator.currentGeneration(),
                                reason = "probe_failed",
                                overlayVisible = isOverlayShowing()
                            )
                        }
                    }
                }
                frameJob = tick
                tick.join()
            }
        }
    }

    private fun requestManualFrame() {
        frameJob?.cancel()
        val manual = scope.launch(start = CoroutineStart.LAZY) {
            // A cancelled ML Kit task may still be reading the bitmap. Let its cleanup finish first.
            pipelineLock.withLock { coordinator.onManualTrigger() }
        }
        frameJob = manual
        manual.start()
    }

    private fun dismissOverlay() {
        // Invalidate the generation before cancellation can run the capture cleanup.
        coordinator.onUserDismiss()
        frameJob?.cancel()
    }

    override fun isUserInteractingWithBall(): Boolean = ball.interacting

    override fun isOverlayShowing(): Boolean = overlay.isShowingOverlay()

    @Suppress("DEPRECATION")
    private fun computeSafeScreenBounds(): PixelBox {
        val screenWidth: Int
        val screenHeight: Int
        var left: Int
        var top: Int
        var right: Int
        var bottom: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = windows.maximumWindowMetrics
            screenWidth = metrics.bounds.width()
            screenHeight = metrics.bounds.height()
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars() or
                    WindowInsets.Type.displayCutout()
            )
            left = insets.left
            top = insets.top
            right = insets.right
            bottom = insets.bottom
        } else {
            val size = Point()
            windows.defaultDisplay.getRealSize(size)
            screenWidth = size.x
            screenHeight = size.y
            val insets = ball.rootWindowInsets
            left = insets?.stableInsetLeft ?: 0
            right = insets?.stableInsetRight ?: 0
            top = maxOf(insets?.stableInsetTop ?: 0, systemBarHeight("status_bar_height"))
            bottom = if (left > 0 || right > 0) {
                insets?.stableInsetBottom ?: 0
            } else {
                maxOf(insets?.stableInsetBottom ?: 0, systemBarHeight("navigation_bar_height"))
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                insets?.displayCutout?.let { cutout ->
                    left = maxOf(left, cutout.safeInsetLeft)
                    top = maxOf(top, cutout.safeInsetTop)
                    right = maxOf(right, cutout.safeInsetRight)
                    bottom = maxOf(bottom, cutout.safeInsetBottom)
                }
            }
        }
        if (screenWidth <= 0 || screenHeight <= 0) return PixelBox(0, 0, 0, 0)
        left = left.coerceIn(0, screenWidth - 1)
        top = top.coerceIn(0, screenHeight - 1)
        return PixelBox(
            left = left,
            top = top,
            right = (screenWidth - right).coerceIn(left + 1, screenWidth),
            bottom = (screenHeight - bottom).coerceIn(top + 1, screenHeight)
        )
    }

    override fun getContentBounds(frame: CapturedFrame): PixelBox {
        val full = PixelBox(0, 0, frame.bitmap.width, frame.bitmap.height)
        val meta = frame.meta
        val contentInFrame = meta.contentBoundsInFrame.intersect(full) ?: full
        if (meta.screenWidth <= 0 || meta.screenHeight <= 0 || meta.safeScreenBounds.isEmpty) {
            return contentInFrame
        }
        val sx = contentInFrame.width.toDouble() / meta.screenWidth.toDouble()
        val sy = contentInFrame.height.toDouble() / meta.screenHeight.toDouble()
        val safeInFrame = PixelBox(
            left = (contentInFrame.left + meta.safeScreenBounds.left * sx).roundToInt(),
            top = (contentInFrame.top + meta.safeScreenBounds.top * sy).roundToInt(),
            right = (contentInFrame.left + meta.safeScreenBounds.right * sx).roundToInt(),
            bottom = (contentInFrame.top + meta.safeScreenBounds.bottom * sy).roundToInt()
        )
        return contentInFrame.intersect(safeInFrame) ?: contentInFrame
    }

    private fun systemBarHeight(name: String): Int {
        val id = resources.getIdentifier(name, "dimen", "android")
        return if (id != 0) resources.getDimensionPixelSize(id) else 0
    }

    override fun getExcludedOverlayBoxes(): List<PixelBox> {
        val screenBoxes = listOf(ball.getScreenBounds()).filterNot { it.isEmpty } + overlay.getOccupiedScreenBoxes()
        val meta = lastCapturedMeta ?: return screenBoxes
        if (meta.screenWidth <= 0 || meta.screenHeight <= 0) return screenBoxes
        val contentInFrame = meta.contentBoundsInFrame
        if (contentInFrame.left == 0 && contentInFrame.top == 0 &&
            contentInFrame.width == meta.screenWidth && contentInFrame.height == meta.screenHeight
        ) {
            return screenBoxes
        }
        val sx = contentInFrame.width.toDouble() / meta.screenWidth.toDouble()
        val sy = contentInFrame.height.toDouble() / meta.screenHeight.toDouble()
        return screenBoxes.mapNotNull { box ->
            val mapped = PixelBox(
                left = (contentInFrame.left + box.left * sx).roundToInt(),
                top = (contentInFrame.top + box.top * sy).roundToInt(),
                right = (contentInFrame.left + box.right * sx).roundToInt(),
                bottom = (contentInFrame.top + box.bottom * sy).roundToInt()
            )
            mapped.takeUnless { it.isEmpty }
        }
    }

    override fun extractSample(frame: CapturedFrame): GrayscaleSample = detector.extractSample(frame.bitmap)

    override fun recycleFrame(frame: CapturedFrame) {
        if (!frame.bitmap.isRecycled) frame.bitmap.recycle()
    }

    override suspend fun captureProbeFrame(): CapturedFrame? =
        capture.captureFrameWithMeta(
            waitForFreshFrame = false,
            safeScreenBounds = computeSafeScreenBounds()
        )?.also { lastCapturedMeta = it.meta }

    override suspend fun captureCleanFrame(): CapturedFrame? {
        restoreOverlayAfterCapture = overlay.isShowingOverlay()
        try {
            ball.setVisibleForCapture(false)
            overlay.setVisibleForCapture(false)
            delay(120L)
            return capture.captureFrameWithMeta(
                waitForFreshFrame = true,
                safeScreenBounds = computeSafeScreenBounds()
            )?.also { lastCapturedMeta = it.meta }
        } finally {
            ball.setVisibleForCapture(true)
            // Restore the retained layout so capture failure and identical results can keep it.
            // hideOverlay() clears this flag if the layout was dismissed during capture.
            if (restoreOverlayAfterCapture) overlay.setVisibleForCapture(true)
            restoreOverlayAfterCapture = false
        }
    }

    override suspend fun runOcrAndTranslate(
        frame: CapturedFrame,
        taskId: Long,
        generation: Long
    ): OverlayRenderPayload<InPlaceRenderFrame>? {
        val config = session
        val recognizedRegions = try {
            ocr.recognizeStructured(frame.bitmap, frame.meta, config.ocrScript)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw IllegalStateException(PIPELINE_FAILED)
        }
        if (generation != coordinator.currentGeneration()) return null
        currentCoroutineContext().ensureActive()
        if (recognizedRegions.isEmpty()) return null

        val translationItems = recognizedRegions.mapNotNull { region ->
            val sourceText = region.mergedSourceText.ifBlank { region.rawOcrText }.trim()
            if (sourceText.isEmpty()) null else TranslationItem(region.regionId, sourceText)
        }
        if (translationItems.isEmpty()) return null

        val outcome = try {
            TranslatorRegistry.translateRegionsWithCache(
                context = this,
                items = translationItems,
                sourceLang = config.sourceLang,
                targetLang = config.targetLang,
                providerId = config.providerId,
                glossary = emptyMap()
            ).getOrThrow()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: TranslationException.NotConfigured) {
            throw IllegalStateException(getString(R.string.engine_not_ready))
        } catch (_: Exception) {
            throw IllegalStateException(TRANSLATION_FAILED)
        }
        if (generation != coordinator.currentGeneration()) return null
        currentCoroutineContext().ensureActive()
        _lastActiveEngineLabel.value = outcome.engineLabel

        val translatedRegions = recognizedRegions.map { region ->
            val translated = outcome.translationsById[region.regionId]?.trim().orEmpty()
            if (translated.isEmpty()) {
                region.copy(
                    translatedText = "",
                    status = RegionStatus.FALLBACK_TRANSLATION_FAILED,
                    fallbackReason = "未返回译文"
                )
            } else {
                region.copy(translatedText = translated)
            }
        }

        val density = (if (::displayContext.isInitialized) displayContext else this)
            .resources.displayMetrics.density
        val latestConfig = session
        val renderFrame = withContext(Dispatchers.Default) {
            ensureActive()
            val measurePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
            MangaInPlaceEngine.buildRenderFrame(
                frameBitmap = frame.bitmap,
                meta = frame.meta,
                regions = translatedRegions,
                engineLabel = outcome.engineLabel,
                displayMode = latestConfig.displayMode,
                debugEnabled = latestConfig.debugOverlayEnabled,
                density = density,
                measureWidth = { text, sizePx ->
                    measurePaint.textSize = sizePx
                    measurePaint.measureText(text)
                },
                lineHeight = { sizePx ->
                    measurePaint.textSize = sizePx
                    val fm = measurePaint.fontMetrics
                    ceil(maxOf(fm.bottom - fm.top, 1.25f * sizePx))
                }
            )
        }
        if (generation != coordinator.currentGeneration()) return null
        currentCoroutineContext().ensureActive()
        if (renderFrame.items.isEmpty() && renderFrame.compatBlocks.isEmpty()) return null

        val signature = AutoTranslateCoordinator.computeSignature(buildList {
            add(outcome.engineLabel)
            add(renderFrame.displayMode.id)
            add(renderFrame.debugEnabled.toString())
            for (item in renderFrame.items) {
                val box = item.screenSourceBox
                add(item.region.status.name)
                add("${box.left},${box.top},${box.right},${box.bottom}")
                item.patchScreenBox?.let { p -> add("p:${p.left},${p.top},${p.right},${p.bottom}") }
                add(item.textColor.toString())
                add(item.region.translatedText.trim())
            }
        })
        return OverlayRenderPayload(listOf(renderFrame), signature, outcome.engineLabel)
    }

    override fun showOverlay(payload: OverlayRenderPayload<InPlaceRenderFrame>) {
        val renderFrame = payload.items.firstOrNull() ?: return
        val synced = renderFrame.copy(
            displayMode = session.displayMode,
            debugEnabled = session.debugOverlayEnabled
        )
        lastRenderFrame = synced
        overlay.showInPlaceFrame(synced)
    }

    override fun hideOverlay() {
        restoreOverlayAfterCapture = false
        lastRenderFrame = null
        overlay.clearBlocks()
    }

    override fun setBusy(busy: Boolean) = ball.setBusy(busy)

    override fun notifyError(message: String, automatic: Boolean) {
        toast(when (message) {
            CAPTURE_FAILED, TRANSLATION_FAILED, getString(R.string.engine_not_ready) -> message
            else -> PIPELINE_FAILED
        })
    }

    override fun notifyEmpty(automatic: Boolean) {
        if (!automatic) toast("未识别到文字，请检查识别语系")
    }

    override suspend fun awaitSettleDelay(millis: Long) = delay(millis)

    private fun toast(message: String) {
        Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
    }

    private fun stopSession() {
        scope.cancel()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        lastRenderFrame = null
        if (::capture.isInitialized) capture.release()
        runCatching { ocr.close() }
        runCatching { TranslatorRegistry.closeOfflineTranslators() }
        if (::ball.isInitialized) runCatching { ball.detachFromWindow(windows) }
        if (::overlay.isInitialized) runCatching { overlay.detachFromWindow(windows) }
        _isRunning.value = false
        _lastActiveEngineLabel.value = ""
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}

internal fun CoroutineScope.launchAutoTicks(
    enabled: Boolean,
    intervalMillis: Long,
    tick: suspend CoroutineScope.() -> Unit
): Job? {
    if (!enabled) return null
    return launch {
        while (isActive) {
            delay(intervalMillis)
            tick()
        }
    }
}
