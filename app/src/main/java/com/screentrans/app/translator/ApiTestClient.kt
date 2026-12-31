package com.screentrans.app.translator

import com.screentrans.app.model.ApiProtocol
import com.screentrans.app.model.AuthMode
import com.screentrans.app.model.GlossaryInjectMode
import com.screentrans.app.model.LangCode
import com.screentrans.app.model.TranslationItem
import com.screentrans.app.model.TranslationRequest
import com.screentrans.app.model.TranslatorConfig
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject

/**
 * 在线 API 测试与模型列表查询的结构化错误分类。
 */
enum class ApiTestErrorCategory(val displayName: String) {
    AUTH_401("鉴权失败（HTTP 401）"),
    PERMISSION_403("权限不足（HTTP 403）"),
    NOT_FOUND_404("路径或模型不存在（HTTP 404）"),
    RATE_LIMIT_OR_QUOTA_429("限流或配额不足（HTTP 429）"),
    HTTP_ERROR("服务端返回异常状态"),
    TIMEOUT_OR_NETWORK("网络超时或连接失败"),
    PARSE_OR_EMPTY_RESPONSE("响应解析失败或译文为空"),
    CANCELLED("已取消"),
    INVALID_CONFIG("配置不完整或地址无效")
}

/**
 * `GET /models` 查询结果。
 */
data class ApiModelsResult(
    val success: Boolean,
    val models: List<String> = emptyList(),
    val requestUrl: String? = null,
    val httpStatus: Int? = null,
    val latencyMs: Long = 0L,
    val errorCategory: ApiTestErrorCategory? = null,
    val errorMessage: String? = null
)

/**
 * 单次真实在线测试翻译的结构化结果。
 *
 * - [responseModel] 仅在服务端 JSON 响应包含非空字符串 `model` 字段时才有值；缺失或空白时为 `null`，
 *   此时 [responseModelLabel] 明确返回「服务端未返回」，绝不用 [requestedModel] 冒充。
 * - 若 [requestedModel] 与 [responseModel] 均存在且不一致，[hasModelMismatch] 为 `true`，
 *   并给出别名/网关路由提示（不声称客户端已独立验证后端真实模型）。
 */
data class ApiTestResult(
    val success: Boolean,
    val sampleText: String,
    val requestedModel: String?,
    val responseModel: String?,
    val translatedText: String? = null,
    val httpStatus: Int? = null,
    val latencyMs: Long = 0L,
    val errorCategory: ApiTestErrorCategory? = null,
    val errorMessage: String? = null
) {
    val responseModelLabel: String
        get() = responseModel?.trim()?.takeIf { it.isNotEmpty() } ?: SERVER_MODEL_NOT_RETURNED

    val hasModelMismatch: Boolean
        get() {
            val req = requestedModel?.trim().orEmpty()
            val res = responseModel?.trim().orEmpty()
            return req.isNotEmpty() && res.isNotEmpty() && req != res
        }

    val modelMismatchNotice: String?
        get() = if (hasModelMismatch) {
            "响应 model（$responseModel）与请求模型（$requestedModel）不一致，可能是别名或网关路由；客户端未独立验证实际后端。"
        } else {
            null
        }

    companion object {
        const val SERVER_MODEL_NOT_RETURNED = "服务端未返回"
    }
}

/**
 * 内部传输层原始 HTTP 响应快照。
 */
internal data class RawHttpResponse(
    val code: Int,
    val body: String
)

/**
 * 内部单次执行明细，确保解析失败或空正文时仍保留已收到的 HTTP 状态码与响应 model。
 */
internal data class DetailedTranslationAttempt(
    val translations: List<String>? = null,
    val httpStatus: Int? = null,
    val responseModel: String? = null,
    val error: Throwable? = null,
    val extractedTerms: List<GlossaryDraftCandidate> = emptyList()
)

/**
 * API 配置页专用的在线验证客户端（获取模型列表 + 真实测试翻译）。
 *
 * 安全与隔离保证：
 * 1. 直接使用未保存的表单草稿，不读写 SharedPreferences，不切换正式翻译引擎；
 * 2. 绝不回退到离线 ML Kit 假装测试成功；
 * 3. 禁用自动跟随重定向（HTTP / HTTPS 跨站跳转均不转发 Authorization 或自定义鉴权头）；
 * 4. 所有错误文案经过密钥脱敏，且绝不透传原始异常 message / cause 或服务端错误正文。
 */
object ApiTestClient {
    const val DEFAULT_TEST_SAMPLE_TEXT = "The library opens at nine."

    private val BEARER_TOKEN_REGEX = Regex("""Bearer\s+\S+""", RegexOption.IGNORE_CASE)
    private val DEEPL_TOKEN_REGEX = Regex("""DeepL-Auth-Key\s+\S+""", RegexOption.IGNORE_CASE)

    // 禁用 HTTP 及 SSL 重定向，防止 Authorization / 自定义鉴权头 / 请求体转发至其他域或降级地址。
    private val sharedSafeBaseClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    internal fun createSafeClient(timeoutMillis: Long): OkHttpClient {
        val timeout = timeoutMillis.coerceIn(2_000L, 120_000L)
        return sharedSafeBaseClient.newBuilder()
            .callTimeout(timeout, TimeUnit.MILLISECONDS)
            .connectTimeout(timeout, TimeUnit.MILLISECONDS)
            .readTimeout(timeout, TimeUnit.MILLISECONDS)
            .writeTimeout(timeout, TimeUnit.MILLISECONDS)
            .build()
    }

    /**
     * 按标准 OpenAI 兼容规则推导模型列表地址（`GET /models`）：
     * - `https://host` / `https://host/` -> `https://host/v1/models`
     * - `https://host/v1` / `https://host/v1/` -> `https://host/v1/models`（绝不重复拼成 `/v1/v1/models`）
     * - `https://host/v1/chat/completions` / `.../completions` / `.../responses` -> `https://host/v1/models`
     * - `https://host/chat/completions` -> `https://host/models`
     * - 已经是 `.../models` -> 原样规范化保留
     * - 其他自定义非标准路径 -> 返回失败提示，绝不瞎猜网关路径
     */
    fun deriveOpenAiModelsUrl(rawEndpoint: String): Result<String> {
        val trimmed = rawEndpoint.trim()
        val url = trimmed.toHttpUrlOrNull()
            ?: return Result.failure(
                TranslationException.NotConfigured("请输入合法的 http:// 或 https:// 接口地址")
            )

        val normalizedPath = url.encodedPath.trimEnd('/').ifEmpty { "/" }
        val modelsPath = when {
            normalizedPath == "/" -> "/v1/models"
            normalizedPath.endsWith("/models", ignoreCase = true) -> normalizedPath
            normalizedPath.endsWith("/chat/completions", ignoreCase = true) -> {
                val prefix = normalizedPath.substring(0, normalizedPath.length - "/chat/completions".length)
                "$prefix/models"
            }
            normalizedPath.endsWith("/completions", ignoreCase = true) -> {
                val prefix = normalizedPath.substring(0, normalizedPath.length - "/completions".length)
                "$prefix/models"
            }
            normalizedPath.endsWith("/responses", ignoreCase = true) -> {
                val prefix = normalizedPath.substring(0, normalizedPath.length - "/responses".length)
                "$prefix/models"
            }
            normalizedPath.endsWith("/v1", ignoreCase = true) -> "$normalizedPath/models"
            else -> return Result.failure(
                TranslationException.NotConfigured(
                    "无法从自定义路径推导模型列表地址（不自动猜测非标准网关路径），请直接手动填写 Model 名称"
                )
            )
        }

        val derived = url.newBuilder()
            .encodedPath(modelsPath)
            .fragment(null)
            .build()
            .toString()
        return Result.success(derived)
    }

    /**
     * 若 OpenAI 兼容地址填写的是 Base URL（根域名、`/v1`、`/v1/` 或 `/models`），自动补全为
     * `/chat/completions` 推理端点；若已填写完整推理端点或自定义路径则原样保留。
     */
    fun resolveOpenAiChatEndpoint(rawEndpoint: String): String {
        val trimmed = rawEndpoint.trim()
        val url = trimmed.toHttpUrlOrNull() ?: return trimmed
        val normalizedPath = url.encodedPath.trimEnd('/').ifEmpty { "/" }
        val resolvedPath = when {
            normalizedPath == "/" -> "/v1/chat/completions"
            normalizedPath.endsWith("/v1", ignoreCase = true) -> "$normalizedPath/chat/completions"
            normalizedPath.endsWith("/models", ignoreCase = true) -> {
                val prefix = normalizedPath.substring(0, normalizedPath.length - "/models".length)
                "$prefix/chat/completions"
            }
            else -> return trimmed
        }
        return url.newBuilder()
            .encodedPath(resolvedPath)
            .fragment(null)
            .build()
            .toString()
    }

    internal fun applyAuthAndHeaders(builder: Request.Builder, config: TranslatorConfig): Request.Builder {
        val key = config.apiKey.trim()
        when (config.authMode) {
            AuthMode.BEARER -> if (key.isNotBlank()) builder.header("Authorization", "Bearer $key")
            AuthMode.DEEPL_AUTH_KEY -> if (key.isNotBlank()) builder.header("Authorization", "DeepL-Auth-Key $key")
            AuthMode.CUSTOM_HEADER -> {
                val headerName = config.authHeaderName.trim()
                if (headerName.isNotBlank() && key.isNotBlank()) {
                    builder.header(headerName, key)
                }
            }
            AuthMode.NONE -> Unit
        }
        for ((name, value) in config.extraHeaders) {
            if (name.isNotBlank()) builder.header(name.trim(), value.trim())
        }
        return builder
    }

    internal fun extractResponseModel(rawBody: String): String? {
        val trimmed = rawBody.trim()
        if (!trimmed.startsWith("{")) return null
        return try {
            extractResponseModel(JSONObject(trimmed))
        } catch (_: JSONException) {
            null
        }
    }

    internal fun extractResponseModel(root: JSONObject): String? {
        val value = root.opt("model") as? String ?: return null
        return value.trim().takeIf { it.isNotEmpty() }
    }

    internal fun parseModelsResponse(rawBody: String): List<String> {
        val trimmed = rawBody.trim()
        if (!trimmed.startsWith("{")) {
            throw TranslationException.ParseError("模型列表响应不是有效的 JSON 对象")
        }
        val root = try {
            JSONObject(trimmed)
        } catch (_: JSONException) {
            throw TranslationException.ParseError("模型列表 JSON 解析失败")
        }
        val data = root.optJSONArray("data")
            ?: throw TranslationException.ParseError("模型列表响应缺少 data 数组")
        val ids = LinkedHashSet<String>(data.length())
        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            val id = (item.opt("id") as? String)?.trim().orEmpty()
            if (id.isNotEmpty()) {
                ids.add(id)
            }
        }
        if (ids.isEmpty()) {
            throw TranslationException.ParseError("接口返回的模型列表为空，请手动填写 Model 名称")
        }
        return ids.toList()
    }

    fun categorizeHttpStatus(code: Int): ApiTestErrorCategory = when (code) {
        401 -> ApiTestErrorCategory.AUTH_401
        403 -> ApiTestErrorCategory.PERMISSION_403
        404 -> ApiTestErrorCategory.NOT_FOUND_404
        429 -> ApiTestErrorCategory.RATE_LIMIT_OR_QUOTA_429
        else -> ApiTestErrorCategory.HTTP_ERROR
    }

    fun formatHttpErrorMessage(code: Int, isModelList: Boolean = false): String = when (code) {
        401 -> "鉴权失败（HTTP 401），请检查 API Key 或鉴权方式"
        403 -> "权限不足（HTTP 403），当前密钥可能无权访问该接口或模型"
        404 -> if (isModelList) {
            "未找到模型列表接口（HTTP 404），可忽略并直接手动填写 Model 名称"
        } else {
            "路径或模型不存在（HTTP 404），请检查接口地址与 Model 名称"
        }
        429 -> "触发限流或配额不足（HTTP 429），请稍后重试或检查账户余额"
        in 300..399 -> "接口返回重定向（HTTP $code），为保护鉴权头未自动跟随跳转，请填写最终接口地址"
        else -> "接口返回 HTTP $code"
    }

    fun sanitizeDiagnosticText(raw: String?, config: TranslatorConfig): String {
        if (raw.isNullOrBlank()) return ""
        var sanitized: String = raw
        val key = config.apiKey.trim()
        if (key.isNotEmpty()) {
            sanitized = sanitized.replace(key, "[REDACTED]")
        }
        for ((name, value) in config.extraHeaders) {
            val trimmedValue = value.trim()
            if (trimmedValue.isNotEmpty() && isSensitiveHeaderName(name, config.authHeaderName)) {
                sanitized = sanitized.replace(trimmedValue, "[REDACTED]")
            }
        }
        sanitized = BEARER_TOKEN_REGEX.replace(sanitized, "Bearer [REDACTED]")
        sanitized = DEEPL_TOKEN_REGEX.replace(sanitized, "DeepL-Auth-Key [REDACTED]")
        return sanitized
    }

    private fun isSensitiveHeaderName(headerName: String, customAuthHeader: String): Boolean {
        val trimmed = headerName.trim()
        if (trimmed.equals("Authorization", ignoreCase = true)) return true
        if (customAuthHeader.isNotBlank() && trimmed.equals(customAuthHeader.trim(), ignoreCase = true)) return true
        return trimmed.contains("key", ignoreCase = true) ||
            trimmed.contains("token", ignoreCase = true) ||
            trimmed.contains("auth", ignoreCase = true) ||
            trimmed.contains("secret", ignoreCase = true)
    }

    fun cancelledResult(sampleText: String, config: TranslatorConfig): ApiTestResult =
        ApiTestResult(
            success = false,
            sampleText = sampleText,
            requestedModel = requestedModelFor(config),
            responseModel = null,
            errorCategory = ApiTestErrorCategory.CANCELLED,
            errorMessage = "已取消本次测试请求"
        )

    private fun requestedModelFor(config: TranslatorConfig): String? =
        if (config.protocol == ApiProtocol.OPENAI_COMPAT) {
            config.modelOrAppId.trim().takeIf { it.isNotEmpty() }
        } else {
            null
        }

    /**
     * 使用当前未保存草稿请求 `GET /models`，不持久化配置、不修改正式引擎状态。
     */
    suspend fun fetchModels(config: TranslatorConfig): ApiModelsResult = withContext(Dispatchers.IO) {
        if (config.protocol != ApiProtocol.OPENAI_COMPAT) {
            return@withContext ApiModelsResult(
                success = false,
                errorCategory = ApiTestErrorCategory.INVALID_CONFIG,
                errorMessage = "当前协议不支持自动获取模型列表；DeepL 无需填写模型，自定义 JSON 请按接口说明手动填写"
            )
        }
        if (config.authMode == AuthMode.CUSTOM_HEADER && config.authHeaderName.isBlank()) {
            return@withContext ApiModelsResult(
                success = false,
                errorCategory = ApiTestErrorCategory.INVALID_CONFIG,
                errorMessage = "请先填写自定义鉴权请求头名称"
            )
        }
        val modelsUrl = deriveOpenAiModelsUrl(config.endpointUrl).getOrElse { err ->
            return@withContext ApiModelsResult(
                success = false,
                errorCategory = ApiTestErrorCategory.INVALID_CONFIG,
                errorMessage = sanitizeDiagnosticText(err.message, config).ifBlank { "接口地址无效" }
            )
        }

        val startNanos = System.nanoTime()
        var httpStatus: Int? = null
        try {
            val client = createSafeClient(config.timeoutMillis)
            val request = applyAuthAndHeaders(
                Request.Builder().url(modelsUrl).get(),
                config
            ).build()
            val response = awaitRawResponse(client.newCall(request))
            httpStatus = response.code
            val latencyMs = elapsedMillis(startNanos)
            if (response.code !in 200..299) {
                return@withContext ApiModelsResult(
                    success = false,
                    requestUrl = modelsUrl,
                    httpStatus = response.code,
                    latencyMs = latencyMs,
                    errorCategory = categorizeHttpStatus(response.code),
                    errorMessage = sanitizeDiagnosticText(
                        formatHttpErrorMessage(response.code, isModelList = true),
                        config
                    )
                )
            }
            if (response.body.isBlank()) {
                return@withContext ApiModelsResult(
                    success = false,
                    requestUrl = modelsUrl,
                    httpStatus = response.code,
                    latencyMs = latencyMs,
                    errorCategory = ApiTestErrorCategory.PARSE_OR_EMPTY_RESPONSE,
                    errorMessage = "模型列表响应体为空，请手动填写 Model 名称"
                )
            }
            val models = parseModelsResponse(response.body)
            ApiModelsResult(
                success = true,
                models = models,
                requestUrl = modelsUrl,
                httpStatus = response.code,
                latencyMs = latencyMs
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val (category, message) = mapThrowableToCategoryAndMessage(e, config, isModelList = true)
            ApiModelsResult(
                success = false,
                requestUrl = modelsUrl,
                httpStatus = httpStatus,
                latencyMs = elapsedMillis(startNanos),
                errorCategory = category,
                errorMessage = message
            )
        }
    }

    /** 试译使用合成区域和正式协议；不把真实词表、历史、术语提取或截图交给未验证的接口。 */
    internal fun sampleConfig(config: TranslatorConfig): TranslatorConfig = config.copy(
        enabled = true,
        glossaryMode = GlossaryInjectMode.OFF,
        glossaryRawText = "",
        autoGlossaryExtractEnabled = false,
        historyContextEnabled = false,
        historyChunkedResetEnabled = false,
        visionContextEnabled = false
    )

    internal fun sampleRequest(text: String, source: LangCode, target: LangCode) = TranslationRequest(
        texts = listOf(text),
        sourceLang = source,
        targetLang = target,
        items = listOf(TranslationItem("item_0", text))
    )

    /**
     * 使用当前未保存草稿走正式 [ConfigurableApiTranslator] 请求与解析链路进行真实在线试译。
     * 绝不保存配置、绝不切换正式引擎、绝不回退离线 ML Kit。
     */
    suspend fun testTranslate(
        config: TranslatorConfig,
        sampleText: String = DEFAULT_TEST_SAMPLE_TEXT,
        sourceLang: LangCode = LangCode.AUTO,
        targetLang: LangCode = LangCode.ZH_CN,
        translator: ConfigurableApiTranslator = ConfigurableApiTranslator()
    ): ApiTestResult = withContext(Dispatchers.IO) {
        val trimmedSample = sampleText.trim()
        val requestedModel = requestedModelFor(config)
        if (trimmedSample.isEmpty()) {
            return@withContext ApiTestResult(
                success = false,
                sampleText = trimmedSample,
                requestedModel = requestedModel,
                responseModel = null,
                errorCategory = ApiTestErrorCategory.INVALID_CONFIG,
                errorMessage = "测试文本不能为空"
            )
        }

        val draft = sampleConfig(config)
        if (!translator.isConfigured(draft)) {
            return@withContext ApiTestResult(
                success = false,
                sampleText = trimmedSample,
                requestedModel = requestedModel,
                responseModel = null,
                errorCategory = ApiTestErrorCategory.INVALID_CONFIG,
                errorMessage = "在线 API 配置不完整，请先检查接口地址、鉴权头、模型或模板参数"
            )
        }

        val request = sampleRequest(trimmedSample, sourceLang, targetLang)

        val startNanos = System.nanoTime()
        val attempt = try {
            translator.executeWithDetails(request, draft)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            DetailedTranslationAttempt(error = e)
        }
        val latencyMs = elapsedMillis(startNanos)

        if (attempt.error != null) {
            val error = attempt.error
            if (error is CancellationException) throw error
            val (category, message) = mapThrowableToCategoryAndMessage(error, draft, isModelList = false)
            val statusCode = attempt.httpStatus ?: (error as? TranslationException.ApiError)?.httpCode
            return@withContext ApiTestResult(
                success = false,
                sampleText = trimmedSample,
                requestedModel = requestedModel,
                responseModel = attempt.responseModel,
                httpStatus = statusCode,
                latencyMs = latencyMs,
                errorCategory = category,
                errorMessage = message
            )
        }

        val httpStatus = attempt.httpStatus
        val translated = attempt.translations?.firstOrNull()?.trim().orEmpty()
        val key = draft.apiKey.trim()
        if (httpStatus == null || httpStatus !in 200..299) {
            val code = httpStatus ?: 0
            return@withContext ApiTestResult(
                success = false,
                sampleText = trimmedSample,
                requestedModel = requestedModel,
                responseModel = attempt.responseModel,
                httpStatus = httpStatus,
                latencyMs = latencyMs,
                errorCategory = if (code > 0) categorizeHttpStatus(code) else ApiTestErrorCategory.HTTP_ERROR,
                errorMessage = sanitizeDiagnosticText(
                    if (code > 0) formatHttpErrorMessage(code, isModelList = false) else "未收到合法的 HTTP 2xx 响应",
                    draft
                )
            )
        }
        if (translated.isEmpty()) {
            return@withContext ApiTestResult(
                success = false,
                sampleText = trimmedSample,
                requestedModel = requestedModel,
                responseModel = attempt.responseModel,
                httpStatus = httpStatus,
                latencyMs = latencyMs,
                errorCategory = ApiTestErrorCategory.PARSE_OR_EMPTY_RESPONSE,
                errorMessage = "接口返回 HTTP $httpStatus，但译文内容为空"
            )
        }
        if (key.isNotEmpty() && translated.contains(key)) {
            return@withContext ApiTestResult(
                success = false,
                sampleText = trimmedSample,
                requestedModel = requestedModel,
                responseModel = attempt.responseModel,
                httpStatus = httpStatus,
                latencyMs = latencyMs,
                errorCategory = ApiTestErrorCategory.PARSE_OR_EMPTY_RESPONSE,
                errorMessage = "接口返回了不安全的响应内容（已拦截）"
            )
        }

        ApiTestResult(
            success = true,
            sampleText = trimmedSample,
            requestedModel = requestedModel,
            responseModel = attempt.responseModel,
            translatedText = translated,
            httpStatus = httpStatus,
            latencyMs = latencyMs
        )
    }

    private fun elapsedMillis(startNanos: Long): Long =
        ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(1L)

    private fun mapThrowableToCategoryAndMessage(
        error: Throwable,
        config: TranslatorConfig,
        isModelList: Boolean
    ): Pair<ApiTestErrorCategory, String> {
        val raw = when (error) {
            is TranslationException.ApiError ->
                return categorizeHttpStatus(error.httpCode) to sanitizeDiagnosticText(
                    formatHttpErrorMessage(error.httpCode, isModelList),
                    config
                )
            is TranslationException.NotConfigured ->
                return ApiTestErrorCategory.INVALID_CONFIG to sanitizeDiagnosticText(
                    error.message ?: "接口配置无效",
                    config
                )
            is TranslationException.ParseError ->
                return ApiTestErrorCategory.PARSE_OR_EMPTY_RESPONSE to sanitizeDiagnosticText(
                    error.message ?: "响应解析失败或译文为空",
                    config
                )
            is TranslationException.NetworkError -> {
                val msg = error.message ?: "网络连接失败或超时"
                return ApiTestErrorCategory.TIMEOUT_OR_NETWORK to sanitizeDiagnosticText(msg, config)
            }
            is InterruptedIOException ->
                ApiTestErrorCategory.TIMEOUT_OR_NETWORK to "在线 API 请求超时，请检查网络或增大超时时间"
            is UnknownHostException ->
                ApiTestErrorCategory.TIMEOUT_OR_NETWORK to "网络不可用或无法解析接口域名，请检查网络连接与接口地址"
            is ConnectException ->
                ApiTestErrorCategory.TIMEOUT_OR_NETWORK to "无法连接到在线 API 服务，请检查网络状态或接口地址"
            is IOException ->
                ApiTestErrorCategory.TIMEOUT_OR_NETWORK to "网络连接中断或请求失败，请检查网络和接口地址"
            is JSONException ->
                ApiTestErrorCategory.PARSE_OR_EMPTY_RESPONSE to "响应 JSON 解析失败，请检查接口响应格式"
            is IllegalArgumentException ->
                ApiTestErrorCategory.INVALID_CONFIG to "接口地址或请求头格式无效"
            is SecurityException ->
                ApiTestErrorCategory.TIMEOUT_OR_NETWORK to "应用缺少网络访问权限"
            else ->
                ApiTestErrorCategory.TIMEOUT_OR_NETWORK to "在线 API 请求处理失败"
        }
        return raw.first to sanitizeDiagnosticText(raw.second, config)
    }

    internal suspend fun awaitRawResponse(call: Call): RawHttpResponse =
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    val outcome = runCatching {
                        response.use { res ->
                            RawHttpResponse(
                                code = res.code,
                                body = res.body?.string().orEmpty()
                            )
                        }
                    }
                    cont.resumeWith(outcome)
                }
            })
        }
}
