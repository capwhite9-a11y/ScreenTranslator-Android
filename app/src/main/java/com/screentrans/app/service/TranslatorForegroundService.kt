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
import android.view.Choreographer
import android.view.Display
import android.view.Surface
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import com.screentrans.app.MainActivity
import com.screentrans.app.R
import com.screentrans.app.capture.CapturedFrame
import com.screentrans.app.capture.FastFrameSample
import com.screentrans.app.capture.ScreenCaptureManager
import com.screentrans.app.inpaint.MangaInPlaceEngine
import com.screentrans.app.model.ApiProtocol
import com.screentrans.app.model.DebugPreviewStage
import com.screentrans.app.model.DisplayMode
import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.InPlaceRenderFrame
import com.screentrans.app.model.LangCode
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.RegionStatus
import com.screentrans.app.model.SmartIdleDelay
import com.screentrans.app.model.TranslationItem
import com.screentrans.app.model.TranslationTriggerMode
import com.screentrans.app.model.TranslatorSessionConfig
import com.screentrans.app.ocr.FrameChangeDetector
import com.screentrans.app.ocr.GrayscaleSample
import com.screentrans.app.ocr.MlKitOcrEngine
import com.screentrans.app.overlay.FloatingBallView
import com.screentrans.app.overlay.FullTextReaderActivity
import com.screentrans.app.overlay.FullTextReaderBridge
import com.screentrans.app.overlay.FullTextReaderCallback
import com.screentrans.app.overlay.FullTextReaderSnapshot
import com.screentrans.app.overlay.TranslationOverlayView
import com.screentrans.app.overlay.feedbackLabel
import com.screentrans.app.translator.TranslationContentFilter
import com.screentrans.app.translator.TranslationException
import com.screentrans.app.translator.TranslationMemoryCache
import com.screentrans.app.translator.TranslatorRegistry
import com.screentrans.app.translator.VisionContextEncoder
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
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
        const val EXTRA_TRIGGER_MODE = "extra_trigger_mode"
        const val EXTRA_SMART_IDLE_DELAY_MS = "extra_smart_idle_delay_ms"
        const val EXTRA_DISPLAY_MODE = "extra_display_mode"
        const val EXTRA_DEBUG_OVERLAY = "extra_debug_overlay"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _activeTriggerMode = MutableStateFlow(TranslationTriggerMode.MANUAL)
        val activeTriggerMode: StateFlow<TranslationTriggerMode> = _activeTriggerMode.asStateFlow()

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
    private data class ProbeGeometry(
        val screenBounds: PixelBox,
        val safeScreenBounds: PixelBox,
        val excludedOverlayBoxes: List<PixelBox>
    )

    private data class PendingFastProbe(val frame: FastFrameSample, val geometry: ProbeGeometry)

    @Volatile
    private var cachedProbeGeometry: ProbeGeometry? = null
    private val pendingFastProbe = AtomicReference<PendingFastProbe?>(null)
    private val fastProbePosted = AtomicBoolean(false)
    private val ballGeometryListener = ViewTreeObserver.OnPreDrawListener {
        refreshProbeExclusions()
        true
    }
    private var lastDisplayRotation = -1
    private var acceptFastSamplesAfterNanos = 0L
    private var cleanCaptureInProgress = false
    private var fastSamplingActive = false
    private var session = TranslatorSessionConfig()
    private var lastRenderFrame: InPlaceRenderFrame? = null
    private var lastCapturedMeta: FrameCaptureMetadata? = null
    private var autoJob: Job? = null
    private var frameJob: Job? = null
    private var slowSettleJob: Job? = null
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
        val rotation = displayRotationDegrees()
        invalidateGeometry(if (rotation != lastDisplayRotation) "display_rotation_changed" else "configuration_changed", rotation)
    }

    private fun startSession(intent: Intent) {
        val initial = readSession(intent)
        promoteToForeground(initial)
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
            onToggleDebug = ::onOverlayToggleDebug,
            onCycleDebugStage = ::onCycleDebugStage,
            diagnosticsSummaryProvider = ::fastClearDiagnosticsSummary,
            onOpenFullTextReader = ::openFullTextReaderActivity,
            rawOcrSummaryProvider = ::rawOcrDiagnosticsSummary,
            versionProvider = { coordinator.currentContentVersion() to coordinator.currentGeometryVersion() }
        )
        overlay.attachToWindow(windows)
        ball = FloatingBallView(
            context,
            onSingleTap = ::requestManualFrame,
            onToggleAuto = {
                val mode = if (session.isSmartIdleMode) TranslationTriggerMode.MANUAL
                    else TranslationTriggerMode.SMART_IDLE
                updateSession(session.withTriggerMode(mode))
                toast("已切换：${mode.feedbackLabel(session.smartIdleDelayMs)}")
            },
            onCloseRequest = ::stopSession
        )
        ball.attachToWindow(windows)
        ball.viewTreeObserver.addOnPreDrawListener(ballGeometryListener)
        overlay.onOccupiedScreenBoxesChanged = ::refreshProbeExclusions
        lastDisplayRotation = displayRotationDegrees()
        refreshProbeGeometry()
        updateSession(initial)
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

    private fun promoteToForeground(config: TranslatorSessionConfig) {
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
            .setContentText("${config.triggerMode.feedbackLabel(config.smartIdleDelayMs)}，点按悬浮球立即翻译，长按切换模式")
            .setOnlyAlertOnce(true)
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
        smartIdleDelayMs = SmartIdleDelay.sanitizeMillis(
            intent.getLongExtra(EXTRA_SMART_IDLE_DELAY_MS, SmartIdleDelay.DEFAULT_MILLIS)
        ),
        displayMode = DisplayMode.fromId(intent.getStringExtra(EXTRA_DISPLAY_MODE) ?: session.displayMode.id),
        debugOverlayEnabled = intent.getBooleanExtra(EXTRA_DEBUG_OVERLAY, session.debugOverlayEnabled)
    ).withTriggerMode(
        intent.getStringExtra(EXTRA_TRIGGER_MODE)?.let { TranslationTriggerMode.fromId(it) }
            ?: if (intent.getBooleanExtra(EXTRA_AUTO_ENABLED, session.isSmartIdleMode)) {
                TranslationTriggerMode.SMART_IDLE
            } else {
                TranslationTriggerMode.MANUAL
            }
    )

    private fun updateSession(next: TranslatorSessionConfig, refreshUnchangedConfig: Boolean = false) {
        val previous = session
        val translationSettingsChanged = previous.withTriggerMode(next.triggerMode).copy(
            smartIdleDelayMs = next.smartIdleDelayMs,
            autoIntervalMillis = next.autoIntervalMillis,
            displayMode = next.displayMode,
            debugOverlayEnabled = next.debugOverlayEnabled
        ) != next
        val presentationChanged = previous.displayMode != next.displayMode ||
            previous.debugOverlayEnabled != next.debugOverlayEnabled
        session = next
        coordinator.setSmartIdleDelayMs(session.smartIdleDelayMs)
        _activeTriggerMode.value = next.triggerMode
        if (previous.sourceLang != next.sourceLang ||
            previous.targetLang != next.targetLang ||
            previous.ocrScript != next.ocrScript
        ) {
            TranslatorRegistry.clearTranslationHistory()
        }
        // The API settings live on a separate screen and can change without changing the session fields.
        if (translationSettingsChanged || (refreshUnchangedConfig && previous == next)) {
            coordinator.onConfigChanged(clearOverlay = translationSettingsChanged)
            frameJob?.cancel()
        } else if (presentationChanged) {
            refreshDisplayedFramePresentation()
        }
        val starting = !_isRunning.value
        val modeChanged = previous.triggerMode != next.triggerMode
        val delayChanged = previous.smartIdleDelayMs != next.smartIdleDelayMs
        if (starting || modeChanged) {
            syncFastSampling(forceReset = true)
        }
        if (starting || modeChanged || delayChanged) {
            ball.setTriggerMode(next.triggerMode, next.smartIdleDelayMs)
            if (!starting) promoteToForeground(next)
        }
        if (starting || modeChanged || delayChanged || previous.autoIntervalMillis != next.autoIntervalMillis) {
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

    private fun onCycleDebugStage() {
        val frame = lastRenderFrame ?: return
        if (!frame.debugEnabled) return
        updateDisplayedFrame(frame.copy(debugPreviewStage = frame.debugPreviewStage.next()))
    }

    private fun refreshDisplayedFramePresentation() {
        val current = lastRenderFrame ?: return
        val enableDebug = session.debugOverlayEnabled
        updateDisplayedFrame(current.copy(
            displayMode = session.displayMode,
            debugEnabled = enableDebug,
            debugPreviewStage = if (enableDebug) current.debugPreviewStage else DebugPreviewStage.FINAL_TYPESET
        ))
        if (enableDebug && !current.debugEnabled && current.items.any { it.debugOriginalRoiArgb == null }) {
            requestManualFrame()
        }
    }

    private fun updateDisplayedFrame(frame: InPlaceRenderFrame) {
        lastRenderFrame = frame
        if (overlay.isShowingOverlay() || restoreOverlayAfterCapture) {
            overlay.showInPlaceFrame(frame, visibleForCapture = !cleanCaptureInProgress)
        }
    }

    private fun syncFastSampling(forceReset: Boolean = false) {
        if (!::capture.isInitialized || !::overlay.isInitialized) return
        val shouldMonitor = session.isSmartIdleMode || overlay.isShowingOverlay() || frameJob?.isActive == true
        if (shouldMonitor && (!fastSamplingActive || forceReset)) {
            setFastSampling(true)
        } else if (!shouldMonitor && (fastSamplingActive || forceReset)) {
            setFastSampling(false)
        }
    }

    private fun setFastSampling(enabled: Boolean) {
        fastSamplingActive = enabled
        acceptFastSamplesAfterNanos = System.nanoTime()
        pendingFastProbe.set(null)
        if (!enabled) {
            capture.setFastFrameListener(listener = null)
            slowSettleJob?.cancel()
            return
        }
        refreshProbeGeometry()
        capture.warmUpReader()
        capture.setFastFrameListener(minIntervalMs = 65L) { fast ->
            val geometry = cachedProbeGeometry ?: return@setFastFrameListener
            pendingFastProbe.set(PendingFastProbe(fast, geometry))
            postLatestFastProbe()
        }
    }

    private fun postLatestFastProbe() {
        if (!fastProbePosted.compareAndSet(false, true)) return
        scope.launch(Dispatchers.Main.immediate) {
            try {
                pendingFastProbe.getAndSet(null)?.let(::handleFastProbe)
            } finally {
                fastProbePosted.set(false)
                if (pendingFastProbe.get() != null) postLatestFastProbe()
            }
        }
    }

    private fun handleFastProbe(probe: PendingFastProbe) {
        if (FullTextReaderBridge.isReaderOpen) return
        val fast = probe.frame
        val manualClearOnly = !session.isSmartIdleMode
        // All View state and coordinator host callbacks are confined to the main thread.
        if ((manualClearOnly && !overlay.isShowingOverlay() && frameJob?.isActive != true) ||
            cleanCaptureInProgress || ball.interacting ||
            fast.capturedNanos < acceptFastSamplesAfterNanos
        ) return
        val rotation = displayRotationDegrees()
        if (rotation != lastDisplayRotation) {
            invalidateGeometry("display_rotation_changed", rotation)
            return
        }
        if (fast.displayRotationDegrees != rotation || fast.frameWidth <= 0 || fast.frameHeight <= 0) return
        val frameBounds = PixelBox(0, 0, fast.frameWidth, fast.frameHeight)
        val geometry = probe.geometry
        val source = geometry.screenBounds
        if (source.isEmpty) return
        val sx = frameBounds.width.toDouble() / source.width
        val sy = frameBounds.height.toDouble() / source.height
        fun map(box: PixelBox) = PixelBox(
            ((box.left - source.left) * sx).roundToInt(),
            ((box.top - source.top) * sy).roundToInt(),
            ((box.right - source.left) * sx).roundToInt(),
            ((box.bottom - source.top) * sy).roundToInt()
        ).intersect(frameBounds)
        val contentBounds = map(geometry.safeScreenBounds) ?: frameBounds
        val excluded = geometry.excludedOverlayBoxes.mapNotNull(::map)
        val changed = coordinator.onFastProbeSample(
            fast.sample, contentBounds, excluded, fast.frameId, fast.capturedNanos,
            scheduleFollowUp = !manualClearOnly
        )
        if (changed) {
            slowSettleJob?.cancel()
            frameJob?.cancel()
            if (manualClearOnly) {
                // 手动翻译模式：翻页/滑动瞬间立即清旧译文与补丁并取消在途旧任务，但绝不自动重新翻译。
                syncFastSampling()
                return
            }
            val contentVersion = coordinator.currentContentVersion()
            val settle = scope.launch(start = CoroutineStart.LAZY) {
                pipelineLock.withLock { coordinator.onFastChangeSettleAndTranslate(contentVersion) }
            }
            slowSettleJob = settle
            frameJob = settle
            settle.start()
        }
    }

    private fun invalidateGeometry(reason: String, rotation: Int) {
        lastDisplayRotation = rotation
        acceptFastSamplesAfterNanos = System.nanoTime()
        pendingFastProbe.set(null)
        lastCapturedMeta = null
        FullTextReaderBridge.markStale(reason, shouldCloseActivity = false)
        coordinator.onEnvironmentChanged(reason)
        frameJob?.cancel()
        refreshProbeGeometry()
        syncFastSampling()
        if (fastSamplingActive) capture.warmUpReader()
    }

    private fun fastClearDiagnosticsSummary(): String =
        diagnostics.computeClearLatencyReport().formatSummary()

    private fun rawOcrDiagnosticsSummary(): String {
        val stats = ocr.lastFrameStats ?: return ""
        return buildString {
            append("识别器原始输出（过滤前）：${stats.rawBlockCount} 块 / ${stats.rawLineCount} 行")
            if (stats.koreanSfxCandidates > 0) {
                append(" · 韩文效果字候选 ${stats.koreanSfxCandidates} / 检出 ${stats.koreanSfxRecovered}")
            }
        }
    }

    private val fullTextReaderCallback = object : FullTextReaderCallback {
        override fun onReturnToOverlay(
            sessionId: Long,
            expectedContentVersion: Long,
            expectedGeometryVersion: Long
        ): Boolean {
            val unchanged = coordinator.isTaskValid(expectedContentVersion, expectedGeometryVersion) &&
                lastRenderFrame != null
            if (unchanged) {
                overlay.setVisibleForCapture(true)
            } else {
                overlay.clearBlocks()
            }
            acceptFastSamplesAfterNanos = System.nanoTime()
            syncFastSampling()
            return unchanged
        }

        override fun onDismissOverlay(sessionId: Long, expectedContentVersion: Long) {
            dismissOverlay()
        }

        override fun onReaderLeftApp(sessionId: Long, reason: String) {
            coordinator.onLeftTargetApp(reason)
            slowSettleJob?.cancel()
            frameJob?.cancel()
            syncFastSampling()
        }
    }

    private fun openFullTextReaderActivity(snapshot: FullTextReaderSnapshot) {
        val sessionId = FullTextReaderBridge.openSession(snapshot, fullTextReaderCallback)
        val intent = FullTextReaderActivity.createIntent(this, sessionId)
        try {
            startActivity(intent)
        } catch (_: RuntimeException) {
            FullTextReaderBridge.closeExternally()
            if (lastRenderFrame != null) {
                overlay.setVisibleForCapture(true)
            }
        }
    }

    private fun scheduleAuto() {
        autoJob?.cancel()
        val interval = maxOf(session.autoIntervalMillis, session.smartIdleDelayMs)
        autoJob = scope.launchAutoTicks(session.isSmartIdleMode, interval) {
            if (slowSettleJob?.isActive != true && frameJob?.isActive != true &&
                !coordinator.isIdleCountdownPending()
            ) {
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
        slowSettleJob?.cancel()
        frameJob?.cancel()
        val manual = scope.launch(start = CoroutineStart.LAZY) {
            // A cancelled ML Kit task may still be reading the bitmap. Let its cleanup finish first.
            pipelineLock.withLock { coordinator.onManualTrigger() }
        }
        frameJob = manual
        syncFastSampling()
        manual.start()
    }

    private fun dismissOverlay() {
        // Invalidate the generation before cancellation can run the capture cleanup.
        FullTextReaderBridge.markStale("user_dismissed", shouldCloseActivity = true)
        coordinator.onUserDismiss()
        frameJob?.cancel()
        syncFastSampling()
    }

    override fun isUserInteractingWithBall(): Boolean = ball.interacting

    override fun isOverlayShowing(): Boolean = overlay.isShowingOverlay()

    @Suppress("DEPRECATION")
    private fun displayRotationDegrees(): Int = when (windows.defaultDisplay.rotation) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }

    @Suppress("DEPRECATION")
    private fun refreshProbeGeometry() {
        val screen: PixelBox
        var left: Int
        var top: Int
        var right: Int
        var bottom: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = windows.maximumWindowMetrics
            screen = PixelBox.fromAndroidRect(metrics.bounds)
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
            screen = PixelBox(0, 0, size.x, size.y)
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
        val safe = PixelBox(screen.left + left, screen.top + top, screen.right - right, screen.bottom - bottom)
        cachedProbeGeometry = ProbeGeometry(
            screenBounds = screen,
            safeScreenBounds = screen.intersect(safe) ?: screen,
            excludedOverlayBoxes = occupiedOverlayBoxes()
        )
    }

    private fun refreshProbeExclusions() {
        val geometry = cachedProbeGeometry ?: return
        val boxes = occupiedOverlayBoxes()
        if (boxes != geometry.excludedOverlayBoxes) {
            cachedProbeGeometry = geometry.copy(excludedOverlayBoxes = boxes)
        }
    }

    private fun occupiedOverlayBoxes(): List<PixelBox> = buildList {
        ball.getScreenBounds().takeUnless { it.isEmpty }?.let(::add)
        addAll(overlay.getOccupiedScreenBoxes())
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
        refreshProbeExclusions()
        val screenBoxes = cachedProbeGeometry?.excludedOverlayBoxes.orEmpty()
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

    override suspend fun captureProbeFrame(): CapturedFrame? {
        refreshProbeGeometry()
        return capture.captureFrameWithMeta(
            waitForFreshFrame = false,
            safeScreenBounds = requireNotNull(cachedProbeGeometry).safeScreenBounds
        )?.also { lastCapturedMeta = it.meta }
    }

    override suspend fun captureCleanFrame(): CapturedFrame? {
        val startVer = coordinator.currentContentVersion()
        restoreOverlayAfterCapture = overlay.isShowingOverlay()
        cleanCaptureInProgress = true
        try {
            capture.setCleanCapturePaused(true)
            ball.setVisibleForCapture(false)
            overlay.setVisibleForCapture(false)
            refreshProbeExclusions()
            delay(120L)
            refreshProbeGeometry()
            return capture.captureFrameWithMeta(
                waitForFreshFrame = true,
                safeScreenBounds = requireNotNull(cachedProbeGeometry).safeScreenBounds
            )?.also { lastCapturedMeta = it.meta }
        } finally {
            try {
                ball.setVisibleForCapture(true)
                if (restoreOverlayAfterCapture && coordinator.currentContentVersion() == startVer &&
                    !coordinator.isCurrentPageDismissed()
                ) {
                    overlay.setVisibleForCapture(true)
                }
                refreshProbeExclusions()
            } finally {
                restoreOverlayAfterCapture = false
                acceptFastSamplesAfterNanos = System.nanoTime()
                cleanCaptureInProgress = false
                capture.setCleanCapturePaused(false)
            }
        }
    }

    override suspend fun runOcrAndTranslate(
        frame: CapturedFrame,
        taskId: Long,
        generation: Long
    ): OverlayRenderPayload<InPlaceRenderFrame>? {
        val startGeometryVersion = coordinator.currentGeometryVersion()
        val config = session
        val recognizedRegions = try {
            ocr.recognizeStructured(frame.bitmap, frame.meta, config.ocrScript)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw IllegalStateException(PIPELINE_FAILED)
        }
        if (!coordinator.isTaskValid(generation, startGeometryVersion)) return null
        currentCoroutineContext().ensureActive()
        if (recognizedRegions.isEmpty()) return null

        val isOnlineTarget = config.providerId != TranslatorRegistry.PROVIDER_OFFLINE &&
            TranslatorRegistry.isOnlineApiActive(this)
        val frameArgb = try {
            com.screentrans.app.model.ArgbImage.fromAndroidBitmap(frame.bitmap)
        } catch (_: RuntimeException) {
            null
        }
        val filterResult = TranslationContentFilter.filterRegionsForTranslation(
            regions = recognizedRegions,
            meta = frame.meta,
            excludedOverlayBoxes = getExcludedOverlayBoxes(),
            isOnlineTarget = isOnlineTarget,
            image = frameArgb
        )
        val translationItems = filterResult.translatableRegions.mapNotNull { region ->
            val sourceText = region.mergedSourceText.ifBlank { region.rawOcrText }.trim()
            if (sourceText.isEmpty()) null else TranslationItem(region.regionId, sourceText)
        }
        val outcome = if (translationItems.isEmpty()) {
            if (!config.debugOverlayEnabled) return null
            null
        } else {
            val (activeEngine, activeConfig) = TranslatorRegistry.resolveActiveEngine(this, config.providerId)
            val visionDataUrl = if (
                activeEngine.id == TranslatorRegistry.PROVIDER_ONLINE &&
                activeConfig.protocol == ApiProtocol.OPENAI_COMPAT &&
                activeConfig.visionContextEnabled
            ) {
                withContext(Dispatchers.Default) {
                    VisionContextEncoder.encodeReadingAreaToDataUrl(
                        bitmap = frame.bitmap,
                        readingBounds = filterResult.effectiveReadingBoundsInFrame
                    )
                }
            } else {
                null
            }
            if (!coordinator.isTaskValid(generation, startGeometryVersion)) return null
            currentCoroutineContext().ensureActive()
            val pageSignature = AutoTranslateCoordinator.computeSignature(
                listOf(config.sourceLang.code, config.targetLang.code) +
                    translationItems.map { TranslationMemoryCache.normalize(it.text) }
            )
            try {
                TranslatorRegistry.translateRegionsWithCache(
                    context = this,
                    items = translationItems,
                    sourceLang = config.sourceLang,
                    targetLang = config.targetLang,
                    providerId = config.providerId,
                    glossary = emptyMap(),
                    isStillValid = { coordinator.isTaskValid(generation, startGeometryVersion) },
                    pageSignature = pageSignature,
                    visionImageDataUrl = visionDataUrl
                ).getOrThrow()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: TranslationException.NotConfigured) {
                throw IllegalStateException(getString(R.string.engine_not_ready))
            } catch (_: Exception) {
                throw IllegalStateException(TRANSLATION_FAILED)
            }
        }
        if (!coordinator.isTaskValid(generation, startGeometryVersion)) return null
        currentCoroutineContext().ensureActive()
        val effectiveEngineLabel = outcome?.let { res ->
            val tags = buildList {
                if (res.historyPagesUsed > 0) add("历史${res.historyPagesUsed}页")
                if (res.matchedGlossaryCount > 0) add("术语${res.matchedGlossaryCount}")
                if (res.usedVisionContext) add("视觉")
            }
            if (tags.isEmpty()) res.engineLabel else "${res.engineLabel}（${tags.joinToString("·")}）"
        } ?: if (isOnlineTarget) "在线 API（本帧已全部过滤）" else "本机离线（本帧已全部过滤）"
        _lastActiveEngineLabel.value = effectiveEngineLabel

        val sentById = translationItems.associate { it.regionId to it.text }
        val translatedRegions = filterResult.allRegionsForDisplay.map { region ->
            if (region.status == RegionStatus.FILTERED_NON_BODY) {
                region
            } else {
                val translated = outcome?.translationsById?.get(region.regionId)?.trim().orEmpty()
                region.copy(
                    sentToTranslatorText = sentById[region.regionId].orEmpty(),
                    rawTranslatedText = outcome?.rawTranslationsById?.get(region.regionId).orEmpty(),
                    translationFromCache = outcome != null && region.regionId in outcome.cachedRegionIds,
                    translatedText = translated,
                    status = if (translated.isEmpty()) RegionStatus.FALLBACK_TRANSLATION_FAILED else region.status,
                    fallbackReason = if (translated.isEmpty()) "未返回译文" else region.fallbackReason
                )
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
                engineLabel = effectiveEngineLabel,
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
        if (!coordinator.isTaskValid(generation, startGeometryVersion)) return null
        currentCoroutineContext().ensureActive()
        if (renderFrame.items.isEmpty() && renderFrame.compatBlocks.isEmpty()) return null

        val signature = AutoTranslateCoordinator.computeSignature(buildList {
            add(effectiveEngineLabel)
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
        return OverlayRenderPayload(listOf(renderFrame), signature, effectiveEngineLabel)
    }

    override fun showOverlay(payload: OverlayRenderPayload<InPlaceRenderFrame>) {
        val renderFrame = payload.items.firstOrNull() ?: return
        val synced = renderFrame.copy(
            displayMode = session.displayMode,
            debugEnabled = session.debugOverlayEnabled
        )
        lastRenderFrame = synced
        overlay.showInPlaceFrame(synced)
        // 手动模式下显示译文后自动开启轻量级换页清层监测（仅清旧层，不自动重翻）。
        syncFastSampling()
    }

    override fun hideOverlay() {
        restoreOverlayAfterCapture = false
        lastRenderFrame = null
        overlay.clearBlocks()
        val ver = coordinator.currentContentVersion()
        val fid = coordinator.currentFrameId()
        val geom = coordinator.currentGeometryVersion()
        Choreographer.getInstance().postFrameCallback { coordinator.notifyClearRendered(ver, fid, geom) }
        syncFastSampling()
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
        FullTextReaderBridge.closeExternally()
        scope.cancel()
        stopSelf()
    }

    override fun onDestroy() {
        FullTextReaderBridge.closeExternally()
        if (::capture.isInitialized) capture.setFastFrameListener(listener = null)
        pendingFastProbe.set(null)
        scope.cancel()
        lastRenderFrame = null
        if (::capture.isInitialized) capture.release()
        runCatching { ocr.close() }
        runCatching { TranslatorRegistry.clearTranslationHistory() }
        runCatching { TranslatorRegistry.closeOfflineTranslators() }
        if (::ball.isInitialized) runCatching {
            ball.viewTreeObserver.removeOnPreDrawListener(ballGeometryListener)
            ball.detachFromWindow(windows)
        }
        if (::overlay.isInitialized) runCatching {
            overlay.onOccupiedScreenBoxesChanged = null
            overlay.detachFromWindow(windows)
        }
        _isRunning.value = false
        _activeTriggerMode.value = TranslationTriggerMode.MANUAL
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
