package com.screentrans.app

import android.content.res.Configuration
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.screentrans.app.databinding.ActivityApiConfigBinding
import com.screentrans.app.model.ApiProtocol
import com.screentrans.app.model.AuthMode
import com.screentrans.app.model.LangCode
import com.screentrans.app.model.TranslatorConfig
import com.screentrans.app.translator.TranslatorRegistry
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityApiConfigBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySystemInsets()

        binding.toolbar.setNavigationOnClickListener { finish() }
        bindMenus()
        bindPresets()
        bindListeners()
        loadSavedConfig()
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

        testApiButton.setOnClickListener { runConnectionTest() }
        clearApiButton.setOnClickListener { clearAndSwitchToOffline() }
        saveApiButton.setOnClickListener { saveConfig() }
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
        updateFieldVisibility()
        updateHttpWarning()
    }

    private fun updateFieldVisibility() = with(binding) {
        val isOpenAi = selectedProtocol == ApiProtocol.OPENAI_COMPAT
        val isCustom = selectedProtocol == ApiProtocol.CUSTOM_JSON
        authHeaderLayout.isVisible = selectedAuthMode == AuthMode.CUSTOM_HEADER
        apiKeyLayout.isVisible = selectedAuthMode != AuthMode.NONE
        modelLayout.isVisible = isOpenAi || isCustom
        promptLayout.isVisible = isOpenAi
        customJsonSection.isVisible = isCustom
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
    }

    private fun buildValidatedConfig(requireComplete: Boolean): TranslatorConfig? = with(binding) {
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
            if (selectedProtocol == ApiProtocol.OPENAI_COMPAT && model.isBlank()) {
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
                if (!template.contains("{{texts_json}}") && !template.contains("{{text}}")) {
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
            extraHeaders = headers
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

    private fun runConnectionTest() {
        val draft = buildValidatedConfig(requireComplete = true) ?: return
        binding.testApiButton.isEnabled = false
        binding.testApiButton.setText(R.string.testing_api_button)
        binding.testResultCard.isVisible = false

        val targetLang = LangCode.fromCode(intent.getStringExtra(EXTRA_TARGET_LANG))
            .takeUnless { it == LangCode.AUTO } ?: LangCode.ZH_CN

        lifecycleScope.launch {
            val result = TranslatorRegistry.onlineTranslator().testConnection(draft, targetLang)
            binding.testApiButton.isEnabled = true
            binding.testApiButton.setText(R.string.test_api_button)
            binding.testResultCard.isVisible = true
            result.fold(
                onSuccess = { translated ->
                    binding.testResultText.text = getString(R.string.test_api_success, translated)
                },
                onFailure = { error ->
                    binding.testResultText.text = getString(
                        R.string.test_api_failed,
                        error.message ?: error.javaClass.simpleName
                    )
                }
            )
            binding.scrollView.post {
                binding.scrollView.smoothScrollTo(0, binding.testResultCard.bottom)
            }
        }
    }

    private fun clearAndSwitchToOffline() {
        TranslatorRegistry.clearOnlineConfig(this)
        Toast.makeText(this, R.string.cleared_api, Toast.LENGTH_SHORT).show()
        setResult(RESULT_OK)
        finish()
    }

    private fun saveConfig() {
        val config = buildValidatedConfig(requireComplete = false) ?: return
        TranslatorRegistry.saveConfig(this, config)
        val message = if (config.enabled) R.string.saved_api_online else R.string.saved_api_offline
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

    companion object {
        const val EXTRA_TARGET_LANG = "extra_target_lang"
    }
}
