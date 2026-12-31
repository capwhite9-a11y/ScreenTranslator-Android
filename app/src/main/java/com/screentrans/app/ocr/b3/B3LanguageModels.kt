package com.screentrans.app.ocr.b3

import android.content.SharedPreferences
import com.screentrans.app.model.LangCode
import com.screentrans.app.model.OcrScript

/**
 * B3 源语言 / OCR 识别模式选择（默认新装为 AUTO，兼容旧版手动四选一配置）。
 */
enum class SourceScriptChoice(val id: String, val displayName: String) {
    AUTO("auto", "自动识别（推荐）"),
    LATIN("latin", "拉丁 / 英语"),
    CHINESE("chinese", "中文（含英文）"),
    JAPANESE("japanese", "日语（含英文）"),
    KOREAN("korean", "韩语（含英文）");

    fun toManualOcrScript(): OcrScript? = when (this) {
        AUTO -> null
        LATIN -> OcrScript.LATIN
        CHINESE -> OcrScript.CHINESE
        JAPANESE -> OcrScript.JAPANESE
        KOREAN -> OcrScript.KOREAN
    }

    fun toTranslationSourceLang(): LangCode = when (this) {
        AUTO -> LangCode.AUTO
        LATIN -> LangCode.EN
        CHINESE -> LangCode.ZH_CN
        JAPANESE -> LangCode.JA
        KOREAN -> LangCode.KO
    }

    companion object {
        fun fromId(id: String?): SourceScriptChoice {
            val normalized = id?.trim()
            if (normalized.isNullOrEmpty()) return AUTO
            return entries.firstOrNull {
                it.id.equals(normalized, ignoreCase = true) ||
                    it.name.equals(normalized, ignoreCase = true)
            } ?: AUTO
        }

        fun fromOcrScript(script: OcrScript): SourceScriptChoice = when (script) {
            OcrScript.LATIN -> LATIN
            OcrScript.CHINESE -> CHINESE
            OcrScript.JAPANESE -> JAPANESE
            OcrScript.KOREAN -> KOREAN
        }
    }
}

/**
 * B3 OCR 模型家族路由标识。
 */
enum class OcrModelFamily(val id: String, val displayName: String) {
    JP_ZH_EN("jp_zh_en", "日中英模型"),
    KO_EN("ko_en", "韩英模型"),
    MLKIT_BASE("mlkit", "基础 OCR");

    fun primaryOcrScript(): OcrScript = when (this) {
        JP_ZH_EN -> OcrScript.JAPANESE
        KO_EN -> OcrScript.KOREAN
        MLKIT_BASE -> OcrScript.LATIN
    }
}

/**
 * 区域 / 页面级检测到的语种分类。
 */
enum class DetectedRegionLanguage(val code: String, val displayName: String) {
    JA("ja", "日语"),
    KO("ko", "韩语"),
    ZH("zh", "中文"),
    EN("en", "英语"),
    MIXED("mixed", "混合"),
    UNKNOWN("unknown", "未知")
}

/**
 * 区域级翻译决策（含目标语种无关的 Smart Skip 与不可翻译过滤）。
 */
enum class RegionTranslationDecision(val code: String) {
    TRANSLATE("translate"),
    SKIP_ALREADY_TARGET("skip_target"),
    SKIP_NON_TRANSLATABLE("skip_non_translatable")
}

/**
 * 单个文本区域的语言评估与翻译路由结果。
 */
data class RegionLanguageAssessment(
    val language: DetectedRegionLanguage,
    val confidence: Float,
    val decision: RegionTranslationDecision,
    val effectiveSourceLang: LangCode,
    val reason: String
)

/**
 * 页面与会话级文字体系上下文，用于对纯汉字短语做保守消歧。
 */
data class PageScriptContext(
    val pageHasKana: Boolean = false,
    val pageHasHangul: Boolean = false,
    val pageHasSimplifiedChineseOnly: Boolean = false,
    val sessionDominantLanguage: DetectedRegionLanguage = DetectedRegionLanguage.UNKNOWN
)

/**
 * B3 单页 OCR 路由与混合页判定摘要（用于状态展示与调试日志）。
 */
data class B3PageRouteSummary(
    val mode: SourceScriptChoice,
    val primaryFamily: OcrModelFamily?,
    val dominantLanguage: DetectedRegionLanguage,
    val isMixedPage: Boolean,
    val sampledLineCount: Int,
    val secondaryReOcrCount: Int,
    val sharedDetectorUsed: Boolean,
    val switchedThisPage: Boolean,
    val statusText: String
)

/**
 * 旧版 `extra_ocr_script` 到 B3 `extra_source_choice` 的幂等迁移工具：
 * - 新装无历史偏好：默认 [SourceScriptChoice.AUTO]；
 * - 旧版已手动选择具体语种：严格保留用户的手动选择，不静默覆盖；
 * - 新版已写入 `extra_source_choice`：始终以新键为准。
 */
object LanguagePreferenceMigration {
    const val KEY_SOURCE_CHOICE = "extra_source_choice"
    const val KEY_LEGACY_OCR_SCRIPT = "extra_ocr_script"
    const val KEY_MIGRATION_VERSION = "b3_lang_migration_version"
    private const val CURRENT_MIGRATION_VERSION = 1

    fun resolveSourceChoice(
        storedSourceChoiceId: String?,
        legacyOcrScriptName: String?
    ): SourceScriptChoice {
        if (!storedSourceChoiceId.isNullOrBlank()) {
            return SourceScriptChoice.fromId(storedSourceChoiceId)
        }
        if (!legacyOcrScriptName.isNullOrBlank()) {
            return SourceScriptChoice.fromOcrScript(OcrScript.fromName(legacyOcrScriptName))
        }
        return SourceScriptChoice.AUTO
    }

    fun migrateAndRead(prefs: SharedPreferences): SourceScriptChoice {
        val storedSourceChoiceId = prefs.getString(KEY_SOURCE_CHOICE, null)
        val legacyOcrScriptName = prefs.getString(KEY_LEGACY_OCR_SCRIPT, null)
        val migratedVersion = prefs.getInt(KEY_MIGRATION_VERSION, 0)

        val resolved = resolveSourceChoice(storedSourceChoiceId, legacyOcrScriptName)
        val needsPersist = migratedVersion < CURRENT_MIGRATION_VERSION ||
            storedSourceChoiceId.isNullOrBlank() ||
            storedSourceChoiceId != resolved.id

        if (needsPersist) {
            prefs.edit()
                .putString(KEY_SOURCE_CHOICE, resolved.id)
                .putInt(KEY_MIGRATION_VERSION, CURRENT_MIGRATION_VERSION)
                .apply()
        }
        return resolved
    }
}
