package com.screentrans.app.translator

import com.screentrans.app.model.ApiProtocol
import com.screentrans.app.model.AuthMode
import com.screentrans.app.model.GlossaryInjectMode
import com.screentrans.app.model.LangCode
import com.screentrans.app.model.PixelBox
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
        TranslatorRegistry.clearTranslationHistory()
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
        assertTrue(messages.getJSONObject(0).getString("content").contains(config.systemPrompt))
        assertEquals("user", messages.getJSONObject(1).getString("role"))
        assertEquals(ocr.texts, openAiInput(sent.body))
        val input = lastUserPayloadJson(sent.body)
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
        assertEquals(listOf(TranslationItem("item_0", "Hello, world!")), openAiInputItems(requests.single().body))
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
        assertTrue(systemPrompt.contains("""{"translations":[{"id":"<regionId>","translation":"<translated text>"}]}"""))
        val userInput = lastUserPayloadJson(sent.body)
        assertEquals(ocr.sourceLang.code, userInput.getString("source"))
        assertEquals(ocr.targetLang.code, userInput.getString("target"))
        assertFalse(userInput.has("texts"))
        assertEquals(regionItems, openAiInputItems(sent.body))

        // 兼容纯字符串数组对象响应（含 regionId 契约优先使用 OBJECT_WITH_TRANSLATIONS_ARRAY）
        val wrapped = JSONObject().put(
            "translations",
            JSONArray()
                .put(JSONObject().put("id", "f1_r0").put("translation", translated[0]))
                .put(JSONObject().put("id", "f1_r1").put("translation", translated[1]))
                .put(JSONObject().put("id", "f1_r2").put("translation", translated[2]))
        )
        reply = Reply(200, openAiContentReply(wrapped.toString()))
        assertEquals(translated, online.translateBatch(regionRequest, cfg).getOrThrow())

        // 兼容 ID Map 对象响应（expected == 1）
        val singleItem = TranslationItem("f1_r0", ocr.texts[0])
        val singleReq = TranslationRequest(
            texts = listOf(singleItem.text),
            sourceLang = LangCode.JA,
            targetLang = LangCode.ZH_CN,
            items = listOf(singleItem)
        )
        reply = Reply(200, openAiContentReply(JSONObject().put("f1_r0", translated[0]).toString()))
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
        assertTrue(systemContent.contains("manga and screen dialogue"))
        assertTrue(systemContent.contains("<regionId>"))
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

    @Test
    fun testFetchModels_normalizesUrlsWithoutDuplicateV1_andDeduplicatesIds() = runBlocking {
        val modelsPayload = JSONObject().put(
            "data",
            JSONArray()
                .put(JSONObject().put("id", "gpt-4o-mini"))
                .put(JSONObject().put("id", "  "))
                .put(JSONObject().put("id", "deepseek-chat"))
                .put(JSONObject().put("id", "gpt-4o-mini"))
                .put(JSONObject().put("id", " deepseek-chat "))
                .put(JSONObject().put("id", 123))
                .put(JSONObject())
                .put(JSONObject().put("id", "qwen-plus"))
        ).toString()
        reply = Reply(200, modelsPayload)

        val cases = listOf(
            "/v1" to "/v1/models",
            "/v1/" to "/v1/models",
            "/v1/chat/completions" to "/v1/models",
            "/v1/completions" to "/v1/models",
            "/v1/responses" to "/v1/models",
            "/v1/models" to "/v1/models",
            "/" to "/v1/models",
            "/chat/completions" to "/models"
        )
        for ((inputPath, expectedPath) in cases) {
            requests.clear()
            val draft = config(path = inputPath).copy(enabled = false, modelOrAppId = "")
            val result = ApiTestClient.fetchModels(draft)
            assertTrue("Expected success for $inputPath: ${result.errorMessage}", result.success)
            assertEquals(200, result.httpStatus)
            assertTrue("Latency must be > 0", result.latencyMs > 0L)
            assertEquals(listOf("gpt-4o-mini", "deepseek-chat", "qwen-plus"), result.models)
            val sent = requests.single()
            assertEquals("GET", sent.method)
            assertEquals(expectedPath, sent.path)
            assertFalse("Must never duplicate /v1/v1/models", sent.path.contains("/v1/v1/models"))
            assertEquals("Bearer $TEST_KEY", sent.authorization)
        }

        // 非标准网关路径：拒绝瞎猜，给出明确提示
        requests.clear()
        val nonStandard = config(path = "/custom-gateway/infer").copy(enabled = false, modelOrAppId = "")
        val nonStandardResult = ApiTestClient.fetchModels(nonStandard)
        assertFalse(nonStandardResult.success)
        assertEquals(ApiTestErrorCategory.INVALID_CONFIG, nonStandardResult.errorCategory)
        assertTrue(requests.isEmpty())

        // 非 OpenAI 协议：不误伤 DeepL / Custom JSON 配置
        val deepLModels = ApiTestClient.fetchModels(config(ApiProtocol.DEEPL, "/v2/translate"))
        assertFalse(deepLModels.success)
        assertEquals(ApiTestErrorCategory.INVALID_CONFIG, deepLModels.errorCategory)
        val customModels = ApiTestClient.fetchModels(config(ApiProtocol.CUSTOM_JSON, "/custom"))
        assertFalse(customModels.success)
        assertEquals(ApiTestErrorCategory.INVALID_CONFIG, customModels.errorCategory)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun testFetchModels404_categorizesNotFound_andManualModelTestStillSucceeds() = runBlocking {
        // 1. /v1/models 返回 404
        reply = Reply(404, "Not found for key $TEST_KEY $TEST_HEADER")
        val modelsDraft = config(path = "/v1").copy(enabled = false, modelOrAppId = "")
        val modelsResult = ApiTestClient.fetchModels(modelsDraft)
        assertFalse(modelsResult.success)
        assertEquals(ApiTestErrorCategory.NOT_FOUND_404, modelsResult.errorCategory)
        assertEquals(404, modelsResult.httpStatus)
        assertTrue(modelsResult.latencyMs > 0L)
        assertFalse(modelsResult.errorMessage.orEmpty().contains(TEST_KEY))
        assertFalse(modelsResult.errorMessage.orEmpty().contains(TEST_HEADER))
        assertEquals("/v1/models", requests.single().path)

        // 2. 用户仍可手填模型并通过未保存 Base URL (/v1) 真实试译成功
        requests.clear()
        reply = Reply(
            200,
            JSONObject()
                .put("model", "manual-model-v1")
                .put(
                    "choices",
                    JSONArray().put(
                        JSONObject().put(
                            "message",
                            JSONObject().put("content", JSONArray(listOf("图书馆九点开门。")).toString())
                        )
                    )
                )
                .toString()
        )
        val manualDraft = config(path = "/v1").copy(enabled = false, modelOrAppId = "manual-model-v1")
        val testResult = ApiTestClient.testTranslate(manualDraft)
        assertTrue("Expected manual test success: ${testResult.errorMessage}", testResult.success)
        assertEquals(200, testResult.httpStatus)
        assertTrue(testResult.latencyMs > 0L)
        assertEquals(ApiTestClient.DEFAULT_TEST_SAMPLE_TEXT, testResult.sampleText)
        assertEquals("manual-model-v1", testResult.requestedModel)
        assertEquals("manual-model-v1", testResult.responseModel)
        assertEquals("manual-model-v1", testResult.responseModelLabel)
        assertFalse(testResult.hasModelMismatch)
        assertEquals("图书馆九点开门。", testResult.translatedText)
        val sent = requests.single()
        assertEquals("POST", sent.method)
        assertEquals("/v1/chat/completions", sent.path)
        assertEquals(listOf(TranslationItem("item_0", "The library opens at nine.")), openAiInputItems(sent.body))
    }

    @Test
    fun testRealTestTranslate_200WithEmptyContentOrBlankBody_failsWithoutOfflineFallback() = runBlocking {
        val draft = config(path = "/v1/chat/completions").copy(enabled = false)

        // 1. HTTP 200 但 choices[0].message.content 为空字符串，且服务端返回了 model
        reply = Reply(
            200,
            JSONObject()
                .put("model", MODEL)
                .put(
                    "choices",
                    JSONArray().put(JSONObject().put("message", JSONObject().put("content", "")))
                )
                .toString()
        )
        val emptyContent = ApiTestClient.testTranslate(draft)
        assertFalse(emptyContent.success)
        assertEquals(ApiTestErrorCategory.PARSE_OR_EMPTY_RESPONSE, emptyContent.errorCategory)
        assertEquals(200, emptyContent.httpStatus)
        assertEquals(MODEL, emptyContent.responseModel)
        assertNull(emptyContent.translatedText)
        assertTrue(emptyContent.latencyMs > 0L)

        // 2. HTTP 200 但译文数组内为空白字符串
        reply = Reply(
            200,
            JSONObject()
                .put("model", MODEL)
                .put(
                    "choices",
                    JSONArray().put(
                        JSONObject().put(
                            "message",
                            JSONObject().put("content", JSONArray(listOf("   ")).toString())
                        )
                    )
                )
                .toString()
        )
        val blankArrayItem = ApiTestClient.testTranslate(draft)
        assertFalse(blankArrayItem.success)
        assertEquals(ApiTestErrorCategory.PARSE_OR_EMPTY_RESPONSE, blankArrayItem.errorCategory)
        assertEquals(200, blankArrayItem.httpStatus)
        assertEquals(MODEL, blankArrayItem.responseModel)
        assertNull(blankArrayItem.translatedText)

        // 3. HTTP 200 但响应体完全为空
        reply = Reply(200, "  \n ")
        val blankBody = ApiTestClient.testTranslate(draft)
        assertFalse(blankBody.success)
        assertEquals(ApiTestErrorCategory.PARSE_OR_EMPTY_RESPONSE, blankBody.errorCategory)
        assertEquals(200, blankBody.httpStatus)
        assertNull(blankBody.responseModel)
        assertEquals(ApiTestResult.SERVER_MODEL_NOT_RETURNED, blankBody.responseModelLabel)
    }

    @Test
    fun testRealTestTranslate_missingResponseModel_displaysServerNotReturned() = runBlocking {
        val draft = config(path = "/v1/chat/completions").copy(enabled = false)

        val variants = listOf(
            // 缺失 model 字段
            JSONObject().put(
                "choices",
                JSONArray().put(
                    JSONObject().put("message", JSONObject().put("content", "[\"图书馆九点开门。\"]"))
                )
            ),
            // model 为 null
            JSONObject().put("model", JSONObject.NULL).put(
                "choices",
                JSONArray().put(
                    JSONObject().put("message", JSONObject().put("content", "[\"图书馆九点开门。\"]"))
                )
            ),
            // model 为空白字符串
            JSONObject().put("model", "   ").put(
                "choices",
                JSONArray().put(
                    JSONObject().put("message", JSONObject().put("content", "[\"图书馆九点开门。\"]"))
                )
            ),
            // model 非字符串
            JSONObject().put("model", 42).put(
                "choices",
                JSONArray().put(
                    JSONObject().put("message", JSONObject().put("content", "[\"图书馆九点开门。\"]"))
                )
            )
        )

        for (body in variants) {
            reply = Reply(200, body.toString())
            val result = ApiTestClient.testTranslate(draft)
            assertTrue(result.success)
            assertEquals(MODEL, result.requestedModel)
            assertNull("缺失或非法 model 不得用请求值冒充", result.responseModel)
            assertEquals("服务端未返回", result.responseModelLabel)
            assertFalse(result.hasModelMismatch)
            assertNull(result.modelMismatchNotice)
        }
    }

    @Test
    fun testRealTestTranslate_mismatchedResponseModel_preservesBothAndShowsAliasNotice() = runBlocking {
        val draft = config(path = "/v1/chat/completions").copy(
            enabled = false,
            modelOrAppId = "gpt-4o-mini"
        )
        reply = Reply(
            200,
            JSONObject()
                .put("model", "gpt-4o-mini-2024-07-18")
                .put(
                    "choices",
                    JSONArray().put(
                        JSONObject().put("message", JSONObject().put("content", "[\"图书馆九点开门。\"]"))
                    )
                )
                .toString()
        )

        val result = ApiTestClient.testTranslate(draft)
        assertTrue(result.success)
        assertEquals("gpt-4o-mini", result.requestedModel)
        assertEquals("gpt-4o-mini-2024-07-18", result.responseModel)
        assertEquals("gpt-4o-mini-2024-07-18", result.responseModelLabel)
        assertTrue(result.hasModelMismatch)
        val notice = result.modelMismatchNotice.orEmpty()
        assertTrue(notice.contains("gpt-4o-mini"))
        assertTrue(notice.contains("gpt-4o-mini-2024-07-18"))
        assertTrue(notice.contains("别名") || notice.contains("网关"))
        assertTrue(notice.contains("未独立验证"))
    }

    @Test
    fun testRealTestTranslate_errorCategoriesAndTimeout_redactApiKey() = runBlocking {
        val statusCases = listOf(
            401 to ApiTestErrorCategory.AUTH_401,
            403 to ApiTestErrorCategory.PERMISSION_403,
            404 to ApiTestErrorCategory.NOT_FOUND_404,
            429 to ApiTestErrorCategory.RATE_LIMIT_OR_QUOTA_429
        )
        for ((code, expectedCategory) in statusCases) {
            reply = Reply(code, "error Bearer $TEST_KEY custom=$TEST_HEADER sample=The library opens at nine.")
            val draft = config(path = "/v1/chat/completions").copy(
                enabled = false,
                extraHeaders = mapOf("X-API-Key" to TEST_KEY, "Authorization" to TEST_HEADER)
            )
            val result = ApiTestClient.testTranslate(draft)
            assertFalse(result.success)
            assertEquals(expectedCategory, result.errorCategory)
            assertEquals(code, result.httpStatus)
            assertTrue(result.latencyMs > 0L)
            assertFalse("API key leaked for HTTP $code", result.errorMessage.orEmpty().contains(TEST_KEY))
            assertFalse("Auth header leaked for HTTP $code", result.errorMessage.orEmpty().contains(TEST_HEADER))
        }

        // 超时
        reply = Reply(200, openAiReply(listOf("图书馆九点开门。")), delayMillis = 3_000L)
        val timeoutDraft = config(path = "/v1/chat/completions").copy(
            enabled = false,
            timeoutMillis = 2_000L
        )
        val timeoutResult = ApiTestClient.testTranslate(timeoutDraft)
        assertFalse(timeoutResult.success)
        assertEquals(ApiTestErrorCategory.TIMEOUT_OR_NETWORK, timeoutResult.errorCategory)
        assertNull(timeoutResult.httpStatus)
        assertTrue(timeoutResult.latencyMs > 0L)
        assertFalse(timeoutResult.errorMessage.orEmpty().contains(TEST_KEY))
    }

    @Test
    fun testCrossOriginRedirect_doesNotForwardAuthorizationOrCustomAuthHeaders() = runBlocking {
        val targetServer = MockWebServer()
        targetServer.start()
        try {
            val targetUrl = targetServer.url("/steal").toString()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse()
                        .setResponseCode(302)
                        .setHeader("Location", targetUrl)
                        .setBody("redirecting $TEST_KEY")
            }

            val draft = config(path = "/v1/chat/completions").copy(
                enabled = false,
                extraHeaders = mapOf("X-API-Key" to TEST_KEY)
            )
            val testResult = ApiTestClient.testTranslate(draft)
            assertFalse(testResult.success)
            assertEquals(302, testResult.httpStatus)
            assertEquals(ApiTestErrorCategory.HTTP_ERROR, testResult.errorCategory)
            assertFalse(testResult.errorMessage.orEmpty().contains(TEST_KEY))
            assertFalse(testResult.errorMessage.orEmpty().contains(targetUrl))
            assertEquals(0, targetServer.requestCount)

            val modelsResult = ApiTestClient.fetchModels(draft)
            assertFalse(modelsResult.success)
            assertEquals(302, modelsResult.httpStatus)
            assertEquals(ApiTestErrorCategory.HTTP_ERROR, modelsResult.errorCategory)
            assertFalse(modelsResult.errorMessage.orEmpty().contains(TEST_KEY))
            assertFalse(modelsResult.errorMessage.orEmpty().contains(targetUrl))
            assertEquals(0, targetServer.requestCount)
        } finally {
            targetServer.shutdown()
        }
    }

    @Test
    fun testFetchModelsAndTestTranslate_doNotMutateSavedConfigOrActiveEngine() = runBlocking {
        val savedOfflineConfig = config(path = "/v1/chat/completions").copy(enabled = false)
        val offline = OfflineDouble(listOf("离线译文"))
        reply = Reply(
            200,
            JSONObject()
                .put("model", "draft-model")
                .put("data", JSONArray().put(JSONObject().put("id", "draft-model")))
                .put(
                    "choices",
                    JSONArray().put(
                        JSONObject().put("message", JSONObject().put("content", "[\"在线测试译文\"]"))
                    )
                )
                .toString()
        )

        val draftConfig = savedOfflineConfig.copy(
            enabled = true,
            modelOrAppId = "draft-model"
        )
        assertTrue(ApiTestClient.fetchModels(draftConfig).success)
        assertTrue(ApiTestClient.testTranslate(draftConfig).success)
        assertEquals(2, requests.size)

        // 原始已保存配置仍保持关闭状态，正式路由依然走离线引擎，且不发新请求
        assertFalse(savedOfflineConfig.enabled)
        assertEquals(MODEL, savedOfflineConfig.modelOrAppId)
        val activeOutcome = TranslatorRegistry.translateWithCacheAndMeta(
            request = TranslationRequest(listOf("Hello"), LangCode.EN, LangCode.ZH_CN),
            onlineConfig = savedOfflineConfig,
            offline = offline,
            online = online,
            providerId = TranslatorRegistry.PROVIDER_AUTO
        ).getOrThrow()
        assertEquals(TranslatorRegistry.PROVIDER_OFFLINE, activeOutcome.engineId)
        assertTrue(activeOutcome.usedOfflineFallback)
        assertEquals(listOf("离线译文"), activeOutcome.translations)
        assertEquals(2, requests.size)
    }

    @Test
    fun testSlidingHistoryWireOrder_andContractObjectRealignsOutOfOrderIds() = runBlocking {
        val history = SlidingTranslationHistory()
        val cache = TranslationMemoryCache()
        val offline = DynamicOfflineDouble()
        val cfg = config(path = "/v1/chat/completions").copy(
            historyContextEnabled = true,
            historyMaxPages = 3,
            structuredJsonOutput = true
        )

        val page1 = listOf(
            TranslationItem("p1_r0", "ユミ、待って！"),
            TranslationItem("p1_r1", "今行くよ。")
        )
        reply = Reply(
            200,
            openAiContentReply(
                JSONObject().put(
                    "translations",
                    JSONArray()
                        .put(JSONObject().put("id", "p1_r1").put("translation", "我现在就来。"))
                        .put(JSONObject().put("id", "p1_r0").put("translation", "由美，等等！"))
                ).toString()
            )
        )
        val out1 = TranslatorRegistry.translateRegionsWithCache(
            items = page1,
            sourceLang = LangCode.JA,
            targetLang = LangCode.ZH_CN,
            onlineConfig = cfg,
            offline = offline,
            online = online,
            cache = cache,
            pageSignature = "page-1",
            history = history
        ).getOrThrow()
        assertEquals(mapOf("p1_r0" to "由美，等等！", "p1_r1" to "我现在就来。"), out1.translationsById)
        assertEquals(0, out1.historyPagesUsed)
        assertEquals(1, history.size())

        val req1Messages = requests.last().body.getJSONArray("messages")
        assertEquals(2, req1Messages.length())
        assertEquals("system", req1Messages.getJSONObject(0).getString("role"))
        assertEquals("user", req1Messages.getJSONObject(1).getString("role"))
        assertEquals("json_object", requests.last().body.getJSONObject("response_format").getString("type"))

        val page2 = listOf(
            TranslationItem("p2_r0", "大丈夫？"),
            TranslationItem("p2_r1", "うん、ありがとう。")
        )
        reply = Reply(
            200,
            openAiContentReply(
                JSONObject().put(
                    "translations",
                    JSONArray()
                        .put(JSONObject().put("id", "p2_r1").put("translation", "嗯，谢谢。"))
                        .put(JSONObject().put("id", "p2_r0").put("translation", "你没事吧？"))
                ).toString()
            )
        )
        val out2 = TranslatorRegistry.translateRegionsWithCache(
            items = page2,
            sourceLang = LangCode.JA,
            targetLang = LangCode.ZH_CN,
            onlineConfig = cfg,
            offline = offline,
            online = online,
            cache = cache,
            pageSignature = "page-2",
            history = history
        ).getOrThrow()
        assertEquals(mapOf("p2_r0" to "你没事吧？", "p2_r1" to "嗯，谢谢。"), out2.translationsById)
        assertEquals(1, out2.historyPagesUsed)

        // [system, user(page1), assistant(page1), user(page2)]
        val req2Messages = requests.last().body.getJSONArray("messages")
        assertEquals(4, req2Messages.length())
        assertEquals("system", req2Messages.getJSONObject(0).getString("role"))
        assertEquals("user", req2Messages.getJSONObject(1).getString("role"))
        assertEquals("assistant", req2Messages.getJSONObject(2).getString("role"))
        assertEquals("user", req2Messages.getJSONObject(3).getString("role"))
        assertTrue(req2Messages.getJSONObject(1).getString("content").contains("p1_r0"))
        assertTrue(req2Messages.getJSONObject(2).getString("content").contains("由美，等等！"))
        assertEquals(page2, openAiInputItems(requests.last().body))
    }

    @Test
    fun testGlossaryInjection_matchingOnlyInVolatileUser_vsFullInSystemPrefixBeforeHistory() = runBlocking {
        val rawGlossary = "ユミ->由美 # 主角\nハナ->花奈 # 配角"
        val page1 = listOf(TranslationItem("g1_r0", "ユミおはよう"))
        val page2 = listOf(TranslationItem("g2_r0", "ユミ、大丈夫？"))
        val offline = DynamicOfflineDouble()

        // 1. MATCHING_ONLY: 仅注入本页命中的词条到易变最后一条 user 消息，不含未命中的「ハナ」
        val matchingHistory = SlidingTranslationHistory()
        val matchingCfg = config(path = "/v1/chat/completions").copy(
            glossaryMode = GlossaryInjectMode.MATCHING_ONLY,
            glossaryRawText = rawGlossary
        )
        reply = Reply(
            200,
            openAiContentReply(
                JSONObject().put(
                    "translations",
                    JSONArray().put(JSONObject().put("id", "g1_r0").put("translation", "由美早上好"))
                ).toString()
            )
        )
        val matchingOut = TranslatorRegistry.translateRegionsWithCache(
            items = page1,
            sourceLang = LangCode.JA,
            targetLang = LangCode.ZH_CN,
            onlineConfig = matchingCfg,
            offline = offline,
            online = online,
            cache = TranslationMemoryCache(),
            pageSignature = "gp-1",
            history = matchingHistory
        ).getOrThrow()
        assertEquals(1, matchingOut.matchedGlossaryCount)
        val matchingMessages = requests.last().body.getJSONArray("messages")
        assertEquals(2, matchingMessages.length())
        assertFalse(matchingMessages.getJSONObject(0).getString("content").contains("ハナ"))
        val matchingUser = matchingMessages.getJSONObject(1).getString("content")
        assertTrue(matchingUser.contains("GLOSSARY:"))
        assertTrue(matchingUser.contains("ユミ -> 由美"))
        assertFalse(matchingUser.contains("ハナ"))

        // 2. FULL: 全表作为 system 消息放在历史 user/assistant 对之前，便于 Prompt Cache 复用
        val fullHistory = SlidingTranslationHistory()
        val fullCfg = config(path = "/v1/chat/completions").copy(
            glossaryMode = GlossaryInjectMode.FULL,
            glossaryRawText = rawGlossary
        )
        fullHistory.recordPage(
            langPairKey = "ja->zh-CN",
            pageSignature = "gp-prev",
            items = page1,
            translationsById = mapOf("g1_r0" to "由美早上好")
        )
        reply = Reply(
            200,
            openAiContentReply(
                JSONObject().put(
                    "translations",
                    JSONArray().put(JSONObject().put("id", "g2_r0").put("translation", "由美，没事吧？"))
                ).toString()
            )
        )
        val fullOut = TranslatorRegistry.translateRegionsWithCache(
            items = page2,
            sourceLang = LangCode.JA,
            targetLang = LangCode.ZH_CN,
            onlineConfig = fullCfg,
            offline = offline,
            online = online,
            cache = TranslationMemoryCache(),
            pageSignature = "gp-2",
            history = fullHistory
        ).getOrThrow()
        assertEquals(2, fullOut.matchedGlossaryCount)
        val fullMessages = requests.last().body.getJSONArray("messages")
        // [system(contract), system(full glossary), user(prev), assistant(prev), user(current)]
        assertEquals(5, fullMessages.length())
        assertEquals("system", fullMessages.getJSONObject(0).getString("role"))
        assertEquals("system", fullMessages.getJSONObject(1).getString("role"))
        val fullGlossarySystem = fullMessages.getJSONObject(1).getString("content")
        assertTrue(fullGlossarySystem.contains("ユミ -> 由美"))
        assertTrue(fullGlossarySystem.contains("ハナ -> 花奈"))
        assertEquals("user", fullMessages.getJSONObject(2).getString("role"))
        assertEquals("assistant", fullMessages.getJSONObject(3).getString("role"))
        assertEquals("user", fullMessages.getJSONObject(4).getString("role"))
        assertFalse(fullMessages.getJSONObject(4).getString("content").contains("GLOSSARY:"))
    }

    @Test
    fun testStructuredResponseFormat400_retriesWithoutResponseFormatAndSucceeds() = runBlocking {
        val items = listOf(TranslationItem("rf_0", "おはよう。"))
        val req = TranslationRequest(items.map { it.text }, LangCode.JA, LangCode.ZH_CN, items = items)
        var attempt = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = JSONObject(request.body.readUtf8())
                requests.add(
                    CapturedRequest(
                        method = request.method.orEmpty(),
                        path = request.path.orEmpty(),
                        authorization = request.getHeader("Authorization"),
                        customAuth = request.getHeader("X-API-Key"),
                        extraHeader = request.getHeader("X-Test-Option"),
                        body = body
                    )
                )
                attempt++
                return if (attempt == 1) {
                    MockResponse()
                        .setResponseCode(400)
                        .setHeader("Content-Type", "application/json; charset=utf-8")
                        .setBody("""{"error":{"message":"response_format json_object is not supported"}}""")
                } else {
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json; charset=utf-8")
                        .setBody(
                            openAiContentReply(
                                JSONObject().put(
                                    "translations",
                                    JSONArray().put(JSONObject().put("id", "rf_0").put("translation", "早上好。"))
                                ).toString()
                            )
                        )
                }
            }
        }

        val cfg = config(path = "/v1/chat/completions").copy(structuredJsonOutput = true)
        assertEquals(listOf("早上好。"), online.translateBatch(req, cfg).getOrThrow())
        assertEquals(2, requests.size)
        val reqList = requests.toList()
        assertTrue(reqList[0].body.has("response_format"))
        assertFalse(reqList[1].body.has("response_format"))
    }

    @Test
    fun testContextLengthOverflow400_dropsHistoryAndRetriesCleanly() = runBlocking {
        val history = SlidingTranslationHistory()
        val prevItems = listOf(TranslationItem("h1_0", "前のページ"))
        history.recordPage("ja->zh-CN", "prev", prevItems, mapOf("h1_0" to "上一页"))

        val items = listOf(TranslationItem("c1_0", "次のページ"))
        var attempt = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = JSONObject(request.body.readUtf8())
                requests.add(
                    CapturedRequest(
                        method = request.method.orEmpty(),
                        path = request.path.orEmpty(),
                        authorization = request.getHeader("Authorization"),
                        customAuth = request.getHeader("X-API-Key"),
                        extraHeader = request.getHeader("X-Test-Option"),
                        body = body
                    )
                )
                attempt++
                return if (attempt == 1) {
                    MockResponse()
                        .setResponseCode(400)
                        .setHeader("Content-Type", "application/json; charset=utf-8")
                        .setBody("""{"error":{"message":"This model's maximum context length is exceeded"}}""")
                } else {
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json; charset=utf-8")
                        .setBody(
                            openAiContentReply(
                                JSONObject().put(
                                    "translations",
                                    JSONArray().put(JSONObject().put("id", "c1_0").put("translation", "下一页"))
                                ).toString()
                            )
                        )
                }
            }
        }

        val cfg = config(path = "/v1/chat/completions").copy(
            historyContextEnabled = true,
            historyMaxPages = 3
        )
        val out = TranslatorRegistry.translateRegionsWithCache(
            items = items,
            sourceLang = LangCode.JA,
            targetLang = LangCode.ZH_CN,
            onlineConfig = cfg,
            offline = DynamicOfflineDouble(),
            online = online,
            cache = TranslationMemoryCache(),
            pageSignature = "curr",
            history = history
        ).getOrThrow()

        assertEquals(mapOf("c1_0" to "下一页"), out.translationsById)
        assertEquals(2, requests.size)
        val reqList = requests.toList()
        assertEquals(4, reqList[0].body.getJSONArray("messages").length())
        assertEquals(2, reqList[1].body.getJSONArray("messages").length())
    }

    @Test
    fun testVisionContext_optInOnly_fallback400ToText_andApiTestNeverSendsImage() = runBlocking {
        val fakeDataUrl = "data:image/jpeg;base64,/9j/4AAQSkZJRgABAQAAAQABAAD/"
        val items = listOf(TranslationItem("v1_0", "おはよう。"))
        val history = SlidingTranslationHistory()
        history.recordPage(
            "ja->zh-CN",
            "v-prev",
            listOf(TranslationItem("vp_0", "前のセリフ")),
            mapOf("vp_0" to "前一句台词")
        )
        reply = Reply(
            200,
            openAiContentReply(
                JSONObject().put(
                    "translations",
                    JSONArray().put(JSONObject().put("id", "v1_0").put("translation", "早上好。"))
                ).toString()
            )
        )

        // 1. 默认 visionContextEnabled = false：即使传入 dataUrl 也绝不上送 image_url
        val optOutCfg = config(path = "/v1/chat/completions").copy(visionContextEnabled = false)
        val optOut = TranslatorRegistry.translateRegionsWithCache(
            items = items,
            sourceLang = LangCode.JA,
            targetLang = LangCode.ZH_CN,
            onlineConfig = optOutCfg,
            offline = DynamicOfflineDouble(),
            online = online,
            cache = TranslationMemoryCache(),
            pageSignature = "v-optout",
            visionImageDataUrl = fakeDataUrl,
            history = history
        ).getOrThrow()
        assertFalse(optOut.usedVisionContext)
        assertFalse(requests.last().body.toString().contains("image_url"))

        // 2. visionContextEnabled = true：仅最后一条 user 消息携带 image_url，历史绝不带图
        requests.clear()
        val optInCfg = config(path = "/v1/chat/completions").copy(visionContextEnabled = true)
        val optIn = TranslatorRegistry.translateRegionsWithCache(
            items = items,
            sourceLang = LangCode.JA,
            targetLang = LangCode.ZH_CN,
            onlineConfig = optInCfg,
            offline = DynamicOfflineDouble(),
            online = online,
            cache = TranslationMemoryCache(),
            pageSignature = "v-optin",
            visionImageDataUrl = fakeDataUrl,
            history = history
        ).getOrThrow()
        assertTrue(optIn.usedVisionContext)
        val optInMessages = requests.single().body.getJSONArray("messages")
        for (i in 0 until optInMessages.length() - 1) {
            assertFalse("History message $i must never contain image_url", optInMessages.getJSONObject(i).toString().contains("image_url"))
        }
        val lastContent = optInMessages.getJSONObject(optInMessages.length() - 1).getJSONArray("content")
        assertEquals("text", lastContent.getJSONObject(0).getString("type"))
        assertEquals("image_url", lastContent.getJSONObject(1).getString("type"))
        assertEquals(fakeDataUrl, lastContent.getJSONObject(1).getJSONObject("image_url").getString("url"))

        // 3. 服务端返回 400 不支持视觉输入时，自动降级为纯文本重试一次并成功
        requests.clear()
        var attempt = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = JSONObject(request.body.readUtf8())
                requests.add(
                    CapturedRequest(
                        method = request.method.orEmpty(),
                        path = request.path.orEmpty(),
                        authorization = request.getHeader("Authorization"),
                        customAuth = request.getHeader("X-API-Key"),
                        extraHeader = request.getHeader("X-Test-Option"),
                        body = body
                    )
                )
                attempt++
                return if (attempt == 1) {
                    MockResponse()
                        .setResponseCode(400)
                        .setHeader("Content-Type", "application/json; charset=utf-8")
                        .setBody("""{"error":{"message":"This model does not support image input"}}""")
                } else {
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json; charset=utf-8")
                        .setBody(
                            openAiContentReply(
                                JSONObject().put(
                                    "translations",
                                    JSONArray().put(JSONObject().put("id", "v1_0").put("translation", "早上好（纯文本降级）。"))
                                ).toString()
                            )
                        )
                }
            }
        }
        val fallbackOut = TranslatorRegistry.translateRegionsWithCache(
            items = items,
            sourceLang = LangCode.JA,
            targetLang = LangCode.ZH_CN,
            onlineConfig = optInCfg,
            offline = DynamicOfflineDouble(),
            online = online,
            cache = TranslationMemoryCache(),
            pageSignature = "v-fallback",
            visionImageDataUrl = fakeDataUrl,
            history = history
        ).getOrThrow()
        assertEquals("早上好（纯文本降级）。", fallbackOut.translationsById["v1_0"])
        assertEquals(2, requests.size)
        val fbList = requests.toList()
        assertTrue(fbList[0].body.toString().contains("image_url"))
        assertFalse(fbList[1].body.toString().contains("image_url"))

        // 4. ApiTestClient.testTranslate 即使草稿开启 visionContextEnabled 也绝不发送 image_url
        requests.clear()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests.add(
                    CapturedRequest(
                        method = request.method.orEmpty(),
                        path = request.path.orEmpty(),
                        authorization = request.getHeader("Authorization"),
                        customAuth = request.getHeader("X-API-Key"),
                        extraHeader = request.getHeader("X-Test-Option"),
                        body = JSONObject(request.body.readUtf8())
                    )
                )
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json; charset=utf-8")
                    .setBody(openAiContentReply("""{"translations":["图书馆九点开门。"]}"""))
            }
        }
        val testResult = ApiTestClient.testTranslate(optInCfg.copy(enabled = false, visionContextEnabled = true))
        assertTrue(testResult.success)
        assertFalse(requests.single().body.toString().contains("image_url"))
    }

    @Test
    fun testProductionParseRetry_retriesOnceOnDuplicateIdAndSucceeds() = runBlocking {
        val items = listOf(
            TranslationItem("pr_0", "おはよう。"),
            TranslationItem("pr_1", "またね。")
        )
        val req = TranslationRequest(items.map { it.text }, LangCode.JA, LangCode.ZH_CN, items = items)
        var attempt = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests.add(
                    CapturedRequest(
                        method = request.method.orEmpty(),
                        path = request.path.orEmpty(),
                        authorization = request.getHeader("Authorization"),
                        customAuth = request.getHeader("X-API-Key"),
                        extraHeader = request.getHeader("X-Test-Option"),
                        body = JSONObject(request.body.readUtf8())
                    )
                )
                attempt++
                val content = if (attempt == 1) {
                    JSONObject().put(
                        "translations",
                        JSONArray()
                            .put(JSONObject().put("id", "pr_0").put("translation", "早上好。"))
                            .put(JSONObject().put("id", "pr_0").put("translation", "重复ID。"))
                    ).toString()
                } else {
                    JSONObject().put(
                        "translations",
                        JSONArray()
                            .put(JSONObject().put("id", "pr_1").put("translation", "再见。"))
                            .put(JSONObject().put("id", "pr_0").put("translation", "早上好。"))
                    ).toString()
                }
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json; charset=utf-8")
                    .setBody(openAiContentReply(content))
            }
        }

        val productionTranslator = ConfigurableApiTranslator(defaultParseRetries = 1)
        val result = productionTranslator.translateBatch(req, config(path = "/v1/chat/completions")).getOrThrow()
        assertEquals(listOf("早上好。", "再见。"), result)
        assertEquals(2, requests.size)
    }

    @Test
    fun testVisionContextEncoder_computeCropAndScale_strictlyCropsChromeAndCapsLongSide() {
        // 1080x2400 手机屏幕，顶部 280px 为状态栏 + 浏览器地址栏，底部 140px 为导航栏
        val readingBounds = PixelBox(left = 0, top = 280, right = 1080, bottom = 2260)
        val plan = VisionContextEncoder.computeCropAndScale(1080, 2400, readingBounds)
        assertEquals(readingBounds, plan.cropBox)
        assertTrue(plan.cropBox.top >= 280)
        assertTrue(plan.cropBox.bottom <= 2260)
        assertEquals(1280, maxOf(plan.targetWidth, plan.targetHeight))
        assertTrue(plan.targetWidth <= 1280 && plan.targetHeight <= 1280)
        val expectedW = kotlin.math.round(1080.0 * (1280.0 / 1980.0)).toInt()
        assertEquals(expectedW, plan.targetWidth)
        assertEquals(1280, plan.targetHeight)

        // 横屏裁剪：越界 readingBounds 严格夹紧到帧边界
        val wideBounds = PixelBox(left = -40, top = 120, right = 2600, bottom = 1000)
        val widePlan = VisionContextEncoder.computeCropAndScale(2400, 1080, wideBounds)
        assertEquals(PixelBox(0, 120, 2400, 1000), widePlan.cropBox)
        assertEquals(1280, widePlan.targetWidth)
        assertTrue(widePlan.targetHeight <= 1280)

        // 小图不放大
        val smallPlan = VisionContextEncoder.computeCropAndScale(600, 800, PixelBox(20, 50, 580, 750))
        assertEquals(560, smallPlan.targetWidth)
        assertEquals(700, smallPlan.targetHeight)

        // 完全不相交的 readingBounds 拒绝输出，绝不退回全屏泄露地址栏
        val disjointPlan = VisionContextEncoder.computeCropAndScale(1080, 2400, PixelBox(0, 2500, 1080, 2800))
        assertTrue(disjointPlan.cropBox.isEmpty)
        assertEquals(0, disjointPlan.targetWidth)
        assertEquals(0, disjointPlan.targetHeight)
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

    private fun lastUserPayloadJson(body: JSONObject): JSONObject {
        val messages = body.getJSONArray("messages")
        val contentNode = messages.getJSONObject(messages.length() - 1).get("content")
        val rawText = when (contentNode) {
            is String -> contentNode
            is JSONArray -> {
                var found = ""
                for (i in 0 until contentNode.length()) {
                    val part = contentNode.getJSONObject(i)
                    if (part.optString("type") == "text") {
                        found = part.getString("text")
                        break
                    }
                }
                found
            }
            else -> contentNode.toString()
        }
        val jsonPart = rawText.substringBefore("\n\nGLOSSARY:").substringBefore("\n\nUse the attached page image").trim()
        return JSONObject(jsonPart)
    }

    private fun openAiInput(body: JSONObject): List<String> =
        lastUserPayloadJson(body).getJSONArray("texts").strings()

    private fun openAiInputItems(body: JSONObject): List<TranslationItem> {
        val array = lastUserPayloadJson(body).getJSONArray("items")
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
