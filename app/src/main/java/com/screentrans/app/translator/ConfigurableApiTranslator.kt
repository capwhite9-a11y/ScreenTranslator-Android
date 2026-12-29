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
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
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
class ConfigurableApiTranslator : TranslationEngine {
    override val id = PROVIDER_ID
    override val displayName = "自定义在线 API"
    override val description = "在 App 内配置接口协议、Endpoint、密钥与解析路径，无需修改源码"

    // 不跟随重定向，避免将鉴权头泄露给跳转目标。
    private val baseClient by lazy { OkHttpClient.Builder().followRedirects(false).build() }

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
    ): Result<List<String>> {
        if (!config.enabled) {
            return Result.failure(TranslationException.NotConfigured("在线翻译 API 未启用"))
        }
        if (!isConfigured(config)) {
            return Result.failure(TranslationException.NotConfigured("在线翻译 API 配置不完整，请先在「配置翻译 API」中补全"))
        }
        if (request.texts.isEmpty()) return Result.success(emptyList())

        return withContext(Dispatchers.IO) {
            try {
                val timeout = config.timeoutMillis.coerceIn(2_000L, 120_000L)
                val client = baseClient.newBuilder()
                    .callTimeout(timeout, TimeUnit.MILLISECONDS)
                    .connectTimeout(timeout, TimeUnit.MILLISECONDS)
                    .readTimeout(timeout, TimeUnit.MILLISECONDS)
                    .writeTimeout(timeout, TimeUnit.MILLISECONDS)
                    .build()

                val translated = when (config.protocol) {
                    ApiProtocol.OPENAI_COMPAT -> executeOpenAiCompat(client, request, config)
                    ApiProtocol.DEEPL -> executeDeepL(client, request, config)
                    ApiProtocol.CUSTOM_JSON -> executeCustomJson(client, request, config)
                }
                val key = config.apiKey.trim()
                if (translated.any { it.isBlank() || (key.isNotEmpty() && it.contains(key)) }) {
                    throw TranslationException.ParseError("接口返回了空白或不安全的译文")
                }
                Result.success(translated)
            } catch (e: CancellationException) {
                throw e
            } catch (e: TranslationException) {
                Result.failure(e)
            } catch (_: InterruptedIOException) {
                // 同时覆盖 OkHttp 整次调用超时和子类 SocketTimeoutException，绝不透传原始 cause。
                Result.failure(TranslationException.NetworkError("在线 API 请求超时，请检查网络或增大超时时间"))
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
            }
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
        val request = TranslationRequest(
            texts = listOf(sampleText),
            sourceLang = sampleSource,
            targetLang = targetLang
        )
        return translateBatch(request, config.copy(enabled = true)).map { it.firstOrNull().orEmpty() }
    }

    private suspend fun executeOpenAiCompat(
        client: OkHttpClient,
        request: TranslationRequest,
        config: TranslatorConfig
    ): List<String> {
        val alignedItems = alignedItemsOrNull(request)
        val useRegionIds = alignedItems != null
        val basePrompt = config.systemPrompt.trim().ifBlank {
            buildDefaultOpenAiPrompt(request.sourceLang, request.targetLang, request.glossary, useRegionIds)
        }
        val systemContent = if (alignedItems != null && alignedItems.size > 1) {
            basePrompt + "\nThe items array contains sequential manga dialogue regions from the same page in reading order. " +
                "Use adjacent dialogue to resolve pronouns, tone and elliptical phrases naturally in ${request.targetLang.displayName}. " +
                "Return only a JSON array with one translation per exact input id (regionId), each exactly once, " +
                "using objects with string fields id and translation. Never merge, concatenate, split or drop bubbles."
        } else {
            basePrompt
        }
        val userPayload = JSONObject()
            .put("source", request.sourceLang.code)
            .put("target", request.targetLang.code)
            .apply {
                if (alignedItems != null) {
                    put("items", buildItemsJsonArray(alignedItems))
                } else {
                    put("texts", JSONArray(request.texts))
                }
            }
            .toString()

        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", systemContent))
            .put(JSONObject().put("role", "user").put("content", userPayload))

        val payload = JSONObject()
            .put("model", config.modelOrAppId.trim())
            .put("temperature", 0.1)
            .put("messages", messages)

        val body = awaitBody(client.newCall(buildPostRequest(config, payload.toString())))
        val trimmedBody = body.trim()
        if (!trimmedBody.startsWith("{")) {
            throw TranslationException.ParseError("响应体不是有效的 JSON 对象")
        }
        val root = JSONObject(trimmedBody)
        val choices = root.optJSONArray("choices")
            ?: throw TranslationException.ParseError("响应中缺少 choices 字段")
        if (choices.length() == 0) {
            throw TranslationException.ParseError("响应 choices 为空")
        }
        val messageObj = choices.optJSONObject(0)?.optJSONObject("message")
            ?: throw TranslationException.ParseError("响应中缺少 choices[0].message")
        val rawContent = messageObj.opt("content") as? String
            ?: throw TranslationException.ParseError("响应中缺少字符串类型的 choices[0].message.content")

        val expectedIds = alignedItems?.map { it.regionId }.orEmpty()
        return parseOpenAiTranslationList(rawContent, request.texts.size, expectedIds)
    }

    private suspend fun executeDeepL(
        client: OkHttpClient,
        request: TranslationRequest,
        config: TranslatorConfig
    ): List<String> {
        val payload = JSONObject()
            .put("text", JSONArray(request.texts))
            .put("target_lang", toDeepLTargetCode(request.targetLang))
        toDeepLSourceCode(request.sourceLang)?.let { payload.put("source_lang", it) }

        val effectiveConfig = if (config.authMode == AuthMode.BEARER) {
            config.copy(authMode = AuthMode.DEEPL_AUTH_KEY)
        } else {
            config
        }
        val body = awaitBody(client.newCall(buildPostRequest(effectiveConfig, payload.toString())))
        val trimmedBody = body.trim()
        if (!trimmedBody.startsWith("{")) {
            throw TranslationException.ParseError("DeepL 响应不是有效的 JSON 对象")
        }
        val items = JSONObject(trimmedBody).optJSONArray("translations")
            ?: throw TranslationException.ParseError("DeepL 响应缺少 translations 数组")
        if (items.length() != request.texts.size) {
            throw TranslationException.ParseError("预期 ${request.texts.size} 条译文，DeepL 返回 ${items.length()} 条")
        }
        return List(items.length()) { index ->
            val itemObj = items.optJSONObject(index)
                ?: throw TranslationException.ParseError("DeepL 响应第 $index 项不是合法对象")
            itemObj.opt("text") as? String
                ?: throw TranslationException.ParseError("DeepL 响应第 $index 项缺少字符串类型的 text 字段")
        }
    }

    private suspend fun executeCustomJson(
        client: OkHttpClient,
        request: TranslationRequest,
        config: TranslatorConfig
    ): List<String> {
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
                val body = awaitBody(client.newCall(buildPostRequest(config, payload)))
                val expectedIds = if (hasItemsPlaceholder || alignedItems != null) {
                    effectiveItems.map { it.regionId }
                } else {
                    emptyList()
                }
                extractByPath(body, responsePath, request.texts.size, expectedIds)
            }
            template.contains("{{text}}") -> {
                val results = ArrayList<String>(request.texts.size)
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
                    val body = awaitBody(client.newCall(buildPostRequest(config, payload)))
                    val extracted = extractByPath(body, responsePath, 1)
                    results.add(extracted.first())
                }
                results
            }
            else -> throw TranslationException.NotConfigured(
                "自定义请求体模板必须包含 {{items_json}}、{{texts_json}}（批量模式）或 {{text}}（逐条模式）占位符"
            )
        }
    }

    private fun buildPostRequest(config: TranslatorConfig, jsonBody: String): Request {
        val builder = Request.Builder()
            .url(config.endpointUrl.trim())
            .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))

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
        return builder.build()
    }

    private suspend fun awaitBody(call: Call): String = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                val outcome = runCatching {
                    response.use { res ->
                        if (!res.isSuccessful) {
                            val code = res.code
                            val message = if (code == 401 || code == 403) {
                                "接口认证失败（HTTP $code），请检查 API Key 或鉴权头"
                            } else {
                                "接口返回 HTTP $code"
                            }
                            throw TranslationException.ApiError(code, message)
                        }
                        val text = res.body?.string().orEmpty()
                        if (text.isBlank()) throw TranslationException.ParseError("接口响应体为空")
                        text
                    }
                }
                cont.resumeWith(outcome)
            }
        })
    }

    private fun buildDefaultOpenAiPrompt(
        source: LangCode,
        target: LangCode,
        glossary: Map<String, String>,
        useRegionIds: Boolean = false
    ): String {
        val srcName = if (source == LangCode.AUTO) "auto-detected language" else source.displayName
        val glossaryPart = if (glossary.isEmpty()) {
            ""
        } else {
            val pairs = glossary.entries.joinToString("; ") { "${it.key} => ${it.value}" }
            " Follow this glossary strictly: $pairs."
        }
        return if (useRegionIds) {
            "You are a concise, accurate screen translator. Translate every object's \"text\" inside the input JSON's " +
                "\"items\" array from $srcName into ${target.displayName}.$glossaryPart " +
                "Return ONLY a valid JSON array of objects in the schema [{\"id\":\"f1_r0\",\"translation\":\"...\"}] " +
                "covering every input \"id\" exactly once without omitting or inventing IDs. " +
                "Do not add markdown fences or explanations."
        } else {
            "You are a concise, accurate screen translator. Translate every string inside the input JSON's " +
                "\"texts\" array from $srcName into ${target.displayName}.$glossaryPart " +
                "Return ONLY a valid JSON array of translated strings with the exact same length and order as \"texts\". " +
                "Do not add markdown fences or explanations."
        }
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
            if (expected == 1 && cleaned.isNotBlank()) {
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
            val values = traverse(listOf(root), segments, 0)
            if (values.isEmpty()) {
                throw TranslationException.ParseError("响应 JSON 中未找到配置的译文路径")
            }

            if (expectedIds.isNotEmpty()) {
                if (values.size == 1 && values[0] is JSONArray) {
                    return extractTranslationsFromArray(values[0] as JSONArray, expected, expectedIds)
                }
                if (values.all { it is JSONObject }) {
                    val array = JSONArray()
                    values.forEach { array.put(it) }
                    return extractObjectArrayById(array, expectedIds)
                }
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
                        if (values.size == 1) {
                            if (expected > 1) {
                                return parseOpenAiTranslationList(value, expected, expectedIds)
                            }
                            val trimmedValue = value.trim()
                            if (expected == 1 && expectedIds.isNotEmpty() && trimmedValue.startsWith("[")) {
                                val parsedArray = try {
                                    JSONArray(trimmedValue)
                                } catch (_: JSONException) {
                                    null
                                }
                                if (parsedArray != null) {
                                    return extractTranslationsFromArray(parsedArray, expected, expectedIds)
                                }
                            }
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
            val first = array.opt(0)
            if (first is JSONObject && expectedIds.isNotEmpty()) {
                return extractObjectArrayById(array, expectedIds)
            }
            return extractStringArray(array, expected)
        }

        private fun extractObjectArrayById(array: JSONArray, expectedIds: List<String>): List<String> {
            val expectedIdSet = expectedIds.toHashSet()
            val mapped = HashMap<String, String>(expectedIds.size)
            for (index in 0 until array.length()) {
                val item = array.opt(index) as? JSONObject
                    ?: throw TranslationException.ParseError("第 $index 项译文不是合法对象")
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
                    item.has("translation") -> item.opt("translation")
                    item.has("text") -> item.opt("text")
                    else -> null
                }
                if (translatedValue !is String) {
                    throw TranslationException.ParseError("第 $index 项缺少字符串类型的译文字段")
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
