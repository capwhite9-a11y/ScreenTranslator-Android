package com.screentrans.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.screentrans.app.databinding.ActivityMainBinding
import com.screentrans.app.model.DisplayMode
import com.screentrans.app.model.LangCode
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.SmartIdleDelay
import com.screentrans.app.model.TranslationTriggerMode
import com.screentrans.app.model.TranslatorSessionConfig
import com.screentrans.app.ocr.B2DiagnosticsFormatter
import com.screentrans.app.ocr.B2ModelManagerDialog
import com.screentrans.app.ocr.b3.LanguagePreferenceMigration
import com.screentrans.app.ocr.b3.SourceScriptChoice
import com.screentrans.app.ocr.comic.ComicRuntimeFactory
import com.screentrans.app.ocr.model.ModelPackManager
import com.screentrans.app.ocr.online.OnlineOcrPreferences
import com.screentrans.app.service.TranslatorForegroundService
import com.screentrans.app.translator.MlKitOfflineTranslator
import com.screentrans.app.translator.TranslatorRegistry
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val prefs by lazy { getPreferences(MODE_PRIVATE) }
    private var session = TranslatorSessionConfig()
    private var startAfterOverlay = false
    private var advancedExpanded = false
    private var starting = false
    private var downloadingOffline = false
    private val running get() = TranslatorForegroundService.isRunning.value

    private val settingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshPermissions()
        // 悬浮窗设置页不保证返回 RESULT_OK，直接查询实际权限。
        if (startAfterOverlay) {
            startAfterOverlay = false
            if (Settings.canDrawOverlays(this)) requestCapture() else notifyUser(R.string.overlay_required)
        }
    }

    private val notificationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        refreshPermissions()
        if (!granted) notifyUser(R.string.notification_optional)
    }

    private val captureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        when {
            running || starting -> Unit
            result.resultCode != RESULT_OK || data == null -> notifyUser(R.string.capture_cancelled)
            !Settings.canDrawOverlays(this) -> notifyUser(R.string.overlay_required)
            else -> startTranslation(result.resultCode, data)
        }
    }

    private val apiConfigLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        renderEngineStatus()
        if (result.resultCode == RESULT_OK && running) {
            sendCommand(TranslatorForegroundService.ACTION_UPDATE_CONFIG, R.string.update_failed)
        }
    }

    private val ocrApiConfigLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        // onResume 会刷新引擎状态；仅保存或清空配置时通知正在运行的服务。
        if (result.resultCode == RESULT_OK && running) {
            sendCommand(TranslatorForegroundService.ACTION_UPDATE_CONFIG, R.string.update_failed)
        }
    }

    private val b2LocalZipLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        Toast.makeText(this, "正在校验并导入 B2 模型包…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val result = B2ModelManagerDialog.importLocalZipUri(this@MainActivity, uri, session.ocrScript)
            result.fold(
                onSuccess = { entry ->
                    Toast.makeText(
                        this@MainActivity,
                        "已导入 ${entry.id}（${B2DiagnosticsFormatter.formatByteSize(entry.sizeBytes)}）",
                        Toast.LENGTH_LONG
                    ).show()
                    renderB2Status()
                },
                onFailure = { err ->
                    Toast.makeText(
                        this@MainActivity,
                        err.message ?: "导入 B2 模型包失败",
                        Toast.LENGTH_LONG
                    ).show()
                }
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySystemInsets()

        startAfterOverlay = savedInstanceState?.getBoolean(START_AFTER_OVERLAY) ?: false
        advancedExpanded = savedInstanceState?.getBoolean(ADVANCED_EXPANDED) ?: false
        restoreSession()
        bindConfiguration()
        binding.overlayButton.setOnClickListener { openOverlaySettings(start = false) }
        binding.notificationsButton.setOnClickListener { requestNotifications() }
        binding.configureApiButton.setOnClickListener { openApiConfig() }
        binding.downloadOfflineButton.setOnClickListener { downloadCurrentOfflineModels() }
        binding.manageB2Button.setOnClickListener { openB2Manager() }
        binding.serviceButton.setOnClickListener {
            if (running) {
                sendCommand(TranslatorForegroundService.ACTION_STOP, R.string.stop_failed)
            } else {
                requestCapture()
            }
        }

        renderServiceState()
        renderSourceModeUi()
        renderEngineStatus()
        renderB2Status()
        refreshOfflineModelStatus()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    combine(
                        TranslatorForegroundService.isRunning,
                        TranslatorForegroundService.activeTriggerMode
                    ) { active, mode -> if (active) mode else null }.collect { mode ->
                        if (mode != null) {
                            updateSession(session.withTriggerMode(mode), notifyService = false)
                        }
                    }
                }
                combine(
                    TranslatorForegroundService.isRunning,
                    TranslatorForegroundService.lastTranslation,
                    TranslatorForegroundService.lastB3StatusText
                ) { _, _, _ -> Unit }.collect {
                    renderServiceState()
                    renderSourceModeUi()
                    renderEngineStatus()
                    renderB2Status()
                }
            }
        }
    }

    private fun applySystemInsets() {
        val nightMode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        WindowCompat.getInsetsController(window, binding.root).apply {
            isAppearanceLightStatusBars = nightMode != Configuration.UI_MODE_NIGHT_YES
            isAppearanceLightNavigationBars = isAppearanceLightStatusBars
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val padding = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            view.setPadding(padding.left, padding.top, padding.right, padding.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(binding.root)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(START_AFTER_OVERLAY, startAfterOverlay)
        outState.putBoolean(ADVANCED_EXPANDED, advancedExpanded)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        refreshPermissions()
        renderSourceModeUi()
        renderEngineStatus()
        renderB2Status()
        refreshOfflineModelStatus()
    }

    private fun openB2Manager() {
        B2ModelManagerDialog.show(
            context = this,
            scope = lifecycleScope,
            currentScript = session.ocrScript,
            onRequestLocalZipImport = {
                try {
                    b2LocalZipLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
                } catch (_: RuntimeException) {
                    Toast.makeText(this, "无法打开系统文件选择器", Toast.LENGTH_SHORT).show()
                }
            },
            onConfigureOnlineOcr = {
                ocrApiConfigLauncher.launch(Intent(this, OcrApiConfigActivity::class.java))
            },
            onStateChanged = { renderB2Status() }
        )
    }

    private fun renderB2Status() = with(binding) {
        val overview = ComicRuntimeFactory.inspectOverview(
            context = this@MainActivity,
            packs = ModelPackManager(applicationContext),
            currentScript = session.ocrScript
        )
        if (session.sourceChoice == SourceScriptChoice.AUTO) {
            val liveStatus = TranslatorForegroundService.lastB3StatusText.value.trim()
            when {
                !overview.enabled -> {
                    b2StatusText.text = B2DiagnosticsFormatter.formatStatusBadge(overview)
                    b2SummaryText.setText(R.string.b2_summary_disabled)
                }
                !overview.runtimeAvailable -> {
                    b2StatusText.text = B2DiagnosticsFormatter.formatStatusBadge(overview)
                    b2SummaryText.setText(R.string.b2_summary_no_runtime)
                }
                overview.installedScripts.isEmpty() -> {
                    b2StatusText.setText(R.string.b2_badge_no_model)
                    b2SummaryText.setText(R.string.b2_summary_auto_no_model)
                }
                else -> {
                    b2StatusText.setText(R.string.b2_badge_ready)
                    val installedLabels = overview.installedScripts
                        .sortedBy { it.ordinal }
                        .joinToString("、") { it.displayName }
                    val base = getString(
                        R.string.b2_summary_auto_ready,
                        overview.installedPackCount,
                        installedLabels,
                        B2DiagnosticsFormatter.formatByteSize(overview.totalBytes)
                    )
                    b2SummaryText.text = if (running && liveStatus.isNotBlank()) {
                        getString(R.string.b2_summary_auto_running, base, liveStatus)
                    } else {
                        base
                    }
                }
            }
        } else {
            b2StatusText.text = B2DiagnosticsFormatter.formatStatusBadge(overview)
            b2SummaryText.text = B2DiagnosticsFormatter.formatStatusSummary(overview)
        }
        val onlineOcr = OnlineOcrPreferences.load(this@MainActivity)
        if (onlineOcr.enabled) {
            b2SummaryText.text = "本机离线 OCR · ${b2StatusText.text}\n${b2SummaryText.text}"
            b2StatusText.text = onlineOcr.displaySummary()
        }
    }

    private fun openApiConfig() {
        val intent = Intent(this, ApiConfigActivity::class.java)
            .putExtra(ApiConfigActivity.EXTRA_TARGET_LANG, session.targetLang.code)
        apiConfigLauncher.launch(intent)
    }

    private fun refreshPermissions() {
        val overlay = Settings.canDrawOverlays(this)
        binding.overlayButton.setText(if (overlay) R.string.permission_enabled else R.string.permission_settings)
        binding.overlayButton.isEnabled = !overlay

        val notifications = (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED) && NotificationManagerCompat.from(this).areNotificationsEnabled()
        binding.notificationsButton.setText(
            when {
                notifications -> R.string.permission_enabled
                canRequestNotifications() -> R.string.permission_enable
                else -> R.string.permission_settings
            }
        )
        binding.notificationsButton.isEnabled = !notifications
    }

    private fun canRequestNotifications(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED &&
            (!prefs.getBoolean(ASKED_NOTIFICATIONS, false) ||
                shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS))

    private fun requestNotifications() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && canRequestNotifications()) {
            prefs.edit { putBoolean(ASKED_NOTIFICATIONS, true) }
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            openSettings(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            )
        }
    }

    private fun openOverlaySettings(start: Boolean) {
        startAfterOverlay = start
        openSettings(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
    }

    private fun openSettings(intent: Intent) {
        try {
            settingsLauncher.launch(intent)
        } catch (_: RuntimeException) {
            startAfterOverlay = false
            notifyUser(R.string.settings_failed)
        }
    }

    private fun restoreSession() {
        val migratedChoice = LanguagePreferenceMigration.migrateAndRead(prefs)
        val target = LangCode.fromCode(prefs.getString(TranslatorForegroundService.EXTRA_TARGET_LANG, null))
        val modeId = prefs.getString(TranslatorForegroundService.EXTRA_TRIGGER_MODE, null)
        val mode = when {
            modeId != null -> TranslationTriggerMode.fromId(modeId)
            prefs.getBoolean(TranslatorForegroundService.EXTRA_AUTO_ENABLED, session.autoTranslateEnabled) ->
                TranslationTriggerMode.SMART_IDLE
            else -> TranslationTriggerMode.MANUAL
        }
        val delayMs = SmartIdleDelay.sanitizeMillis(
            prefs.getLong(TranslatorForegroundService.EXTRA_SMART_IDLE_DELAY_MS, SmartIdleDelay.DEFAULT_MILLIS)
        )
        session = session.withTriggerMode(mode).copy(
            sourceChoice = migratedChoice,
            smartIdleDelayMs = delayMs,
            ocrScript = migratedChoice.toManualOcrScript() ?: OcrScript.JAPANESE,
            sourceLang = migratedChoice.toTranslationSourceLang(),
            targetLang = if (target == LangCode.AUTO) session.targetLang else target,
            providerId = TranslatorRegistry.PROVIDER_AUTO,
            displayMode = DisplayMode.fromId(
                prefs.getString(TranslatorForegroundService.EXTRA_DISPLAY_MODE, session.displayMode.id)
            ),
            debugOverlayEnabled = prefs.getBoolean(
                TranslatorForegroundService.EXTRA_DEBUG_OVERLAY, session.debugOverlayEnabled
            ),
            smartSkipTargetLang = prefs.getBoolean(
                TranslatorForegroundService.EXTRA_SMART_SKIP_TARGET, true
            ),
            mixedScriptEnabled = prefs.getBoolean(
                TranslatorForegroundService.EXTRA_MIXED_SCRIPT, true
            )
        )
    }

    private fun updateSession(next: TranslatorSessionConfig, notifyService: Boolean = true) {
        val synced = next.copy(
            ocrScript = next.sourceChoice.toManualOcrScript() ?: OcrScript.JAPANESE,
            sourceLang = next.sourceChoice.toTranslationSourceLang()
        )
        if (session == synced) return
        val langChanged = session.sourceLang != synced.sourceLang || session.targetLang != synced.targetLang
        session = synced
        prefs.edit {
            putString(TranslatorForegroundService.EXTRA_SOURCE_CHOICE, synced.sourceChoice.id)
            putString(TranslatorForegroundService.EXTRA_OCR_SCRIPT, synced.ocrScript.name)
            putString(TranslatorForegroundService.EXTRA_SOURCE_LANG, synced.sourceLang.code)
            putString(TranslatorForegroundService.EXTRA_TARGET_LANG, synced.targetLang.code)
            putString(TranslatorForegroundService.EXTRA_PROVIDER_ID, synced.providerId)
            putString(TranslatorForegroundService.EXTRA_TRIGGER_MODE, synced.triggerMode.id)
            putLong(TranslatorForegroundService.EXTRA_SMART_IDLE_DELAY_MS, synced.smartIdleDelayMs)
            putBoolean(TranslatorForegroundService.EXTRA_AUTO_ENABLED, synced.autoTranslateEnabled)
            putString(TranslatorForegroundService.EXTRA_DISPLAY_MODE, synced.displayMode.id)
            putBoolean(TranslatorForegroundService.EXTRA_DEBUG_OVERLAY, synced.debugOverlayEnabled)
            putBoolean(TranslatorForegroundService.EXTRA_SMART_SKIP_TARGET, synced.smartSkipTargetLang)
            putBoolean(TranslatorForegroundService.EXTRA_MIXED_SCRIPT, synced.mixedScriptEnabled)
        }
        renderSourceModeUi()
        renderTriggerModeUi()
        renderB2Status()
        if (langChanged) {
            refreshOfflineModelStatus()
        }
        if (notifyService && running) {
            sendCommand(TranslatorForegroundService.ACTION_UPDATE_CONFIG, R.string.update_failed)
        }
    }

    private fun bindConfiguration() = with(binding) {
        ocrMenu.bindMenu(SourceScriptChoice.entries, session.sourceChoice, { it.displayName }) { choice ->
            updateSession(
                session.copy(
                    sourceChoice = choice,
                    ocrScript = choice.toManualOcrScript() ?: OcrScript.JAPANESE,
                    sourceLang = choice.toTranslationSourceLang()
                )
            )
        }
        sourceMenu.setText(session.sourceLang.displayName, false)
        val targets = LangCode.entries.filterNot { it == LangCode.AUTO }
        targetMenu.bindMenu(targets, session.targetLang, { it.displayName }) {
            updateSession(session.copy(targetLang = it))
        }
        triggerModeMenu.bindMenu(TranslationTriggerMode.entries, session.triggerMode, { it.displayName }) {
            updateSession(session.withTriggerMode(it))
        }
        idleDelayMenu.bindMenu(
            SmartIdleDelay.entries, SmartIdleDelay.fromMillis(session.smartIdleDelayMs), { it.displayName }
        ) {
            updateSession(session.copy(smartIdleDelayMs = it.millis))
        }
        renderSourceModeUi()
        renderTriggerModeUi()
        advancedToggleRow.setOnClickListener {
            advancedExpanded = !advancedExpanded
            renderAdvancedSection()
        }
        displayModeMenu.bindMenu(DisplayMode.entries, session.displayMode, { it.displayName }) {
            updateSession(session.copy(displayMode = it))
        }
        smartSkipTargetSwitch.isChecked = session.smartSkipTargetLang
        smartSkipTargetSwitch.setOnCheckedChangeListener { _, enabled ->
            updateSession(session.copy(smartSkipTargetLang = enabled))
        }
        mixedScriptSwitch.isChecked = session.mixedScriptEnabled
        mixedScriptSwitch.setOnCheckedChangeListener { _, enabled ->
            updateSession(session.copy(mixedScriptEnabled = enabled))
        }
        debugOverlaySwitch.isChecked = session.debugOverlayEnabled
        debugOverlaySwitch.setOnCheckedChangeListener { _, enabled ->
            updateSession(session.copy(debugOverlayEnabled = enabled))
        }
        renderAdvancedSection()
    }

    private fun renderSourceModeUi() = with(binding) {
        val isAuto = session.sourceChoice == SourceScriptChoice.AUTO
        ocrMenu.setText(session.sourceChoice.displayName, false)
        sourceMenu.setText(session.sourceLang.displayName, false)
        val liveStatus = TranslatorForegroundService.lastB3StatusText.value.trim()
        sourceModeStatusText.text = when {
            !running && isAuto -> getString(R.string.source_mode_status_auto_idle)
            !running -> getString(R.string.source_mode_status_manual_idle, session.sourceChoice.displayName)
            isAuto -> liveStatus.ifBlank { getString(R.string.source_mode_status_auto_pending) }
            else -> getString(R.string.source_mode_status_manual_running, session.sourceChoice.displayName)
        }
        if (smartSkipTargetSwitch.isChecked != session.smartSkipTargetLang) {
            smartSkipTargetSwitch.isChecked = session.smartSkipTargetLang
        }
        mixedScriptSwitch.isEnabled = isAuto
        if (mixedScriptSwitch.isChecked != session.mixedScriptEnabled) {
            mixedScriptSwitch.isChecked = session.mixedScriptEnabled
        }
        mixedScriptDetailText.setText(
            if (isAuto) R.string.mixed_script_detail else R.string.mixed_script_detail_manual
        )
    }

    private fun renderAdvancedSection() = with(binding) {
        advancedSection.visibility = if (advancedExpanded) View.VISIBLE else View.GONE
        advancedToggleIndicator.setText(
            if (advancedExpanded) R.string.advanced_options_expanded else R.string.advanced_options_collapsed
        )
    }

    private fun renderTriggerModeUi() = with(binding) {
        val delay = SmartIdleDelay.fromMillis(session.smartIdleDelayMs)
        triggerModeMenu.setText(session.triggerMode.displayName, false)
        idleDelayMenu.setText(delay.displayName, false)
        idleDelayLayout.visibility = if (session.isSmartIdleMode) View.VISIBLE else View.GONE
        triggerModeSummaryText.text = if (session.isSmartIdleMode) {
            getString(R.string.trigger_mode_smart_summary, delay.displayName.substringBefore("（"))
        } else {
            getString(R.string.trigger_mode_manual_summary)
        }
    }

    private fun <T> MaterialAutoCompleteTextView.bindMenu(
        options: List<T>,
        selected: T,
        label: (T) -> String,
        onSelected: (T) -> Unit
    ) {
        setSimpleItems(options.map(label).toTypedArray())
        setText(label(selected), false)
        setOnItemClickListener { _, _, index, _ -> onSelected(options[index]) }
    }

    private fun renderEngineStatus() = with(binding) {
        val route = TranslatorRegistry.pageRoute(this@MainActivity, session.providerId)
        val config = route.config
        val configuredSummary = if (route.engine.id == TranslatorRegistry.PROVIDER_ONLINE) {
            val host = config.endpointUrl.trim().toHttpUrlOrNull()?.host.orEmpty()
            val detail = if (config.modelOrAppId.isNotBlank()) "$host · ${config.modelOrAppId}" else host
            engineModeText.setText(if (config.requiresOnlineTranslation) R.string.engine_badge_online_only
                else R.string.engine_badge_online)
            engineModeBadge.setCardBackgroundColor(getColor(R.color.mode_online))
            engineModeText.setTextColor(getColor(R.color.on_mode_online))
            val policy = when {
                !config.requiresOnlineTranslation -> R.string.engine_policy_fallback
                !route.engine.isConfigured(config) -> R.string.engine_policy_incomplete
                else -> R.string.engine_policy_online_only
            }
            getString(R.string.engine_summary_online, config.protocol.displayName, detail) + "\n" + getString(policy) +
                if (config.fastTextEnabled && config.protocol == com.screentrans.app.model.ApiProtocol.OPENAI_COMPAT)
                    "\n" + getString(R.string.fast_text_status) else ""
        } else {
            engineModeText.setText(R.string.engine_badge_offline)
            engineModeBadge.setCardBackgroundColor(getColor(R.color.mode_offline))
            engineModeText.setTextColor(getColor(R.color.on_mode_offline))
            getString(R.string.engine_summary_offline)
        }
        val actualEngineLabel = TranslatorForegroundService.lastTranslation.value?.labelFor(route.revision)
        engineSummaryText.text = if (running && actualEngineLabel != null) {
            getString(R.string.engine_summary_actual, actualEngineLabel, configuredSummary)
        } else {
            configuredSummary
        }
    }

    private fun refreshOfflineModelStatus() {
        lifecycleScope.launch {
            val downloaded = TranslatorRegistry.offlineTranslator().getDownloadedLanguageCodes()
            if (downloaded.isEmpty()) {
                binding.offlineModelStatusText.setText(R.string.offline_models_none)
            } else {
                val labels = downloaded.sorted().joinToString("、") { MlKitOfflineTranslator.labelForCode(it) }
                binding.offlineModelStatusText.text = getString(R.string.offline_models_ready, labels)
            }
            if (!downloadingOffline) {
                val targetCode = MlKitOfflineTranslator.toMlKitLanguage(session.targetLang)
                val targetReady = targetCode != null && targetCode in downloaded
                val requiredSourceCodes = if (session.sourceLang == LangCode.AUTO) {
                    listOfNotNull(
                        MlKitOfflineTranslator.toMlKitLanguage(LangCode.EN),
                        MlKitOfflineTranslator.toMlKitLanguage(LangCode.JA),
                        MlKitOfflineTranslator.toMlKitLanguage(LangCode.KO)
                    ).filter { it != targetCode }
                } else {
                    listOfNotNull(MlKitOfflineTranslator.toMlKitLanguage(session.sourceLang))
                        .filter { it != targetCode }
                }
                val sourceReady = requiredSourceCodes.all { it in downloaded }
                if (targetReady && sourceReady) {
                    binding.downloadOfflineButton.setText(R.string.verify_offline_button)
                } else {
                    binding.downloadOfflineButton.setText(R.string.download_offline_button)
                }
            }
        }
    }

    private fun downloadCurrentOfflineModels() {
        if (downloadingOffline) return
        downloadingOffline = true
        binding.downloadOfflineButton.isEnabled = false
        binding.downloadOfflineButton.setText(R.string.downloading_offline_button)

        lifecycleScope.launch {
            val result = TranslatorRegistry.offlineTranslator()
                .ensureModelsDownloaded(session.sourceLang, session.targetLang)
            downloadingOffline = false
            binding.downloadOfflineButton.isEnabled = true
            binding.downloadOfflineButton.setText(R.string.download_offline_button)
            result.fold(
                onSuccess = {
                    notifyUser(R.string.download_offline_done)
                    refreshOfflineModelStatus()
                },
                onFailure = { error ->
                    Toast.makeText(
                        this@MainActivity,
                        getString(R.string.download_offline_failed, error.message ?: "请检查网络"),
                        Toast.LENGTH_LONG
                    ).show()
                }
            )
        }
    }

    private fun requestCapture() {
        if (running || starting) return
        if (!Settings.canDrawOverlays(this)) {
            openOverlaySettings(start = true)
            return
        }
        val projection = getSystemService(MediaProjectionManager::class.java)
        if (projection == null) {
            notifyUser(R.string.capture_unavailable)
            return
        }
        try {
            captureLauncher.launch(projection.createScreenCaptureIntent())
        } catch (_: RuntimeException) {
            notifyUser(R.string.capture_unavailable)
        }
    }

    private fun sessionIntent(action: String) =
        Intent(this, TranslatorForegroundService::class.java).apply {
            this.action = action
            putExtra(TranslatorForegroundService.EXTRA_SOURCE_CHOICE, session.sourceChoice.id)
            putExtra(TranslatorForegroundService.EXTRA_OCR_SCRIPT, session.ocrScript.name)
            putExtra(TranslatorForegroundService.EXTRA_SOURCE_LANG, session.sourceLang.code)
            putExtra(TranslatorForegroundService.EXTRA_TARGET_LANG, session.targetLang.code)
            putExtra(TranslatorForegroundService.EXTRA_PROVIDER_ID, session.providerId)
            putExtra(TranslatorForegroundService.EXTRA_TRIGGER_MODE, session.triggerMode.id)
            putExtra(TranslatorForegroundService.EXTRA_SMART_IDLE_DELAY_MS, session.smartIdleDelayMs)
            putExtra(TranslatorForegroundService.EXTRA_AUTO_ENABLED, session.autoTranslateEnabled)
            putExtra(TranslatorForegroundService.EXTRA_DISPLAY_MODE, session.displayMode.id)
            putExtra(TranslatorForegroundService.EXTRA_DEBUG_OVERLAY, session.debugOverlayEnabled)
            putExtra(TranslatorForegroundService.EXTRA_SMART_SKIP_TARGET, session.smartSkipTargetLang)
            putExtra(TranslatorForegroundService.EXTRA_MIXED_SCRIPT, session.mixedScriptEnabled)
        }

    private fun startTranslation(resultCode: Int, data: Intent) {
        // 每次会话仅传递一次系统授权，不持久化也不重复使用该 Intent。
        val intent = sessionIntent(TranslatorForegroundService.ACTION_START)
            .putExtra(TranslatorForegroundService.EXTRA_RESULT_CODE, resultCode)
            .putExtra(TranslatorForegroundService.EXTRA_RESULT_DATA, data)
        try {
            ContextCompat.startForegroundService(this, intent)
        } catch (_: RuntimeException) {
            notifyUser(R.string.service_failed)
            return
        }

        starting = true
        renderServiceState()
        lifecycleScope.launch {
            val started = withTimeoutOrNull(10_000L) {
                TranslatorForegroundService.isRunning.first { it }
            }
            starting = false
            renderServiceState()
            if (started == null) notifyUser(R.string.service_failed)
        }
    }

    private fun sendCommand(action: String, failureMessage: Int) {
        try {
            startService(sessionIntent(action))
        } catch (_: RuntimeException) {
            notifyUser(failureMessage)
        }
    }

    private fun renderServiceState() = with(binding) {
        val active = running
        statusText.setText(
            when {
                active -> R.string.status_running
                starting -> R.string.status_starting
                else -> R.string.status_idle
            }
        )
        statusBadge.setCardBackgroundColor(
            getColor(if (active) R.color.status_running else R.color.status_idle)
        )
        statusText.setTextColor(
            getColor(if (active) R.color.on_status_running else R.color.on_status_idle)
        )
        serviceButton.setText(if (active) R.string.stop_service else R.string.start_translation)
        serviceButton.isEnabled = active || !starting
    }

    private fun notifyUser(message: Int) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        const val START_AFTER_OVERLAY = "start_after_overlay"
        const val ADVANCED_EXPANDED = "advanced_expanded"
        const val ASKED_NOTIFICATIONS = "asked_notifications"
    }
}
