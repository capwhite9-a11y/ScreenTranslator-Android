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
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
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
import com.screentrans.app.inpaint.PreparedInPlaceRegion
import com.screentrans.app.model.ApiProtocol
import com.screentrans.app.model.DebugPreviewStage
import com.screentrans.app.model.DisplayMode
import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.InPlaceRenderFrame
import com.screentrans.app.model.LangCode
import com.screentrans.app.translator.OfflineSfxGlossary
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.RegionDiagnostics
import com.screentrans.app.model.RegionStatus
import com.screentrans.app.model.SmartIdleDelay
import com.screentrans.app.model.TextRegion
import com.screentrans.app.model.TranslationItem
import com.screentrans.app.model.TranslationTriggerMode
import com.screentrans.app.model.TranslatorSessionConfig
import com.screentrans.app.ocr.B2DiagnosticsFormatter
import com.screentrans.app.ocr.B2FallbackReason
import com.screentrans.app.ocr.B2OcrPreferences
import com.screentrans.app.ocr.FrameDiffEngine
import com.screentrans.app.ocr.GrayscaleSample
import com.screentrans.app.ocr.MlKitBackendAdapter
import com.screentrans.app.ocr.OcrBackendSelector
import com.screentrans.app.ocr.OcrFrameStats
import com.screentrans.app.ocr.b3.B3AutoOcrRouter
import com.screentrans.app.ocr.b3.B3PageRouteSummary
import com.screentrans.app.ocr.b3.B3RouterConfig
import com.screentrans.app.ocr.b3.DetectedRegionLanguage
import com.screentrans.app.ocr.b3.OcrModelFamily
import com.screentrans.app.ocr.b3.EarlyOcrRead
import com.screentrans.app.overlay.canYieldInvisibleFrameTo
import com.screentrans.app.translator.EarlyTranslation
import kotlin.coroutines.EmptyCoroutineContext
import com.screentrans.app.ocr.b3.ProductionB3ModelDriver
import com.screentrans.app.ocr.b3.RegionLanguageAssessment
import com.screentrans.app.ocr.b3.RegionTranslationDecision
import com.screentrans.app.ocr.b3.SourceScriptChoice
import com.screentrans.app.ocr.b3.routeFrameSafely
import com.screentrans.app.ocr.comic.AndroidThermalMonitor
import com.screentrans.app.ocr.comic.ComicOcrEngine
import com.screentrans.app.ocr.comic.ComicRuntimeFactory
import com.screentrans.app.ocr.comic.OrtRuntimeProbe
import com.screentrans.app.ocr.model.ModelPackManager
import com.screentrans.app.ocr.online.EncodedOcrCrop
import com.screentrans.app.ocr.online.OnlineOcrConfig
import com.screentrans.app.ocr.online.OnlineOcrCoordinator
import com.screentrans.app.ocr.online.OnlineOcrPreferences
import com.screentrans.app.ocr.online.computeSafeReadingCropBounds
import com.screentrans.app.overlay.FloatingBallView
import com.screentrans.app.overlay.FullTextReaderActivity
import com.screentrans.app.overlay.FullTextReaderBridge
import com.screentrans.app.overlay.FullTextReaderCallback
import com.screentrans.app.overlay.FullTextReaderSnapshot
import com.screentrans.app.overlay.RegionSelectionOverlayView
import com.screentrans.app.overlay.RegionSelectionPolicy
import com.screentrans.app.overlay.ScanProgressPillView
import com.screentrans.app.overlay.TranslationOverlayView
import com.screentrans.app.overlay.feedbackLabel
import com.screentrans.app.translator.ContentFilterResult
import com.screentrans.app.translator.OnlineRequestStageTiming
import com.screentrans.app.translator.RegionTranslationOutcome
import com.screentrans.app.translator.TranslationContentFilter
import com.screentrans.app.translator.TranslationException
import com.screentrans.app.translator.TranslationFeedback
import com.screentrans.app.translator.TranslationMemoryCache
import com.screentrans.app.translator.TranslatorRegistry
import com.screentrans.app.translator.VisionContextEncoder
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.plus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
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
        const val EXTRA_SOURCE_CHOICE = "extra_source_choice"
        const val EXTRA_SMART_SKIP_TARGET = "extra_smart_skip_target"
        const val EXTRA_MIXED_SCRIPT = "extra_mixed_script"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _activeTriggerMode = MutableStateFlow(TranslationTriggerMode.MANUAL)
        val activeTriggerMode: StateFlow<TranslationTriggerMode> = _activeTriggerMode.asStateFlow()

        private val _lastTranslation = MutableStateFlow<TranslationStatus?>(null)
        internal val lastTranslation: StateFlow<TranslationStatus?> = _lastTranslation.asStateFlow()

        private val _lastB3StatusText = MutableStateFlow("")
        val lastB3StatusText: StateFlow<String> = _lastB3StatusText.asStateFlow()

        private const val CHANNEL_ID = "screen_translation"
        private const val NOTIFICATION_ID = 1001
        private const val TRANSLATION_FAILED = "翻译失败，请检查翻译接口"
        private const val PIPELINE_FAILED = "识别或翻译失败，请稍后重试"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val diagnostics = PipelineDiagnostics()
    private val frameDiff = FrameDiffEngine()
    private val returnGuard = FullTextReturnGuard()
    private val coordinator = AutoTranslateCoordinator(this, diffEngine = frameDiff, diagnostics = diagnostics)
    private class OcrStack(
        val selector: OcrBackendSelector,
        val b3Driver: ProductionB3ModelDriver,
        val b3Router: B3AutoOcrRouter
    )

    private val ocrLazy = lazy {
        val packs = ModelPackManager(applicationContext)
        val thermal = AndroidThermalMonitor(applicationContext)
        val runtimeAvailable = OrtRuntimeProbe.inspect().available
        val comicEngine: ComicOcrEngine = ComicRuntimeFactory.createEngine(packs, thermal)
        val fallback = MlKitBackendAdapter()
        val enabledProvider = { B2OcrPreferences.isEnabled(applicationContext) }
        val runtimeProvider = { runtimeAvailable }
        val selector = OcrBackendSelector(
            packs = packs,
            comic = comicEngine,
            fallback = fallback,
            enabledProvider = enabledProvider,
            runtimeAvailableProvider = runtimeProvider
        )
        val driver = ProductionB3ModelDriver(
            packs = packs,
            comic = comicEngine,
            fallback = fallback,
            enabledProvider = enabledProvider,
            runtimeAvailableProvider = runtimeProvider
        )
        OcrStack(
            selector = selector,
            b3Driver = driver,
            b3Router = B3AutoOcrRouter(driver = driver)
        )
    }
    private val ocr: OcrBackendSelector get() = ocrLazy.value.selector
    private val b3Driver: ProductionB3ModelDriver get() = ocrLazy.value.b3Driver
    private val b3Router: B3AutoOcrRouter get() = ocrLazy.value.b3Router
    private val onlineOcrCoordinator = OnlineOcrCoordinator()
    @Volatile
    private var lastOcrFrameStats: OcrFrameStats? = null
    @Volatile
    private var lastB3Summary: B3PageRouteSummary? = null
    private var lastTranslatedLanguageFamily: OcrModelFamily? = null
    private var lastEmptyWasAllTargetSkipped = false
    private lateinit var displayContext: Context
    private lateinit var capture: ScreenCaptureManager
    private lateinit var windows: WindowManager
    private lateinit var overlay: TranslationOverlayView
    private var regionSelector: RegionSelectionOverlayView? = null
    private var pendingSnipeCropInScreen: PixelBox? = null
    private lateinit var ball: FloatingBallView
    private lateinit var progressPill: ScanProgressPillView
    private var pillGraceJob: Job? = null
    private val progressController = ScanProgressStageController(
        schedule = { millis, show ->
            val job = scope.launch {
                delay(millis)
                show()
            }
            val cancel: () -> Unit = { job.cancel() }
            cancel
        },
        render = ::renderScanProgress
    )
    private val scanBallVisibility = ScanBallVisibilityCoordinator()
    private var lastProbeBallBox: PixelBox? = null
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
    private val overlayGeometryListener = ViewTreeObserver.OnPreDrawListener {
        refreshProbeExclusions()
        true
    }
    private var lastDisplayRotation = -1
    private var acceptFastSamplesAfterNanos = 0L
    private var fastSamplingActive = false
    private var session = TranslatorSessionConfig()
    private var appliedApiRevision = TranslatorRegistry.configurationRevision
    private var lastRenderFrame: InPlaceRenderFrame? = null
    private var lastCapturedMeta: FrameCaptureMetadata? = null
    private var streamingTaskId: Long? = null
    @Volatile
    private var lastCleanCapturedMeta: FrameCaptureMetadata? = null
    private val scheduler = TranslationFrameScheduler(
        scope, coordinator,
        readerOpen = { FullTextReaderBridge.isReaderOpen || regionSelector != null },
        smartMode = { session.isSmartIdleMode },
        syncSampling = { syncFastSampling() },
        cancelPreview = ::clearStreamingPreview,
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

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (ocrLazy.isInitialized()) {
            ocr.trimMemory(level)
        }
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
            onDoubleTap = ::toggleOverlayToolbar,
            onToggleAuto = {
                val mode = if (session.isSmartIdleMode) TranslationTriggerMode.MANUAL
                    else TranslationTriggerMode.SMART_IDLE
                updateSession(session.withTriggerMode(mode))
                toast("已切换：${mode.feedbackLabel(session.smartIdleDelayMs)}")
            },
            onCloseRequest = ::stopSession,
            canDoubleTap = { overlay.isShowingOverlay() }
        )
        ball.attachToWindow(windows)
        ball.viewTreeObserver.addOnPreDrawListener(overlayGeometryListener)
        progressPill = ScanProgressPillView(context)
        progressPill.attachToWindow(windows)
        progressPill.viewTreeObserver.addOnPreDrawListener(overlayGeometryListener)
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
            .setContentText("${config.triggerMode.feedbackLabel(config.smartIdleDelayMs)}，单击悬浮球翻译，双击显隐选项栏，长按切换模式")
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

    private fun readSession(intent: Intent): TranslatorSessionConfig {
        val hasSourceChoice = intent.hasExtra(EXTRA_SOURCE_CHOICE)
        val rawSourceChoice = intent.getStringExtra(EXTRA_SOURCE_CHOICE)
        val hasLegacyScript = intent.hasExtra(EXTRA_OCR_SCRIPT)
        val rawLegacyScript = intent.getStringExtra(EXTRA_OCR_SCRIPT)
        val resolvedChoice = B3TranslationBatchPlanner.resolveSessionSourceChoice(
            hasSourceChoiceExtra = hasSourceChoice,
            sourceChoiceExtra = rawSourceChoice,
            hasLegacyOcrScriptExtra = hasLegacyScript,
            legacyOcrScriptExtra = rawLegacyScript,
            currentChoice = session.sourceChoice
        )
        val resolvedOcrScript = when {
            hasLegacyScript && !rawLegacyScript.isNullOrBlank() -> OcrScript.fromName(rawLegacyScript)
            else -> resolvedChoice.toManualOcrScript() ?: session.ocrScript
        }
        val resolvedSourceLang = when {
            intent.hasExtra(EXTRA_SOURCE_LANG) ->
                LangCode.fromCode(intent.getStringExtra(EXTRA_SOURCE_LANG) ?: session.sourceLang.code)
            hasSourceChoice -> resolvedChoice.toTranslationSourceLang()
            else -> session.sourceLang
        }
        return session.copy(
            ocrScript = resolvedOcrScript,
            sourceLang = resolvedSourceLang,
            targetLang = LangCode.fromCode(intent.getStringExtra(EXTRA_TARGET_LANG))
                .takeUnless { it == LangCode.AUTO } ?: session.targetLang,
            providerId = intent.getStringExtra(EXTRA_PROVIDER_ID) ?: session.providerId,
            smartIdleDelayMs = SmartIdleDelay.sanitizeMillis(
                intent.getLongExtra(EXTRA_SMART_IDLE_DELAY_MS, SmartIdleDelay.DEFAULT_MILLIS)
            ),
            displayMode = DisplayMode.fromId(intent.getStringExtra(EXTRA_DISPLAY_MODE) ?: session.displayMode.id),
            debugOverlayEnabled = intent.getBooleanExtra(EXTRA_DEBUG_OVERLAY, session.debugOverlayEnabled),
            sourceChoice = resolvedChoice,
            smartSkipTargetLang = intent.getBooleanExtra(EXTRA_SMART_SKIP_TARGET, session.smartSkipTargetLang),
            mixedScriptEnabled = intent.getBooleanExtra(EXTRA_MIXED_SCRIPT, session.mixedScriptEnabled)
        ).withTriggerMode(
            intent.getStringExtra(EXTRA_TRIGGER_MODE)?.let { TranslationTriggerMode.fromId(it) }
                ?: if (intent.getBooleanExtra(EXTRA_AUTO_ENABLED, session.isSmartIdleMode)) {
                    TranslationTriggerMode.SMART_IDLE
                } else {
                    TranslationTriggerMode.MANUAL
                }
        )
    }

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
        if (shouldClearB3SessionMemory(previous, next) && ocrLazy.isInitialized()) {
            b3Router.sessionMemory.clear("config_changed")
        }
        if (previous.sourceChoice != next.sourceChoice ||
            previous.sourceLang != next.sourceLang ||
            previous.targetLang != next.targetLang ||
            previous.ocrScript != next.ocrScript ||
            previous.providerId != next.providerId
        ) {
            TranslatorRegistry.clearTranslationHistory()
            lastTranslatedLanguageFamily = null
        } else if (refreshUnchangedConfig && TranslatorRegistry.translationHistorySize() == 0) {
            // API 设置页可以独立清空历史，返回时会话字段可能完全相同。
            lastTranslatedLanguageFamily = null
        }
        // The API settings live on a separate screen and can change without changing the session fields.
        val revision = TranslatorRegistry.configurationRevision
        val apiChanged = appliedApiRevision != revision
        appliedApiRevision = revision
        if (translationSettingsChanged || apiChanged || (refreshUnchangedConfig && previous == next)) {
            if (translationSettingsChanged || apiChanged) _lastTranslation.value = null
            progressController.onFinished()
            returnGuard.disarm("config_changed")
            coordinator.onConfigChanged(clearOverlay = translationSettingsChanged || apiChanged)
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
        clearStreamingPreview()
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
            overlay.showInPlaceFrame(frame, visibleForCapture = !scanBallVisibility.cleanCaptureInProgress)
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
            scanBallVisibility.cleanCaptureInProgress || ball.interacting ||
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
        val contentInFrame = lastCleanCapturedMeta?.takeIf {
            it.captureWidth == fast.frameWidth && it.captureHeight == fast.frameHeight &&
                it.screenWidth == source.width && it.screenHeight == source.height
        }?.contentBoundsInFrame ?: frameBounds
        val sx = contentInFrame.width.toDouble() / source.width
        val sy = contentInFrame.height.toDouble() / source.height
        fun map(box: PixelBox) = PixelBox(
            contentInFrame.left + ((box.left - source.left) * sx).roundToInt(),
            contentInFrame.top + ((box.top - source.top) * sy).roundToInt(),
            contentInFrame.left + ((box.right - source.left) * sx).roundToInt(),
            contentInFrame.top + ((box.bottom - source.top) * sy).roundToInt()
        ).intersect(contentInFrame)
        val contentBounds = map(geometry.safeScreenBounds) ?: contentInFrame
        val excluded = geometry.excludedOverlayBoxes.mapNotNull(::map)
        // onFastProbeSample invalidates the version and hides the overlay synchronously.
        if (shouldIgnoreReturnProbe(fast.sample, contentBounds, excluded)) return
        val changed = coordinator.onFastProbeSample(
            fast.sample, contentBounds, excluded, fast.frameId, fast.capturedNanos,
            scheduleFollowUp = !manualClearOnly
        )
        if (changed) scheduler.onPageChanged()
    }

    private fun shouldIgnoreReturnProbe(
        sample: GrayscaleSample,
        bounds: PixelBox,
        excluded: List<PixelBox>
    ): Boolean {
        if (!returnGuard.active) return false
        val content = coordinator.currentContentVersion()
        val geometry = coordinator.currentGeometryVersion()
        if (!returnGuard.shouldIgnoreProbe(
                SystemClock.elapsedRealtime(), content, geometry, frameDiff, sample, bounds, excluded
            )
        ) return false
        diagnostics.record(
            kind = AutoTranslateCoordinator.EVT_PROBE_SKIP,
            generation = content,
            geometryVersion = geometry,
            reason = "reader_return_transient_chrome",
            overlayVisible = isOverlayShowing()
        )
        return true
    }

    private fun invalidateGeometry(reason: String, rotation: Int) {
        progressController.onFinished()
        returnGuard.disarm(reason)
        detachRegionSelector()
        lastDisplayRotation = rotation
        acceptFastSamplesAfterNanos = System.nanoTime()
        pendingFastProbe.set(null)
        lastCapturedMeta = null
        lastCleanCapturedMeta = null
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
        val stats = lastOcrFrameStats ?: if (ocrLazy.isInitialized()) ocr.lastFrameStats else null
        stats ?: return ""
        val b3Summary = lastB3Summary
        return buildString {
            append("识别器原始输出（过滤前）：${stats.rawBlockCount} 块 / ${stats.rawLineCount} 行")
            val telemetry = stats.telemetry
            if (telemetry != null) {
                append(" · ")
                append(B2DiagnosticsFormatter.formatFrameTelemetry(telemetry))
            } else if (stats.backendName.isNotBlank()) {
                append(" · 引擎=${stats.backendName}")
            }
            if (b3Summary != null) {
                append(" · ${b3Summary.statusText}")
                if (b3Summary.sampledLineCount > 0) append(" · 抽样${b3Summary.sampledLineCount}行")
                if (b3Summary.secondaryReOcrCount > 0) append(" · 局部复识${b3Summary.secondaryReOcrCount}行")
                if (b3Summary.sharedDetectorUsed) append(" · 共享检测")
                if (b3Summary.switchedThisPage) append(" · 当页切模型")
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
            if (unchanged) overlay.setVisibleForCapture(true)
            val restored = unchanged && overlay.isShowingOverlay()
            if (restored) {
                returnGuard.armOnOverlayRestored(
                    nowMs = SystemClock.elapsedRealtime(),
                    contentVersion = expectedContentVersion,
                    geometryVersion = expectedGeometryVersion,
                    graceMs = FullTextReturnGuard.DEFAULT_RETURN_GRACE_MS,
                    activitySettleMs = FullTextReturnGuard.DEFAULT_ACTIVITY_SETTLE_MS
                )
            } else {
                returnGuard.disarm("restore_failed")
                lastRenderFrame = null
                overlay.clearBlocks()
            }
            acceptFastSamplesAfterNanos = System.nanoTime()
            syncFastSampling()
            return restored
        }

        override fun onDismissOverlay(sessionId: Long, expectedContentVersion: Long) {
            dismissOverlay()
        }

        override fun onStaleReaderClosed(sessionId: Long) {
            returnGuard.disarm("stale_reader")
            lastRenderFrame = null
            overlay.clearBlocks()
            syncFastSampling(forceReset = true)
        }

        override fun onReaderLeftApp(sessionId: Long, reason: String) {
            returnGuard.disarm("left_app")
            coordinator.onLeftTargetApp(reason)
            scheduler.cancelFrame()
            syncFastSampling()
        }
    }

    private fun openFullTextReaderActivity(snapshot: FullTextReaderSnapshot) {
        progressController.onFinished()
        returnGuard.disarm("reader_open")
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
        returnGuard.disarm("manual_translate")
        pendingSnipeCropInScreen = null
        scheduler.requestManual()
    }

    private fun toggleOverlayToolbar() {
        if (regionSelector != null || FullTextReaderBridge.isReaderOpen) return
        when (overlay.toggleToolbarVisibility()) {
            null -> toast("当前暂无译文，单击悬浮球开始翻译")
            true, false -> refreshProbeExclusions()
        }
    }

    private fun detachRegionSelector() {
        val selector = regionSelector
        regionSelector = null
        pendingSnipeCropInScreen = null
        selector?.detachFromWindow(windows)
    }

    private fun beginRegionSelection() {
        if (!_isRunning.value || FullTextReaderBridge.isReaderOpen) return
        progressController.onFinished()
        returnGuard.disarm("region_selection")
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
        progressController.onFinished()
        returnGuard.disarm("user_dismissed")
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

    private var feedbackJob: Job? = null

    private fun renderScanProgress(stage: ScanProgressStage) =
        renderScanLabel(stage.label.takeUnless { stage == ScanProgressStage.HIDDEN })

    private fun renderScanLabel(label: String?) {
        feedbackJob?.cancel()
        feedbackJob = null
        pillGraceJob?.cancel()
        pillGraceJob = null
        if (label == null) {
            progressPill.hide()
            // 合成帧可能晚于窗口显隐，宽限结束时即使没有重绘也要更新探测缓存。
            pillGraceJob = scope.launch {
                delay(350L)
                pillGraceJob = null
                refreshProbeExclusions()
            }
        } else {
            progressPill.showStage(label)
        }
        refreshProbeExclusions()
    }

    private fun occupiedOverlayBoxes(): List<PixelBox> = buildList {
        // 恢复可见到窗口完成布局之间，View 的两个边界查询都可能暂时为空。
        val current = ball.getScreenBounds()
        val known = ball.getLastKnownScreenBounds()
        lastProbeBallBox = scanBallVisibility.resolveProbeExcludedBallBox(
            current, if (known.isEmpty) lastProbeBallBox ?: known else known, System.nanoTime()
        )
        lastProbeBallBox?.let(::add)
        if (::progressPill.isInitialized) {
            val pill = progressPill.getScreenBounds()
            if (!pill.isEmpty) {
                add(pill)
            } else if (pillGraceJob != null) {
                progressPill.getLastKnownScreenBounds().takeUnless { it.isEmpty }?.let(::add)
            }
        }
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
            scanBallVisibility.resolveOcrChromeFilterBallBox(ball.getScreenBounds())?.let(::add)
            addAll(overlay.getChromeScreenBoxes())
        }
        return mapScreenBoxesToFrame(chromeBoxes)
    }

    override fun extractSample(frame: CapturedFrame): GrayscaleSample = frame.captureSample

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
        val frame = capture.captureFrameWithMeta(
            waitForFreshFrame = false,
            safeScreenBounds = requireNotNull(cachedProbeGeometry).safeScreenBounds
        ) ?: return null
        lastCapturedMeta = frame.meta
        // A Smart Idle tick can race the fast listener. Filter the same evidence before
        // onAutoTick can begin a change, without suspending monitoring or starting a delay.
        if (!returnGuard.active) return frame
        var handedOff = false
        try {
            if (shouldIgnoreReturnProbe(extractSample(frame), getContentBounds(frame), getExcludedOverlayBoxes())) {
                return null
            }
            handedOff = true
            return frame
        } finally {
            if (!handedOff) recycleFrame(frame)
        }
    }

    override suspend fun captureCleanFrame(): CapturedFrame? {
        if (FullTextReaderBridge.isReaderOpen) {
            progressController.onFinished()
            return null
        }
        val captureStart = SystemClock.elapsedRealtime()
        // captureCleanFrame 没有任务参数，协调器在调用前同步写入本次抓帧的任务编号。
        val captureTask = diagnostics.snapshot().lastOrNull { it.kind == AutoTranslateCoordinator.EVT_CLEAN_CAPTURE_START }
        progressController.onCleanCaptureStarted()
        val startVer = coordinator.currentContentVersion()
        restoreOverlayAfterCapture = overlay.isShowingOverlay()
        scanBallVisibility.onCleanCaptureChanged(true, System.nanoTime())
        try {
            capture.setCleanCapturePaused(true)
            pendingFastProbe.set(null)
            // A manual retry may arrive while the previous page's feedback is still visible.
            dismissFeedback()
            ball.setVisibleForCapture(false)
            overlay.setVisibleForCapture(false)
            val hiddenAt = System.nanoTime()
            refreshProbeExclusions()
            // Keep the compositor settling interval. A newer buffer produced
            // during it can already be the final frame of a static page.
            delay(120L)
            if (FullTextReaderBridge.isReaderOpen || startVer != coordinator.currentContentVersion()) return null
            refreshProbeGeometry()
            return capture.captureFrameWithMeta(
                waitForFreshFrame = true,
                safeScreenBounds = requireNotNull(cachedProbeGeometry).safeScreenBounds,
                hiddenAtNanos = hiddenAt
            )?.also {
                lastCapturedMeta = it.meta
                lastCleanCapturedMeta = it.meta
                diagnostics.recordStageTiming(
                    PipelineDiagnostics.EVT_CAPTURE_READY, captureTask?.taskId ?: 0L, startVer,
                    durationMs = SystemClock.elapsedRealtime() - captureStart,
                    detail = "duringHide=${it.capturedDuringHide},timedOut=${it.waitedForTimeout}",
                    frameId = it.meta.frameId, geometryVersion = coordinator.currentGeometryVersion()
                )
            }
        } finally {
            try {
                scanBallVisibility.onCleanCaptureChanged(false, System.nanoTime())
                progressController.onCleanCaptureCompleted()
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
                pendingFastProbe.set(null)
                capture.setCleanCapturePaused(false)
            }
        }
    }

    private fun encodeReadingAreaForOnlineOcr(
        bitmap: Bitmap,
        meta: FrameCaptureMetadata,
        config: OnlineOcrConfig
    ): EncodedOcrCrop? {
        if (bitmap.isRecycled) return null
        val bounds = computeSafeReadingCropBounds(bitmap.width, bitmap.height, meta) ?: return null
        val plan = VisionContextEncoder.computeCropAndScale(
            bitmap.width, bitmap.height, bounds, config.maxImageLongEdge
        )
        if (plan.targetWidth < 8 || plan.targetHeight < 8) return null

        var cropped = bitmap
        var scaled = bitmap
        return try {
            if (bounds.width != bitmap.width || bounds.height != bitmap.height) {
                cropped = Bitmap.createBitmap(bitmap, bounds.left, bounds.top, bounds.width, bounds.height)
            }
            scaled = if (cropped.width == plan.targetWidth && cropped.height == plan.targetHeight) {
                cropped
            } else {
                Bitmap.createScaledBitmap(cropped, plan.targetWidth, plan.targetHeight, true)
            }
            val out = ByteArrayOutputStream()
            if (!scaled.compress(Bitmap.CompressFormat.JPEG, config.jpegQuality.coerceIn(1, 100), out)) return null
            EncodedOcrCrop(out.toByteArray(), scaled.width, scaled.height, bounds)
        } catch (_: OutOfMemoryError) {
            null
        } finally {
            if (scaled !== bitmap && scaled !== cropped) scaled.recycle()
            if (cropped !== bitmap) cropped.recycle()
        }
    }

    override suspend fun runOcrAndTranslate(
        frame: CapturedFrame,
        taskId: Long,
        generation: Long
    ): OverlayRenderPayload<InPlaceRenderFrame>? = coroutineScope {
        val early = FrameEarlyWork(this)
        try {
            processFrame(frame, taskId, generation, early)
        } finally {
            early.translation?.cancel()
        }
    }

    private class FrameEarlyWork(val scope: CoroutineScope) {
        @Volatile var translation: EarlyTranslation? = null
    }

    private suspend fun processFrame(
        frame: CapturedFrame, taskId: Long, generation: Long, early: FrameEarlyWork
    ): OverlayRenderPayload<InPlaceRenderFrame>? {
        progressController.onStage(ScanProgressStage.RECOGNIZING)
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
        val route = TranslatorRegistry.pageRoute(this, config.providerId)
        val apiRevision = route.revision
        lastEmptyWasAllTargetSkipped = false
        // 整帧 ARGB 像素只在后台线程提取一次，供 OCR、过滤与原位擦字全程复用，避免双份 10MB 拷贝。
        val frameArgb = withContext(Dispatchers.Default) {
            ensureActive()
            MangaInPlaceEngine.readFramePixels(frame.bitmap)
        }
        val isStillValid: () -> Boolean = {
            apiRevision == TranslatorRegistry.configurationRevision &&
                coordinator.isTaskValid(generation, startGeometryVersion) && lastCleanCapturedMeta?.frameId == frame.meta.frameId
        }
        if (!isStillValid()) return null
        val activeEngine = route.engine
        val activeConfig = route.config
        val httpStatus = PageHttpStatus()
        val isOnlineTarget = activeEngine.id == TranslatorRegistry.PROVIDER_ONLINE
        val excludedBoxes = getFilterOverlayChromeBoxes()
        val previousFamily = lastTranslatedLanguageFamily
        val canStartEarly = isOnlineTarget && activeConfig.earlyTranslationEnabled &&
            activeConfig.protocol == ApiProtocol.OPENAI_COMPAT && !activeConfig.visionContextEnabled &&
            !activeConfig.autoGlossaryExtractEnabled && snipeFrameBox == null &&
            config.displayMode == DisplayMode.MANGA_INPLACE && !config.debugOverlayEnabled
        val observer = if (!canStartEarly) null else EarlyOcrRead offer@{ regions, assessments, family ->
            if (early.translation != null || !isStillValid() ||
                shouldResetHistoryOnLanguageFamilyChange(previousFamily, family)) return@offer true
            // Same reading area, overlay exclusion, language skip and outbound filtering as the final page.
            val filtered = TranslationContentFilter.filterRegionsForTranslation(
                regions = regions, meta = frame.meta, excludedOverlayBoxes = excludedBoxes,
                isOnlineTarget = true, image = frameArgb
            )
            val planned = B3TranslationBatchPlanner.plan(filtered, assessments, config.sourceChoice, true)
            val source = when (family) {
                OcrModelFamily.JP_ZH_EN -> LangCode.JA
                OcrModelFamily.KO_EN -> LangCode.KO
                else -> return@offer true
            }
            val stable = planned.translatableItems.filter { item ->
                assessments[item.regionId]?.effectiveSourceLang == source &&
                    item.text.count(Char::isLetter) >= 2 &&
                    item.text.any { ch ->
                        if (source == LangCode.JA) ch in 'ぁ'..'ゖ' || ch in 'ァ'..'ヺ'
                        else ch in '가'..'힣'
                    }
            }
            if (stable.isEmpty() || !isStillValid()) return@offer false
            early.translation = TranslatorRegistry.beginEarly(
                early.scope + diagnostics.httpTimings(true, taskId, generation, frame.meta.frameId, startGeometryVersion, httpStatus),
                regions, stable, source, config.targetLang, config.providerId, activeConfig,
                isStillValid, { timing ->
                    diagnostics.recordOnlineStage(timing, taskId, generation, frame.meta.frameId, startGeometryVersion)
                }
            )
            early.translation != null
        }
        val routeResult = try {
            suspend fun recognizeOffline() = withContext(Dispatchers.Default) {
                routeFrameSafely(
                    router = b3Router,
                    driver = b3Driver,
                    bitmap = frame.bitmap,
                    image = frameArgb,
                    meta = ocrMeta,
                    choice = config.sourceChoice,
                    targetLang = config.targetLang,
                    config = B3RouterConfig(
                        mixedScriptEnabled = config.mixedScriptEnabled,
                        smartSkipTargetEnabled = config.smartSkipTargetLang
                    ),
                    isStillValid = isStillValid
                )
            }
            withContext(Dispatchers.Default) {
                val onlineOcrConfig = OnlineOcrPreferences.load(applicationContext)
                suspend fun recognize() = onlineOcrCoordinator.recognizeWithFallback(
                    config = onlineOcrConfig,
                    encodeReadingCrop = { encodeReadingAreaForOnlineOcr(frame.bitmap, ocrMeta, onlineOcrConfig) },
                    meta = ocrMeta,
                    choice = config.sourceChoice,
                    targetLang = config.targetLang,
                    smartSkipTargetEnabled = config.smartSkipTargetLang,
                    isStillValid = isStillValid,
                    offlineFallback = ::recognizeOffline
                )
                if (onlineOcrConfig.isUsable()) withContext(Dispatchers.IO) { recognize() }
                else if (observer != null) withContext(observer) { recognize() }
                else recognize()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw IllegalStateException(PIPELINE_FAILED)
        }
        if (!isStillValid()) return null
        currentCoroutineContext().ensureActive()
        lastOcrFrameStats = routeResult.frameStats
        lastB3Summary = routeResult.summary
        _lastB3StatusText.value = routeResult.summary.statusText
        val telemetry = routeResult.frameStats.telemetry
        diagnostics.record(
            kind = "B3_OCR_ROUTE",
            taskId = taskId,
            generation = generation,
            reason = buildString {
                append("mode=").append(routeResult.summary.mode.id)
                append(",family=").append(routeResult.summary.primaryFamily?.id ?: "none")
                append(",dom=").append(routeResult.summary.dominantLanguage.code)
                append(",mixed=").append(routeResult.summary.isMixedPage)
                append(",backend=").append(routeResult.frameStats.backendName)
                if (telemetry != null) {
                    if (telemetry.detectorMs > 0L) append(",detMs=").append(telemetry.detectorMs)
                    if (telemetry.recognizerMs > 0L) append(",recMs=").append(telemetry.recognizerMs)
                    append(",edgeRetries=").append(telemetry.edgeReOcrCount)
                    append(telemetry.recognition.diagnosticFields())
                    if (telemetry.fallbackReason != B2FallbackReason.NONE) {
                        append(",fb=").append(telemetry.fallbackReason.code)
                    }
                }
                if (routeResult.summary.sampledLineCount > 0) {
                    append(",sampled=").append(routeResult.summary.sampledLineCount)
                }
                if (routeResult.summary.secondaryReOcrCount > 0) {
                    append(",reocr=").append(routeResult.summary.secondaryReOcrCount)
                }
                if (routeResult.summary.switchedThisPage) append(",switched=true")
            },
            blockCount = routeResult.regions.size,
            overlayVisible = isOverlayShowing(),
            frameId = frame.meta.frameId,
            geometryVersion = startGeometryVersion
        )
        val ocrRegions = routeResult.regions
        val recognizedRegions = if (snipeFrameBox == null) ocrRegions else ocrRegions.filter {
            RegionSelectionPolicy.isSelectionOverlapSignificant(it.sourceBoundsInFrame, snipeFrameBox)
        }
        if (recognizedRegions.isEmpty()) return null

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
        if (!isStillValid()) return null
        fun recordStage(kind: String, ms: Long?, count: Int, detail: String = "") {
            diagnostics.recordStageTiming(
                kind, taskId, generation, ms, count, detail, frame.meta.frameId, startGeometryVersion
            )
        }
        val planStart = SystemClock.elapsedRealtime()
        val b3Plan = B3TranslationBatchPlanner.plan(
            filterResult = filterResult,
            assessmentsByRegionId = routeResult.assessmentsByRegionId,
            sourceChoice = config.sourceChoice,
            isOnlineTarget = isOnlineTarget
        )
        val translationItems = b3Plan.translatableItems
        val displayRegions = b3Plan.allRegionsForDisplay
        // 诊断白名单中的 blocks 记录被过滤的区域数，itemCount 记录待译数。
        val filteredCount = displayRegions.count { it.status == RegionStatus.FILTERED_NON_BODY }
        recordStage(
            PipelineDiagnostics.EVT_TRANSLATION_BATCH_READY, SystemClock.elapsedRealtime() - planStart,
            translationItems.size, "blocks=$filteredCount,batches=${b3Plan.batches.size}"
        )
        val density = (if (::displayContext.isInitialized) displayContext else this)
            .resources.displayMetrics.density
        // Both paths run on Default and use separate Paint instances with identical font metrics.
        fun render(
            regions: List<TextRegion>, prepared: Map<String, PreparedInPlaceRegion>?,
            label: String, presentation: TranslatorSessionConfig, streamingPreview: Boolean = false
        ): InPlaceRenderFrame {
            val measurePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
            val measureWidth: (String, Float) -> Float = { text, sizePx ->
                measurePaint.textSize = sizePx
                measurePaint.measureText(text)
            }
            val lineHeight: (Float) -> Float = { sizePx ->
                measurePaint.textSize = sizePx
                val fm = measurePaint.fontMetrics
                ceil(maxOf(fm.bottom - fm.top, 1.25f * sizePx))
            }
            return if (prepared != null) {
                MangaInPlaceEngine.finalizeRenderFrameFromPrepared(
                    frameArgb, frame.meta, regions, prepared, label, presentation.displayMode,
                    presentation.debugOverlayEnabled, density, measureWidth, lineHeight,
                    streamingPreview = streamingPreview
                )
            } else {
                MangaInPlaceEngine.buildRenderFrameFromArgb(
                    frameArgb, frame.meta, regions, label, presentation.displayMode,
                    presentation.debugOverlayEnabled, density, measureWidth, lineHeight
                )
            }
        }
        val currentFamily = routeResult.summary.translationHistoryFamily()
        val (outcome, prepared) = if (translationItems.isEmpty()) {
            lastEmptyWasAllTargetSkipped = b3Plan.skippedTargetCount > 0
            if (!config.debugOverlayEnabled) return null
            null to null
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
                        readingBounds = visionBounds,
                        watermarkBoxes = filterResult.visionWatermarkBoxes()
                    )
                }
            } else {
                null
            }
            if (!isStillValid()) return null
            currentCoroutineContext().ensureActive()
            progressController.onStage(ScanProgressStage.TRANSLATING)
            // 在首个批次读取历史快照之前清理。失败、取消或空译文不登记为成功页。
            if (shouldResetHistoryOnLanguageFamilyChange(lastTranslatedLanguageFamily, currentFamily)) {
                TranslatorRegistry.clearTranslationHistory()
                lastTranslatedLanguageFamily = null
            }
            val stream = if (isOnlineTarget && activeConfig.protocol == ApiProtocol.OPENAI_COMPAT &&
                config.displayMode == DisplayMode.MANGA_INPLACE && !config.debugOverlayEnabled &&
                !overlay.isShowingOverlay() && b3Plan.batches.size == 1
            ) {
                val expected = BubbleVersion(generation, startGeometryVersion, frame.meta.frameId)
                val streamStart = SystemClock.elapsedRealtime()
                var shown = 0
                var previewEpoch = 0L
                streamingTaskId = taskId
                StreamingBubbleSession(
                    expected, displayRegions,
                    currentVersion = {
                        // Read all live state immediately before adding a window on Main.
                        val cleanId = lastCleanCapturedMeta?.frameId
                        if (streamingTaskId != taskId || cleanId == null || !isStillValid() ||
                            scanBallVisibility.cleanCaptureInProgress || FullTextReaderBridge.isReaderOpen ||
                            regionSelector != null || session.displayMode != DisplayMode.MANGA_INPLACE ||
                            session.debugOverlayEnabled
                        ) null else BubbleVersion(coordinator.currentGeneration(), coordinator.currentGeometryVersion(), cleanId)
                    },
                    layout = { region, patch ->
                        render(listOf(region), mapOf(region.regionId to patch), activeEngine.displayName, config,
                            streamingPreview = true)
                    },
                    append = { bubble ->
                        // No visible slices means there was no fast page-clear callback.
                        // Drop only a stale, textless capture. Keep any visible page and reader.
                        if (shown == 0 && !overlay.isShowingOverlay() &&
                            lastRenderFrame?.canYieldInvisibleFrameTo(bubble.frameId) == true
                        ) {
                            lastRenderFrame = null
                            overlay.clearBlocks()
                        }
                        overlay.appendStreamingBubble(bubble).also { installed ->
                            if (installed) {
                                ++shown
                                recordStage(
                                    if (shown == 1) PipelineDiagnostics.EVT_STREAM_FIRST_BUBBLE
                                    else PipelineDiagnostics.EVT_STREAM_NEXT_BUBBLE,
                                    SystemClock.elapsedRealtime() - streamStart, shown
                                )
                                if (shown == 1) {
                                    val epoch = previewEpoch
                                    Choreographer.getInstance().postFrameCallback {
                                        if (streamingTaskId == taskId && epoch == previewEpoch &&
                                            shown > 0 && isStillValid()
                                        ) {
                                            recordStage(PipelineDiagnostics.EVT_STREAM_FIRST_FRAME,
                                                SystemClock.elapsedRealtime() - streamStart, shown)
                                        }
                                    }
                                }
                            }
                        }
                    },
                    rollback = {
                        if (streamingTaskId == taskId) {
                            overlay.rollbackStreamingBubbles()
                            recordStage(PipelineDiagnostics.EVT_STREAM_ROLLBACK, null, shown)
                            ++previewEpoch
                            shown = 0
                        }
                    }
                )
            } else null
            val prepare: (suspend () -> Map<String, PreparedInPlaceRegion>)? =
                if (config.displayMode == DisplayMode.MANGA_INPLACE && filteredCount < displayRegions.size) {
                    {
                        val start = SystemClock.elapsedRealtime()
                        val results = MangaInPlaceEngine.prepareRegionsParallel(
                            frameArgb, frame.meta, displayRegions, config.debugOverlayEnabled, density,
                            concurrency = 2, onPrepared = stream?.let { it::onPrepared }, isStillValid = isStillValid
                        )
                        currentCoroutineContext().ensureActive()
                        if (isStillValid()) recordStage(
                            PipelineDiagnostics.EVT_INPAINT_PREP_DONE, SystemClock.elapsedRealtime() - start,
                            results.values.count { it.bubble != null }
                        )
                        results
                    }
                } else null
            overlapTranslationAndPreparation(
                prepare = prepare,
                isStillValid = isStillValid,
                hasTranslation = { result: RegionTranslationOutcome? ->
                    result?.translationsById?.values?.any { it.isNotBlank() } == true
                },
                onTranslated = { progressController.onStage(ScanProgressStage.TYPESETTING) }
            ) translate@{
                try {
                    val batchOutcomes = ArrayList<RegionTranslationOutcome>(b3Plan.batches.size)
                    for (batch in b3Plan.batches) {
                        if (!isStillValid()) return@translate null
                        currentCoroutineContext().ensureActive()
                        val pageSignature = B3TranslationBatchPlanner.buildPageSignature(
                            sourceChoice = config.sourceChoice,
                            batchSourceLang = batch.sourceLang,
                            targetLang = config.targetLang,
                            items = batch.items
                        )
                        var fallbackStart: Long? = null
                        val confirmed = early.translation?.confirm(
                            displayRegions, batch.items,
                            routeResult.assessmentsByRegionId.mapValues { it.value.effectiveSourceLang },
                            sourceSignature = { source ->
                                if (batch.sourceLang == source) pageSignature else
                                    B3TranslationBatchPlanner.buildPageSignature(
                                        config.sourceChoice, source, config.targetLang, batch.items
                                    )
                            }
                        ) { hits, attempted ->
                            recordStage(PipelineDiagnostics.EVT_EARLY_TRANSLATION_JOIN, null, attempted,
                                "hits=$hits,misses=" + (attempted - hits))
                        }
                        val networkTimer = diagnostics.httpTimings(false, taskId, generation, frame.meta.frameId, startGeometryVersion, httpStatus)
                        val batchResult = withContext((confirmed ?: EmptyCoroutineContext) + networkTimer) {
                            TranslatorRegistry.translateRegionsWithCache(
                                context = this@TranslatorForegroundService,
                                items = batch.items,
                                sourceLang = batch.sourceLang,
                                targetLang = config.targetLang,
                                route = route,
                                glossary = emptyMap(),
                                isStillValid = isStillValid,
                                pageSignature = pageSignature,
                                visionImageDataUrl = if (b3Plan.batches.size == 1) visionDataUrl else null,
                                streamObserver = stream,
                                onStageTiming = { timing ->
                                    if (timing.phase == PipelineDiagnostics.EVT_API_RESPONSE_RECEIVED &&
                                        !timing.success && !activeConfig.requiresOnlineTranslation) {
                                        fallbackStart = SystemClock.elapsedRealtime()
                                    }
                                    diagnostics.recordOnlineStage(timing, taskId, generation, frame.meta.frameId, startGeometryVersion)
                                }
                            )
                        }
                        fallbackStart?.let { start ->
                            recordStage(PipelineDiagnostics.EVT_OFFLINE_FALLBACK_DONE,
                                SystemClock.elapsedRealtime() - start, batch.items.size,
                                "ok=${batchResult.isSuccess}")
                        }
                        batchOutcomes.add(batchResult.getOrThrow())
                    }
                    B3TranslationBatchPlanner.mergeOutcomes(batchOutcomes)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: TranslationException.NotConfigured) {
                    throw IllegalStateException(getString(R.string.engine_not_ready))
                } catch (error: TranslationException.NetworkError) {
                    throw IllegalStateException(TranslationFeedback.withTimeoutDetail(error.message, httpStatus.timeout))
                } catch (_: Exception) {
                    throw IllegalStateException(TRANSLATION_FAILED)
                }
            }
        }
        if (!isStillValid()) return null
        currentCoroutineContext().ensureActive()
        if (currentFamily != null && outcome?.translationsById?.values?.any { it.isNotBlank() } == true) {
            lastTranslatedLanguageFamily = currentFamily
        }
        if (translationItems.isEmpty()) progressController.onStage(ScanProgressStage.TYPESETTING)
        val effectiveEngineLabel = outcome?.let { res ->
            val tags = buildList {
                if (isOnlineTarget && activeConfig.protocol == ApiProtocol.OPENAI_COMPAT) {
                    if (activeConfig.fastTextEnabled) add("快速文字")
                    httpStatus.label()?.let { add(it) }
                }
                res.cacheLabel()?.let { add(it) }
                if (res.historyPagesUsed > 0) add("历史${res.historyPagesUsed}页")
                if (res.matchedGlossaryCount > 0) add("术语${res.matchedGlossaryCount}")
                if (res.usedVisionContext) add("视觉")
                if (res.attemptedVisionContext && !res.usedVisionContext) {
                    add(if (res.usedOfflineFallback) "曾尝试图片" else "曾尝试图片，最终仅文字")
                }
                if (res.attemptedHistoryPages > res.historyPagesUsed) add("曾尝试历史${res.attemptedHistoryPages}页")
            }
            if (tags.isEmpty()) res.engineLabel else "${res.engineLabel}（${tags.joinToString("·")}）"
        } ?: when {
            b3Plan.skippedTargetCount > 0 && translationItems.isEmpty() -> B3TranslationBatchPlanner.NOTE_SKIP_ALREADY_TARGET
            isOnlineTarget -> "在线 API（本帧已全部过滤）"
            else -> "本机离线（本帧已全部过滤）"
        }
        var effectTerms = 0
        val sentById = outcome?.requestedInputsById.orEmpty()
        val translatedRegions = displayRegions.map { region ->
            if (region.status == RegionStatus.FILTERED_NON_BODY) {
                region
            } else if (outcome != null && region.regionId in outcome.blockedRegionIds) {
                val baseDiag = region.diagnostics ?: RegionDiagnostics()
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
                val raw = outcome?.translationsById?.get(region.regionId)?.trim().orEmpty()
                val term = if (raw.isEmpty() || isOnlineTarget) null
                    else offlineSfxGlossary.lookup(region, config.targetLang, outcome?.engineId)
                if (term != null) effectTerms++
                val stillKana = outcome != null && region.regionId in outcome.unresolvedKanaRegionIds
                val translated = if (stillKana) "" else term ?: raw
                region.copy(
                    sentToTranslatorText = sentById[region.regionId].orEmpty(),
                    translationEngineId = outcome?.engineId,
                    rawTranslatedText = outcome?.rawTranslationsById?.get(region.regionId).orEmpty(),
                    translationFromCache = outcome != null && region.regionId in outcome.cachedRegionIds,
                    translatedText = translated,
                    status = if (translated.isEmpty()) RegionStatus.FALLBACK_TRANSLATION_FAILED else region.status,
                    fallbackReason = when {
                        stillKana -> "中文目标仍只返回日文假名，保留原画"
                        translated.isEmpty() -> "未返回译文"
                        else -> region.fallbackReason
                    }
                )
            }
        }

        val displayLabel = if (effectTerms > 0) "$effectiveEngineLabel · 效果词 $effectTerms 处" else effectiveEngineLabel
        val latestConfig = session
        val renderFrame = withContext(Dispatchers.Default) {
            ensureActive()
            val start = SystemClock.elapsedRealtime()
            val result = render(translatedRegions, prepared, displayLabel, latestConfig)
            recordStage(PipelineDiagnostics.EVT_LAYOUT_FINISHED, SystemClock.elapsedRealtime() - start, result.items.size)
            result
        }
        if (!isStillValid()) return null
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
                // 相同原文位置的译文也可能因邻近底图变化而移位或重新换行。
                if (item.region.status.isTextOnly) {
                    add(item.screenTypesetBox.toString())
                    add(item.fontSizePx.toString())
                    item.lines.forEach { add(it.text) }
                }
                add(item.textColor.toString())
                add(item.region.translatedText.trim())
            }
        })
        pendingOverlayTiming = OverlayTiming(taskId, generation, startGeometryVersion, renderFrame.frameId, apiRevision)
        return OverlayRenderPayload(listOf(renderFrame), signature, displayLabel)
    }

    private val offlineSfxGlossary = OfflineSfxGlossary {
        try {
            assets.open("ko_sfx_zh_cn.tsv").bufferedReader().use { it.readText() }
        } catch (_: java.io.IOException) {
            ""
        }
    }

    private data class OverlayTiming(
        val taskId: Long, val generation: Long, val geometry: Long, val frameId: Long, val apiRevision: Long
    )
    private var pendingOverlayTiming: OverlayTiming? = null

    private fun clearStreamingPreview() {
        if (streamingTaskId == null) return
        streamingTaskId = null
        overlay.rollbackStreamingBubbles()
    }

    override fun onPipelineFinished(taskId: Long) {
        if (streamingTaskId == taskId) clearStreamingPreview()
        if (pendingOverlayTiming?.taskId == taskId) pendingOverlayTiming = null
    }

    override fun showOverlay(payload: OverlayRenderPayload<InPlaceRenderFrame>) {
        progressController.onFinished()
        val renderFrame = payload.items.firstOrNull() ?: return
        val timing = pendingOverlayTiming
        pendingOverlayTiming = null
        if (timing == null || timing.frameId != renderFrame.frameId ||
            timing.apiRevision != TranslatorRegistry.configurationRevision
        ) return
        val synced = renderFrame.copy(
            displayMode = session.displayMode,
            debugEnabled = session.debugOverlayEnabled
        )
        lastRenderFrame = synced
        val start = SystemClock.elapsedRealtime()
        overlay.showInPlaceFrame(synced)
        if (synced.displayMode == DisplayMode.MANGA_INPLACE && !synced.debugEnabled) {
            ball.avoidText(synced.items.mapNotNull { item ->
                item.screenTypesetBox?.takeIf { item.lines.isNotEmpty() }
            } + overlay.getChromeScreenBoxes())
        }
        streamingTaskId = null
        // Report the engine only after the corresponding frame has actually been submitted.
        _lastTranslation.value = TranslationStatus(timing.apiRevision, payload.engineLabel)
        Choreographer.getInstance().postFrameCallback {
            if (lastRenderFrame?.frameId == timing.frameId && overlay.isShowingOverlay() &&
                coordinator.isTaskValid(timing.generation, timing.geometry)
            ) {
                diagnostics.recordStageTiming(
                    PipelineDiagnostics.EVT_OVERLAY_FIRST_FRAME, timing.taskId, timing.generation,
                    durationMs = SystemClock.elapsedRealtime() - start, itemCount = synced.items.size,
                    frameId = timing.frameId, geometryVersion = timing.geometry
                )
            }
        }
        // 手动模式下显示译文后自动开启轻量级换页清层监测（仅清旧层，不自动重翻）。
        syncFastSampling()
    }

    override fun hideOverlay() {
        progressController.onFinished()
        returnGuard.disarm("overlay_hidden")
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

    override fun setBusy(busy: Boolean) {
        // 连续手动点击可以直接从上一次忙态进入下一次忙态。
        if (!busy || scanBallVisibility.scanBusy) progressController.onFinished()
        scanBallVisibility.onBusyChanged(busy, System.nanoTime())
        ball.setBusy(busy)
        ball.setHiddenForScan(scanBallVisibility.shouldHideBallForScan)
        refreshProbeExclusions()
    }

    override fun notifyError(message: String, automatic: Boolean) {
        progressController.onFinished()
        val safe = when (message) {
            AutoTranslateCoordinator.CAPTURE_FAILED, TRANSLATION_FAILED, getString(R.string.engine_not_ready) -> message
            else -> if (TranslationFeedback.isSafe(message)) message else PIPELINE_FAILED
        }
        _lastTranslation.value = TranslationStatus(appliedApiRevision, safe)
        showScanFeedback(safe)
    }

    override fun notifyEmpty(automatic: Boolean) {
        _lastTranslation.value = null
        progressController.onFinished()
        if (!automatic) {
            showScanFeedback(
                if (lastEmptyWasAllTargetSkipped) "本页已与目标语言一致（保留原文）"
                else "未识别到文字，请检查识别语系"
            )
        }
    }

    override suspend fun awaitSettleDelay(millis: Long) = delay(millis)

    // A cancelled system Toast can still be fading in the next screenshot.
    // The existing progress window is under our control and participates in probe exclusions.
    private fun showScanFeedback(message: String) {
        renderScanLabel(message)
        feedbackJob = scope.launch {
            delay(2_000L)
            feedbackJob = null
            renderScanLabel(null)
        }
    }

    private var activeFeedback: Toast? = null

    private fun dismissFeedback() {
        if (feedbackJob != null) renderScanLabel(null)
        activeFeedback?.cancel()
        activeFeedback = null
    }

    private fun toast(message: String) {
        dismissFeedback()
        activeFeedback = Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).also { it.show() }
    }

    private fun resetScanBallVisibility() {
        scanBallVisibility.reset(System.nanoTime())
        lastProbeBallBox = null
        if (::ball.isInitialized) {
            ball.setBusy(false)
            ball.setHiddenForScan(false)
            ball.setVisibleForCapture(true)
        }
    }

    private fun stopSession() {
        progressController.onFinished()
        detachRegionSelector()
        FullTextReaderBridge.closeExternally()
        scheduler.cancelFrame()
        scope.cancel()
        resetScanBallVisibility()
        stopSelf()
    }

    override fun onDestroy() {
        progressController.onFinished()
        detachRegionSelector()
        FullTextReaderBridge.closeExternally()
        if (::capture.isInitialized) capture.setFastFrameListener(listener = null)
        pendingFastProbe.set(null)
        scheduler.cancelFrame()
        scope.cancel()
        resetScanBallVisibility()
        lastRenderFrame = null
        if (::capture.isInitialized) capture.release()
        if (ocrLazy.isInitialized()) {
            runCatching { b3Router.sessionMemory.clear("service_stopped") }
            runCatching { ocr.close() }
        }
        lastOcrFrameStats = null
        lastB3Summary = null
        lastTranslatedLanguageFamily = null
        runCatching { TranslatorRegistry.clearTranslationHistory() }
        runCatching { TranslatorRegistry.closeOfflineTranslators() }
        if (::ball.isInitialized) runCatching {
            ball.viewTreeObserver.removeOnPreDrawListener(overlayGeometryListener)
            ball.detachFromWindow(windows)
        }
        if (::progressPill.isInitialized) runCatching {
            progressPill.viewTreeObserver.removeOnPreDrawListener(overlayGeometryListener)
            progressPill.detachFromWindow(windows)
        }
        if (::overlay.isInitialized) runCatching {
            overlay.onOccupiedScreenBoxesChanged = null
            overlay.detachFromWindow(windows)
        }
        _isRunning.value = false
        _activeTriggerMode.value = TranslationTriggerMode.MANUAL
        _lastTranslation.value = null
        _lastB3StatusText.value = ""
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}

internal fun PipelineDiagnostics.recordOnlineStage(
    timing: OnlineRequestStageTiming,
    taskId: Long,
    generation: Long,
    frameId: Long,
    geometryVersion: Long
) {
    when (timing.phase) {
        PipelineDiagnostics.EVT_API_ATTEMPT_ISSUE -> {
            val reason = com.screentrans.app.translator.AttemptIssue.entries
                .firstOrNull { it.name == timing.failureKind } ?: return
            recordStageTiming(
                timing.phase, taskId, generation, null, timing.itemCount,
                "attempts=${timing.attemptCount},issue=${reason.name}", frameId, geometryVersion
            )
        }
        PipelineDiagnostics.EVT_API_ONLINE_RECOVERY ->
            recordStageTiming(timing.phase, taskId, generation, null, timing.itemCount,
                "batches=${timing.attemptCount}", frameId, geometryVersion)
        PipelineDiagnostics.EVT_EARLY_TRANSLATION_REUSED ->
            recordStageTiming(timing.phase, taskId, generation, itemCount = timing.itemCount,
                frameId = frameId, geometryVersion = geometryVersion)
        PipelineDiagnostics.EVT_API_REPAIR_DECISION -> {
            val accepted = (timing.acceptedCount ?: 0).coerceIn(0, timing.itemCount)
            recordStageTiming(
                timing.phase, taskId, generation, null, timing.itemCount,
                "hits=$accepted,misses=" + (timing.itemCount - accepted), frameId, geometryVersion
            )
        }
        PipelineDiagnostics.EVT_API_REPAIR_MISSING, PipelineDiagnostics.EVT_API_REPAIR_QUALITY,
        PipelineDiagnostics.EVT_API_REQUEST_START, PipelineDiagnostics.EVT_API_RESPONSE_RECEIVED ->
            recordStageTiming(
                timing.phase, taskId, generation, timing.durationMs, timing.itemCount,
                "cached=${timing.cachedCount},attempts=${timing.attemptCount},ok=${timing.success}" +
                    (if (timing.head) ",head=true" else "") +
                    (timing.attemptedItems?.let { ",items=$it" } ?: "") +
                    (timing.failureKind?.takeIf { it in setOf("TIMEOUT", "NETWORK", "PARSE", "AUTH", "OTHER") }
                        ?.let { ",failure=$it" } ?: ""),
                frameId, geometryVersion
            )
    }
}

/** Only await speculative work for a current frame with usable translations. */
internal suspend fun <T, P> overlapTranslationAndPreparation(
    prepare: (suspend () -> P)?,
    isStillValid: () -> Boolean,
    hasTranslation: (T) -> Boolean,
    onTranslated: () -> Unit = {},
    translate: suspend () -> T
): Pair<T, P?> = coroutineScope {
    val prepJob = prepare?.let { work -> async(Dispatchers.Default) { work() } }
    try {
        val result = if (prepJob == null) translate() else withContext(Dispatchers.IO) { translate() }
        currentCoroutineContext().ensureActive()
        if (!isStillValid()) return@coroutineScope result to null
        onTranslated()
        val ready = if (hasTranslation(result)) prepJob?.await() else null
        result to ready
    } finally {
        prepJob?.cancel()
    }
}

// MLKIT_BASE 仅代表通用后端，不能据此推断页面发生跨语种切换。
internal fun B3PageRouteSummary.translationHistoryFamily(): OcrModelFamily? =
    primaryFamily?.takeUnless { it == OcrModelFamily.MLKIT_BASE || dominantLanguage == DetectedRegionLanguage.UNKNOWN }

internal fun shouldResetHistoryOnLanguageFamilyChange(
    previousFamily: OcrModelFamily?,
    currentFamily: OcrModelFamily?
): Boolean =
    (previousFamily == OcrModelFamily.JP_ZH_EN && currentFamily == OcrModelFamily.KO_EN) ||
        (previousFamily == OcrModelFamily.KO_EN && currentFamily == OcrModelFamily.JP_ZH_EN)

internal data class B3TranslationBatch(
    val sourceLang: LangCode,
    val items: List<TranslationItem>
)

internal data class B3TranslationPlan(
    val allRegionsForDisplay: List<TextRegion>,
    val translatableItems: List<TranslationItem>,
    val effectiveRequestSourceLang: LangCode,
    val batches: List<B3TranslationBatch>,
    val skippedTargetCount: Int,
    val skippedNonTranslatableCount: Int
)

internal fun shouldClearB3SessionMemory(
    previous: TranslatorSessionConfig,
    next: TranslatorSessionConfig
): Boolean = previous.sourceChoice != next.sourceChoice ||
    previous.targetLang != next.targetLang ||
    previous.ocrScript != next.ocrScript ||
    previous.mixedScriptEnabled != next.mixedScriptEnabled

internal object B3TranslationBatchPlanner {
    const val NOTE_SKIP_ALREADY_TARGET = "已跳过：与目标语言一致（保留原文）"
    const val NOTE_SKIP_NON_TRANSLATABLE = "非正文跳过"

    fun resolveSessionSourceChoice(
        hasSourceChoiceExtra: Boolean,
        sourceChoiceExtra: String?,
        hasLegacyOcrScriptExtra: Boolean,
        legacyOcrScriptExtra: String?,
        currentChoice: SourceScriptChoice
    ): SourceScriptChoice = when {
        hasSourceChoiceExtra && !sourceChoiceExtra.isNullOrBlank() -> SourceScriptChoice.fromId(sourceChoiceExtra)
        hasLegacyOcrScriptExtra && !legacyOcrScriptExtra.isNullOrBlank() ->
            SourceScriptChoice.fromOcrScript(OcrScript.fromName(legacyOcrScriptExtra))
        else -> currentChoice
    }

    fun resolveBatchSourceLanguage(
        items: List<TranslationItem>,
        assessmentsByRegionId: Map<String, RegionLanguageAssessment>,
        fallbackSourceLang: LangCode = LangCode.AUTO
    ): LangCode {
        if (items.isEmpty()) return fallbackSourceLang
        val resolvedLangs = items.map { item ->
            val assessed = assessmentsByRegionId[item.regionId]?.effectiveSourceLang ?: LangCode.AUTO
            if (assessed != LangCode.AUTO) assessed else fallbackSourceLang
        }
        val distinct = resolvedLangs.toSet()
        return if (distinct.size == 1 && distinct.single() != LangCode.AUTO) {
            distinct.single()
        } else {
            LangCode.AUTO
        }
    }

    fun buildPageSignature(
        sourceChoice: SourceScriptChoice,
        batchSourceLang: LangCode,
        targetLang: LangCode,
        items: List<TranslationItem>
    ): String = AutoTranslateCoordinator.computeSignature(
        listOf(sourceChoice.id, batchSourceLang.code, targetLang.code) +
            items.map { TranslationMemoryCache.normalize(it.text) }
    )

    fun plan(
        filterResult: ContentFilterResult,
        assessmentsByRegionId: Map<String, RegionLanguageAssessment>,
        sourceChoice: SourceScriptChoice,
        isOnlineTarget: Boolean
    ): B3TranslationPlan {
        val skippedTargetIds = HashSet<String>()
        val skippedNonTranslatableIds = HashSet<String>()

        val displayRegions = filterResult.allRegionsForDisplay.map { region ->
            if (region.status == RegionStatus.FILTERED_NON_BODY) {
                region
            } else {
                val assessment = assessmentsByRegionId[region.regionId]
                when (assessment?.decision) {
                    RegionTranslationDecision.SKIP_ALREADY_TARGET -> {
                        skippedTargetIds.add(region.regionId)
                        val baseDiag = region.diagnostics ?: RegionDiagnostics()
                        region.copy(
                            translatedText = "",
                            sentToTranslatorText = "",
                            rawTranslatedText = "",
                            translationFromCache = false,
                            translationEngineId = null,
                            bubbleBoundsInFrame = null,
                            bubbleMask = null,
                            glyphMask = null,
                            typesetBoundsInFrame = null,
                            status = RegionStatus.FILTERED_NON_BODY,
                            fallbackReason = NOTE_SKIP_ALREADY_TARGET,
                            diagnostics = baseDiag.copy(
                                filterCategory = "b3_skip_already_target",
                                protectionReason = "b3_smart_skip:${assessment.reason}",
                                outcomeDetail = NOTE_SKIP_ALREADY_TARGET,
                                tracePipelineSummary = "B3跳过:${assessment.language.code}"
                            )
                        )
                    }
                    RegionTranslationDecision.SKIP_NON_TRANSLATABLE -> {
                        skippedNonTranslatableIds.add(region.regionId)
                        val baseDiag = region.diagnostics ?: RegionDiagnostics()
                        region.copy(
                            translatedText = "",
                            sentToTranslatorText = "",
                            rawTranslatedText = "",
                            translationFromCache = false,
                            translationEngineId = null,
                            bubbleBoundsInFrame = null,
                            bubbleMask = null,
                            glyphMask = null,
                            typesetBoundsInFrame = null,
                            status = RegionStatus.FILTERED_NON_BODY,
                            fallbackReason = NOTE_SKIP_NON_TRANSLATABLE,
                            diagnostics = baseDiag.copy(
                                filterCategory = "b3_skip_non_translatable",
                                protectionReason = "b3_non_translatable:${assessment.reason}",
                                outcomeDetail = "$NOTE_SKIP_NON_TRANSLATABLE（${assessment.reason}）",
                                tracePipelineSummary = "B3非正文跳过"
                            )
                        )
                    }
                    else -> region
                }
            }
        }

        val translatableItems = filterResult.translationItems().filter { item ->
            item.regionId !in skippedTargetIds && item.regionId !in skippedNonTranslatableIds
        }
        val fallbackSourceLang = sourceChoice.toTranslationSourceLang()
        val effectiveRequestSourceLang = resolveBatchSourceLanguage(
            items = translatableItems,
            assessmentsByRegionId = assessmentsByRegionId,
            fallbackSourceLang = fallbackSourceLang
        )

        val batches = when {
            translatableItems.isEmpty() -> emptyList()
            isOnlineTarget || effectiveRequestSourceLang != LangCode.AUTO -> {
                listOf(B3TranslationBatch(sourceLang = effectiveRequestSourceLang, items = translatableItems))
            }
            else -> {
                val grouped = LinkedHashMap<LangCode, MutableList<TranslationItem>>()
                for (item in translatableItems) {
                    val assessed = assessmentsByRegionId[item.regionId]?.effectiveSourceLang ?: LangCode.AUTO
                    val itemLang = if (assessed != LangCode.AUTO) assessed else fallbackSourceLang
                    grouped.getOrPut(itemLang) { mutableListOf() }.add(item)
                }
                grouped.entries.map { (lang, list) -> B3TranslationBatch(sourceLang = lang, items = list) }
            }
        }

        return B3TranslationPlan(
            allRegionsForDisplay = displayRegions,
            translatableItems = translatableItems,
            effectiveRequestSourceLang = effectiveRequestSourceLang,
            batches = batches,
            skippedTargetCount = skippedTargetIds.size,
            skippedNonTranslatableCount = skippedNonTranslatableIds.size
        )
    }

    fun mergeOutcomes(outcomes: List<RegionTranslationOutcome>): RegionTranslationOutcome {
        require(outcomes.isNotEmpty()) { "At least one translation outcome is required" }
        if (outcomes.size == 1) return outcomes.single()
        val first = outcomes.first()
        val translationsById = LinkedHashMap<String, String>()
        val rawTranslationsById = LinkedHashMap<String, String>()
        val cachedRegionIds = LinkedHashSet<String>()
        val requestedInputsById = LinkedHashMap<String, String>()
        val blockedRegionIds = LinkedHashSet<String>()
        for (outcome in outcomes) {
            translationsById.putAll(outcome.translationsById)
            rawTranslationsById.putAll(outcome.rawTranslationsById)
            cachedRegionIds.addAll(outcome.cachedRegionIds)
            requestedInputsById.putAll(outcome.requestedInputsById)
            blockedRegionIds.addAll(outcome.blockedRegionIds)
        }
        return RegionTranslationOutcome(
            translationsById = translationsById,
            engineId = first.engineId,
            engineLabel = first.engineLabel,
            usedOfflineFallback = outcomes.any { it.usedOfflineFallback },
            cachedRegionIds = cachedRegionIds,
            rawTranslationsById = rawTranslationsById,
            usedVisionContext = outcomes.any { it.usedVisionContext },
            historyPagesUsed = outcomes.maxOf { it.historyPagesUsed },
            matchedGlossaryCount = outcomes.sumOf { it.matchedGlossaryCount },
            attemptedVisionContext = outcomes.any { it.attemptedVisionContext },
            attemptedHistoryPages = outcomes.maxOf { it.attemptedHistoryPages },
            requestedInputsById = requestedInputsById,
            blockedRegionIds = blockedRegionIds,
            unresolvedKanaRegionIds = outcomes.flatMapTo(linkedSetOf()) { it.unresolvedKanaRegionIds }
        )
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
