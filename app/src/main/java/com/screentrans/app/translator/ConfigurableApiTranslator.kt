package com.screentrans.app.translator

import com.screentrans.app.model.ApiProtocol
import com.screentrans.app.model.AuthMode
import com.screentrans.app.model.LangCode
import com.screentrans.app.model.TranslationItem
import com.screentrans.app.model.TranslationRequest
import com.screentrans.app.model.TranslatorConfig
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.UnknownHostException
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * 零改代码通用在线翻译 API 引擎。
 *
 * 所有参数均在 App 内「配置翻译 API」页面配置并持久化，支持三种免改代码模式：
 * 1. [ApiProtocol.OPENAI_COMPAT]：OpenAI / DeepSeek / 硅基流动 / 本地 Ollama 等 `/v1/chat/completions` 接口；
 * 2. [ApiProtocol.DEEPL]：DeepL Free / Pro `/v2/translate` 接口；
 * 3. [ApiProtocol.CUSTOM_JSON]：自定义 HTTP JSON 模板（支持 `{{items_json}}`、`{{texts_json}}` 批量或 `{{text}}` 逐条）+ 响应 JSON 路径提取。
 */
class ConfigurableApiTranslator(
    private val defaultParseRetries: Int = 0
) : TranslationEngine {
    override val id = PROVIDER_ID
    override val displayName = "自定义在线 API"
    override val description = "在 App 内配置接口协议、Endpoint、密钥与解析路径，无需修改源码"

    override fun isConfigured(config: TranslatorConfig): Boolean {
        val url = config.endpointUrl.trim()
        if (url.toHttpUrlOrNull() == null) return false
        if (config.authMode == AuthMode.CUSTOM_HEADER && config.authHeaderName.isBlank()) return false
        return when (config.protocol) {
            ApiProtocol.OPENAI_COMPAT -> config.modelOrAppId.isNotBlank()
            ApiProtocol.DEEPL -> config.apiKey.isNotBlank()
            ApiProtocol.CUSTOM_JSON ->
                (config.requestBodyTemplate.contains("{{items_json}}") ||
                    config.requestBodyTemplate.contains("{{texts_json}}") ||
                    config.requestBodyTemplate.contains("{{text}}")) && config.responseJsonPath.isNotBlank()
        }
    }

    override suspend fun translateBatch(
        request: TranslationRequest,
        config: TranslatorConfig
    ): Result<List<String>> = translateBatchWithContext(request, config) {}

    internal suspend fun translateBatchWithContext(
        request: TranslationRequest,
        config: TranslatorConfig,
        onExtractedTerms: (List<GlossaryDraftCandidate>) -> Unit = {},
        onHttpAttempt: ((Int) -> Unit)? = null,
        allowLowReasoningEffort: Boolean = true,
        streamObserver: TranslationStreamObserver? = null,
        onAttempt: (AssembledOpenAiPayload) -> Unit
    ): Result<List<String>> {
        if (!config.enabled) {
            return Result.failure(TranslationException.NotConfigured("在线翻译 API 未启用"))
        }
        if (!isConfigured(config)) {
            return Result.failure(TranslationException.NotConfigured("在线翻译 API 配置不完整，请先在「配置翻译 API」中补全"))
        }
        if (request.texts.isEmpty()) return Result.success(emptyList())
        val sanitized = TranslationContentFilter.sanitizeRequestForOnline(request)
        if (sanitized.request.texts.isEmpty()) {
            return Result.failure(TranslationException.ParseError("请求项已全部被安全过滤，未发送到远端"))
        }

        val compact = if ((config.earlyTranslationEnabled || FastTextPage.enabled(config)) &&
            config.protocol == ApiProtocol.OPENAI_COMPAT &&
            !config.visionContextEnabled && !config.autoGlossaryExtractEnabled) {
            CompactPageIds.create(sanitized.request)
        } else null
        val preview = streamObserver?.let { StreamPreview(compact?.restore(it) ?: it) }
        return withContext(Dispatchers.IO) {
            var accepted = false
            try {
                val attempt = executeWithDetails(
                    request = compact?.request ?: sanitized.request,
                    config = config,
                    allowLowReasoningEffort = allowLowReasoningEffort,
                    onHttpAttempt = onHttpAttempt,
                    preview = preview,
                    onAttempt = onAttempt
                )
                if (attempt.error != null) {
                    throw attempt.error
                }
                val translated = attempt.translations.orEmpty()
                val key = config.apiKey.trim()
                if (translated.any { it.isBlank() || (key.isNotEmpty() && it.contains(key)) }) {
                    throw TranslationException.ParseError("接口返回了空白或不安全的译文")
                }
                if (config.autoGlossaryExtractEnabled && attempt.extractedTerms.isNotEmpty()) {
                    onExtractedTerms(attempt.extractedTerms)
                }
                val restored = if (sanitized.blockedByIndex.isEmpty()) {
                    translated
                } else {
                    val out = MutableList(request.texts.size) { "" }
                    sanitized.keptIndices.forEachIndexed { filteredIdx, origIdx ->
                        out[origIdx] = translated.getOrElse(filteredIdx) { "" }
                    }
                    out
                }
                kotlin.coroutines.coroutineContext.ensureActive()
                accepted = true
                Result.success(restored)
            } catch (e: CancellationException) {
                throw e
            } catch (e: TranslationException) {
                Result.failure(e)
            } catch (_: InterruptedIOException) {
                // 同时覆盖 OkHttp 整次调用超时和子类 SocketTimeoutException，绝不透传原始 cause。
                Result.failure(TranslationException.NetworkError(TranslationFeedback.ONLINE_TIMEOUT))
            } catch (_: UnknownHostException) {
                Result.failure(TranslationException.NetworkError("网络不可用或无法解析接口域名，请检查网络连接与接口地址"))
            } catch (_: ConnectException) {
                Result.failure(TranslationException.NetworkError("无法连接到在线 API 服务，请检查网络状态或接口地址"))
            } catch (_: IOException) {
                // 第三方异常可能包含 URL、请求头或响应原文，绝不传递原消息或 cause。
                Result.failure(TranslationException.NetworkError("网络连接中断或请求失败，请检查网络和接口地址"))
            } catch (_: JSONException) {
                Result.failure(TranslationException.ParseError("响应 JSON 解析失败，请检查接口响应格式"))
            } catch (_: IllegalArgumentException) {
                Result.failure(TranslationException.NotConfigured("接口地址或请求头格式无效"))
            } catch (_: SecurityException) {
                Result.failure(TranslationException.NetworkError("应用缺少网络访问权限"))
            } catch (_: RuntimeException) {
                Result.failure(TranslationException.NetworkError("在线 API 请求处理失败"))
            } finally {
                if (!accepted) preview?.rollback()
            }
        }
    }

    /**
     * 供正式翻译与 API 配置页测试翻译共用的真实执行入口。
     * 返回 HTTP 状态码与服务端响应的 `model`（缺失时为 null），即使解析失败或正文为空也保留元数据。
     */
    internal suspend fun executeWithDetails(
        request: TranslationRequest,
        config: TranslatorConfig,
        allowLowReasoningEffort: Boolean = false,
        onHttpAttempt: ((Int) -> Unit)? = null,
        preview: StreamPreview? = null,
        onAttempt: (AssembledOpenAiPayload) -> Unit = {}
    ): DetailedTranslationAttempt {
        val client = ApiTestClient.createSafeClient(config.timeoutMillis)
        return when (config.protocol) {
            ApiProtocol.OPENAI_COMPAT -> executeOpenAiCompat(
                client, request, config, allowLowReasoningEffort, onHttpAttempt, preview, onAttempt
            )
            ApiProtocol.DEEPL -> executeDeepL(client, request, config) { onHttpAttempt?.invoke(request.texts.size) }
            ApiProtocol.CUSTOM_JSON -> executeCustomJson(client, request, config, onHttpAttempt)
        }
    }

    /**
     * 供 App 内「测试接口」按钮直接验证未保存的表单草稿。
     */
    suspend fun testConnection(
        config: TranslatorConfig,
        targetLang: LangCode = LangCode.ZH_CN
    ): Result<String> {
        val sampleText = if (targetLang == LangCode.EN) "你好，世界！" else "Hello, world!"
        val sampleSource = if (targetLang == LangCode.EN) LangCode.ZH_CN else LangCode.EN
        val request = ApiTestClient.sampleRequest(sampleText, sampleSource, targetLang)
        return translateBatchWithContext(request, ApiTestClient.sampleConfig(config), allowLowReasoningEffort = false) {}
            .map { it.firstOrNull().orEmpty() }
    }

    private suspend fun executeOpenAiCompat(
        client: OkHttpClient,
        request: TranslationRequest,
        config: TranslatorConfig,
        allowLowReasoningEffort: Boolean,
        onHttpAttempt: ((Int) -> Unit)?,
        preview: StreamPreview?,
        onAttempt: (AssembledOpenAiPayload) -> Unit
    ): DetailedTranslationAttempt {
        val resolvedUrl = ApiTestClient.resolveOpenAiChatEndpoint(config.endpointUrl)
        val modelId = config.modelOrAppId.trim()
        val capabilityKey = capabilityKey(resolvedUrl, config)
        val capabilities = OnlineEndpointCapabilityCache[capabilityKey]
        val alignedItems = alignedItemsOrNull(request)
        val visionAllowed = capabilities.supportsVision && config.visionContextEnabled &&
            !request.visionImageDataUrl.isNullOrBlank()
        // 纵深防御：未显式开启视觉上下文时，在进入组装层前直接剥离图像字段。
        val effectiveRequest = if (visionAllowed) request else request.copy(visionImageDataUrl = null)

        var stream = capabilities.supportsStreaming && alignedItems != null && preview != null
        var triedStreamFallback = false
        var includeResponseFormat = config.structuredJsonOutput && capabilities.supportsResponseFormat
        var includeVision = visionAllowed
        val reasoning = if (allowLowReasoningEffort && alignedItems != null && capabilities.supportsReasoningEffort) {
            reasoningSettings(modelId)
        } else {
            null
        }
        var effort = reasoning?.effort
        var maxHistoryPagesOverride: Int? = null
        var triedResponseFormatFallback = false
        var triedVisionFallback = false
        var triedHistoryDrop = false
        var parseAttemptsUsed = 0
        val diagnostics = if (preview != null) kotlin.coroutines.coroutineContext[PageRepairBudget] else null
        var attempt = 0
        fun issue(reason: AttemptIssue) {
            diagnostics?.reportIssue(reason, attempt, effectiveRequest.texts.size)
        }

        val allowParseRetry = defaultParseRetries > 0 &&
            !(request.items.isEmpty() && request.historyTurns.isEmpty() && request.visionImageDataUrl == null)
        val maxParseRetries = if (allowParseRetry) defaultParseRetries else 0
        // Reuse the existing bounded parse retry. A broken stream must not be
        // replayed in streaming mode, and must not disable SSE for other pages.
        fun retryPlainJson(): Boolean {
            if (parseAttemptsUsed >= maxParseRetries) return false
            parseAttemptsUsed++
            if (config.onlineOnlyEnabled) {
                stream = false
                includeVision = false
            }
            return true
        }

        while (true) {
            kotlin.coroutines.coroutineContext.ensureActive()
            val assembled = OnlineTranslationContract.assembleOpenAiMessages(
                request = effectiveRequest,
                alignedItems = alignedItems,
                config = config,
                includeVision = includeVision,
                // A repeated malformed reply can reflect stale IDs from a previous page.
                // Retry only the current batch, still requiring an exact ID bijection.
                maxHistoryPagesOverride = if (parseAttemptsUsed > 0) 0 else maxHistoryPagesOverride,
                repairAlignment = parseAttemptsUsed > 0,
                includeResponseFormat = includeResponseFormat,
                autoGlossaryExtractEnabled = config.autoGlossaryExtractEnabled
            )

            val payload = JSONObject()
                .put("model", modelId)
                .put("messages", assembled.messages)
            if (effort != null) payload.put("reasoning_effort", effort)
            if (effort == null || reasoning?.omitTemperature != true) {
                payload.put("temperature", 0.1)
            }
            if (assembled.responseFormat != null) {
                payload.put("response_format", assembled.responseFormat)
            }

            if (stream) payload.put("stream", true)
            val transport = kotlin.coroutines.coroutineContext[HttpTimings]?.observe(
                client, effectiveRequest.texts.size, stream, alignedItems?.sumOf { it.regionId.length } ?: 0
            ) ?: client
            val call = transport.newCall(buildPostRequest(config, payload.toString(), resolvedUrl))
            ++attempt
            preview?.beginAttempt()
            onAttempt(assembled)
            val response = if (stream) {
                kotlin.coroutines.coroutineContext.ensureActive()
                onHttpAttempt?.invoke(effectiveRequest.texts.size)
                try {
                    call.readChatStream(requireNotNull(alignedItems), config.apiKey.trim(), requireNotNull(preview))
                } catch (e: TranslationException.ParseError) {
                    preview?.rollback()
                    issue(requireNotNull(preview).issue)
                    if (e.refused || !retryPlainJson()) throw e
                    continue
                }
            } else {
                ChatResponse(awaitTranslationResponse(call) { onHttpAttempt?.invoke(effectiveRequest.texts.size) })
            }
            val raw = response.raw
            if (raw.code !in 200..299) {
                if (effort != null && OnlineTranslationContract.isReasoningParamUnsupported(raw.code, raw.body)) {
                    effort = null
                    issue(AttemptIssue.PARAM_FALLBACK)
                    OnlineEndpointCapabilityCache.markUnsupported(capabilityKey, reasoningEffort = true)
                    continue
                }
                if (assembled.responseFormat != null &&
                    OnlineTranslationContract.isResponseFormatUnsupportedError(raw.code, raw.body)
                ) {
                    includeResponseFormat = false
                    triedResponseFormatFallback = true
                    issue(AttemptIssue.PARAM_FALLBACK)
                    continue
                }
                if (assembled.usedVision &&
                    OnlineTranslationContract.isVisionUnsupportedError(raw.code, raw.body)
                ) {
                    includeVision = false
                    triedVisionFallback = true
                    issue(AttemptIssue.PARAM_FALLBACK)
                    continue
                }
                if ((raw.code == 400 || raw.code == 413) &&
                    assembled.includedHistoryPages > 0 &&
                    !triedHistoryDrop &&
                    OnlineTranslationContract.isContextLengthError(raw.code, raw.body)
                ) {
                    maxHistoryPagesOverride = 0
                    triedHistoryDrop = true
                    issue(AttemptIssue.PARAM_FALLBACK)
                    continue
                }
                if (stream && raw.code in setOf(400, 422, 501) && STREAM_PARAM.containsMatchIn(raw.body)) {
                    stream = false
                    triedStreamFallback = true
                    issue(AttemptIssue.PARAM_FALLBACK)
                    continue
                }
                val tooLong = OnlineTranslationContract.isContextLengthError(raw.code, raw.body)
                return DetailedTranslationAttempt(
                    httpStatus = raw.code,
                    error = if (tooLong) TranslationException.ApiError(raw.code, "在线请求内容过长", inputTooLong = true)
                        else buildHttpError(raw.code)
                )
            }

            val responseModel: String?
            val rawContent: String
            if (response.page != null) {
                responseModel = response.page.model
                rawContent = response.page.content
            } else {
                val trimmedBody = raw.body.trim()
                if (config.onlineOnlyEnabled && (trimmedBody.isBlank() || !trimmedBody.startsWith("{")) &&
                    retryPlainJson()) {
                    preview?.rollback()
                    issue(AttemptIssue.CONTRACT)
                    continue
                }
                if (trimmedBody.isBlank()) {
                    return DetailedTranslationAttempt(
                        httpStatus = raw.code,
                        error = TranslationException.ParseError("接口响应体为空")
                    )
                }
                if (!trimmedBody.startsWith("{")) {
                    return DetailedTranslationAttempt(
                        httpStatus = raw.code,
                        error = TranslationException.ParseError("响应体不是有效的 JSON 对象")
                    )
                }
                val root = try {
                    JSONObject(trimmedBody)
                } catch (_: JSONException) {
                    if (config.onlineOnlyEnabled && retryPlainJson()) {
                        preview?.rollback()
                        issue(AttemptIssue.CONTRACT)
                        continue
                    }
                    return DetailedTranslationAttempt(
                        httpStatus = raw.code,
                        error = TranslationException.ParseError("响应 JSON 解析失败，请检查接口响应格式")
                    )
                }
                responseModel = ApiTestClient.extractResponseModel(root)
                rawContent = try {
                    if (!root.isNull("error")) refusedResponse()
                    val choices = root.optJSONArray("choices")
                        ?: throw TranslationException.ParseError("响应中缺少 choices 字段")
                    if (choices.length() == 0) {
                        throw TranslationException.ParseError("响应 choices 为空")
                    }
                    val choice = choices.optJSONObject(0)
                    if (choice?.optString("finish_reason") == "content_filter") refusedResponse()
                    val messageObj = choice?.optJSONObject("message")
                        ?: throw TranslationException.ParseError("响应中缺少 choices[0].message")
                    if (!messageObj.isNull("refusal")) refusedResponse()
                    chatTextContent(messageObj.opt("content"))
                } catch (e: TranslationException) {
                    if (config.onlineOnlyEnabled && e is TranslationException.ParseError &&
                        !e.refused && retryPlainJson()) {
                        preview?.rollback()
                        issue(AttemptIssue.CONTRACT)
                        continue
                    }
                    return DetailedTranslationAttempt(
                        httpStatus = raw.code,
                        responseModel = responseModel,
                        error = e
                    )
                }
            }

            val parsedResult = OnlineTranslationContract.parseAndValidateResponse(
                rawContent = rawContent,
                expectedCount = request.texts.size,
                alignedItems = alignedItems
            )
            if (parsedResult.isSuccess) {
                val parsed = parsedResult.getOrThrow()
                if (triedResponseFormatFallback || triedVisionFallback || triedStreamFallback) {
                    OnlineEndpointCapabilityCache.markUnsupported(
                        capabilityKey, responseFormat = triedResponseFormatFallback, vision = triedVisionFallback,
                        streaming = triedStreamFallback
                    )
                }
                return DetailedTranslationAttempt(
                    translations = parsed.translations,
                    httpStatus = raw.code,
                    responseModel = responseModel,
                    extractedTerms = parsed.extractedTerms
                )
            }

            preview?.rollback()
            issue(AttemptIssue.CONTRACT)
            if (parseAttemptsUsed < maxParseRetries) {
                val recovered = if (alignedItems != null) {
                    OnlinePageRepair.missing(rawContent, effectiveRequest, config, onHttpAttempt)
                } else null
                if (recovered != null) {
                    return DetailedTranslationAttempt(
                        translations = recovered.getOrNull(), httpStatus = raw.code,
                        responseModel = responseModel, error = recovered.exceptionOrNull()
                    )
                }
                retryPlainJson()
                continue
            }

            val safeMessage = ApiTestClient.sanitizeDiagnosticText(
                parsedResult.exceptionOrNull()?.message,
                config
            ).ifBlank { "模型返回译文格式无效" }
            return DetailedTranslationAttempt(
                httpStatus = raw.code,
                responseModel = responseModel,
                error = TranslationException.ParseError(safeMessage, cause = null)
            )
        }
    }

    private suspend fun executeDeepL(
        client: OkHttpClient,
        request: TranslationRequest,
        config: TranslatorConfig,
        onHttpAttempt: (() -> Unit)?
    ): DetailedTranslationAttempt {
        val payload = JSONObject()
            .put("text", JSONArray(request.texts))
            .put("target_lang", toDeepLTargetCode(request.targetLang))
        toDeepLSourceCode(request.sourceLang)?.let { payload.put("source_lang", it) }

        val effectiveConfig = if (config.authMode == AuthMode.BEARER) {
            config.copy(authMode = AuthMode.DEEPL_AUTH_KEY)
        } else {
            config
        }
        val raw = awaitTranslationResponse(
            client.newCall(buildPostRequest(effectiveConfig, payload.toString())), onHttpAttempt
        )
        if (raw.code !in 200..299) {
            return DetailedTranslationAttempt(
                httpStatus = raw.code,
                error = buildHttpError(raw.code)
            )
        }
        val trimmedBody = raw.body.trim()
        if (trimmedBody.isBlank()) {
            return DetailedTranslationAttempt(
                httpStatus = raw.code,
                error = TranslationException.ParseError("接口响应体为空")
            )
        }
        if (!trimmedBody.startsWith("{")) {
            return DetailedTranslationAttempt(
                httpStatus = raw.code,
                error = TranslationException.ParseError("DeepL 响应不是有效的 JSON 对象")
            )
        }
        return try {
            val root = JSONObject(trimmedBody)
            val items = root.optJSONArray("translations")
                ?: throw TranslationException.ParseError("DeepL 响应缺少 translations 数组")
            if (items.length() != request.texts.size) {
                throw TranslationException.ParseError("预期 ${request.texts.size} 条译文，DeepL 返回 ${items.length()} 条")
            }
            val translations = List(items.length()) { index ->
                val itemObj = items.optJSONObject(index)
                    ?: throw TranslationException.ParseError("DeepL 响应第 $index 项不是合法对象")
                itemObj.opt("text") as? String
                    ?: throw TranslationException.ParseError("DeepL 响应第 $index 项缺少字符串类型的 text 字段")
            }
            DetailedTranslationAttempt(
                translations = translations,
                httpStatus = raw.code,
                responseModel = ApiTestClient.extractResponseModel(root)
            )
        } catch (e: TranslationException) {
            DetailedTranslationAttempt(httpStatus = raw.code, error = e)
        } catch (_: JSONException) {
            DetailedTranslationAttempt(
                httpStatus = raw.code,
                error = TranslationException.ParseError("响应 JSON 解析失败，请检查接口响应格式")
            )
        }
    }

    private suspend fun executeCustomJson(
        client: OkHttpClient,
        request: TranslationRequest,
        config: TranslatorConfig,
        onHttpAttempt: ((Int) -> Unit)?
    ): DetailedTranslationAttempt {
        val template = config.requestBodyTemplate.trim()
        val responsePath = config.responseJsonPath.trim()
        val alignedItems = alignedItemsOrNull(request)
        val hasItemsPlaceholder = template.contains("{{items_json}}")
        val hasTextsPlaceholder = template.contains("{{texts_json}}")
        return when {
            hasItemsPlaceholder || hasTextsPlaceholder -> {
                val effectiveItems = alignedItems
                    ?: request.texts.mapIndexed { index, text -> TranslationItem("item_$index", text) }
                val payload = renderTemplate(
                    template = template,
                    source = request.sourceLang.code,
                    target = request.targetLang.code,
                    model = config.modelOrAppId.trim(),
                    textsJson = JSONArray(request.texts).toString(),
                    singleText = null,
                    itemsJson = buildItemsJsonArray(effectiveItems).toString()
                )
                val raw = awaitTranslationResponse(
                    client.newCall(buildPostRequest(config, payload))
                ) { onHttpAttempt?.invoke(request.texts.size) }
                if (raw.code !in 200..299) {
                    return DetailedTranslationAttempt(httpStatus = raw.code, error = buildHttpError(raw.code))
                }
                if (raw.body.isBlank()) {
                    return DetailedTranslationAttempt(
                        httpStatus = raw.code,
                        error = TranslationException.ParseError("接口响应体为空")
                    )
                }
                val responseModel = ApiTestClient.extractResponseModel(raw.body)
                try {
                    // 只有 items_json 向服务端提供了区域 ID；旧版 texts_json 仍按请求顺序解析。
                    val expectedIds = if (hasItemsPlaceholder) {
                        effectiveItems.map { it.regionId }
                    } else {
                        emptyList()
                    }
                    val translations = extractByPath(raw.body, responsePath, request.texts.size, expectedIds)
                    DetailedTranslationAttempt(
                        translations = translations,
                        httpStatus = raw.code,
                        responseModel = responseModel
                    )
                } catch (e: TranslationException) {
                    DetailedTranslationAttempt(httpStatus = raw.code, responseModel = responseModel, error = e)
                } catch (_: JSONException) {
                    DetailedTranslationAttempt(
                        httpStatus = raw.code,
                        responseModel = responseModel,
                        error = TranslationException.ParseError("响应 JSON 解析失败，请检查接口响应格式")
                    )
                }
            }
            template.contains("{{text}}") -> {
                val results = ArrayList<String>(request.texts.size)
                var lastStatus: Int? = null
                var lastModel: String? = null
                for (item in request.texts) {
                    kotlin.coroutines.coroutineContext.ensureActive()
                    val payload = renderTemplate(
                        template = template,
                        source = request.sourceLang.code,
                        target = request.targetLang.code,
                        model = config.modelOrAppId.trim(),
                        textsJson = null,
                        singleText = item,
                        itemsJson = null
                    )
                    val raw = awaitTranslationResponse(
                        client.newCall(buildPostRequest(config, payload))
                    ) { onHttpAttempt?.invoke(1) }
                    lastStatus = raw.code
                    if (raw.code !in 200..299) {
                        return DetailedTranslationAttempt(httpStatus = raw.code, error = buildHttpError(raw.code))
                    }
                    if (raw.body.isBlank()) {
                        return DetailedTranslationAttempt(
                            httpStatus = raw.code,
                            error = TranslationException.ParseError("接口响应体为空")
                        )
                    }
                    lastModel = ApiTestClient.extractResponseModel(raw.body)
                    try {
                        val extracted = extractByPath(raw.body, responsePath, 1)
                        results.add(extracted.first())
                    } catch (e: TranslationException) {
                        return DetailedTranslationAttempt(httpStatus = raw.code, responseModel = lastModel, error = e)
                    } catch (_: JSONException) {
                        return DetailedTranslationAttempt(
                            httpStatus = raw.code,
                            responseModel = lastModel,
                            error = TranslationException.ParseError("响应 JSON 解析失败，请检查接口响应格式")
                        )
                    }
                }
                DetailedTranslationAttempt(
                    translations = results,
                    httpStatus = lastStatus,
                    responseModel = lastModel
                )
            }
            else -> DetailedTranslationAttempt(
                error = TranslationException.NotConfigured(
                    "自定义请求体模板必须包含 {{items_json}}、{{texts_json}}（批量模式）或 {{text}}（逐条模式）占位符"
                )
            )
        }
    }

    private suspend fun awaitTranslationResponse(call: Call, onHttpAttempt: (() -> Unit)?): RawHttpResponse {
        kotlin.coroutines.coroutineContext.ensureActive()
        onHttpAttempt?.invoke()
        return ApiTestClient.awaitRawResponse(call)
    }

    private fun buildPostRequest(
        config: TranslatorConfig,
        jsonBody: String,
        targetUrl: String = config.endpointUrl.trim()
    ): Request {
        val builder = Request.Builder()
            .url(targetUrl)
            .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))
        return ApiTestClient.applyAuthAndHeaders(builder, config).build()
    }

    private fun buildHttpError(code: Int): TranslationException.ApiError {
        val message = if (code == 401 || code == 403) {
            "接口认证失败（HTTP $code），请检查 API Key 或鉴权头"
        } else {
            "接口返回 HTTP $code"
        }
        return TranslationException.ApiError(code, message)
    }

    private fun toDeepLTargetCode(lang: LangCode): String = when (lang) {
        LangCode.ZH_CN -> "ZH-HANS"
        LangCode.ZH_TW -> "ZH-HANT"
        LangCode.EN -> "EN"
        LangCode.JA -> "JA"
        LangCode.KO -> "KO"
        LangCode.AUTO -> "ZH-HANS"
    }

    private fun toDeepLSourceCode(lang: LangCode): String? = when (lang) {
        LangCode.AUTO -> null
        LangCode.ZH_CN, LangCode.ZH_TW -> "ZH"
        LangCode.EN -> "EN"
        LangCode.JA -> "JA"
        LangCode.KO -> "KO"
    }

    companion object {
        const val PROVIDER_ID = "online_api"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val THINK_BLOCK = Regex("""<think>[\s\S]*?</think>""", RegexOption.IGNORE_CASE)
        private val CODE_FENCE = Regex("""^```(?:json)?\s*([\s\S]*?)\s*```$""", RegexOption.IGNORE_CASE)
        private val SEGMENT_PATTERN = Regex("""^([^\[.\]]*)(?:\[(\*|\d+)])?$""")
        private val STREAM_PARAM = Regex("""\bstream(?:ing)?\b""", RegexOption.IGNORE_CASE)
        private val OPENAI_REASONING_FAMILY = Regex("""^(?:o[134]|gpt-[56](?:\.\d+)?)(?:-|$)""")
        private val GEMINI_REASONING_FAMILY = Regex("""^gemini-(?:2\.5|3(?:\.\d+)?)(?:-|$)""")
        private val OTHER_REASONING_FAMILY = Regex("""^(?:deepseek-r1|deepseek-v3\.2|qwen3(?:\.\d+)?|qwq)(?:-|$)""")
        private val NON_REASONING_VARIANT = Regex("""(?:^|-)(?:chat|instruct|coder|embedding|reranker|tts|image|audio)(?:-|$)""")

        private data class ReasoningSettings(val effort: String, val omitTemperature: Boolean = false)

        private fun reasoningSettings(modelId: String): ReasoningSettings? {
            // 兼容常见的 provider/model 命名，保留完整模型 ID 作为缓存键。
            val model = modelId.substringAfterLast('/').lowercase(Locale.ROOT)
            if (NON_REASONING_VARIANT.containsMatchIn(model)) return null
            return when {
                model.startsWith("o1-mini") || model.startsWith("o1-preview") -> null
                OPENAI_REASONING_FAMILY.containsMatchIn(model) ->
                    if ("-pro" in model) null else ReasoningSettings("low", omitTemperature = true)
                GEMINI_REASONING_FAMILY.containsMatchIn(model) || OTHER_REASONING_FAMILY.containsMatchIn(model) ->
                    ReasoningSettings("low")
                else -> null
            }
        }

        private fun capabilityKey(resolvedUrl: String, config: TranslatorConfig): OnlineEndpointCapabilityCache.Key {
            val url = requireNotNull(resolvedUrl.toHttpUrlOrNull())
            // 不保留 userinfo、查询字符串和片段。也防止自定义网关将密钥放在路径中。
            val secret = config.apiKey.trim()
            fun sanitized(value: String) = if (secret.isEmpty()) value else value.replace(secret, "<redacted>")
            val path = if (secret.isNotEmpty() && url.pathSegments.any { it.contains(secret) }) {
                url.pathSegments.joinToString("/", prefix = "/") { sanitized(it) }
            } else {
                url.encodedPath
            }
            return OnlineEndpointCapabilityCache.Key(
                sanitized(url.host), url.port, sanitized(path.trimEnd('/')), sanitized(config.modelOrAppId.trim())
            )
        }

        internal fun supportsVision(config: TranslatorConfig): Boolean {
            val resolvedUrl = ApiTestClient.resolveOpenAiChatEndpoint(config.endpointUrl)
            return OnlineEndpointCapabilityCache[capabilityKey(resolvedUrl, config)].supportsVision
        }

        private fun alignedItemsOrNull(request: TranslationRequest): List<TranslationItem>? {
            val items = request.items
            if (items.isEmpty() || items.size != request.texts.size) return null
            val seenIds = HashSet<String>(items.size)
            for (index in items.indices) {
                val item = items[index]
                if (item.regionId.isBlank() || item.text != request.texts[index] || !seenIds.add(item.regionId)) {
                    return null
                }
            }
            return items
        }

        private fun buildItemsJsonArray(items: List<TranslationItem>): JSONArray {
            val array = JSONArray()
            for (item in items) {
                array.put(
                    JSONObject()
                        .put("id", item.regionId)
                        .put("text", item.text)
                )
            }
            return array
        }

        internal fun renderTemplate(
            template: String,
            source: String,
            target: String,
            model: String,
            textsJson: String?,
            singleText: String?,
            itemsJson: String? = null
        ): String {
            var rendered = template
                .replace("{{source}}", escapeJsonString(source))
                .replace("{{target}}", escapeJsonString(target))
                .replace("{{model}}", escapeJsonString(model))
            if (textsJson != null) {
                rendered = rendered.replace("{{texts_json}}", textsJson)
            }
            if (itemsJson != null) {
                rendered = rendered.replace("{{items_json}}", itemsJson)
            }
            if (singleText != null) {
                rendered = rendered.replace("{{text}}", escapeJsonString(singleText))
            }
            return rendered
        }

        private fun escapeJsonString(raw: String): String {
            val quoted = JSONObject.quote(raw)
            return if (quoted.length >= 2) quoted.substring(1, quoted.length - 1) else raw
        }

        internal fun parseOpenAiTranslationList(
            rawContent: String,
            expected: Int,
            expectedIds: List<String> = emptyList()
        ): List<String> {
            var cleaned = THINK_BLOCK.replace(rawContent, "").trim()
            CODE_FENCE.matchEntire(cleaned)?.let { cleaned = it.groupValues[1].trim() }
            if (cleaned.isBlank()) {
                throw TranslationException.ParseError("模型返回译文内容为空")
            }

            if (cleaned.startsWith("[")) {
                val arr = try {
                    JSONArray(cleaned)
                } catch (_: JSONException) {
                    throw TranslationException.ParseError("模型返回内容不是合法的 JSON 数组")
                }
                return extractTranslationsFromArray(arr, expected, expectedIds)
            }
            if (cleaned.startsWith("{")) {
                val obj = try {
                    JSONObject(cleaned)
                } catch (_: JSONException) {
                    throw TranslationException.ParseError("模型返回内容不是合法的 JSON 对象")
                }
                for (key in listOf("items", "translations", "texts", "result", "data")) {
                    val arr = obj.optJSONArray(key)
                    if (arr != null) return extractTranslationsFromArray(arr, expected, expectedIds)
                }
                throw TranslationException.ParseError("模型返回的 JSON 对象中缺少译文数组")
            }
            val startBracket = cleaned.indexOf('[')
            val endBracket = cleaned.lastIndexOf(']')
            if (startBracket in 0 until endBracket) {
                val parsedArray = try {
                    JSONArray(cleaned.substring(startBracket, endBracket + 1))
                } catch (_: JSONException) {
                    null
                }
                if (parsedArray != null) {
                    return extractTranslationsFromArray(parsedArray, expected, expectedIds)
                }
            }
            if (expected == 1 && expectedIds.isEmpty() && cleaned.isNotBlank()) {
                return listOf(cleaned)
            }
            throw TranslationException.ParseError("模型返回内容不是合法的 $expected 项 JSON 数组")
        }

        /**
         * 支持点路径、下标与数组通配符，例如：
         * - `translations`
         * - `data.translations`
         * - `translations[*].text`
         * - `choices[0].message.content`
         * - `result.translatedText`
         */
        internal fun extractByPath(
            rawBody: String,
            path: String,
            expected: Int,
            expectedIds: List<String> = emptyList()
        ): List<String> {
            val trimmed = rawBody.trim()
            val root: Any = when {
                trimmed.startsWith("{") -> JSONObject(trimmed)
                trimmed.startsWith("[") -> JSONArray(trimmed)
                else -> throw TranslationException.ParseError("响应体不是有效的 JSON 对象或数组")
            }

            val segments = path.trim().split('.').filter { it.isNotBlank() }
            if (expectedIds.isNotEmpty()) {
                // 先定位数组中的区域对象，再逐个沿余下路径取译文。直接展开 *.text 会丢失同级 id。
                val wildcard = segments.indexOfFirst { it.endsWith("[*]") }
                if (wildcard >= 0) {
                    val rows = traverse(listOf(root), segments.take(wildcard + 1), 0)
                    return extractObjectArrayById(JSONArray(rows), expectedIds, segments.drop(wildcard + 1))
                }
            }
            val values = traverse(listOf(root), segments, 0)
            if (values.isEmpty()) {
                throw TranslationException.ParseError("响应 JSON 中未找到配置的译文路径")
            }

            if (expectedIds.isNotEmpty()) {
                if (values.size == 1 && values[0] is JSONArray) {
                    return extractTranslationsFromArray(values[0] as JSONArray, expected, expectedIds)
                }
                if (values.size == 1 && values[0] is String) {
                    return parseOpenAiTranslationList(values[0] as String, expected, expectedIds)
                }
                return extractObjectArrayById(JSONArray(values), expectedIds)
            }

            val flattened = mutableListOf<String>()
            for (value in values) {
                when (value) {
                    is JSONArray -> {
                        for (i in 0 until value.length()) {
                            val item = value.opt(i)
                            if (item is String) {
                                flattened.add(item)
                            } else {
                                throw TranslationException.ParseError("译文数组的第 $i 项不是字符串")
                            }
                        }
                    }
                    is String -> {
                        if (values.size == 1 && expected > 1) {
                            return parseOpenAiTranslationList(value, expected)
                        }
                        flattened.add(value)
                    }
                    else -> throw TranslationException.ParseError("译文路径提取结果不是字符串或字符串数组")
                }
            }

            if (flattened.size != expected) {
                throw TranslationException.ParseError("预期 $expected 条译文，实际提取到 ${flattened.size} 条")
            }
            return flattened
        }

        private fun traverse(nodes: List<Any>, segments: List<String>, depth: Int): List<Any> {
            if (depth >= segments.size) return nodes
            val match = SEGMENT_PATTERN.matchEntire(segments[depth])
                ?: throw TranslationException.ParseError("响应路径语法无效")
            val fieldName = match.groupValues[1]
            val indexToken = match.groupValues[2]

            val nextNodes = mutableListOf<Any>()
            for (node in nodes) {
                val target = if (fieldName.isEmpty()) {
                    node
                } else {
                    if (node !is JSONObject || !node.has(fieldName)) continue
                    node.opt(fieldName) ?: continue
                }

                when {
                    indexToken.isEmpty() -> nextNodes.add(target)
                    indexToken == "*" -> {
                        if (target is JSONArray) {
                            for (i in 0 until target.length()) {
                                target.opt(i)?.let { nextNodes.add(it) }
                            }
                        }
                    }
                    else -> {
                        val idx = indexToken.toIntOrNull() ?: continue
                        if (target is JSONArray && idx in 0 until target.length()) {
                            target.opt(idx)?.let { nextNodes.add(it) }
                        }
                    }
                }
            }
            return traverse(nextNodes, segments, depth + 1)
        }

        private fun extractTranslationsFromArray(
            array: JSONArray,
            expected: Int,
            expectedIds: List<String>
        ): List<String> {
            if (expected == 0) {
                if (array.length() == 0) return emptyList()
                throw TranslationException.ParseError("预期 0 条译文，实际收到 ${array.length()} 条")
            }
            if (array.length() == 0) {
                throw TranslationException.ParseError("预期 $expected 条译文，实际收到 0 条")
            }
            if (expectedIds.isNotEmpty()) {
                return extractObjectArrayById(array, expectedIds)
            }
            return extractStringArray(array, expected)
        }

        private fun extractObjectArrayById(
            array: JSONArray,
            expectedIds: List<String>,
            valuePath: List<String> = emptyList()
        ): List<String> {
            val expectedIdSet = expectedIds.toHashSet()
            val mapped = HashMap<String, String>(expectedIds.size)
            for (index in 0 until array.length()) {
                val item = array.opt(index) as? JSONObject
                    ?: throw TranslationException.ParseError("items_json 模式需要包含 id 的译文对象，请检查响应路径")
                val idValue = item.opt("id")
                if (idValue !is String || idValue.isBlank()) {
                    throw TranslationException.ParseError("第 $index 项缺少合法字符串 id")
                }
                if (idValue !in expectedIdSet) {
                    throw TranslationException.ParseError("译文响应包含未知区域 id")
                }
                if (mapped.containsKey(idValue)) {
                    throw TranslationException.ParseError("译文响应包含重复区域 id")
                }
                val translatedValue = when {
                    valuePath.isNotEmpty() -> traverse(listOf(item), valuePath, 0).singleOrNull()
                    item.has("translation") -> item.opt("translation")
                    item.has("text") -> item.opt("text")
                    else -> null
                }
                if (translatedValue !is String || translatedValue.isBlank()) {
                    throw TranslationException.ParseError("第 $index 项需要唯一、非空的字符串译文")
                }
                mapped[idValue] = translatedValue
            }
            if (mapped.size != expectedIds.size) {
                throw TranslationException.ParseError("译文响应缺漏区域 id（预期 ${expectedIds.size} 条，实际 ${mapped.size} 条）")
            }
            return expectedIds.map { mapped.getValue(it) }
        }

        private fun extractStringArray(array: JSONArray, expected: Int): List<String> {
            if (array.length() != expected) {
                throw TranslationException.ParseError("预期 $expected 条译文，实际收到 ${array.length()} 条")
            }
            return List(expected) { index ->
                val item = array.opt(index)
                item as? String
                    ?: throw TranslationException.ParseError("第 $index 项译文不是字符串")
            }
        }
    }
}
