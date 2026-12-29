package com.screentrans.app.translator

import com.screentrans.app.model.ApiProtocol
import com.screentrans.app.model.AuthMode
import com.screentrans.app.model.LangCode
import com.screentrans.app.model.TranslationRequest
import com.screentrans.app.model.TranslatorConfig
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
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

    private fun config(protocol: ApiProtocol = ApiProtocol.OPENAI_COMPAT, path: String = "/translate") =
        TranslatorConfig(
            enabled = true,
            protocol = protocol,
            endpointUrl = server.url(path).toString(),
            apiKey = TEST_KEY,
            modelOrAppId = MODEL
        )

    private fun openAiReply(texts: List<String>): String {
        val message = JSONObject().put("content", JSONArray(texts).toString())
        return JSONObject().put("choices", JSONArray().put(JSONObject().put("message", message))).toString()
    }

    private fun openAiInput(body: JSONObject): List<String> {
        val content = body.getJSONArray("messages").getJSONObject(1).getString("content")
        return JSONObject(content).getJSONArray("texts").strings()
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

    private companion object {
        const val TEST_KEY = "fake-key-loopback-only"
        const val TEST_HEADER = "Bearer synthetic-header-only"
        const val MODEL = "test-model"
    }
}
