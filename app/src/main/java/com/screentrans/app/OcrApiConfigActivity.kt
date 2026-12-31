package com.screentrans.app

import android.content.res.Configuration
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.android.material.R as MaterialR
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.screentrans.app.model.AuthMode
import com.screentrans.app.ocr.online.OnlineOcrConfig
import com.screentrans.app.ocr.online.OnlineOcrPreferences
import com.screentrans.app.ocr.online.OnlineOcrProtocol
import com.screentrans.app.ocr.online.OnlineOcrTestClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class OcrApiConfigActivity : AppCompatActivity() {
    private lateinit var enabledSwitch: MaterialSwitch
    private lateinit var fallbackSwitch: MaterialSwitch
    private lateinit var protocolButton: MaterialButton
    private lateinit var authButton: MaterialButton
    private lateinit var edgeButton: MaterialButton
    private lateinit var endpoint: TextInputLayout
    private lateinit var apiKey: TextInputLayout
    private lateinit var authHeader: TextInputLayout
    private lateinit var model: TextInputLayout
    private lateinit var prompt: TextInputLayout
    private lateinit var bodyTemplate: TextInputLayout
    private lateinit var responsePath: TextInputLayout
    private lateinit var extraHeaders: TextInputLayout
    private lateinit var timeout: TextInputLayout
    private lateinit var testButton: MaterialButton
    private lateinit var status: TextView
    private lateinit var scroll: ScrollView
    private var selection = OnlineOcrConfig()
    private var activeTestJob: Job? = null
    private var cleared = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val root = column()
        root.setBackgroundColor(MaterialColors.getColor(root, MaterialR.attr.colorSurface))
        val bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(16), dp(4))
            addView(button("返回") { finish() })
            addView(label("配置在线 OCR API（可选）", 18f, bold = true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        root.addView(bar, MATCH_PARENT, WRAP_CONTENT)
        scroll = ScrollView(this)
        root.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        val content = column().apply { setPadding(dp(16), 0, dp(16), dp(24)) }
        scroll.addView(content, MATCH_PARENT, WRAP_CONTENT)
        buildForm(content)
        setContentView(root)
        applySystemInsets(root)
        bindConfig(OnlineOcrPreferences.load(this))
        cleared = savedInstanceState?.getBoolean("cleared") == true
        if (cleared) setResult(RESULT_OK)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("cleared", cleared)
        super.onSaveInstanceState(outState)
    }

    private fun applySystemInsets(root: View) {
        val nightMode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        WindowCompat.getInsetsController(window, root).apply {
            isAppearanceLightStatusBars = nightMode != Configuration.UI_MODE_NIGHT_YES
            isAppearanceLightNavigationBars = isAppearanceLightStatusBars
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val padding = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            view.setPadding(padding.left, padding.top, padding.right, padding.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    private fun buildForm(content: LinearLayout) {
        content.section("隐私与离线识别", highlighted = true).apply {
            addView(label(
                "在线 OCR 默认关闭。关闭时，OCR 不发送任何网络请求，完全使用本机 B2 漫画 OCR / ML Kit 离线识别。\n" +
                    "开启后仅上传裁剪后的阅读区 JPEG，自动排除状态栏和导航栏。API Key 仅保存在本机私有存储，不写入日志。\n" +
                    "默认开启「在线 OCR 失败时自动回退离线 OCR」。",
                color = MaterialR.attr.colorOnPrimaryContainer
            ))
        }
        content.section("识别方式").apply {
            enabledSwitch = addSwitch("启用在线 OCR API")
            fallbackSwitch = addSwitch("在线 OCR 失败时自动回退离线 OCR")
        }
        content.section("接口与鉴权").apply {
            addView(label("左右滑动选择预设。用预设切换接口时会清空表单中的密钥和额外请求头，不会自动启用在线 OCR。"))
            addView(presetRow())
            protocolButton = button("") {
                choose("OCR 协议", OnlineOcrProtocol.entries, selection.protocol, { it.displayName }) {
                    selection = selection.copy(protocol = it)
                }
            }
            addView(protocolButton, MATCH_PARENT, WRAP_CONTENT)
            endpoint = field("接口地址（Endpoint URL）", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
            endpoint.editText?.doAfterTextChanged {
                endpoint.helperText = if (it.toString().trim().startsWith("http://", ignoreCase = true)) {
                    "HTTP 不加密传输，请仅在可信的本地环境中使用。"
                } else null
            }
            authButton = button("") {
                choose("鉴权方式", AuthMode.entries, selection.authMode, { it.displayName }) {
                    selection = selection.copy(authMode = it)
                }
            }
            addView(authButton, MATCH_PARENT, WRAP_CONTENT)
            authHeader = field("鉴权请求头名称")
            apiKey = field("API Key", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
            model = field("模型名称")
            prompt = field("自定义提示词（可选）", lines = 3)
            bodyTemplate = field("自定义 JSON 请求体模板", lines = 4)
            responsePath = field("响应 JSON 路径")
        }
        content.section("请求设置").apply {
            extraHeaders = field("额外请求头（可选）", lines = 2).apply { helperText = "每行填写一个 Key: Value" }
            timeout = field("超时时间（秒，3–60）", InputType.TYPE_CLASS_NUMBER)
            edgeButton = button("") {
                choose("图片最长边", listOf(960, 1280, 1600), selection.maxImageLongEdge, { "$it px" }) {
                    selection = selection.copy(maxImageLongEdge = it)
                }
            }
            addView(edgeButton, MATCH_PARENT, WRAP_CONTENT)
        }
        content.section("测试与保存").apply {
            addView(label("打开上方开关后可发送测试请求。阅读时使用的配置以保存结果为准。"))
            testButton = button("测试 OCR 连接") { testConnection() }
            addView(testButton, MATCH_PARENT, WRAP_CONTENT)
            status = label("").apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
            addView(status)
            addView(button("保存配置", MaterialR.attr.materialButtonStyle) { saveConfig() }, MATCH_PARENT, WRAP_CONTENT)
            addView(button("清空并切回离线 OCR") { confirmClear() }.apply {
                setTextColor(MaterialColors.getColor(this, MaterialR.attr.colorError))
            }, MATCH_PARENT, WRAP_CONTENT)
        }
    }

    private fun presetRow(): HorizontalScrollView {
        val row = LinearLayout(this)
        fun preset(
            title: String, url: String, modelName: String,
            auth: AuthMode = AuthMode.BEARER,
            protocol: OnlineOcrProtocol = OnlineOcrProtocol.OPENAI_VISION
        ) {
            row.addView(button(title) {
                if (endpoint.value != url) {
                    apiKey.value = ""
                    extraHeaders.value = ""
                }
                endpoint.value = url
                model.value = modelName
                authHeader.value = if (auth == AuthMode.CUSTOM_HEADER) "apikey" else "X-API-Key"
                selection = selection.copy(protocol = protocol, authMode = auth)
                updateOptions()
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(8) })
        }
        preset("OpenAI Vision (4o-mini)", "https://api.openai.com/v1/chat/completions", "gpt-4o-mini")
        preset("Qwen-VL (硅基流动)", "https://api.siliconflow.cn/v1/chat/completions", "Qwen/Qwen2.5-VL-72B-Instruct")
        preset("Gemini OpenAI 兼容", "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions", "gemini-2.0-flash")
        preset("OCR.space", "https://api.ocr.space/parse/image", "", AuthMode.CUSTOM_HEADER, OnlineOcrProtocol.OCR_SPACE)
        preset("本地 Ollama Vision", "http://127.0.0.1:11434/v1/chat/completions", "qwen2.5vl:7b", AuthMode.NONE)
        return HorizontalScrollView(this).apply { addView(row) }
    }

    private fun <T> choose(title: String, options: List<T>, current: T, label: (T) -> String, select: (T) -> Unit) {
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setSingleChoiceItems(options.map(label).toTypedArray(), options.indexOf(current)) { dialog, index ->
                select(options[index])
                updateOptions()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun bindConfig(config: OnlineOcrConfig) {
        selection = config
        enabledSwitch.isChecked = config.enabled
        fallbackSwitch.isChecked = config.fallbackToOfflineOnError
        endpoint.value = config.endpointUrl
        authHeader.value = config.authHeaderName
        apiKey.value = config.apiKey
        model.value = config.modelName
        prompt.value = config.customPrompt
        bodyTemplate.value = config.requestBodyTemplate
        responsePath.value = config.responseJsonPath
        extraHeaders.value = OnlineOcrPreferences.formatExtraHeaders(config.extraHeaders)
        timeout.value = (config.timeoutMillis / 1_000L).toString()
        updateOptions()
    }

    private fun updateOptions() {
        protocolButton.text = "协议：${selection.protocol.displayName}"
        authButton.text = "鉴权：${selection.authMode.displayName}"
        edgeButton.text = "图片最长边：${selection.maxImageLongEdge} px"
        authHeader.isVisible = selection.authMode == AuthMode.CUSTOM_HEADER
        apiKey.isVisible = selection.authMode != AuthMode.NONE
        model.isVisible = selection.protocol == OnlineOcrProtocol.OPENAI_VISION
        prompt.isVisible = model.isVisible
        bodyTemplate.isVisible = selection.protocol == OnlineOcrProtocol.CUSTOM_JSON
        responsePath.isVisible = bodyTemplate.isVisible
        invalidateTest()
    }

    private fun readDraft(): OnlineOcrConfig? {
        val enabled = enabledSwitch.isChecked
        val seconds = timeout.value.toLongOrNull()?.takeIf { it in 3L..60L }
        if (enabled && seconds == null) return invalid(timeout, "超时时间须为 3 到 60 秒的整数。")
        val raw = extraHeaders.value
        val headers = try {
            OnlineOcrPreferences.parseExtraHeaders(raw)
        } catch (_: IllegalArgumentException) {
            if (enabled) return invalid(extraHeaders, "请按 Key: Value 格式填写额外请求头。")
            emptyMap()
        }
        if (enabled && raw.lineSequence().any { it.isNotBlank() && it.trim().indexOf(':') <= 0 }) {
            return invalid(extraHeaders, "请按 Key: Value 格式填写额外请求头。")
        }
        val config = selection.copy(
            enabled = enabled,
            fallbackToOfflineOnError = fallbackSwitch.isChecked,
            endpointUrl = endpoint.value,
            authHeaderName = authHeader.value,
            apiKey = if (selection.authMode == AuthMode.NONE) "" else apiKey.value,
            modelName = model.value,
            customPrompt = prompt.value,
            requestBodyTemplate = bodyTemplate.value.ifBlank { OnlineOcrConfig.DEFAULT_CUSTOM_OCR_BODY_TEMPLATE },
            responseJsonPath = responsePath.value.ifBlank { OnlineOcrConfig.DEFAULT_CUSTOM_OCR_JSON_PATH },
            extraHeaders = headers,
            timeoutMillis = if (seconds != null) seconds * 1_000L else OnlineOcrConfig.DEFAULT_TIMEOUT_MS
        )
        if (enabled && !config.isUsable()) {
            return when {
                config.endpointUrl.toHttpUrlOrNull() == null -> invalid(endpoint, "请填写有效的 HTTP 或 HTTPS 接口地址。")
                authHeader.isVisible && config.authHeaderName.isBlank() -> invalid(authHeader, "请填写鉴权请求头名称。")
                apiKey.isVisible && config.apiKey.isBlank() -> invalid(apiKey, "请填写 API Key，或选择无鉴权。")
                model.isVisible && config.modelName.isBlank() -> invalid(model, "请填写视觉模型名称。")
                else -> invalid(null, "在线 OCR 配置不可用，请检查协议、接口地址、鉴权及请求设置。")
            }
        }
        return config
    }

    private fun invalid(field: TextInputLayout?, message: String): Nothing? {
        field?.error = message
        field?.editText?.requestFocus()
        showStatus(message, error = true)
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        return null
    }

    private fun invalidateTest() {
        activeTestJob?.cancel()
        activeTestJob = null
        testButton.isEnabled = enabledSwitch.isChecked
        status.isVisible = false
    }

    private fun testConnection() {
        if (!enabledSwitch.isChecked || activeTestJob?.isActive == true) return
        val draft = readDraft() ?: return
        testButton.isEnabled = false
        showStatus("正在测试 OCR 连接…")
        activeTestJob = lifecycleScope.launch {
            try {
                val result = OnlineOcrTestClient.testConnection(draft)
                if (!isActive) return@launch
                val title = if (result.success) "连接成功" else "连接失败"
                var message = result.message
                for (secret in (draft.extraHeaders.values + draft.apiKey).sortedByDescending { it.length }) {
                    if (secret.isNotBlank()) message = message.replace(secret, "••••")
                }
                message = message.replace(Regex("https?://\\S+", RegexOption.IGNORE_CASE), "[接口]")
                showStatus("$title · ${result.latencyMs} ms · ${result.regionCount} 个区域\n${message.take(240)}", !result.success)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (isActive) showStatus("测试失败，请检查网络和接口配置。", error = true)
            } finally {
                if (isActive) testButton.isEnabled = enabledSwitch.isChecked
            }
        }
    }

    private fun showStatus(message: String, error: Boolean = false) {
        status.setTextColor(MaterialColors.getColor(status, if (error) MaterialR.attr.colorError else MaterialR.attr.colorPrimary))
        status.text = message
        status.isVisible = true
    }

    private fun saveConfig() {
        val config = readDraft() ?: return
        OnlineOcrPreferences.save(this, config)
        setResult(RESULT_OK)
        val message = if (config.enabled) "在线 OCR 配置已保存" else "配置已保存，使用本机离线 OCR"
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun confirmClear() {
        MaterialAlertDialogBuilder(this)
            .setTitle("清空在线 OCR 配置？")
            .setMessage("将删除已保存的接口地址、API Key 和请求设置，切回本机离线 OCR。")
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("确认清空") { _, _ ->
                invalidateTest()
                OnlineOcrPreferences.clear(this)
                bindConfig(OnlineOcrConfig())
                cleared = true
                setResult(RESULT_OK)
                scroll.smoothScrollTo(0, 0)
                Toast.makeText(this, "已清空配置并切回离线 OCR", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    override fun onDestroy() {
        activeTestJob?.cancel()
        super.onDestroy()
    }

    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun label(
        value: String,
        size: Float = 13f,
        bold: Boolean = false,
        color: Int = if (bold) MaterialR.attr.colorOnSurface else MaterialR.attr.colorOnSurfaceVariant
    ) = TextView(this).apply {
        text = value
        textSize = size
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setTextColor(MaterialColors.getColor(this, color))
        setLineSpacing(dp(3).toFloat(), 1f)
    }

    private fun LinearLayout.section(title: String, highlighted: Boolean = false): LinearLayout {
        val card = MaterialCardView(context).apply {
            radius = dp(14).toFloat()
            cardElevation = 0f
            strokeWidth = if (highlighted) 0 else dp(1)
            strokeColor = MaterialColors.getColor(this, MaterialR.attr.colorOutlineVariant)
            val backgroundAttr = if (highlighted) MaterialR.attr.colorPrimaryContainer else MaterialR.attr.colorSurfaceContainerLow
            setCardBackgroundColor(MaterialColors.getColor(this, backgroundAttr))
        }
        val body = column().apply { setPadding(dp(14), dp(12), dp(14), dp(12)) }
        val titleColor = if (highlighted) MaterialR.attr.colorOnPrimaryContainer else MaterialR.attr.colorOnSurface
        body.addView(label(title, 16f, true, titleColor).apply { setPadding(0, 0, 0, dp(6)) })
        card.addView(body, MATCH_PARENT, WRAP_CONTENT)
        addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
        return body
    }

    private fun button(title: String, style: Int = MaterialR.attr.materialButtonOutlinedStyle, click: () -> Unit) =
        MaterialButton(this, null, style).apply {
            text = title
            isAllCaps = false
            setOnClickListener { click() }
        }

    private fun LinearLayout.addSwitch(title: String) = MaterialSwitch(context).apply {
        text = title
        textSize = 15f
        setTextColor(MaterialColors.getColor(this, MaterialR.attr.colorOnSurface))
        minHeight = dp(48)
        setOnCheckedChangeListener { _, _ -> invalidateTest() }
    }.also { addView(it, MATCH_PARENT, WRAP_CONTENT) }

    private var TextInputLayout.value: String
        get() = editText?.text?.toString().orEmpty().trim()
        set(value) { editText?.setText(value) }

    private fun LinearLayout.field(title: String, type: Int = InputType.TYPE_CLASS_TEXT, lines: Int = 1): TextInputLayout {
        val field = TextInputLayout(context).apply {
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            hint = title
        }
        val input = TextInputEditText(field.context).apply {
            isSingleLine = lines == 1
            inputType = if (lines > 1) type or InputType.TYPE_TEXT_FLAG_MULTI_LINE else type
            minLines = lines
            if (lines > 1) gravity = Gravity.TOP or Gravity.START
        }
        field.addView(input, MATCH_PARENT, WRAP_CONTENT)
        addView(field, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        input.doAfterTextChanged {
            field.error = null
            invalidateTest()
        }
        return field
    }
}
