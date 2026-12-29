package com.screentrans.app.model

import android.graphics.Color
import android.graphics.Rect

/**
 * 支持的源语言 / 目标语言代码（供 OCR、离线翻译与在线 API 统一使用）
 */
enum class LangCode(val code: String, val displayName: String) {
    AUTO("auto", "自动检测"),
    ZH_CN("zh-CN", "简体中文"),
    ZH_TW("zh-TW", "繁体中文"),
    EN("en", "英语"),
    JA("ja", "日语"),
    KO("ko", "韩语");

    companion object {
        fun fromCode(code: String?): LangCode =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: AUTO
    }
}

/**
 * ML Kit 离线 OCR 文字体系选择
 */
enum class OcrScript(val displayName: String) {
    LATIN("拉丁 / 英语"),
    CHINESE("中文（含英文）"),
    JAPANESE("日语（含英文）"),
    KOREAN("韩语（含英文）");

    companion object {
        fun fromName(name: String?): OcrScript =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: JAPANESE
    }
}

/**
 * App 内可直接切换的在线翻译 API 协议（无需修改源码）
 */
enum class ApiProtocol(val id: String, val displayName: String) {
    OPENAI_COMPAT("openai_compat", "OpenAI 兼容接口（DeepSeek / GPT / 硅基等）"),
    DEEPL("deepl", "DeepL 接口（Free / Pro）"),
    CUSTOM_JSON("custom_json", "自定义 HTTP JSON 接口");

    companion object {
        fun fromId(id: String?): ApiProtocol =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: OPENAI_COMPAT
    }
}

/**
 * App 内可配置的鉴权请求头模式
 */
enum class AuthMode(val id: String, val displayName: String) {
    BEARER("bearer", "Authorization: Bearer <Key>"),
    DEEPL_AUTH_KEY("deepl_key", "Authorization: DeepL-Auth-Key <Key>"),
    CUSTOM_HEADER("custom_header", "自定义请求头（如 X-API-Key）"),
    NONE("none", "无鉴权");

    companion object {
        fun fromId(id: String?): AuthMode =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: BEARER
    }
}

/**
 * OCR 识别出的单个文本块（含屏幕像素坐标系矩形）
 */
data class OcrTextBlock(
    val id: Int,
    val text: String,
    val boundingBox: Rect,
    val lineCount: Int = 1,
    val backgroundColor: Int = Color.argb(225, 24, 24, 28),
    val textColor: Int = Color.WHITE
)

/**
 * 渲染到悬浮窗上的译文块
 */
data class TranslatedOverlayBlock(
    val id: Int,
    val originalText: String,
    val translatedText: String,
    val boundingBox: Rect,
    val backgroundColor: Int,
    val textColor: Int
)

/**
 * 单条带稳定区域 ID 的待翻译项（防止在线批量响应乱序错配）
 */
data class TranslationItem(
    val regionId: String,
    val text: String
)

/**
 * 批量翻译请求对象
 */
data class TranslationRequest(
    val texts: List<String>,
    val sourceLang: LangCode = LangCode.AUTO,
    val targetLang: LangCode = LangCode.ZH_CN,
    val glossary: Map<String, String> = emptyMap(),
    val items: List<TranslationItem> = emptyList()
)

/**
 * 在线翻译 API 配置（所有字段均在 App 内「配置翻译 API」页面填写与持久化）
 */
data class TranslatorConfig(
    val providerId: String = "online_api",
    val enabled: Boolean = false,
    val protocol: ApiProtocol = ApiProtocol.OPENAI_COMPAT,
    val endpointUrl: String = "",
    val apiKey: String = "",
    val authMode: AuthMode = AuthMode.BEARER,
    val authHeaderName: String = "X-API-Key",
    val modelOrAppId: String = "",
    val systemPrompt: String = "",
    val requestBodyTemplate: String = DEFAULT_JSON_BODY_TEMPLATE,
    val responseJsonPath: String = DEFAULT_RESPONSE_JSON_PATH,
    val timeoutMillis: Long = 15_000L,
    val extraHeaders: Map<String, String> = emptyMap()
) {
    companion object {
        const val DEFAULT_JSON_BODY_TEMPLATE =
            """{"source":"{{source}}","target":"{{target}}","texts":{{texts_json}}}"""
        const val DEFAULT_RESPONSE_JSON_PATH = "translations"
    }
}

/**
 * 翻译触发模式：
 * - [MANUAL]：纯手动翻译（仅点击悬浮球时触发）
 * - [SMART_IDLE]：智能停留翻译（翻页/滑动瞬间立即清旧层，画面持续稳定达到设定时长后自动翻译一次）
 */
enum class TranslationTriggerMode(val id: String, val displayName: String) {
    MANUAL("manual", "手动翻译"),
    SMART_IDLE("smart_idle", "智能停留翻译");

    companion object {
        fun fromId(id: String?): TranslationTriggerMode =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: MANUAL
    }
}

/**
 * 智能停留翻译可选等待时长（默认推荐 1.5 秒）
 */
enum class SmartIdleDelay(val millis: Long, val displayName: String) {
    MS_500(500L, "0.5 秒"),
    MS_1000(1_000L, "1 秒"),
    MS_1500(1_500L, "1.5 秒（推荐）"),
    MS_2000(2_000L, "2 秒"),
    MS_3000(3_000L, "3 秒"),
    MS_5000(5_000L, "5 秒");

    companion object {
        const val DEFAULT_MILLIS = 1_500L

        fun fromMillis(millis: Long): SmartIdleDelay =
            entries.firstOrNull { it.millis == millis } ?: MS_1500

        fun sanitizeMillis(millis: Long): Long = when {
            millis <= 0L -> DEFAULT_MILLIS
            else -> entries.firstOrNull { it.millis == millis }?.millis ?: millis.coerceIn(500L, 5_000L)
        }
    }
}

/**
 * 悬浮翻译运行配置（MainActivity 与 ForegroundService 共享）
 *
 * 默认 providerId = "auto"：
 * - 若已在 App 内启用并填写在线 API，则优先走在线 API；
 * - 若未填写或未启用在线 API，则自动使用 ML Kit 本机离线机翻。
 */
data class TranslatorSessionConfig(
    val ocrScript: OcrScript = OcrScript.JAPANESE,
    val sourceLang: LangCode = LangCode.JA,
    val targetLang: LangCode = LangCode.ZH_CN,
    val providerId: String = "auto",
    val autoTranslateEnabled: Boolean = false,
    val triggerMode: TranslationTriggerMode = if (autoTranslateEnabled) {
        TranslationTriggerMode.SMART_IDLE
    } else {
        TranslationTriggerMode.MANUAL
    },
    val smartIdleDelayMs: Long = SmartIdleDelay.DEFAULT_MILLIS,
    val autoIntervalMillis: Long = 1_800L,
    val displayMode: DisplayMode = DisplayMode.MANGA_INPLACE,
    val debugOverlayEnabled: Boolean = false
) {
    val isSmartIdleMode: Boolean
        get() = triggerMode == TranslationTriggerMode.SMART_IDLE || autoTranslateEnabled

    fun withTriggerMode(mode: TranslationTriggerMode): TranslatorSessionConfig = copy(
        triggerMode = mode,
        autoTranslateEnabled = (mode == TranslationTriggerMode.SMART_IDLE)
    )
}
