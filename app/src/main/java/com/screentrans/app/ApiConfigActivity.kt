package com.screentrans.app

import android.content.res.Configuration
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.screentrans.app.databinding.ActivityApiConfigBinding
import com.screentrans.app.model.ApiProtocol
import com.screentrans.app.model.AuthMode
import com.screentrans.app.model.GlossaryInjectMode
import com.screentrans.app.model.LangCode
import com.screentrans.app.model.TranslatorConfig
import com.screentrans.app.translator.ApiModelsResult
import com.screentrans.app.translator.ApiTestClient
import com.screentrans.app.translator.ApiTestErrorCategory
import com.screentrans.app.translator.ApiTestResult
import com.screentrans.app.translator.GlossaryDraftEntry
import com.screentrans.app.translator.TranslationGlossary
import com.screentrans.app.translator.TranslatorRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * 独立的 App 内翻译 API 配置页面。
 *
 * 所有协议、Endpoint、鉴权方式、密钥、请求模板与响应提取路径均在此页面直接填写和实测，
 * 无需修改任何源码文件；关闭开关或清空配置后，App 自动切回 ML Kit 本机离线机翻。
 */
class ApiConfigActivity : AppCompatActivity() {

    private lateinit var binding: ActivityApiConfigBinding
    private var selectedProtocol = ApiProtocol.OPENAI_COMPAT
    private var selectedAuthMode = AuthMode.BEARER
    private var selectedHistoryMaxPages = TranslatorConfig.DEFAULT_HISTORY_MAX_PAGES
    private var loadedHistoryTokenBudget = TranslatorConfig.DEFAULT_HISTORY_TOKEN_BUDGET
    private var selectedGlossaryMode = GlossaryInjectMode.MATCHING_ONLY
    private var activeTestJob: Job? = null
    private var activeModelsJob: Job? = null
    private var modelPickerDialog: AlertDialog? = null
    private var glossaryDraftDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityApiConfigBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySystemInsets()

        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.testSampleInput.setText(ApiTestClient.DEFAULT_TEST_SAMPLE_TEXT)
        bindMenus()
        bindPresets()
        bindListeners()
        loadSavedConfig()
    }

    override fun onResume() {
        super.onResume()
        updateHistoryStatus()
        updateGlossaryDraftStatus()
    }

    override fun onDestroy() {
        modelPickerDialog?.dismiss()
        modelPickerDialog = null
        glossaryDraftDialog?.dismiss()
        glossaryDraftDialog = null
        activeTestJob?.cancel()
        activeModelsJob?.cancel()
        super.onDestroy()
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

    private fun bindMenus() = with(binding) {
        protocolMenu.bindDropdown(ApiProtocol.entries, selectedProtocol, { it.displayName }) { protocol ->
            selectedProtocol = protocol
            if (protocol == ApiProtocol.DEEPL && selectedAuthMode == AuthMode.BEARER) {
                selectedAuthMode = AuthMode.DEEPL_AUTH_KEY
                authModeMenu.setText(selectedAuthMode.displayName, false)
            } else if (protocol == ApiProtocol.OPENAI_COMPAT && selectedAuthMode == AuthMode.DEEPL_AUTH_KEY) {
                selectedAuthMode = AuthMode.BEARER
                authModeMenu.setText(selectedAuthMode.displayName, false)
            }
            updateFieldVisibility()
        }
        authModeMenu.bindDropdown(AuthMode.entries, selectedAuthMode, { it.displayName }) { auth ->
            selectedAuthMode = auth
            updateFieldVisibility()
        }
        historyMaxPagesMenu.bindDropdown(
            options = HISTORY_PAGE_OPTIONS,
            selected = historyOptionFor(selectedHistoryMaxPages),
            label = { getString(it.labelRes) }
        ) { option ->
            selectedHistoryMaxPages = option.pages
        }
        glossaryModeMenu.bindDropdown(
            options = GlossaryInjectMode.entries,
            selected = selectedGlossaryMode,
            label = { it.displayName }
        ) { mode ->
            selectedGlossaryMode = mode
            updateFieldVisibility()
        }
    }

    private fun bindPresets() = with(binding) {
        presetDeepSeek.setOnClickListener {
            applyPreset(
                protocol = ApiProtocol.OPENAI_COMPAT,
                endpoint = "https://api.deepseek.com/chat/completions",
                authMode = AuthMode.BEARER,
                model = "deepseek-chat"
            )
        }
        presetOpenAi.setOnClickListener {
            applyPreset(
                protocol = ApiProtocol.OPENAI_COMPAT,
                endpoint = "https://api.openai.com/v1/chat/completions",
                authMode = AuthMode.BEARER,
                model = "gpt-4o-mini"
            )
        }
        presetDeepL.setOnClickListener {
            applyPreset(
                protocol = ApiProtocol.DEEPL,
                endpoint = "https://api-free.deepl.com/v2/translate",
                authMode = AuthMode.DEEPL_AUTH_KEY,
                model = ""
            )
        }
        presetCustomJson.setOnClickListener {
            applyPreset(
                protocol = ApiProtocol.CUSTOM_JSON,
                endpoint = "",
                authMode = AuthMode.BEARER,
                model = "",
                bodyTemplate = TranslatorConfig.DEFAULT_JSON_BODY_TEMPLATE,
                responsePath = TranslatorConfig.DEFAULT_RESPONSE_JSON_PATH
            )
        }
    }

    private fun applyPreset(
        protocol: ApiProtocol,
        endpoint: String,
        authMode: AuthMode,
        model: String,
        bodyTemplate: String? = null,
        responsePath: String? = null
    ) = with(binding) {
        enableApiSwitch.isChecked = true
        selectedProtocol = protocol
        selectedAuthMode = authMode
        protocolMenu.setText(protocol.displayName, false)
        authModeMenu.setText(authMode.displayName, false)
        if (endpoint.isNotEmpty()) endpointInput.setText(endpoint)
        modelInput.setText(model)
        bodyTemplate?.let { bodyTemplateInput.setText(it) }
        responsePath?.let { responsePathInput.setText(it) }
        clearErrors()
        updateFieldVisibility()
        updateHttpWarning()
    }

    private fun bindListeners() = with(binding) {
        endpointInput.doAfterTextChanged {
            endpointLayout.error = null
            updateHttpWarning()
        }
        authHeaderInput.doAfterTextChanged { authHeaderLayout.error = null }
        apiKeyInput.doAfterTextChanged { apiKeyLayout.error = null }
        modelInput.doAfterTextChanged { modelLayout.error = null }
        bodyTemplateInput.doAfterTextChanged { bodyTemplateLayout.error = null }
        responsePathInput.doAfterTextChanged { responsePathLayout.error = null }
        extraHeadersInput.doAfterTextChanged { extraHeadersLayout.error = null }
        timeoutInput.doAfterTextChanged { timeoutLayout.error = null }
        testSampleInput.doAfterTextChanged { testSampleLayout.error = null }
        fastTextSwitch.setOnCheckedChangeListener { _, _ -> updateSpeedOptions() }
        historyContextSwitch.setOnCheckedChangeListener { _, isChecked ->
            historyMaxPagesLayout.isVisible = isChecked
            chunkedHistoryRow.isVisible = isChecked
            updateHistoryStatus()
        }
        chunkedHistorySwitch.setOnCheckedChangeListener { _, _ ->
            updateHistoryStatus()
        }
        clearHistoryButton.setOnClickListener {
            TranslatorRegistry.clearTranslationHistory()
            setResult(RESULT_OK)
            updateHistoryStatus()
            Toast.makeText(this@ApiConfigActivity, R.string.history_cleared_toast, Toast.LENGTH_SHORT).show()
        }
        glossaryInput.doAfterTextChanged { text ->
            updateGlossaryStatus(text?.toString().orEmpty())
        }
        reviewGlossaryDraftsButton.setOnClickListener {
            showGlossaryDraftsDialog()
        }

        fetchModelsButton.setOnClickListener { onFetchModelsClicked() }
        testApiButton.setOnClickListener { onTestApiClicked() }
        clearApiButton.setOnClickListener { confirmClearAndSwitchToOffline() }
        saveApiButton.setOnClickListener { saveConfig() }
    }

    private fun confirmClearAndSwitchToOffline() {
        MaterialAlertDialogBuilder(this)
            .setTitle("清空在线 API 配置")
            .setMessage("将清除已保存的接口地址、API Key、术语表与历史设置，并切回本机离线翻译。确认继续？")
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("确认清空") { _, _ -> clearAndSwitchToOffline() }
            .show()
    }

    private fun loadSavedConfig() = with(binding) {
        val saved = TranslatorRegistry.loadConfig(this@ApiConfigActivity, TranslatorRegistry.PROVIDER_ONLINE)
        enableApiSwitch.isChecked = saved.enabled
        selectedProtocol = saved.protocol
        selectedAuthMode = saved.authMode
        protocolMenu.setText(saved.protocol.displayName, false)
        authModeMenu.setText(saved.authMode.displayName, false)
        endpointInput.setText(saved.endpointUrl)
        authHeaderInput.setText(saved.authHeaderName.ifBlank { "X-API-Key" })
        apiKeyInput.setText(saved.apiKey)
        modelInput.setText(saved.modelOrAppId)
        promptInput.setText(saved.systemPrompt)
        bodyTemplateInput.setText(
            saved.requestBodyTemplate.ifBlank { TranslatorConfig.DEFAULT_JSON_BODY_TEMPLATE }
        )
        responsePathInput.setText(
            saved.responseJsonPath.ifBlank { TranslatorConfig.DEFAULT_RESPONSE_JSON_PATH }
        )
        extraHeadersInput.setText(
            saved.extraHeaders.entries.joinToString("\n") { "${it.key}: ${it.value}" }
        )
        timeoutInput.setText((saved.timeoutMillis / 1_000L).coerceIn(2L, 120L).toString())

        structuredJsonSwitch.isChecked = saved.structuredJsonOutput
        historyContextSwitch.isChecked = saved.historyContextEnabled
        chunkedHistorySwitch.isChecked = saved.historyChunkedResetEnabled
        loadedHistoryTokenBudget = saved.historyTokenBudget.takeIf { it > 0 }
            ?: TranslatorConfig.DEFAULT_HISTORY_TOKEN_BUDGET
        selectedHistoryMaxPages = historyOptionFor(saved.historyMaxPages).pages
        historyMaxPagesMenu.setText(getString(historyOptionFor(selectedHistoryMaxPages).labelRes), false)
        selectedGlossaryMode = saved.glossaryMode
        glossaryModeMenu.setText(saved.glossaryMode.displayName, false)
        glossaryInput.setText(saved.glossaryRawText)
        autoGlossarySwitch.isChecked = saved.autoGlossaryExtractEnabled
        visionContextSwitch.isChecked = saved.visionContextEnabled
        earlyTranslationSwitch.isChecked = saved.earlyTranslationEnabled
        repairTranslationSwitch.isChecked = saved.repairTranslationEnabled
        fastTextSwitch.isChecked = saved.fastTextEnabled
        onlineOnlySwitch.isChecked = saved.onlineOnlyEnabled

        updateHistoryStatus()
        updateGlossaryStatus(saved.glossaryRawText)
        updateGlossaryDraftStatus()
        updateFieldVisibility()
        updateHttpWarning()
    }

    // Retain the original preferences. The page route derives the effective settings.
    private fun updateSpeedOptions() = with(binding) {
        val normal = !fastTextSwitch.isChecked
        visionContextSwitch.isEnabled = normal
        autoGlossarySwitch.isEnabled = normal
        earlyTranslationSwitch.isEnabled = normal
        visionPrivacyHint.isVisible = normal
    }

    private fun updateFieldVisibility() = with(binding) {
        updateSpeedOptions()
        val isOpenAi = selectedProtocol == ApiProtocol.OPENAI_COMPAT
        val isCustom = selectedProtocol == ApiProtocol.CUSTOM_JSON
        authHeaderLayout.isVisible = selectedAuthMode == AuthMode.CUSTOM_HEADER
        apiKeyLayout.isVisible = selectedAuthMode != AuthMode.NONE
        modelRow.isVisible = isOpenAi || isCustom
        fetchModelsButton.isVisible = isOpenAi || isCustom
        fetchModelsButton.isEnabled = isOpenAi && activeModelsJob?.isActive != true
        if (!isOpenAi && activeModelsJob?.isActive == true) {
            activeModelsJob?.cancel()
            activeModelsJob = null
            fetchModelsButton.setText(R.string.fetch_models_button)
        }
        when (selectedProtocol) {
            ApiProtocol.OPENAI_COMPAT -> {
                modelProtocolNoteText.isVisible = false
            }
            ApiProtocol.DEEPL -> {
                modelProtocolNoteText.isVisible = true
                modelProtocolNoteText.setText(R.string.fetch_models_unsupported_deepl)
            }
            ApiProtocol.CUSTOM_JSON -> {
                modelProtocolNoteText.isVisible = true
                modelProtocolNoteText.setText(R.string.fetch_models_unsupported_custom)
            }
        }
        promptLayout.isVisible = isOpenAi
        onlineEnhancementCard.isVisible = isOpenAi
        historyMaxPagesLayout.isVisible = historyContextSwitch.isChecked
        chunkedHistoryRow.isVisible = historyContextSwitch.isChecked
        val glossaryEnabled = selectedGlossaryMode != GlossaryInjectMode.OFF
        glossaryInputLayout.isVisible = glossaryEnabled
        glossaryStatusText.isVisible = glossaryEnabled
        customJsonSection.isVisible = isCustom
    }

    private fun updateHistoryStatus() = with(binding) {
        if (historyContextSwitch.isChecked && chunkedHistorySwitch.isChecked) {
            val stats = TranslatorRegistry.translationHistoryStats()
            historyStatusText.text = getString(
                R.string.history_status_chunked_count,
                stats.currentWindowPages,
                stats.consecutiveStableSnapshots,
                stats.prefixResetCount
            )
        } else {
            val count = TranslatorRegistry.translationHistorySize()
            historyStatusText.text = getString(R.string.history_status_count, count)
        }
    }

    private fun updateGlossaryDraftStatus() = with(binding) {
        val pendingCount = TranslatorRegistry.pendingGlossaryDrafts(this@ApiConfigActivity).size
        glossaryDraftStatusText.text = getString(R.string.glossary_draft_status_count, pendingCount)
        reviewGlossaryDraftsButton.isEnabled = pendingCount > 0
    }

    private fun showGlossaryDraftsDialog() {
        val drafts = TranslatorRegistry.pendingGlossaryDrafts(this)
        if (drafts.isEmpty()) {
            Toast.makeText(this, R.string.glossary_draft_empty_toast, Toast.LENGTH_SHORT).show()
            updateGlossaryDraftStatus()
            return
        }
        val labels = drafts.map { entry ->
            val noteSuffix = if (entry.note.isBlank()) "" else " # ${entry.note}"
            "${entry.src} -> ${entry.dst}$noteSuffix（出现 ${entry.seenCount} 次）"
        }.toTypedArray()

        glossaryDraftDialog?.dismiss()
        glossaryDraftDialog = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.glossary_draft_dialog_title, drafts.size))
            .setItems(labels) { _, which ->
                showSingleGlossaryDraftActionDialog(drafts[which])
            }
            .setNeutralButton("清空待确认") { _, _ ->
                TranslatorRegistry.clearPendingGlossaryDrafts(this)
                updateGlossaryDraftStatus()
                Toast.makeText(this, R.string.glossary_draft_cleared_toast, Toast.LENGTH_SHORT).show()
            }
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun showSingleGlossaryDraftActionDialog(entry: GlossaryDraftEntry) {
        val paddingPx = (20 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(paddingPx, paddingPx / 2, paddingPx, 0)
        }
        val dstInput = EditText(this).apply {
            hint = "译词"
            setText(entry.dst)
            setSingleLine(true)
        }
        val noteInput = EditText(this).apply {
            hint = "备注（可选）"
            setText(entry.note)
            setSingleLine(true)
        }
        container.addView(dstInput)
        container.addView(noteInput)

        glossaryDraftDialog?.dismiss()
        glossaryDraftDialog = MaterialAlertDialogBuilder(this)
            .setTitle("审核术语：${entry.src}")
            .setMessage("出现 ${entry.seenCount} 次，可修改译词或备注后采纳。")
            .setView(container)
            .setPositiveButton("采纳并追加") { _, _ ->
                val line = TranslatorRegistry.acceptGlossaryDraft(
                    context = this,
                    src = entry.src,
                    editedDst = dstInput.text?.toString(),
                    editedNote = noteInput.text?.toString()
                )
                if (line != null) {
                    appendGlossaryLine(line)
                    updateGlossaryDraftStatus()
                    Toast.makeText(this, R.string.glossary_draft_accepted_toast, Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, R.string.glossary_draft_invalid_toast, Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton("忽略") { _, _ ->
                TranslatorRegistry.ignoreGlossaryDraft(this, entry.src)
                updateGlossaryDraftStatus()
                Toast.makeText(this, getString(R.string.glossary_draft_ignored_toast, entry.src), Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun appendGlossaryLine(line: String) = with(binding) {
        val current = glossaryInput.text?.toString().orEmpty().trimEnd()
        val updated = if (current.isEmpty()) line else "$current\n$line"
        glossaryInput.setText(updated)
        if (selectedGlossaryMode == GlossaryInjectMode.OFF) {
            selectedGlossaryMode = GlossaryInjectMode.MATCHING_ONLY
            glossaryModeMenu.setText(selectedGlossaryMode.displayName, false)
            updateFieldVisibility()
        }
        updateGlossaryStatus(updated)
    }

    private fun updateGlossaryStatus(rawText: String) = with(binding) {
        if (rawText.isBlank()) {
            glossaryStatusText.setTextColor(
                MaterialColors.getColor(
                    glossaryStatusText,
                    com.google.android.material.R.attr.colorOnSurfaceVariant
                )
            )
            glossaryStatusText.setText(R.string.glossary_status_empty)
            return@with
        }
        val parsed = TranslationGlossary.parse(rawText)
        val count = parsed.terms.size
        val warnings = parsed.warnings
        if (warnings.isEmpty()) {
            glossaryStatusText.setTextColor(
                ContextCompat.getColor(this@ApiConfigActivity, R.color.on_mode_online)
            )
            glossaryStatusText.text = getString(
                R.string.glossary_status_valid,
                count,
                parsed.detectedFormat
            )
        } else {
            glossaryStatusText.setTextColor(
                ContextCompat.getColor(this@ApiConfigActivity, R.color.warning_text)
            )
            val preview = warnings.take(MAX_GLOSSARY_WARNING_PREVIEW).joinToString("\n")
            val suffix = if (warnings.size > MAX_GLOSSARY_WARNING_PREVIEW) {
                "\n" + getString(
                    R.string.glossary_status_warnings_more,
                    warnings.size - MAX_GLOSSARY_WARNING_PREVIEW
                )
            } else {
                ""
            }
            glossaryStatusText.text = if (count == 0) {
                getString(R.string.glossary_status_warnings_only, warnings.size, preview + suffix)
            } else {
                getString(
                    R.string.glossary_status_with_warnings,
                    count,
                    parsed.detectedFormat,
                    warnings.size,
                    preview + suffix
                )
            }
        }
    }

    private fun updateHttpWarning() = with(binding) {
        val url = endpointInput.text?.toString().orEmpty().trim()
        httpWarningText.isVisible = url.startsWith("http://", ignoreCase = true)
    }

    private fun clearErrors() = with(binding) {
        endpointLayout.error = null
        authHeaderLayout.error = null
        apiKeyLayout.error = null
        modelLayout.error = null
        bodyTemplateLayout.error = null
        responsePathLayout.error = null
        extraHeadersLayout.error = null
        timeoutLayout.error = null
        testSampleLayout.error = null
    }

    private fun buildValidatedConfig(
        requireComplete: Boolean,
        requireModelForOpenAi: Boolean = true
    ): TranslatorConfig? = with(binding) {
        clearErrors()
        val enabled = enableApiSwitch.isChecked
        val endpoint = endpointInput.text?.toString().orEmpty().trim()
        val authHeader = authHeaderInput.text?.toString().orEmpty().trim()
        val apiKey = apiKeyInput.text?.toString().orEmpty().trim()
        val model = modelInput.text?.toString().orEmpty().trim()
        val prompt = promptInput.text?.toString().orEmpty().trim()
        val template = bodyTemplateInput.text?.toString().orEmpty().trim()
            .ifBlank { TranslatorConfig.DEFAULT_JSON_BODY_TEMPLATE }
        val responsePath = responsePathInput.text?.toString().orEmpty().trim()
            .ifBlank { TranslatorConfig.DEFAULT_RESPONSE_JSON_PATH }

        val timeoutSec = timeoutInput.text?.toString().orEmpty().trim().toLongOrNull()
        if (timeoutSec == null || timeoutSec !in 2L..120L) {
            timeoutLayout.error = getString(R.string.invalid_timeout)
            timeoutInput.requestFocus()
            return null
        }

        val headers = parseExtraHeaders(extraHeadersInput.text?.toString().orEmpty())
        if (headers == null) {
            extraHeadersLayout.error = getString(R.string.invalid_extra_headers)
            extraHeadersInput.requestFocus()
            return null
        }

        val mustValidate = requireComplete || enabled
        if (mustValidate) {
            if (endpoint.toHttpUrlOrNull() == null) {
                endpointLayout.error = getString(R.string.invalid_endpoint)
                endpointInput.requestFocus()
                return null
            }
            if (selectedAuthMode == AuthMode.CUSTOM_HEADER && authHeader.isBlank()) {
                authHeaderLayout.error = getString(R.string.missing_auth_header)
                authHeaderInput.requestFocus()
                return null
            }
            if (requireModelForOpenAi && selectedProtocol == ApiProtocol.OPENAI_COMPAT && model.isBlank()) {
                modelLayout.error = getString(R.string.missing_model)
                modelInput.requestFocus()
                return null
            }
            if (selectedProtocol == ApiProtocol.DEEPL && apiKey.isBlank()) {
                apiKeyLayout.error = getString(R.string.missing_deepl_key)
                apiKeyInput.requestFocus()
                return null
            }
            if (selectedProtocol == ApiProtocol.CUSTOM_JSON) {
                if (!template.contains("{{items_json}}") &&
                    !template.contains("{{texts_json}}") &&
                    !template.contains("{{text}}")
                ) {
                    bodyTemplateLayout.error = getString(R.string.invalid_template)
                    bodyTemplateInput.requestFocus()
                    return null
                }
                if (responsePath.isBlank()) {
                    responsePathLayout.error = getString(R.string.missing_response_path)
                    responsePathInput.requestFocus()
                    return null
                }
            }
        }

        return TranslatorConfig(
            providerId = TranslatorRegistry.PROVIDER_ONLINE,
            enabled = enabled && endpoint.toHttpUrlOrNull() != null,
            protocol = selectedProtocol,
            endpointUrl = endpoint,
            apiKey = apiKey,
            authMode = selectedAuthMode,
            authHeaderName = authHeader.ifBlank { "X-API-Key" },
            modelOrAppId = model,
            systemPrompt = prompt,
            requestBodyTemplate = template,
            responseJsonPath = responsePath,
            timeoutMillis = timeoutSec * 1_000L,
            extraHeaders = headers,
            structuredJsonOutput = structuredJsonSwitch.isChecked,
            historyContextEnabled = historyContextSwitch.isChecked,
            historyMaxPages = selectedHistoryMaxPages.coerceIn(0, TranslatorConfig.MAX_HISTORY_PAGES),
            historyTokenBudget = loadedHistoryTokenBudget,
            historyChunkedResetEnabled = chunkedHistorySwitch.isChecked,
            glossaryMode = selectedGlossaryMode,
            glossaryRawText = glossaryInput.text?.toString().orEmpty(),
            autoGlossaryExtractEnabled = autoGlossarySwitch.isChecked,
            visionContextEnabled = visionContextSwitch.isChecked,
            earlyTranslationEnabled = earlyTranslationSwitch.isChecked,
            repairTranslationEnabled = repairTranslationSwitch.isChecked,
            fastTextEnabled = fastTextSwitch.isChecked,
            onlineOnlyEnabled = onlineOnlySwitch.isChecked
        )
    }

    private fun parseExtraHeaders(raw: String): Map<String, String>? {
        val result = linkedMapOf<String, String>()
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val colon = trimmed.indexOf(':')
            if (colon <= 0) return null
            val key = trimmed.substring(0, colon).trim()
            val value = trimmed.substring(colon + 1).trim()
            if (key.isEmpty()) return null
            result[key] = value
        }
        return result
    }

    private fun onFetchModelsClicked() {
        val existing = activeModelsJob
        if (existing != null && existing.isActive) {
            existing.cancel()
            activeModelsJob = null
            binding.fetchModelsButton.setText(R.string.fetch_models_button)
            renderModelsCancelled()
            return
        }

        val draft = buildValidatedConfig(requireComplete = true, requireModelForOpenAi = false) ?: return
        binding.fetchModelsButton.setText(R.string.fetching_models_cancel)
        binding.testResultCard.isVisible = false

        val job = lifecycleScope.launch {
            try {
                val result = ApiTestClient.fetchModels(draft)
                if (result.success) {
                    showSearchableModelPicker(result.models)
                } else {
                    renderModelsError(result)
                }
            } catch (_: CancellationException) {
                // 用户取消或页面销毁
            } finally {
                if (activeModelsJob === coroutineContext[Job]) {
                    activeModelsJob = null
                    binding.fetchModelsButton.isEnabled = selectedProtocol == ApiProtocol.OPENAI_COMPAT
                    binding.fetchModelsButton.setText(R.string.fetch_models_button)
                }
            }
        }
        activeModelsJob = job
    }

    private fun showSearchableModelPicker(models: List<String>) {
        modelPickerDialog?.dismiss()
        val padPx = (18 * resources.displayMetrics.density).toInt()
        val gapPx = (8 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padPx, gapPx, padPx, 0)
        }
        val searchInput = EditText(this).apply {
            hint = getString(R.string.model_picker_search_hint)
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val emptyView = TextView(this).apply {
            text = getString(R.string.model_picker_empty)
            setPadding(0, padPx, 0, padPx)
            isVisible = false
        }
        val filtered = ArrayList<String>(models)
        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, filtered)
        val listView = ListView(this).apply {
            this.adapter = adapter
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (280 * resources.displayMetrics.density).toInt()
            )
        }
        container.addView(searchInput)
        container.addView(emptyView)
        container.addView(listView)

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.model_picker_title, models.size))
            .setView(container)
            .setNegativeButton(R.string.model_picker_close, null)
            .create()

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val query = s?.toString().orEmpty().trim()
                filtered.clear()
                if (query.isEmpty()) {
                    filtered.addAll(models)
                } else {
                    filtered.addAll(models.filter { it.contains(query, ignoreCase = true) })
                }
                emptyView.isVisible = filtered.isEmpty()
                adapter.notifyDataSetChanged()
            }
        })

        listView.setOnItemClickListener { _, _, position, _ ->
            val picked = filtered.getOrNull(position) ?: return@setOnItemClickListener
            binding.modelInput.setText(picked)
            binding.modelLayout.error = null
            dialog.dismiss()
        }

        dialog.setOnDismissListener {
            if (modelPickerDialog === dialog) modelPickerDialog = null
        }
        modelPickerDialog = dialog
        dialog.show()
    }

    private fun onTestApiClicked() {
        val existing = activeTestJob
        if (existing != null && existing.isActive) {
            existing.cancel()
            activeTestJob = null
            binding.testApiButton.setText(R.string.test_api_button)
            renderTestCancelled()
            return
        }

        val draft = buildValidatedConfig(requireComplete = true) ?: return
        val sampleText = binding.testSampleInput.text?.toString().orEmpty().trim()
        if (sampleText.isEmpty()) {
            binding.testSampleLayout.error = getString(R.string.missing_test_sample)
            binding.testSampleInput.requestFocus()
            return
        }

        binding.testApiButton.setText(R.string.cancel_test_button)
        binding.testResultCard.isVisible = false

        val targetLang = LangCode.fromCode(intent.getStringExtra(EXTRA_TARGET_LANG))
            .takeUnless { it == LangCode.AUTO } ?: LangCode.ZH_CN

        // 仅使用未保存表单草稿直连真实在线 API，绝不保存参数、绝不切换引擎、绝不回退离线 ML Kit。
        val job = lifecycleScope.launch {
            try {
                val result = ApiTestClient.testTranslate(
                    config = draft,
                    sampleText = sampleText,
                    sourceLang = LangCode.AUTO,
                    targetLang = targetLang
                )
                renderTestResult(result)
            } catch (_: CancellationException) {
                // 用户取消或页面销毁
            } finally {
                if (activeTestJob === coroutineContext[Job]) {
                    activeTestJob = null
                    binding.testApiButton.isEnabled = true
                    binding.testApiButton.setText(R.string.test_api_button)
                }
            }
        }
        activeTestJob = job
    }

    private fun renderTestResult(result: ApiTestResult) = with(binding) {
        testResultCard.isVisible = true
        val color = when {
            result.success -> ContextCompat.getColor(this@ApiConfigActivity, R.color.on_mode_online)
            result.errorCategory == ApiTestErrorCategory.CANCELLED ->
                ContextCompat.getColor(this@ApiConfigActivity, R.color.warning_text)
            else -> MaterialColors.getColor(testResultTitle, androidx.appcompat.R.attr.colorError)
        }
        testResultTitle.setTextColor(color)
        testResultTitle.text = when {
            result.success -> getString(R.string.test_api_success_title)
            result.httpStatus != null && result.httpStatus in 200..299 -> getString(R.string.test_api_bad_response_title)
            result.errorCategory == ApiTestErrorCategory.CANCELLED -> getString(R.string.test_api_cancelled_title)
            else -> getString(
                R.string.test_api_failed_title,
                result.errorCategory?.displayName ?: ApiTestErrorCategory.HTTP_ERROR.displayName
            )
        }

        val reqModelLabel = result.requestedModel ?: getString(R.string.test_value_none)
        testRequestedModelText.isVisible = true
        testRequestedModelText.text = getString(R.string.test_requested_model, reqModelLabel)

        testResponseModelText.isVisible = true
        testResponseModelText.text = getString(R.string.test_response_model, result.responseModelLabel)

        val mismatch = result.modelMismatchNotice
        testModelMismatchText.isVisible = !mismatch.isNullOrBlank()
        testModelMismatchText.text = mismatch.orEmpty()

        testMetaText.isVisible = true
        testMetaText.text = if (result.httpStatus != null) {
            getString(R.string.test_meta_status_latency, result.httpStatus, result.latencyMs)
        } else {
            getString(R.string.test_meta_no_status_latency, result.latencyMs)
        }

        testResultText.text = if (result.success) {
            getString(R.string.test_api_translated, result.translatedText.orEmpty())
        } else {
            getString(R.string.test_api_failed, result.errorMessage.orEmpty())
        }
        scrollToResult()
    }

    private fun renderTestCancelled() = with(binding) {
        val sampleText = testSampleInput.text?.toString().orEmpty().trim()
        val draft = TranslatorConfig(
            protocol = selectedProtocol,
            modelOrAppId = modelInput.text?.toString().orEmpty().trim()
        )
        renderTestResult(ApiTestClient.cancelledResult(sampleText, draft))
    }

    private fun renderModelsError(result: ApiModelsResult) = with(binding) {
        testResultCard.isVisible = true
        val errorColor = MaterialColors.getColor(testResultTitle, androidx.appcompat.R.attr.colorError)
        testResultTitle.setTextColor(errorColor)
        testResultTitle.text = getString(
            R.string.fetch_models_failed_title,
            result.errorCategory?.displayName ?: ApiTestErrorCategory.HTTP_ERROR.displayName
        )
        testRequestedModelText.isVisible = false
        testResponseModelText.isVisible = false
        testModelMismatchText.isVisible = false
        testMetaText.isVisible = result.latencyMs > 0L || result.httpStatus != null
        testMetaText.text = if (result.httpStatus != null) {
            getString(R.string.test_meta_status_latency, result.httpStatus, result.latencyMs)
        } else {
            getString(R.string.test_meta_no_status_latency, result.latencyMs)
        }
        testResultText.text = getString(R.string.fetch_models_failed_detail, result.errorMessage.orEmpty())
        scrollToResult()
    }

    private fun renderModelsCancelled() = with(binding) {
        testResultCard.isVisible = true
        testResultTitle.setTextColor(ContextCompat.getColor(this@ApiConfigActivity, R.color.warning_text))
        testResultTitle.setText(R.string.fetch_models_cancelled_title)
        testRequestedModelText.isVisible = false
        testResponseModelText.isVisible = false
        testModelMismatchText.isVisible = false
        testMetaText.isVisible = false
        testResultText.setText(R.string.fetch_models_cancelled_detail)
        scrollToResult()
    }

    private fun scrollToResult() {
        binding.scrollView.post {
            binding.scrollView.smoothScrollTo(0, binding.testResultCard.bottom)
        }
    }

    private fun clearAndSwitchToOffline() {
        activeTestJob?.cancel()
        activeModelsJob?.cancel()
        resetEnhancementFieldsToDefaults()
        TranslatorRegistry.clearOnlineConfig(this)
        Toast.makeText(this, R.string.cleared_api, Toast.LENGTH_SHORT).show()
        setResult(RESULT_OK)
        finish()
    }

    private fun resetEnhancementFieldsToDefaults() = with(binding) {
        val defaults = TranslatorConfig(providerId = TranslatorRegistry.PROVIDER_ONLINE, enabled = false)
        selectedHistoryMaxPages = defaults.historyMaxPages
        loadedHistoryTokenBudget = defaults.historyTokenBudget
        selectedGlossaryMode = defaults.glossaryMode
        structuredJsonSwitch.isChecked = defaults.structuredJsonOutput
        historyContextSwitch.isChecked = defaults.historyContextEnabled
        chunkedHistorySwitch.isChecked = defaults.historyChunkedResetEnabled
        historyMaxPagesMenu.setText(getString(historyOptionFor(defaults.historyMaxPages).labelRes), false)
        glossaryModeMenu.setText(defaults.glossaryMode.displayName, false)
        glossaryInput.setText(defaults.glossaryRawText)
        autoGlossarySwitch.isChecked = defaults.autoGlossaryExtractEnabled
        visionContextSwitch.isChecked = defaults.visionContextEnabled
        earlyTranslationSwitch.isChecked = defaults.earlyTranslationEnabled
        repairTranslationSwitch.isChecked = defaults.repairTranslationEnabled
        fastTextSwitch.isChecked = defaults.fastTextEnabled
        onlineOnlySwitch.isChecked = defaults.onlineOnlyEnabled
        updateHistoryStatus()
        updateGlossaryStatus(defaults.glossaryRawText)
        updateGlossaryDraftStatus()
    }

    private fun historyOptionFor(pages: Int): HistoryPageOption =
        HISTORY_PAGE_OPTIONS.firstOrNull { it.pages == pages }
            ?: HISTORY_PAGE_OPTIONS.first { it.pages == TranslatorConfig.DEFAULT_HISTORY_MAX_PAGES }

    private fun saveConfig() {
        val config = buildValidatedConfig(requireComplete = false) ?: return
        TranslatorRegistry.saveConfig(this, config)
        val message = when {
            config.requiresOnlineTranslation -> R.string.saved_api_online_only
            config.enabled -> R.string.saved_api_online
            else -> R.string.saved_api_offline
        }
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        setResult(RESULT_OK)
        finish()
    }

    private fun <T> MaterialAutoCompleteTextView.bindDropdown(
        options: List<T>,
        selected: T,
        label: (T) -> String,
        onSelected: (T) -> Unit
    ) {
        setSimpleItems(options.map(label).toTypedArray())
        setText(label(selected), false)
        setOnItemClickListener { _, _, index, _ -> onSelected(options[index]) }
    }

    private data class HistoryPageOption(val pages: Int, val labelRes: Int)

    companion object {
        const val EXTRA_TARGET_LANG = "extra_target_lang"
        private const val MAX_GLOSSARY_WARNING_PREVIEW = 3
        private val HISTORY_PAGE_OPTIONS = listOf(
            HistoryPageOption(0, R.string.history_pages_0),
            HistoryPageOption(1, R.string.history_pages_1),
            HistoryPageOption(2, R.string.history_pages_2),
            HistoryPageOption(3, R.string.history_pages_3_recommended),
            HistoryPageOption(5, R.string.history_pages_5)
        )
    }
}
