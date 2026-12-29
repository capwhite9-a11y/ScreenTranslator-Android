package com.screentrans.app.translator

import com.screentrans.app.model.ApiProtocol
import com.screentrans.app.model.AuthMode
import com.screentrans.app.model.LangCode
import com.screentrans.app.model.TranslationItem
import com.screentrans.app.model.TranslationRequest
import com.screentrans.app.model.TranslatorConfig
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OnlineApiVerificationTest {
    private data class CapturedRequest(
        val method: String,
        val path: String,
        val authorization: String?,
        val customAuth: String?,
        val extraHeader: String?,
        val body: JSONObject
    )

    private data class Reply(val code: Int, val body: String, val delayMillis: Long = 0)

    private val requests = ConcurrentLinkedQueue<CapturedRequest>()
    private val online = ConfigurableApiTranslator()
    private lateinit var server: MockWebServer

    @Volatile
    private var reply = Reply(500, "")

    private val ocr = TranslationRequest(
        texts = listOf("おはよう。", "「またね」\nと彼は言った。", "どこへ行くの？"),
        sourceLang = LangCode.JA,
        targetLang = LangCode.ZH_CN
    )
    private val translated = listOf("早上好。", "他说‘再见’。", "你要去哪里？")

    @Before
    fun startServer() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val rawBody = request.body.readUtf8()
                requests.add(
                    CapturedRequest(
                        method = request.method.orEmpty(),
                        path = request.path.orEmpty(),
                        authorization = request.getHeader("Authorization"),
                        customAuth = request.getHeader("X-API-Key"),
                        extraHeader = request.getHeader("X-Test-Option"),
                        body = if (rawBody.isBlank()) JSONObject() else JSONObject(rawBody)
                    )
                )
                val response = reply
                return MockResponse()
                    .setResponseCode(response.code)
                    .setHeader("Content-Type", "application/json; charset=utf-8")
                    .setBody(response.body)
                    .apply {
                        if (response.delayMillis > 0) {
                            setHeadersDelay(response.delayMillis, TimeUnit.MILLISECONDS)
                        }
                    }
            }
        }
        server.start()
    }

    @After
    fun stopServer() {
        if (::server.isInitialized) server.shutdown()
    }

    @Test
    fun testOpenAiCompat_configTakesEffect_andParsesBatch() = runBlocking {
        reply = Reply(200, openAiReply(translated))
        val config = config(path = "/v1/chat/completions").copy(systemPrompt = "Return a JSON array.")

        assertEquals(translated, online.translateBatch(ocr, config).getOrThrow())

        val sent = requests.single()
        assertEquals("POST", sent.method)
        assertEquals("/v1/chat/completions", sent.path)
        assertEquals("Bearer $TEST_KEY", sent.authorization)
        assertEquals(MODEL, sent.body.getString("model"))
        val messages = sent.body.getJSONArray("messages")
        assertEquals("system", messages.getJSONObject(0).getString("role"))
        assertEquals(config.systemPrompt, messages.getJSONObject(0).getString("content"))
        assertEquals("user", messages.getJSONObject(1).getString("role"))
        assertEquals(ocr.texts, openAiInput(sent.body))
        val input = JSONObject(messages.getJSONObject(1).getString("content"))
        assertEquals(ocr.sourceLang.code, input.getString("source"))
        assertEquals(ocr.targetLang.code, input.getString("target"))
    }

    @Test
    fun testDeepL_andCustomJson_protocolsWork() = runBlocking {
        val items = JSONArray(translated.map { JSONObject().put("text", it) })
        reply = Reply(200, JSONObject().put("translations", items).toString())

        assertEquals(translated, online.translateBatch(ocr, config(ApiProtocol.DEEPL, "/v2/translate")).getOrThrow())
        val deepL = requests.single()
        assertEquals("/v2/translate", deepL.path)
        assertEquals("DeepL-Auth-Key $TEST_KEY", deepL.authorization)
        assertEquals("JA", deepL.body.getString("source_lang"))
        assertEquals("ZH-HANS", deepL.body.getString("target_lang"))
        assertEquals(ocr.texts, deepL.body.getJSONArray("text").strings())

        val custom = config(ApiProtocol.CUSTOM_JSON, "/custom").copy(
            authMode = AuthMode.CUSTOM_HEADER,
            requestBodyTemplate = """{"from":"{{source}}","to":"{{target}}","model":"{{model}}","items":{{texts_json}}}""",
            responseJsonPath = "translations[*].text",
            extraHeaders = mapOf("X-Test-Option" to "enabled")
        )
        assertEquals(translated, online.translateBatch(ocr, custom).getOrThrow())
        assertEquals(2, requests.size)
        val sent = requests.last()
        assertEquals("/custom", sent.path)
        assertNull(sent.authorization)
        assertEquals(TEST_KEY, sent.customAuth)
        assertEquals("enabled", sent.extraHeader)
        assertEquals(ocr.sourceLang.code, sent.body.getString("from"))
        assertEquals(ocr.targetLang.code, sent.body.getString("to"))
        assertEquals(MODEL, sent.body.getString("model"))
        assertEquals(ocr.texts, sent.body.getJSONArray("items").strings())
    }

    @Test
    fun testTimeout_returnsNetworkError() = runBlocking {
        val config = config().copy(timeoutMillis = 2_000)
        reply = Reply(200, openAiReply(translated), delayMillis = config.timeoutMillis + 1_000)

        val error = online.translateBatch(ocr, config).exceptionOrNull()

        assertEquals(1, requests.size)
        assertTrue(error is TranslationException.NetworkError)
        assertTrue(error?.message.orEmpty().contains("超时"))
        assertNull(error?.cause)
    }

    @Test
    fun testAuthFailure401_doesNotLeakApiKey() = runBlocking {
        for (code in listOf(401, 403, 500)) {
            reply = Reply(code, "Bearer $TEST_KEY; $TEST_HEADER; ${ocr.texts.first()}; ${translated.first()}")
            val config = config().copy(extraHeaders = mapOf("Authorization" to TEST_HEADER))
            val error = online.translateBatch(ocr, config).exceptionOrNull()

            assertTrue(error is TranslationException.ApiError)
            assertEquals(code, (error as TranslationException.ApiError).httpCode)
            val expectedMessage = if (code == 500) "接口返回 HTTP $code"
                else "接口认证失败（HTTP $code），请检查 API Key 或鉴权头"
            assertEquals(expectedMessage, error.message)
            assertEquals(TEST_HEADER, requests.last().authorization)
            assertRedacted(error)
        }
    }

    @Test
    fun testEmptyResponseBody_returnsParseError() = runBlocking {
        for (body in listOf("", " \n\t ")) {
            reply = Reply(200, body)
            val error = online.translateBatch(ocr, config()).exceptionOrNull()
            assertTrue(error is TranslationException.ParseError)
            assertEquals("接口响应体为空", error?.message)
        }
        assertEquals(2, requests.size)
    }

    @Test
    fun testDisabledOnlineConfig_sendsZeroRequests_andRoutesOffline() = runBlocking {
        val offline = OfflineDouble(translated)
        val disabled = config().copy(enabled = false)
        assertTrue(online.isConfigured(disabled))
        assertTrue(online.translateBatch(ocr, disabled).exceptionOrNull() is TranslationException.NotConfigured)

        for (config in listOf(disabled, config().copy(endpointUrl = ""), config().copy(modelOrAppId = ""))) {
            for (provider in listOf(TranslatorRegistry.PROVIDER_AUTO, TranslatorRegistry.PROVIDER_ONLINE)) {
                val outcome = TranslatorRegistry.translateWithCacheAndMeta(ocr, config, offline, online, provider)
                    .getOrThrow()
                assertEquals(TranslatorRegistry.PROVIDER_OFFLINE, outcome.engineId)
                assertEquals("离线机翻 · Google ML Kit", outcome.engineLabel)
                assertTrue(outcome.usedOfflineFallback)
                assertEquals(translated, outcome.translations)
            }
        }
        assertEquals(List(6) { ocr }, offline.received)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun testSameOcrInputConsistency_betweenOfflineAndOnlineDoubles() = runBlocking {
        reply = Reply(200, openAiReply(translated))
        val offline = OfflineDouble(translated)
        val config = config()
        val offlineResult = TranslatorRegistry.translateWithCacheAndMeta(
            ocr, config, offline, online, TranslatorRegistry.PROVIDER_OFFLINE
        ).getOrThrow()
        assertTrue(requests.isEmpty())

        val onlineResult = TranslatorRegistry.translateWithCacheAndMeta(ocr, config, offline, online).getOrThrow()

        assertEquals(ocr.texts, offline.received.single().texts)
        assertEquals(offline.received.single().texts, openAiInput(requests.single().body))
        assertEquals(TranslatorRegistry.PROVIDER_OFFLINE, offlineResult.engineId)
        assertFalse(offlineResult.usedOfflineFallback)
        assertEquals(TranslatorRegistry.PROVIDER_ONLINE, onlineResult.engineId)
        assertEquals("在线 API · OpenAI 兼容接口", onlineResult.engineLabel)
        assertFalse(onlineResult.usedOfflineFallback)
        assertEquals(translated, offlineResult.translations)
        assertEquals(translated, onlineResult.translations)
    }

    @Test
    fun testConnectionCanTestDisabledDraft_withBuiltInSample() = runBlocking {
        reply = Reply(200, openAiReply(listOf("你好，世界！")))

        assertEquals("你好，世界！", online.testConnection(config().copy(enabled = false)).getOrThrow())
        assertEquals(listOf("Hello, world!"), openAiInput(requests.single().body))
    }

    @Test
    fun testInvalidHeaderAndMalformedJson_doNotExposeRawExceptions() = runBlocking {
        val invalidHeader = config().copy(extraHeaders = mapOf("Authorization" to "$TEST_HEADER\u0000"))
        val invalidHeaderError = online.translateBatch(ocr, invalidHeader).exceptionOrNull()
        assertTrue(invalidHeaderError is TranslationException.NotConfigured)
        assertRedacted(checkNotNull(invalidHeaderError))
        assertTrue(requests.isEmpty())

        reply = Reply(200, "{\"$TEST_KEY\":\"$TEST_HEADER ${ocr.texts.first()} ${translated.first()}\"")
        val parseError = online.translateBatch(ocr, config()).exceptionOrNull()
        assertTrue(parseError is TranslationException.ParseError)
        assertRedacted(checkNotNull(parseError))
    }

    @Test
    fun testOpenAiRegionIdBatch_mapsOutOfOrderResponseById() = runBlocking {
        val regionItems = listOf(
            TranslationItem("f1_r0", ocr.texts[0]),
            TranslationItem("f1_r1", ocr.texts[1]),
            TranslationItem("f1_r2", ocr.texts[2])
        )
        val regionRequest = ocr.copy(items = regionItems)

        val outOfOrder = JSONArray()
            .put(JSONObject().put("id", "f1_r2").put("translation", translated[2]))
            .put(JSONObject().put("id", "f1_r0").put("text", translated[0]))
            .put(JSONObject().put("id", "f1_r1").put("translation", translated[1]))
        reply = Reply(200, openAiContentReply(outOfOrder.toString()))

        val cfg = config(path = "/v1/chat/completions")
        assertEquals(translated, online.translateBatch(regionRequest, cfg).getOrThrow())

        val sent = requests.single()
        val messages = sent.body.getJSONArray("messages")
        val systemPrompt = messages.getJSONObject(0).getString("content")
        assertTrue(systemPrompt.contains("""[{"id":"f1_r0","translation":"..."}]"""))
        val userInput = JSONObject(messages.getJSONObject(1).getString("content"))
        assertEquals(ocr.sourceLang.code, userInput.getString("source"))
        assertEquals(ocr.targetLang.code, userInput.getString("target"))
        assertFalse(userInput.has("texts"))
        assertEquals(regionItems, openAiInputItems(sent.body))

        // 兼容纯字符串数组响应（长度严格一致）
        reply = Reply(200, openAiReply(translated))
        assertEquals(translated, online.translateBatch(regionRequest, cfg).getOrThrow())

        // 兼容单条文本兜底（expected == 1）
        val singleItem = TranslationItem("f1_r0", ocr.texts[0])
        val singleReq = TranslationRequest(
            texts = listOf(singleItem.text),
            sourceLang = LangCode.JA,
            targetLang = LangCode.ZH_CN,
            items = listOf(singleItem)
        )
        reply = Reply(200, openAiContentReply(translated[0]))
        assertEquals(listOf(translated[0]), online.translateBatch(singleReq, cfg).getOrThrow())
    }

    @Test
    fun testOpenAiRegionIdBatch_rejectsMissingDuplicateOrUnknownId() = runBlocking {
        val regionItems = listOf(
            TranslationItem("f1_r0", ocr.texts[0]),
            TranslationItem("f1_r1", ocr.texts[1]),
            TranslationItem("f1_r2", ocr.texts[2])
        )
        val regionRequest = ocr.copy(items = regionItems)

        val invalidContents = listOf(
            // 缺漏 ID
            JSONArray()
                .put(JSONObject().put("id", "f1_r0").put("translation", translated[0]))
                .put(JSONObject().put("id", "f1_r1").put("translation", translated[1]))
                .toString(),
            // 重复 ID（长度一致但缺漏 f1_r1）
            JSONArray()
                .put(JSONObject().put("id", "f1_r0").put("translation", translated[0]))
                .put(JSONObject().put("id", "f1_r0").put("translation", translated[1]))
                .put(JSONObject().put("id", "f1_r2").put("translation", translated[2]))
                .toString(),
            // 重复 ID（多余项）
            JSONArray()
                .put(JSONObject().put("id", "f1_r0").put("translation", translated[0]))
                .put(JSONObject().put("id", "f1_r1").put("translation", translated[1]))
                .put(JSONObject().put("id", "f1_r2").put("translation", translated[2]))
                .put(JSONObject().put("id", "f1_r0").put("translation", translated[0]))
                .toString(),
            // 未知 ID
            JSONArray()
                .put(JSONObject().put("id", "f1_r0").put("translation", translated[0]))
                .put(JSONObject().put("id", "f1_r1").put("translation", translated[1]))
                .put(JSONObject().put("id", "f1_r999").put("translation", translated[2]))
                .toString(),
            // 译文非字符串（数字）
            JSONArray()
                .put(JSONObject().put("id", "f1_r0").put("translation", 123))
                .put(JSONObject().put("id", "f1_r1").put("translation", translated[1]))
                .put(JSONObject().put("id", "f1_r2").put("translation", translated[2]))
                .toString(),
            // 译文非字符串（布尔）
            JSONArray()
                .put(JSONObject().put("id", "f1_r0").put("translation", true))
                .put(JSONObject().put("id", "f1_r1").put("translation", translated[1]))
                .put(JSONObject().put("id", "f1_r2").put("translation", translated[2]))
                .toString(),
            // 缺少译文字段
            JSONArray()
                .put(JSONObject().put("id", "f1_r0"))
                .put(JSONObject().put("id", "f1_r1").put("translation", translated[1]))
                .put(JSONObject().put("id", "f1_r2").put("translation", translated[2]))
                .toString(),
            // id 非字符串
            JSONArray()
                .put(JSONObject().put("id", 0).put("translation", translated[0]))
                .put(JSONObject().put("id", "f1_r1").put("translation", translated[1]))
                .put(JSONObject().put("id", "f1_r2").put("translation", translated[2]))
                .toString()
        )

        val cfg = config()
        for (content in invalidContents) {
            reply = Reply(200, openAiContentReply(content))
            val error = online.translateBatch(regionRequest, cfg).exceptionOrNull()
            assertTrue("Expected ParseError for: $content", error is TranslationException.ParseError)
            assertRedacted(checkNotNull(error))
        }
        assertEquals(invalidContents.size, requests.size)
    }

    @Test
    fun testNetworkDisconnectedOrRefused_returnsNetworkErrorWithoutLeakingKey() = runBlocking {
        val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val closedUrl = "http://127.0.0.1:$closedPort/v1/chat/completions"

        val cfg = TranslatorConfig(
            enabled = true,
            protocol = ApiProtocol.OPENAI_COMPAT,
            endpointUrl = closedUrl,
            apiKey = TEST_KEY,
            modelOrAppId = MODEL,
            timeoutMillis = 10_000L,
            extraHeaders = mapOf("Authorization" to TEST_HEADER)
        )

        val error = online.translateBatch(ocr, cfg).exceptionOrNull()

        assertTrue(error is TranslationException.NetworkError)
        assertRedacted(checkNotNull(error))
        assertFalse(error.stackTraceToString().contains(closedUrl))
        val msg = error.message.orEmpty()
        assertTrue(msg.contains("连接") || msg.contains("网络") || msg.contains("超时"))
    }

    @Test
    fun testUnexpectedJsonStructure_returnsParseError() = runBlocking {
        val singleOcr = TranslationRequest(
            texts = listOf(ocr.texts.first()),
            sourceLang = LangCode.JA,
            targetLang = LangCode.ZH_CN,
            items = listOf(TranslationItem("f1_r0", ocr.texts.first()))
        )

        val unexpectedOpenAiBodies = listOf(
            """{"unexpected": 123}""",
            """[1, 2, 3]""",
            """{"choices": []}""",
            """{"choices": [123]}""",
            """{"choices": [{"message": {}}]}""",
            """{"choices": [{"message": {"content": 123}}]}""",
            """{"choices": [{"message": {"content": true}}]}""",
            openAiContentReply("""{"unexpected": 123}"""),
            openAiContentReply("""[1, 2, 3]"""),
            openAiContentReply("""[true, false, true]"""),
            openAiContentReply("""{"translations": 123}""")
        )
        val openAiCfg = config()
        for (body in unexpectedOpenAiBodies) {
            reply = Reply(200, body)
            val batchErr = online.translateBatch(ocr, openAiCfg).exceptionOrNull()
            assertTrue("Expected ParseError for batch body: $body", batchErr is TranslationException.ParseError)
            assertRedacted(checkNotNull(batchErr))

            val singleErr = online.translateBatch(singleOcr, openAiCfg).exceptionOrNull()
            assertTrue("Expected ParseError for single body: $body", singleErr is TranslationException.ParseError)
            assertRedacted(checkNotNull(singleErr))
        }

        val deepLCfg = config(ApiProtocol.DEEPL, "/v2/translate")
        val unexpectedDeepLBodies = listOf(
            """{"unexpected": 123}""",
            """[1, 2, 3]""",
            """{"translations": [1, 2, 3]}""",
            """{"translations": [{"text": 123}, {"text": 456}, {"text": 789}]}"""
        )
        for (body in unexpectedDeepLBodies) {
            reply = Reply(200, body)
            val err = online.translateBatch(ocr, deepLCfg).exceptionOrNull()
            assertTrue("Expected DeepL ParseError for: $body", err is TranslationException.ParseError)
            assertRedacted(checkNotNull(err))
        }

        val customCfg = config(ApiProtocol.CUSTOM_JSON, "/custom").copy(
            requestBodyTemplate = TranslatorConfig.DEFAULT_JSON_BODY_TEMPLATE,
            responseJsonPath = "translations"
        )
        val unexpectedCustomBodies = listOf(
            """{"unexpected": 123}""",
            """[1, 2, 3]""",
            """{"translations": 123}""",
            """{"translations": [1, 2, 3]}"""
        )
        for (body in unexpectedCustomBodies) {
            reply = Reply(200, body)
            val err = online.translateBatch(ocr, customCfg).exceptionOrNull()
            assertTrue("Expected CustomJson ParseError for: $body", err is TranslationException.ParseError)
            assertRedacted(checkNotNull(err))
        }
    }

    @Test
    fun testRegionTranslationCache_isolatesLanguageAndEngine_andOfflineFallback() = runBlocking {
        val sharedCache = TranslationMemoryCache()
        val offline = DynamicOfflineDouble()
        val items = listOf(
            TranslationItem("f1_r0", "おはよう。"),
            TranslationItem("f1_r1", "どこへ行くの？"),
            TranslationItem("f1_r2", "おはよう。  ")
        )

        // 1. 未启用在线 API：发 0 网络请求，自动回退离线引擎并去重同文回填全部 regionId
        val disabledCfg = config().copy(enabled = false)
        val offlineFallback = TranslatorRegistry.translateRegionsWithCache(
            items = items,
            sourceLang = LangCode.JA,
            targetLang = LangCode.ZH_CN,
            onlineConfig = disabledCfg,
            offline = offline,
            online = online,
            providerId = TranslatorRegistry.PROVIDER_AUTO,
            cache = sharedCache
        ).getOrThrow()

        assertTrue(requests.isEmpty())
        assertEquals(TranslatorRegistry.PROVIDER_OFFLINE, offlineFallback.engineId)
        assertEquals("离线机翻 · Google ML Kit", offlineFallback.engineLabel)
        assertTrue(offlineFallback.usedOfflineFallback)
        assertEquals(1, offline.received.size)
        assertEquals(listOf("f1_r0", "f1_r1"), offline.received.single().items.map { it.regionId })
        assertEquals(
            mapOf(
                "f1_r0" to "offline[ja->zh-CN]:おはよう。",
                "f1_r1" to "offline[ja->zh-CN]:どこへ行くの？",
                "f1_r2" to "offline[ja->zh-CN]:おはよう。"
            ),
            offlineFallback.translationsById
        )

        // 2. 同引擎同语言再次翻译（换帧号 regionId）：命中缓存，不重复调用引擎
        val nextFrameHit = TranslatorRegistry.translateRegionsWithCache(
            items = listOf(
                TranslationItem("f2_r0", "おはよう。"),
                TranslationItem("f2_r1", "どこへ行くの？")
            ),
            sourceLang = LangCode.JA,
            targetLang = LangCode.ZH_CN,
            onlineConfig = disabledCfg,
            offline = offline,
            online = online,
            providerId = TranslatorRegistry.PROVIDER_AUTO,
            cache = sharedCache
        ).getOrThrow()
        assertEquals(1, offline.received.size)
        assertTrue(requests.isEmpty())
        assertEquals("offline[ja->zh-CN]:おはよう。", nextFrameHit.translationsById["f2_r0"])
        assertEquals("offline[ja->zh-CN]:どこへ行くの？", nextFrameHit.translationsById["f2_r1"])

        // 3. 目标语言变化：缓存严格隔离
        val enOutcome = TranslatorRegistry.translateRegionsWithCache(
            items = listOf(TranslationItem("f3_r0", "おはよう。")),
            sourceLang = LangCode.JA,
            targetLang = LangCode.EN,
            onlineConfig = disabledCfg,
            offline = offline,
            online = online,
            providerId = TranslatorRegistry.PROVIDER_AUTO,
            cache = sharedCache
        ).getOrThrow()
        assertEquals(2, offline.received.size)
        assertEquals("offline[ja->en]:おはよう。", enOutcome.translationsById["f3_r0"])

        // 4. 源语言变化：缓存严格隔离
        val autoOutcome = TranslatorRegistry.translateRegionsWithCache(
            items = listOf(TranslationItem("f4_r0", "おはよう。")),
            sourceLang = LangCode.AUTO,
            targetLang = LangCode.ZH_CN,
            onlineConfig = disabledCfg,
            offline = offline,
            online = online,
            providerId = TranslatorRegistry.PROVIDER_AUTO,
            cache = sharedCache
        ).getOrThrow()
        assertEquals(3, offline.received.size)
        assertEquals("offline[auto->zh-CN]:おはよう。", autoOutcome.translationsById["f4_r0"])

        // 5. 切换为已启用在线 API（相同语言对）：不复用离线缓存，按 regionId 归位乱序响应
        val enabledCfg = config()
        reply = Reply(
            200,
            openAiContentReply(
                JSONArray()
                    .put(JSONObject().put("id", "f1_r1").put("translation", "你要去哪里？"))
                    .put(JSONObject().put("id", "f1_r0").put("translation", "早上好。"))
                    .toString()
            )
        )
        val onlineOutcome = TranslatorRegistry.translateRegionsWithCache(
            items = items,
            sourceLang = LangCode.JA,
            targetLang = LangCode.ZH_CN,
            onlineConfig = enabledCfg,
            offline = offline,
            online = online,
            providerId = TranslatorRegistry.PROVIDER_AUTO,
            cache = sharedCache
        ).getOrThrow()
        assertEquals(1, requests.size)
        assertEquals(TranslatorRegistry.PROVIDER_ONLINE, onlineOutcome.engineId)
        assertEquals("在线 API · OpenAI 兼容接口", onlineOutcome.engineLabel)
        assertFalse(onlineOutcome.usedOfflineFallback)
        assertEquals(
            mapOf("f1_r0" to "早上好。", "f1_r1" to "你要去哪里？", "f1_r2" to "早上好。"),
            onlineOutcome.translationsById
        )

        // 6. 同一在线配置部分命中缓存：仅发送未命中的新区域 f5_r2
        reply = Reply(
            200,
            openAiContentReply(
                JSONArray()
                    .put(JSONObject().put("id", "f5_r2").put("translation", "回头见。"))
                    .toString()
            )
        )
        val partialOutcome = TranslatorRegistry.translateRegionsWithCache(
            items = listOf(
                TranslationItem("f5_r0", "おはよう。"),
                TranslationItem("f5_r1", "どこへ行くの？"),
                TranslationItem("f5_r2", "またね。")
            ),
            sourceLang = LangCode.JA,
            targetLang = LangCode.ZH_CN,
            onlineConfig = enabledCfg,
            offline = offline,
            online = online,
            providerId = TranslatorRegistry.PROVIDER_AUTO,
            cache = sharedCache
        ).getOrThrow()
        assertEquals(2, requests.size)
        assertEquals(listOf(TranslationItem("f5_r2", "またね。")), openAiInputItems(requests.last().body))
        assertEquals(
            mapOf("f5_r0" to "早上好。", "f5_r1" to "你要去哪里？", "f5_r2" to "回头见。"),
            partialOutcome.translationsById
        )

        // 7. 在线配置切换模型：缓存严格隔离
        reply = Reply(
            200,
            openAiContentReply(
                JSONArray()
                    .put(JSONObject().put("id", "f6_r0").put("translation", "早安（新模型）。"))
                    .toString()
            )
        )
        val otherModelOutcome = TranslatorRegistry.translateRegionsWithCache(
            items = listOf(TranslationItem("f6_r0", "おはよう。")),
            sourceLang = LangCode.JA,
            targetLang = LangCode.ZH_CN,
            onlineConfig = enabledCfg.copy(modelOrAppId = "other-model"),
            offline = offline,
            online = online,
            providerId = TranslatorRegistry.PROVIDER_AUTO,
            cache = sharedCache
        ).getOrThrow()
        assertEquals(3, requests.size)
        assertEquals("早安（新模型）。", otherModelOutcome.translationsById["f6_r0"])
    }

    @Test
    fun testCustomJson_itemsJsonPlaceholder_mapsOutOfOrderById() = runBlocking {
        val regionItems = listOf(
            TranslationItem("f1_r0", ocr.texts[0]),
            TranslationItem("f1_r1", ocr.texts[1]),
            TranslationItem("f1_r2", ocr.texts[2])
        )
        val custom = config(ApiProtocol.CUSTOM_JSON, "/custom-items").copy(
            authMode = AuthMode.CUSTOM_HEADER,
            requestBodyTemplate = """{"from":"{{source}}","to":"{{target}}","items":{{items_json}}}""",
            responseJsonPath = "translations"
        )
        assertTrue(online.isConfigured(custom))

        val outOfOrder = JSONArray()
            .put(JSONObject().put("id", "f1_r2").put("translation", translated[2]))
            .put(JSONObject().put("id", "f1_r0").put("translation", translated[0]))
            .put(JSONObject().put("id", "f1_r1").put("text", translated[1]))
        reply = Reply(200, JSONObject().put("translations", outOfOrder).toString())

        assertEquals(translated, online.translateBatch(ocr.copy(items = regionItems), custom).getOrThrow())
        val sent = requests.single()
        assertEquals("/custom-items", sent.path)
        val sentItems = sent.body.getJSONArray("items")
        assertEquals(3, sentItems.length())
        assertEquals("f1_r0", sentItems.getJSONObject(0).getString("id"))
        assertEquals(ocr.texts[0], sentItems.getJSONObject(0).getString("text"))

        reply = Reply(
            200,
            JSONObject().put(
                "translations",
                JSONArray().put(JSONObject().put("id", "item_0").put("translation", "你好，世界！"))
            ).toString()
        )
        assertEquals("你好，世界！", online.testConnection(custom.copy(enabled = false)).getOrThrow())
    }

    @Test
    fun testOpenAiAdjacentDialogueContextPrompt_preservesStrictRegionIdMapping() = runBlocking {
        val items = listOf(
            TranslationItem("f10_r0", "では"),
            TranslationItem("f10_r1", "それでも、先生が好まれている味なら"),
            TranslationItem("f10_r2", "心ばかり記憶しているつもりです")
        )
        val request = TranslationRequest(
            texts = items.map { it.text },
            sourceLang = LangCode.JA,
            targetLang = LangCode.ZH_CN,
            items = items
        )
        val shuffled = JSONArray()
            .put(JSONObject().put("id", "f10_r2").put("translation", "多少还是记在心里的"))
            .put(JSONObject().put("id", "f10_r0").put("translation", "那么"))
            .put(JSONObject().put("id", "f10_r1").put("translation", "不过，如果是老师喜欢的口味"))
        reply = Reply(200, openAiContentReply(shuffled.toString()))

        val result = online.translateBatch(request, config(path = "/v1/chat/completions")).getOrThrow()
        assertEquals(
            listOf("那么", "不过，如果是老师喜欢的口味", "多少还是记在心里的"),
            result
        )
        val systemContent = requests.single().body.getJSONArray("messages").getJSONObject(0).getString("content")
        assertTrue(systemContent.contains("sequential manga dialogue"))
        assertTrue(systemContent.contains("regionId"))
    }

    @Test
    fun testDelayedOnlineCallbackAndCacheHit_rejectedWhenPageVersionInvalidated() = runBlocking {
        val cache = TranslationMemoryCache()
        val offline = DynamicOfflineDouble()
        val cfg = config(path = "/v1/chat/completions")
        val items = listOf(
            TranslationItem("f20_r0", "おはよう。"),
            TranslationItem("f20_r1", "またね。")
        )
        reply = Reply(
            code = 200,
            body = openAiContentReply(
                JSONArray()
                    .put(JSONObject().put("id", "f20_r0").put("translation", "早上好。"))
                    .put(JSONObject().put("id", "f20_r1").put("translation", "再见。"))
                    .toString()
            ),
            delayMillis = 120L
        )

        // 1. 慢请求在途时页面版本失效，必须抛出 CancellationException 且不写入缓存
        val valid = AtomicBoolean(true)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                // 模拟请求已到达服务器期间，用户翻页导致版本作废
                valid.set(false)
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json; charset=utf-8")
                    .setBody(reply.body)
                    .setHeadersDelay(60L, TimeUnit.MILLISECONDS)
            }
        }
        var cancelled = false
        try {
            TranslatorRegistry.translateRegionsWithCache(
                items = items,
                sourceLang = LangCode.JA,
                targetLang = LangCode.ZH_CN,
                onlineConfig = cfg,
                offline = offline,
                online = online,
                providerId = TranslatorRegistry.PROVIDER_AUTO,
                cache = cache,
                isStillValid = { valid.get() }
            )
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue("过期迟到回调必须被版本校验拒绝", cancelled)

        // 2. 先正常写入缓存，随后在版本已失效状态下命中缓存也必须被拒绝
        val valid2 = AtomicBoolean(true)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json; charset=utf-8")
                    .setBody(reply.body)
        }
        val fresh = TranslatorRegistry.translateRegionsWithCache(
            items = items,
            sourceLang = LangCode.JA,
            targetLang = LangCode.ZH_CN,
            onlineConfig = cfg,
            offline = offline,
            online = online,
            providerId = TranslatorRegistry.PROVIDER_AUTO,
            cache = cache,
            isStillValid = { valid2.get() }
        ).getOrThrow()
        assertEquals("早上好。", fresh.translationsById["f20_r0"])

        var cacheCancelled = false
        try {
            TranslatorRegistry.translateRegionsWithCache(
                items = items,
                sourceLang = LangCode.JA,
                targetLang = LangCode.ZH_CN,
                onlineConfig = cfg,
                offline = offline,
                online = online,
                providerId = TranslatorRegistry.PROVIDER_AUTO,
                cache = cache,
                isStillValid = { false }
            )
        } catch (_: CancellationException) {
            cacheCancelled = true
        }
        assertTrue("版本失效时连缓存命中也必须拒绝提交", cacheCancelled)
    }

    @Test
    fun testOnlineAuthFailure401_fallsBackToOfflineWithExplicitLabelAndZeroKeyLeak() = runBlocking {
        val offline = DynamicOfflineDouble()
        val cfg = config(path = "/v1/chat/completions")
        reply = Reply(401, "Unauthorized Bearer $TEST_KEY $TEST_HEADER")

        val outcome = TranslatorRegistry.translateRegionsWithCache(
            items = listOf(TranslationItem("f30_r0", "おはよう。")),
            sourceLang = LangCode.JA,
            targetLang = LangCode.ZH_CN,
            onlineConfig = cfg,
            offline = offline,
            online = online,
            providerId = TranslatorRegistry.PROVIDER_AUTO,
            cache = TranslationMemoryCache()
        ).getOrThrow()

        assertTrue(outcome.usedOfflineFallback)
        assertEquals(TranslatorRegistry.PROVIDER_OFFLINE, outcome.engineId)
        assertTrue("引擎标识必须明确体现失败回退", outcome.engineLabel.contains("失败") && outcome.engineLabel.contains("回退"))
        assertFalse(outcome.engineLabel.contains(TEST_KEY))
        assertFalse(outcome.engineLabel.contains(TEST_HEADER))
        assertEquals("offline[ja->zh-CN]:おはよう。", outcome.translationsById["f30_r0"])
    }

    @Test
    fun testRegionTranslationCache_reportsAccurateCachedRegionIdsAndRawOutputs() = runBlocking {
        val cache = TranslationMemoryCache()
        val cfg = config()
        val offline = DynamicOfflineDouble()
        suspend fun translate(items: List<TranslationItem>) =
            TranslatorRegistry.translateRegionsWithCache(
                items, LangCode.JA, LangCode.ZH_CN, cfg, offline, online, cache = cache
            ).getOrThrow()

        reply = Reply(200, openAiReply(listOf("早上好。")))
        val first = translate(listOf(TranslationItem("initial", "おはよう。")))
        assertTrue(first.cachedRegionIds.isEmpty())
        assertEquals(mapOf("initial" to "早上好。"), first.rawTranslationsById)
        assertEquals(first.translationsById, first.rawTranslationsById)

        val fresh = TranslationItem("new", "またね。")
        reply = Reply(200, openAiReply(listOf("再见。")))
        val second = translate(listOf(
            TranslationItem("cached", "おはよう。"),
            fresh,
            TranslationItem("repeat", "おはよう。  "),
            TranslationItem("duplicate", fresh.text)
        ))
        assertEquals(2, requests.size)
        assertEquals(listOf(fresh), openAiInputItems(requests.last().body))
        assertEquals(setOf("cached", "repeat"), second.cachedRegionIds)
        val expected = mapOf(
            "cached" to "早上好。", "repeat" to "早上好。",
            "new" to "再见。", "duplicate" to "再见。"
        )
        assertEquals(expected, second.rawTranslationsById)
        assertEquals(expected, second.translationsById)
        assertTrue(offline.received.isEmpty())
    }

    @Test
    fun testCorrectedJapaneseAbComparison_mapsIdenticalInputOneToOneAcrossOfflineAndOnlineMock() = runBlocking {
        val items = listOf(
            TranslationItem("surprise", "なんでもない！急に虫が飛んできてびっくりしただけだから！"),
            TranslationItem("rest", "ちょうどいい、あっちのベンチでひと休みしよう")
        )
        val cfg = config()
        val offline = OfflineDouble(listOf("没事！突然飞来一只虫子，吓了我一跳！", "正好，去那边的长椅休息一下吧。"))
        suspend fun translate(provider: String) =
            TranslatorRegistry.translateRegionsWithCache(
                items, LangCode.JA, LangCode.ZH_CN, cfg, offline, online, providerId = provider
            ).getOrThrow()

        val local = translate(TranslatorRegistry.PROVIDER_OFFLINE)
        assertTrue(requests.isEmpty())
        val shuffled = JSONArray()
            .put(JSONObject().put("id", "rest").put("translation", "正好，我们去那边的长椅上歇会儿吧。"))
            .put(JSONObject().put("id", "surprise").put("translation", "没什么！只是突然飞来一只虫子，把我吓了一跳！"))
        reply = Reply(200, openAiContentReply(shuffled.toString()))
        val remote = translate(TranslatorRegistry.PROVIDER_ONLINE)

        val received = offline.received.single()
        assertEquals(items.map { it.text }, received.texts)
        assertEquals(items, received.items)
        assertEquals(received.items, openAiInputItems(requests.single().body))
        assertEquals("离线机翻 · Google ML Kit", local.engineLabel)
        assertEquals("在线 API · ${cfg.protocol.displayName.substringBefore('（')}", remote.engineLabel)
        assertFalse(remote.usedOfflineFallback)
        assertEquals(mapOf(
            "surprise" to "没事！突然飞来一只虫子，吓了我一跳！",
            "rest" to "正好，去那边的长椅休息一下吧。"
        ), local.translationsById)
        assertEquals(mapOf(
            "surprise" to "没什么！只是突然飞来一只虫子，把我吓了一跳！",
            "rest" to "正好，我们去那边的长椅上歇会儿吧。"
        ), remote.translationsById)
    }

    private fun config(protocol: ApiProtocol = ApiProtocol.OPENAI_COMPAT, path: String = "/translate") =
        TranslatorConfig(
            enabled = true,
            protocol = protocol,
            endpointUrl = server.url(path).toString(),
            apiKey = TEST_KEY,
            modelOrAppId = MODEL
        )

    private fun openAiReply(texts: List<String>): String =
        openAiContentReply(JSONArray(texts).toString())

    private fun openAiContentReply(content: String): String {
        val message = JSONObject().put("content", content)
        return JSONObject().put("choices", JSONArray().put(JSONObject().put("message", message))).toString()
    }

    private fun openAiInput(body: JSONObject): List<String> {
        val content = body.getJSONArray("messages").getJSONObject(1).getString("content")
        return JSONObject(content).getJSONArray("texts").strings()
    }

    private fun openAiInputItems(body: JSONObject): List<TranslationItem> {
        val content = body.getJSONArray("messages").getJSONObject(1).getString("content")
        val array = JSONObject(content).getJSONArray("items")
        return List(array.length()) { index ->
            val obj = array.getJSONObject(index)
            TranslationItem(obj.getString("id"), obj.getString("text"))
        }
    }

    private fun JSONArray.strings(): List<String> = List(length()) { getString(it) }

    private fun assertRedacted(error: Throwable) {
        assertNull("Underlying exceptions must not be exposed", error.cause)
        val stack = error.stackTraceToString()
        assertFalse(stack.contains(TEST_KEY))
        assertFalse(stack.contains(TEST_HEADER))
        assertFalse(stack.contains(ocr.texts.first()))
        assertFalse(stack.contains(translated.first()))
    }

    private class OfflineDouble(private val translations: List<String>) : TranslationEngine {
        override val id = TranslatorRegistry.PROVIDER_OFFLINE
        override val displayName = "Offline test double"
        override val description = "Captures the input batch"
        val received = mutableListOf<TranslationRequest>()

        override suspend fun translateBatch(
            request: TranslationRequest,
            config: TranslatorConfig
        ): Result<List<String>> {
            received += request
            return Result.success(translations)
        }
    }

    private class DynamicOfflineDouble : TranslationEngine {
        override val id = TranslatorRegistry.PROVIDER_OFFLINE
        override val displayName = "Dynamic offline test double"
        override val description = "Returns engine and language tagged outputs"
        val received = mutableListOf<TranslationRequest>()

        override suspend fun translateBatch(
            request: TranslationRequest,
            config: TranslatorConfig
        ): Result<List<String>> {
            received += request
            return Result.success(
                request.texts.map { "offline[${request.sourceLang.code}->${request.targetLang.code}]:$it" }
            )
        }
    }

    private companion object {
        const val TEST_KEY = "fake-key-loopback-only"
        const val TEST_HEADER = "Bearer synthetic-header-only"
        const val MODEL = "test-model"
    }
}
