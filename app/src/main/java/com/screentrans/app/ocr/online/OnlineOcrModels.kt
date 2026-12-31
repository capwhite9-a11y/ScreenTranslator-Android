package com.screentrans.app.ocr.online

import android.content.Context
import com.screentrans.app.model.AuthMode
import java.net.URI
import java.net.URISyntaxException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

enum class OnlineOcrProtocol(val id: String, val displayName: String) {
    OPENAI_VISION("openai_vision", "OpenAI 兼容视觉 OCR（GPT-4o / Qwen-VL / Gemini / Ollama）"),
    OCR_SPACE("ocr_space", "OCR.space 在线 OCR 接口"),
    CUSTOM_JSON("custom_json", "自定义 HTTP JSON OCR 接口");

    companion object {
        fun fromId(id: String?): OnlineOcrProtocol =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: OPENAI_VISION
    }
}

enum class OnlineOcrErrorCategory {
    CONFIG_INVALID, AUTH_FAILED, HTTP_ERROR, TIMEOUT, NETWORK_ERROR, PARSE_ERROR, IMAGE_INVALID
}

class OnlineOcrException(
    val category: OnlineOcrErrorCategory,
    val safeMessage: String,
    val httpCode: Int? = null
) : Exception(safeMessage)

data class OnlineOcrTestResult(
    val success: Boolean,
    val category: OnlineOcrErrorCategory? = null,
    val message: String,
    val latencyMs: Long = 0L,
    val regionCount: Int = 0,
    val sampleText: String = ""
)

data class OnlineOcrConfig(
    val enabled: Boolean = false,
    val protocol: OnlineOcrProtocol = OnlineOcrProtocol.OPENAI_VISION,
    val endpointUrl: String = "",
    val apiKey: String = "",
    val authMode: AuthMode = AuthMode.BEARER,
    val authHeaderName: String = "X-API-Key",
    val modelName: String = "",
    val customPrompt: String = "",
    val requestBodyTemplate: String = DEFAULT_CUSTOM_OCR_BODY_TEMPLATE,
    val responseJsonPath: String = DEFAULT_CUSTOM_OCR_JSON_PATH,
    val extraHeaders: Map<String, String> = emptyMap(),
    val timeoutMillis: Long = DEFAULT_TIMEOUT_MS,
    val maxImageLongEdge: Int = DEFAULT_MAX_IMAGE_LONG_EDGE,
    val jpegQuality: Int = DEFAULT_JPEG_QUALITY,
    val fallbackToOfflineOnError: Boolean = true
) {
    fun isUsable(): Boolean {
        if (!enabled) return false
        val url = endpointUrl.trim()
        val uri = try {
            URI(url)
        } catch (_: URISyntaxException) {
            return false
        }
        if (!uri.scheme.equals("http", true) && !uri.scheme.equals("https", true)) return false
        if (uri.host.isNullOrBlank() || url.toHttpUrlOrNull() == null) return false
        if (authMode != AuthMode.NONE && (apiKey.isBlank() || !validHeaderValue(apiKey))) return false
        if (authMode == AuthMode.CUSTOM_HEADER && !validHeaderName(authHeaderName)) return false
        if (extraHeaders.any { (name, value) -> !validHeaderName(name) || !validHeaderValue(value) }) return false
        return when (protocol) {
            OnlineOcrProtocol.OPENAI_VISION -> modelName.isNotBlank()
            OnlineOcrProtocol.OCR_SPACE -> true
            OnlineOcrProtocol.CUSTOM_JSON -> responseJsonPath.isNotBlank() &&
                ("{{image_base64}}" in requestBodyTemplate || "{{image_data_url}}" in requestBodyTemplate)
        }
    }

    fun displaySummary(): String = when {
        !enabled -> "未启用（使用本地离线 OCR）"
        isUsable() -> "在线 OCR · ${modelName.ifBlank { protocol.id }}"
        else -> "在线 OCR（配置不完整，将回退离线）"
    }

    // 防止 data class 默认输出把密钥、鉴权头或带查询参数的地址带入日志。
    override fun toString(): String = "OnlineOcrConfig(enabled=$enabled, protocol=$protocol)"

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 20_000L
        const val MIN_TIMEOUT_MS: Long = 3_000L
        const val MAX_TIMEOUT_MS: Long = 60_000L
        const val DEFAULT_MAX_IMAGE_LONG_EDGE: Int = 1280
        const val DEFAULT_JPEG_QUALITY: Int = 82
        const val DEFAULT_CUSTOM_OCR_BODY_TEMPLATE: String =
            """{"image":"{{image_base64}}","language":"{{language}}","model":"{{model}}","prompt":"{{prompt}}"}"""
        const val DEFAULT_CUSTOM_OCR_JSON_PATH: String = "regions"
    }
}

private val HEADER_TOKEN = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
private fun validHeaderName(name: String) = HEADER_TOKEN.matches(name.trim(' ', '\t'))
private fun validHeaderValue(value: String) = value.all { it == '\t' || it in ' '..'~' }

object OnlineOcrPreferences {
    private fun prefs(context: Context) = context.getSharedPreferences("online_ocr_prefs", Context.MODE_PRIVATE)

    fun load(context: Context): OnlineOcrConfig {
        val p = prefs(context)
        val defaults = OnlineOcrConfig()
        fun string(key: String, fallback: String = "") = p.getString(key, fallback) ?: fallback
        return OnlineOcrConfig(
            enabled = p.getBoolean("enabled", false),
            protocol = OnlineOcrProtocol.fromId(string("protocol")),
            endpointUrl = string("endpoint_url"),
            apiKey = string("api_key"),
            authMode = AuthMode.fromId(string("auth_mode")),
            authHeaderName = string("auth_header_name", defaults.authHeaderName),
            modelName = string("model_name"),
            customPrompt = string("custom_prompt"),
            requestBodyTemplate = string("request_template", defaults.requestBodyTemplate),
            responseJsonPath = string("response_path", defaults.responseJsonPath),
            extraHeaders = parseExtraHeaders(string("extra_headers")),
            timeoutMillis = p.getLong("timeout_ms", defaults.timeoutMillis),
            maxImageLongEdge = p.getInt("max_image_long_edge", defaults.maxImageLongEdge),
            jpegQuality = p.getInt("jpeg_quality", defaults.jpegQuality),
            fallbackToOfflineOnError = p.getBoolean("fallback_offline", defaults.fallbackToOfflineOnError)
        )
    }

    fun save(context: Context, config: OnlineOcrConfig) {
        prefs(context).edit()
            .putBoolean("enabled", config.enabled)
            .putString("protocol", config.protocol.id)
            .putString("endpoint_url", config.endpointUrl)
            .putString("api_key", config.apiKey)
            .putString("auth_mode", config.authMode.id)
            .putString("auth_header_name", config.authHeaderName)
            .putString("model_name", config.modelName)
            .putString("custom_prompt", config.customPrompt)
            .putString("request_template", config.requestBodyTemplate)
            .putString("response_path", config.responseJsonPath)
            .putString("extra_headers", formatExtraHeaders(config.extraHeaders))
            .putLong("timeout_ms", config.timeoutMillis)
            .putInt("max_image_long_edge", config.maxImageLongEdge)
            .putInt("jpeg_quality", config.jpegQuality)
            .putBoolean("fallback_offline", config.fallbackToOfflineOnError)
            .apply()
    }

    fun clear(context: Context) = prefs(context).edit().clear().apply()

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean("enabled", false)

    /** 每行一个 Name: Value，仅第一个冒号是分隔符。 */
    fun parseExtraHeaders(raw: String): Map<String, String> = buildMap {
        for (line in raw.lineSequence()) {
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val name = line.substring(0, colon).trim()
            val value = line.substring(colon + 1).trim()
            if (validHeaderName(name) && validHeaderValue(value)) put(name, value)
        }
    }

    fun formatExtraHeaders(headers: Map<String, String>): String = headers.entries
        .filter { (name, value) -> validHeaderName(name) && validHeaderValue(value) }
        .joinToString("\n") { (name, value) -> "${name.trim()}: ${value.trim()}" }
}
