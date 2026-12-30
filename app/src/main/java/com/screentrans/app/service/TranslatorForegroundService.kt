package com.screentrans.app.service

import android.app.Activity
import android.app.KeyguardManager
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
import android.os.PowerManager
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
import com.screentrans.app.model.TranslationTriggerMode
import com.screentrans.app.model.TranslatorSessionConfig
import com.screentrans.app.ocr.B2DiagnosticsFormatter
import com.screentrans.app.ocr.B2OcrPreferences
import com.screentrans.app.ocr.FrameChangeDetector
import com.screentrans.app.ocr.GrayscaleSample
import com.screentrans.app.ocr.MlKitBackendAdapter
import com.screentrans.app.ocr.OcrBackend
import com.screentrans.app.ocr.OcrBackendSelector
import com.screentrans.app.ocr.comic.AndroidThermalMonitor
import com.screentrans.app.ocr.comic.ComicRuntimeFactory
import com.screentrans.app.ocr.comic.OrtRuntimeProbe
import com.screentrans.app.ocr.model.ModelPackManager
import com.screentrans.app.overlay.FloatingBallView
import com.screentrans.app.overlay.FullTextReaderActivity
import com.screentrans.app.overlay.FullTextReaderBridge
import com.screentrans.app.overlay.FullTextReaderCallback
import com.screentrans.app.overlay.FullTextReaderSnapshot
import com.screentrans.app.overlay.RegionSelectionOverlayView
import com.screentrans.app.overlay.RegionSelectionPolicy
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
    private val ocrLazy = lazy {
        val packs = ModelPackManager(applicationContext)
        val thermal = AndroidThermalMonitor(applicationContext)
        val runtimeAvailable = OrtRuntimeProbe.inspect().available
        OcrBackendSelector(
            packs = packs,
            comic = ComicRuntimeFactory.createEngine(packs, thermal),
            fallback = MlKitBackendAdapter(),
            enabledProvider = { B2OcrPreferences.isEnabled(applicationContext) },
            runtimeAvailableProvider = { runtimeAvailable }
        )
    }
    private val ocr: OcrBackend by ocrLazy
    private lateinit var displayContext: Context
    private lateinit var capture: ScreenCaptureManager
    private lateinit var windows: WindowManager
    private lateinit var overlay: TranslationOverlayView
    private var regionSelector: RegionSelectionOverlayView? = null
    private var pendingSnipeCropInScreen: PixelBox? = null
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
    private val scheduler = TranslationFrameScheduler(
        scope, coordinator,
        readerOpen = { FullTextReaderBridge.isReaderOpen || regionSelector != null },
        smartMode = { session.isSmartIdleMode },
        syncSampling = { syncFastSampling() },
        onProbeError = {
            diagnostics.record(
                kind = AutoTranslateCoordinator.EVT_PROBE_SKIP,
                generation = coordinator.currentGeneration(),
                reason = "probe_failed",
                overlayVisible = isOverlayShowing()
            )
        }
    )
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
        overlay.onRegionSelectRequest = { beginRegionSelection() }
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
            toast("屏幕共享授权已结束，请重新启动悬浮翻译")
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
        if (previous.isSmartIdleMode && !next.isSmartIdleMode) scheduler.leaveSmartMode()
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
            scheduler.cancelFrame()
            syncFastSampling()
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
        // A failed or cancelled capture may finish before OCR consumes its selection.
        if (!scheduler.hasFrame) pendingSnipeCropInScreen = null
        val shouldMonitor = scheduler.shouldMonitor(overlay.isShowingOverlay())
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
        if (!fastSamplingActive || regionSelector != null || FullTextReaderBridge.isReaderOpen) return
        val fast = probe.frame
        val manualClearOnly = !session.isSmartIdleMode
        // All View state and coordinator host callbacks are confined to the main thread.
        if ((manualClearOnly && !overlay.isShowingOverlay() && !scheduler.hasFrame) ||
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
        if (changed) scheduler.onPageChanged()
    }

    private fun invalidateGeometry(reason: String, rotation: Int) {
        detachRegionSelector()
        lastDisplayRotation = rotation
        acceptFastSamplesAfterNanos = System.nanoTime()
        pendingFastProbe.set(null)
        lastCapturedMeta = null
        lastRenderFrame = null
        if (::overlay.isInitialized) {
            overlay.clearBlocks()
        }
        FullTextReaderBridge.markStale(reason, shouldCloseActivity = false)
        coordinator.onEnvironmentChanged(reason)
        scheduler.cancelFrame()
        refreshProbeGeometry()
        syncFastSampling()
        if (fastSamplingActive) capture.warmUpReader()
    }

    private fun fastClearDiagnosticsSummary(): String =
        diagnostics.computeClearLatencyReport().formatSummary()

    private fun rawOcrDiagnosticsSummary(): String {
        if (!ocrLazy.isInitialized()) return ""
        val stats = ocr.lastFrameStats ?: return ""
        return buildString {
            append("识别器原始输出（过滤前）：${stats.rawBlockCount} 块 / ${stats.rawLineCount} 行")
            val telemetry = stats.telemetry
            if (telemetry != null) {
                append(" · ")
                append(B2DiagnosticsFormatter.formatFrameTelemetry(telemetry))
            } else if (stats.backendName.isNotBlank()) {
                append(" · 引擎=${stats.backendName}")
            }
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

        override fun onStaleReaderClosed(sessionId: Long) {
            lastRenderFrame = null
            overlay.clearBlocks()
            syncFastSampling(forceReset = true)
        }

        override fun onReaderLeftApp(sessionId: Long, reason: String) {
            coordinator.onLeftTargetApp(reason)
            scheduler.cancelFrame()
            syncFastSampling()
        }
    }

    private fun openFullTextReaderActivity(snapshot: FullTextReaderSnapshot) {
        if (!coordinator.isTaskValid(snapshot.contentVersion, snapshot.geometryVersion)) {
            overlay.clearBlocks()
            return
        }
        val paused = snapshot.copy(contentVersion = scheduler.pauseForReader())
        val sessionId = FullTextReaderBridge.openSession(paused, fullTextReaderCallback)
        syncFastSampling()
        val intent = FullTextReaderActivity.createIntent(this, sessionId)
        try {
            startActivity(intent)
        } catch (_: RuntimeException) {
            FullTextReaderBridge.closeExternally()
            if (lastRenderFrame != null && coordinator.isTaskValid(paused.contentVersion, paused.geometryVersion)) {
                overlay.setVisibleForCapture(true)
            }
            syncFastSampling()
        }
    }

    private fun scheduleAuto() {
        scheduler.schedule(maxOf(session.autoIntervalMillis, session.smartIdleDelayMs))
    }

    private fun requestManualFrame() {
        if (regionSelector != null) return
        pendingSnipeCropInScreen = null
        scheduler.requestManual()
    }

    private fun detachRegionSelector() {
        val selector = regionSelector
        regionSelector = null
        pendingSnipeCropInScreen = null
        selector?.detachFromWindow(windows)
    }

    private fun beginRegionSelection() {
        if (!_isRunning.value || FullTextReaderBridge.isReaderOpen) return
        detachRegionSelector()
        val selector = RegionSelectionOverlayView(
            displayContext,
            onSelectionCancelled = {
                detachRegionSelector()
                overlay.setVisibleForCapture(true)
                syncFastSampling()
            },
            onSelectionConfirmed = { screenBox ->
                detachRegionSelector()
                overlay.clearBlocks()
                lastRenderFrame = null
                pendingSnipeCropInScreen = screenBox
                scheduler.requestManual()
            }
        )
        regionSelector = selector
        coordinator.invalidatePendingWork("region_selection")
        scheduler.cancelFrame()
        overlay.setVisibleForCapture(false)
        syncFastSampling()
        selector.attachToWindow(windows)
    }

    private fun dismissOverlay() {
        // Invalidate the generation before cancellation can run the capture cleanup.
        FullTextReaderBridge.markStale("user_dismissed", shouldCloseActivity = true)
        coordinator.onUserDismiss()
        scheduler.cancelFrame()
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

    private fun mapScreenBoxesToFrame(screenBoxes: List<PixelBox>): List<PixelBox> {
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

    override fun getExcludedOverlayBoxes(): List<PixelBox> {
        refreshProbeExclusions()
        return mapScreenBoxesToFrame(cachedProbeGeometry?.excludedOverlayBoxes.orEmpty())
    }

    /**
     * 供纯净截图后的内容过滤使用：仅排除悬浮球与控制条/调试 HUD，不排除旧译文气泡位置，
     * 否则已有译文时二次手动点击会因 restoreOverlayAfterCapture 恢复旧气泡而把整页真正文全过滤成空结果。
     */
    private fun getFilterOverlayChromeBoxes(): List<PixelBox> {
        val chromeBoxes = buildList {
            ball.getScreenBounds().takeUnless { it.isEmpty }?.let(::add)
            addAll(overlay.getChromeScreenBoxes())
        }
        return mapScreenBoxesToFrame(chromeBoxes)
    }

    override fun extractSample(frame: CapturedFrame): GrayscaleSample = detector.extractSample(frame.bitmap)

    override fun recycleFrame(frame: CapturedFrame) {
        if (!frame.bitmap.isRecycled) frame.bitmap.recycle()
    }

    private fun isDisplayInteractiveAndUnlocked(): Boolean {
        val power = getSystemService(PowerManager::class.java)
        if (power != null && !power.isInteractive) return false
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (keyguard != null && keyguard.isKeyguardLocked) return false
        return true
    }

    override suspend fun captureProbeFrame(): CapturedFrame? {
        if (FullTextReaderBridge.isReaderOpen || !isDisplayInteractiveAndUnlocked()) return null
        refreshProbeGeometry()
        return capture.captureFrameWithMeta(
            waitForFreshFrame = false,
            safeScreenBounds = requireNotNull(cachedProbeGeometry).safeScreenBounds
        )?.also { lastCapturedMeta = it.meta }
    }

    override suspend fun captureCleanFrame(): CapturedFrame? {
        if (FullTextReaderBridge.isReaderOpen) return null
        val startVer = coordinator.currentContentVersion()
        restoreOverlayAfterCapture = overlay.isShowingOverlay()
        cleanCaptureInProgress = true
        try {
            capture.setCleanCapturePaused(true)
            ball.setVisibleForCapture(false)
            overlay.setVisibleForCapture(false)
            refreshProbeExclusions()
            delay(120L)
            if (FullTextReaderBridge.isReaderOpen || startVer != coordinator.currentContentVersion()) return null
            refreshProbeGeometry()
            return capture.captureFrameWithMeta(
                waitForFreshFrame = true,
                safeScreenBounds = requireNotNull(cachedProbeGeometry).safeScreenBounds
            )?.also { lastCapturedMeta = it.meta }
        } finally {
            try {
                ball.setVisibleForCapture(true)
                if (restoreOverlayAfterCapture && coordinator.currentContentVersion() == startVer &&
                    !coordinator.isCurrentPageDismissed() && !FullTextReaderBridge.isReaderOpen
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
        // The scheduler serializes frames on Main. Consume before the first suspension.
        val snipeScreenBox = pendingSnipeCropInScreen.also { pendingSnipeCropInScreen = null }
        val snipeFrameBox = snipeScreenBox?.let {
            RegionSelectionPolicy.mapScreenSelectionToFrame(
                it, frame.bitmap.width, frame.bitmap.height,
                cachedProbeGeometry?.screenBounds ?: PixelBox(0, 0, frame.bitmap.width, frame.bitmap.height)
            ) ?: return null
        }
        // Keep the original content-to-screen transform for filtering and rendering.
        val ocrMeta = snipeFrameBox?.let { frame.meta.copy(contentBoundsInFrame = it) } ?: frame.meta
        val config = session
        // 整帧 ARGB 像素只在后台线程提取一次，供 OCR、过滤与原位擦字全程复用，避免双份 10MB 拷贝。
        val frameArgb = withContext(Dispatchers.Default) {
            ensureActive()
            MangaInPlaceEngine.readFramePixels(frame.bitmap)
        }
        if (!coordinator.isTaskValid(generation, startGeometryVersion)) return null
        val ocrRegions = try {
            ocr.recognizeStructured(
                frame.bitmap,
                ocrMeta,
                config.ocrScript,
                preExtractedArgb = frameArgb,
                isStillValid = { coordinator.isTaskValid(generation, startGeometryVersion) }
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw IllegalStateException(PIPELINE_FAILED)
        }
        if (!coordinator.isTaskValid(generation, startGeometryVersion)) return null
        currentCoroutineContext().ensureActive()
        val recognizedRegions = if (snipeFrameBox == null) ocrRegions else ocrRegions.filter {
            RegionSelectionPolicy.isSelectionOverlapSignificant(it.sourceBoundsInFrame, snipeFrameBox)
        }
        if (recognizedRegions.isEmpty()) return null

        val (activeEngine, activeConfig) = TranslatorRegistry.resolveActiveEngine(this, config.providerId)
        val isOnlineTarget = activeEngine.id == TranslatorRegistry.PROVIDER_ONLINE
        val excludedBoxes = getFilterOverlayChromeBoxes()
        val filterResult = withContext(Dispatchers.Default) {
            ensureActive()
            TranslationContentFilter.filterRegionsForTranslation(
                regions = recognizedRegions,
                meta = frame.meta,
                excludedOverlayBoxes = excludedBoxes,
                isOnlineTarget = isOnlineTarget,
                image = frameArgb
            )
        }
        if (!coordinator.isTaskValid(generation, startGeometryVersion)) return null
        val translationItems = filterResult.translationItems()
        val outcome = if (translationItems.isEmpty()) {
            if (!config.debugOverlayEnabled) return null
            null
        } else {
            val visionBounds = filterResult.visionReadingBoundsInFrame?.let {
                if (snipeFrameBox == null) it else it.intersect(snipeFrameBox)
            }
            val visionDataUrl = if (
                isOnlineTarget &&
                activeConfig.protocol == ApiProtocol.OPENAI_COMPAT &&
                activeConfig.visionContextEnabled &&
                visionBounds != null &&
                frame.bitmap.width == frame.meta.captureWidth &&
                frame.bitmap.height == frame.meta.captureHeight
            ) {
                withContext(Dispatchers.Default) {
                    VisionContextEncoder.encodeReadingAreaToDataUrl(
                        bitmap = frame.bitmap,
                        readingBounds = visionBounds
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
                if (res.attemptedVisionContext && !res.usedVisionContext) {
                    add(if (res.usedOfflineFallback) "曾尝试图片" else "曾尝试图片，最终仅文字")
                }
                if (res.attemptedHistoryPages > res.historyPagesUsed) add("曾尝试历史${res.attemptedHistoryPages}页")
            }
            if (tags.isEmpty()) res.engineLabel else "${res.engineLabel}（${tags.joinToString("·")}）"
        } ?: if (isOnlineTarget) "在线 API（本帧已全部过滤）" else "本机离线（本帧已全部过滤）"
        _lastActiveEngineLabel.value = effectiveEngineLabel

        val sentById = outcome?.requestedInputsById.orEmpty()
        val translatedRegions = filterResult.allRegionsForDisplay.map { region ->
            if (region.status == RegionStatus.FILTERED_NON_BODY) {
                region
            } else if (outcome != null && region.regionId in outcome.blockedRegionIds) {
                val baseDiag = region.diagnostics ?: com.screentrans.app.model.RegionDiagnostics()
                region.copy(
                    status = RegionStatus.FILTERED_NON_BODY, fallbackReason = "在线请求前已过滤",
                    sentToTranslatorText = "", rawTranslatedText = "", translatedText = "",
                    translationFromCache = false, translationEngineId = null,
                    diagnostics = baseDiag.copy(
                        filterCategory = "online_preflight_blocked",
                        outcomeDetail = "已过滤非正文（在线请求前已拦截）"
                    )
                )
            } else {
                val translated = outcome?.translationsById?.get(region.regionId)?.trim().orEmpty()
                region.copy(
                    sentToTranslatorText = sentById[region.regionId].orEmpty(),
                    translationEngineId = outcome?.engineId,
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
            MangaInPlaceEngine.buildRenderFrameFromArgb(
                image = frameArgb,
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
        val wasVisible = overlay.isShowingOverlay()
        restoreOverlayAfterCapture = false
        lastRenderFrame = null
        overlay.clearBlocks()
        if (wasVisible) {
            val ver = coordinator.currentContentVersion()
            val fid = coordinator.currentFrameId()
            val geom = coordinator.currentGeometryVersion()
            Choreographer.getInstance().postFrameCallback { coordinator.notifyClearRendered(ver, fid, geom) }
        }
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
        detachRegionSelector()
        FullTextReaderBridge.closeExternally()
        scope.cancel()
        stopSelf()
    }

    override fun onDestroy() {
        detachRegionSelector()
        FullTextReaderBridge.closeExternally()
        if (::capture.isInitialized) capture.setFastFrameListener(listener = null)
        pendingFastProbe.set(null)
        scope.cancel()
        lastRenderFrame = null
        if (::capture.isInitialized) capture.release()
        if (ocrLazy.isInitialized()) runCatching { ocr.close() }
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
