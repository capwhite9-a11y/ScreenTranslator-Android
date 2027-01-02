package com.screentrans.app.translator

import com.screentrans.app.model.TranslationRequest
import com.screentrans.app.model.TranslatorConfig

/**
 * 可插拔翻译引擎接口（翻译接口预留核心契约）
 *
 * 接入任何第三方翻译（百度 / 腾讯 / DeepL / 有道 / OpenAI 兼容大模型 / 离线 NMT）
 * 只需实现本接口并在 TranslatorRegistry 中注册即可，无需改动截屏、OCR 或悬浮窗代码。
 */
interface TranslationEngine {
    /** 引擎唯一标识，例如 "offline_mlkit"、"online_api" */
    val id: String

    /** 界面展示名称 */
    val displayName: String

    /** 简短说明（是否需要联网/API Key 等） */
    val description: String

    /** 当前配置是否已就绪 */
    fun isConfigured(config: TranslatorConfig): Boolean = true

    /**
     * 批量翻译接口：输入顺序与输出顺序必须 1:1 严格对齐。
     * @return Result.success(译文列表，长度与 request.texts 一致) 或 Result.failure(TranslationException)
     */
    suspend fun translateBatch(
        request: TranslationRequest,
        config: TranslatorConfig = TranslatorConfig(providerId = id)
    ): Result<List<String>>
}

/**
 * 统一翻译异常类型，方便 UI 提示具体失败原因
 */
sealed class TranslationException(
    message: String,
    cause: Throwable? = null
) : Exception(message, cause) {
    class NotConfigured(message: String) : TranslationException(message)
    class NetworkError(message: String, cause: Throwable? = null) : TranslationException(message, cause)
    class ApiError(
        val httpCode: Int, message: String, val inputTooLong: Boolean = httpCode == 413
    ) : TranslationException(message)
    class ParseError(message: String, cause: Throwable? = null, val refused: Boolean = false) :
        TranslationException(message, cause)
}
