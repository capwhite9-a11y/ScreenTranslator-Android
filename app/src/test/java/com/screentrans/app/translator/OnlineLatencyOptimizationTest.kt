package com.screentrans.app.translator

import com.screentrans.app.model.ApiProtocol
import com.screentrans.app.model.LangCode
import com.screentrans.app.model.TranslationHistoryTurn
import com.screentrans.app.model.TranslationItem
import com.screentrans.app.model.TranslationRequest
import com.screentrans.app.model.TranslatorConfig
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OnlineLatencyOptimizationTest {
    private val online = ConfigurableApiTranslator(defaultParseRetries = 1)
    private val offline = object : TranslationEngine {
        override val id = TranslatorRegistry.PROVIDER_OFFLINE
        override val displayName = "Offline"
        override val description = "Test double"
        override suspend fun translateBatch(request: TranslationRequest, config: TranslatorConfig) =
            Result.success(request.texts.map { "离线译文" })
    }

    @Before fun resetCapabilities() = OnlineEndpointCapabilityCache.clearForTests()

    @After fun clearCapabilities() = OnlineEndpointCapabilityCache.clearForTests()

    @Test fun compactMapsPreserveBijectionAndLegacyShapes() {
        val glossaryPrompt = OnlineTranslationContract.buildSystemContract(
            LangCode.ZH_CN, "", historyEnabled = true, useRegionIds = true, autoGlossaryExtractEnabled = true
        )
        assertTrue(glossaryPrompt.contains("""{"translations":{"<regionId>":"<translated text>"}}"""))
        assertTrue(glossaryPrompt.contains("\"new_terms\""))
        val items = listOf(TranslationItem("r1", "おはよう"), TranslationItem("r2", "またね"))
        val terms = """"new_terms":[{"src":"Alice","dst":"爱丽丝"}]"""
        val legacyRows = """[{"id":"r2","translation":"乙"},{"id":"r1","translation":"甲"}]"""
        val compact = """{"r2":"乙","r1":"甲"}"""
        val cases = listOf(
            compact to ResponseShape.ID_MAP,
            """{"translations":$compact,$terms}""" to ResponseShape.OBJECT_WITH_TRANSLATIONS_MAP,
            """{"translations":$legacyRows,$terms}""" to ResponseShape.OBJECT_WITH_TRANSLATIONS_ARRAY,
            legacyRows to ResponseShape.LEGACY_ARRAY
        )
        for ((raw, shape) in cases) {
            val parsed = OnlineTranslationContract.parseAndValidateResponse(raw, 2, items).getOrThrow()
            assertEquals(shape, parsed.shape)
            assertEquals(listOf("甲", "乙"), parsed.translations)
            assertEquals(if (raw.contains(terms)) listOf(GlossaryDraftCandidate("Alice", "爱丽丝")) else emptyList(),
                parsed.extractedTerms)
        }
        assertEquals(ResponseShape.STRING_ARRAY,
            OnlineTranslationContract.parseOpenAiResponse("""["甲"]""", 1, items.take(1)).getOrThrow().shape)

        val invalidMaps = listOf(
            """{"r1":"甲","r1":"重复","r2":"乙"}""",
            """{"r1":"甲","\u00721":"重复","r2":"乙"}""",
            """{"r1":"甲"}""",
            """{"r1":"甲","r2":"乙","r3":"多余"}""",
            """{"r1":"甲","r2":"  "}""",
            """{"r1":"甲","r2":123}"""
        )
        for (map in invalidMaps) {
            assertTrue(map, OnlineTranslationContract.parseOpenAiResponse(map, 2, items).isFailure)
            val wrapped = """{"translations":$map,$terms}"""
            assertTrue(wrapped, OnlineTranslationContract.parseOpenAiResponse(wrapped, 2, items).isFailure)
        }
        assertTrue(OnlineTranslationContract.parseOpenAiResponse(
            """[{"id":"r2","id":"r1","translation":"甲"},{"id":"r2","translation":"乙"}]""", 2, items
        ).isFailure)
    }

    @Test fun compactHistoryUsesStableLocalIdMapsAndLeavesCurrentInputsUnchanged() {
        val history = TranslationHistoryTurn(
            "old", listOf(TranslationItem("same", "Earlier line")), listOf(TranslationItem("same", "之前的台词"))
        )
        val current = listOf(TranslationItem("same", "Next line"))
        val req = TranslationRequest(current.map { it.text }, items = current, historyTurns = listOf(history))
        val config = TranslatorConfig(historyContextEnabled = true)
        val base = OnlineTranslationContract.assembleOpenAiMessages(req, current, config)
        val next = OnlineTranslationContract.assembleOpenAiMessages(
            req.copy(historyTurns = listOf(history, history.copy(pageSignature = "another"))), current, config
        )
        for (i in 0..2) assertEquals(base.messages.getJSONObject(i).toString(), next.messages.getJSONObject(i).toString())
        assertEquals("""{"same":"Earlier line"}""", base.messages.getJSONObject(1).getString("content"))
        assertEquals("""{"same":"之前的台词"}""", base.messages.getJSONObject(2).getString("content"))
        val last = JSONObject(base.messages.getJSONObject(3).getString("content"))
        assertEquals("Next line", last.getJSONArray("items").getJSONObject(0).getString("text"))
        assertTrue(last.has("source"))
    }

    @Test fun unsupportedResponseFormatAndVisionAreRememberedAfterSuccess() = withServer { config ->
        val req = request(vision = IMAGE)
        for ((feature, error) in listOf(
            "response_format" to "unknown parameter response_format",
            "vision" to "image input is not supported"
        )) {
            val cfg = config.copy(
                structuredJsonOutput = feature == "response_format", visionContextEnabled = feature == "vision"
            )
            fun JSONObject.hasFeature() = if (feature == "vision") {
                getJSONArray("messages").getJSONObject(1).optJSONArray("content") != null
            } else {
                has(feature)
            }

            val before = requestCount
            enqueue(error(400, error))
            enqueue(reply())
            assertEquals(listOf("你好"), online.translateBatch(req, cfg).getOrThrow())
            assertEquals(before + 2, requestCount)
            assertTrue(nextBody().hasFeature())
            assertFalse(nextBody().hasFeature())

            enqueue(reply())
            // Changes to API credentials and query/fragment data leave the capability key unchanged.
            val alias = cfg.copy(endpointUrl = url("/v1/?tag=ignored#fragment").toString(), apiKey = "rotated")
            if (feature == "vision") assertFalse(ConfigurableApiTranslator.supportsVision(alias))
            assertEquals(listOf("你好"), ConfigurableApiTranslator().translateBatch(req, alias).getOrThrow())
            assertEquals(before + 3, requestCount)
            assertFalse(nextBody().hasFeature())

            enqueue(reply())
            val otherModel = cfg.copy(modelOrAppId = "another-model")
            online.translateBatch(req, otherModel).getOrThrow()
            assertTrue(nextBody().hasFeature())
        }
    }

    @Test fun failedFormatDowngradeDoesNotCacheAnUnconfirmedCapability() = withServer { config ->
        val cfg = config.copy(structuredJsonOutput = true)
        enqueue(error(400, "response_format unsupported"))
        enqueue(error(503, "unavailable"))
        assertTrue(online.translateBatch(request(), cfg).isFailure)
        assertTrue(nextBody().has("response_format"))
        assertFalse(nextBody().has("response_format"))

        enqueue(reply())
        online.translateBatch(request(), cfg).getOrThrow()
        assertTrue(nextBody().has("response_format"))
    }

    @Test fun chainedDowngradesAndParseRetryReportOnePairAndRestoreTextCache() = withServer { config ->
        val cfg = config.copy(visionContextEnabled = true, modelOrAppId = "o3", structuredJsonOutput = true)
        val cache = TranslationMemoryCache()
        val timings = mutableListOf<OnlineRequestStageTiming>()
        suspend fun send() = TranslatorRegistry.translateRegionsWithCache(
            request().items, LangCode.JA, LangCode.ZH_CN, cfg, offline, online, cache = cache,
            history = SlidingTranslationHistory(), visionImageDataUrl = IMAGE, onStageTiming = timings::add
        ).getOrThrow()

        enqueue(error(422, "reasoning_effort unsupported"))
        enqueue(error(400, "response_format unsupported"))
        enqueue(error(400, "unsupported image_url"))
        enqueue(reply("""{"unknown":"错位"}"""))
        enqueue(reply())
        val first = send()
        assertTrue(first.attemptedVisionContext)
        assertFalse(first.usedVisionContext)
        assertFalse(first.usedOfflineFallback)
        assertEquals(5, requestCount)
        assertEquals(2, timings.size)
        assertEquals(5, timings.last().attemptCount)
        assertTrue(timings.last().success)
        repeat(5) { index ->
            val body = nextBody()
            assertEquals(index == 0, body.has("reasoning_effort"))
            assertEquals(index < 2, body.has("response_format"))
            assertEquals(index < 3, body.toString().contains("image_url"))
        }
        assertTrue(cfg.visionContextEnabled)
        assertFalse(ConfigurableApiTranslator.supportsVision(cfg))

        timings.clear()
        enqueue(reply())
        assertFalse(send().attemptedVisionContext)
        val subsequent = nextBody()
        assertFalse(subsequent.has("response_format"))
        assertFalse(subsequent.has("reasoning_effort"))
        assertFalse(subsequent.toString().contains("image_url"))
        assertEquals(1, timings.last().attemptCount)
        assertEquals(setOf("r1"), send().cachedRegionIds)
        assertEquals(6, requestCount)
        assertEquals(2, timings.size)
    }

    @Test fun reasoningRejectionIsRememberedEvenWhenRetryFails() = withServer { config ->
        val cfg = config.copy(modelOrAppId = "o3-mini")
        enqueue(error(400, "invalid model"))
        assertTrue(online.translateBatch(request(), cfg).isFailure)
        assertEquals(1, requestCount)
        assertTrue(nextBody().has("reasoning_effort"))

        enqueue(error(422, "reasoning_effort"))
        enqueue(error(503, "unavailable"))
        assertTrue(online.translateBatch(request(), cfg).isFailure)
        assertTrue(nextBody().has("reasoning_effort"))
        assertFalse(nextBody().has("reasoning_effort"))
        enqueue(reply())
        online.translateBatch(request(), cfg).getOrThrow()
        assertFalse(nextBody().has("reasoning_effort"))
        assertEquals(4, requestCount)
    }

    @Test fun reasoningEffortIsOptedInOnlyForKnownProductionModelFamilies() = withServer { config ->
        val reasoningModels = listOf("o1", "o3-mini", "openai/o4-mini", "gpt-5", "gpt-5.2", "gpt-6", "gemini-2.5-flash",
            "google/gemini-3-pro-preview", "deepseek-r1", "deepseek-v3.2", "Qwen/Qwen3-32B", "qwq-32b")
        val ordinaryModels = listOf("gpt-4o-mini", "deepseek-chat", "qwen3-embedding-4b", "gpt-5-chat-latest", "shadow-o3")
        for (model in reasoningModels + ordinaryModels) {
            enqueue(reply())
            online.translateBatch(request(), config.copy(modelOrAppId = model)).getOrThrow()
            val body = nextBody()
            assertEquals(model, model in reasoningModels, body.has("reasoning_effort"))
            if (model in reasoningModels) assertEquals("low", body.getString("reasoning_effort"))
        }

        val reasoner = config.copy(modelOrAppId = "o3")
        enqueue(reply("""["你好"]"""))
        online.translateBatch(request().copy(items = emptyList()), reasoner).getOrThrow()
        assertFalse(nextBody().has("reasoning_effort"))

        enqueue(reply("""{"item_0":"你好"}"""))
        assertTrue(online.testConnection(reasoner).isSuccess)
        assertFalse(nextBody().has("reasoning_effort"))

        enqueue(reply("""{"item_0":"你好"}"""))
        assertTrue(ApiTestClient.testTranslate(reasoner, translator = online).success)
        assertFalse(nextBody().has("reasoning_effort"))
    }

    @Test fun reasoningRejectionsAt400And422DowngradeOnlyTheRejectedEndpointAndModel() = withServer { config ->
        for (code in listOf(400, 422)) {
            val cfg = config.copy(endpointUrl = url("/gateway-$code").toString(), modelOrAppId = "gpt-5")
            val before = requestCount
            enqueue(error(code, "invalid reasoning_effort: $SECRET"))
            enqueue(reply())
            online.translateBatch(request(), cfg).getOrThrow()
            assertEquals(before + 2, requestCount)
            val first = nextBody()
            assertEquals("low", first.getString("reasoning_effort"))
            assertFalse(first.has("temperature"))
            val retry = nextBody()
            assertFalse(retry.has("reasoning_effort"))
            assertEquals(0.1, retry.getDouble("temperature"), 0.0)

            enqueue(reply())
            online.translateBatch(request(), cfg).getOrThrow()
            assertEquals(before + 3, requestCount)
            assertFalse(nextBody().has("reasoning_effort"))
        }
        assertFalse(OnlineTranslationContract.isReasoningParamUnsupported(401, "reasoning_effort unsupported"))
        assertFalse(OnlineTranslationContract.isReasoningParamUnsupported(400, "invalid model"))
        assertTrue(OnlineTranslationContract.isReasoningParamUnsupported(422, "Reasoning effort invalid"))
    }

    @Test fun boundedCapabilityCacheMergesConcurrentUpdates() {
        val cache = OnlineEndpointCapabilityCache
        val key = OnlineEndpointCapabilityCache.Key("local", 443, "/path", "model")
        val workers = listOf(
            thread { cache.markUnsupported(key, responseFormat = true) },
            thread { cache.markUnsupported(key, vision = true) },
            thread { cache.markUnsupported(key, reasoningEffort = true) }
        )
        workers.forEach { it.join() }
        assertEquals(OnlineEndpointCapabilityCache.Capabilities(false, false, false), cache[key])
        repeat(64) { cache.markUnsupported(key.copy(modelId = "model-$it"), vision = true) }
        assertEquals(OnlineEndpointCapabilityCache.Capabilities(), cache[key])
        assertFalse(cache[key.copy(modelId = "model-63")].supportsVision)
    }

    @Test fun stageTimingCountsActualRequestsAndCacheHitsWithoutSensitiveData() = withServer { config ->
        val shared = TranslationMemoryCache()
        val timings = mutableListOf<OnlineRequestStageTiming>()
        val cachedItem = TranslationItem("warm", "待ってください！")
        val current = request().items.single()
        val cfg = config.copy(structuredJsonOutput = true)
        enqueue(reply("""{"warm":"请等一下！"}"""))
        page(cfg, listOf(cachedItem), shared).getOrThrow()
        enqueue(error(400, "response_format unsupported $SECRET"))
        enqueue(reply())
        var requestCountAtStart = -1
        val outcome = page(cfg, listOf(cachedItem, current, current.copy(regionId = "same-text")), shared) { event ->
            if (event.phase == "API_REQUEST_START") requestCountAtStart = requestCount
            timings += event
        }.getOrThrow()

        assertEquals(1, requestCountAtStart)
        assertEquals(3, requestCount)
        assertEquals(setOf("warm"), outcome.cachedRegionIds)
        assertEquals(OnlineRequestStageTiming("API_REQUEST_START", 1, cachedCount = 1), timings.first())
        val end = timings.last()
        assertEquals(2, timings.size)
        assertTrue(requireNotNull(end.durationMs) >= 0)
        assertEquals(OnlineRequestStageTiming("API_RESPONSE_RECEIVED", 1, end.durationMs, 1, 2, true, attemptedItems = 2), end)
        assertFalse(timings.toString().contains(SECRET))
        assertFalse(timings.toString().contains(current.text))
        assertFalse(timings.toString().contains("你好"))

        timings.clear()
        page(cfg, listOf(cachedItem, current), shared, timings::add).getOrThrow()
        page(cfg, listOf(TranslationItem("filtered", "https://example.invalid")), shared, timings::add).getOrThrow()
        assertTrue(timings.isEmpty())
        assertEquals(3, requestCount)
    }

    @Test fun failedOnlineBatchReportsFailureBeforeOfflineFallback() = withServer { config ->
        val timings = mutableListOf<OnlineRequestStageTiming>()
        enqueue(error(401, SECRET))
        val result = page(config, request().items, TranslationMemoryCache(), timings::add).getOrThrow()
        assertTrue(result.usedOfflineFallback)
        assertEquals(listOf("API_REQUEST_START", "API_RESPONSE_RECEIVED"), timings.map { it.phase })
        assertFalse(timings.last().success)
        assertEquals("AUTH", timings.last().failureKind)
        assertEquals(1, timings.last().attemptCount)
        assertFalse(timings.toString().contains(SECRET))
    }

    @Test fun invalidHeadersDoNotEmitHttpStages() = withServer { config ->
        val timings = mutableListOf<OnlineRequestStageTiming>()
        val invalid = config.copy(extraHeaders = mapOf("Authorization" to "key\u0000"))
        assertTrue(page(invalid, request().items, TranslationMemoryCache(), timings::add).getOrThrow().usedOfflineFallback)
        assertTrue(timings.isEmpty())
        assertEquals(0, requestCount)
    }

    @Test fun inFlightCancellationClosesTheTimingPairWithoutFallingBack() = withServer { config ->
        enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val started = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<OnlineRequestStageTiming>()
        withTimeout(3_000L) {
            val job = launch {
                page(config, request().items, TranslationMemoryCache()) {
                    if (it.phase == "API_REQUEST_START") started.complete(Unit) else finished.complete(it)
                }
            }
            started.await()
            job.cancel()
            job.join()
            assertFalse(finished.await().success)
        }
    }

    @Test fun customJsonPerItemRequestsCountAsSeparateAttempts() = withServer { config ->
        val cfg = config.copy(protocol = ApiProtocol.CUSTOM_JSON, requestBodyTemplate = """{"text":"{{text}}"}""",
            responseJsonPath = "translation")
        val timings = mutableListOf<OnlineRequestStageTiming>()
        repeat(2) { enqueue(MockResponse().setBody("""{"translation":"你好"}""")) }
        val items = request().items + TranslationItem("r2", "またね！")
        page(cfg, items, TranslationMemoryCache(), timings::add).getOrThrow()
        assertEquals(2, requestCount)
        assertEquals(2, timings.size)
        assertEquals(2, timings.last().attemptCount)
        assertEquals(2, timings.last().itemCount)
        assertEquals(2, timings.last().attemptedItems)
        assertTrue(timings.last().success)
        assertNull(timings.first().durationMs)
    }

    private fun withServer(test: suspend MockWebServer.(TranslatorConfig) -> Unit) = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            server.test(TranslatorConfig(enabled = true, endpointUrl = server.url("/v1/chat/completions").toString(),
                modelOrAppId = "test-model", apiKey = SECRET, historyContextEnabled = false, timeoutMillis = 3_000))
        }
    }

    private suspend fun page(config: TranslatorConfig, items: List<TranslationItem>, cache: TranslationMemoryCache,
        onStage: ((OnlineRequestStageTiming) -> Unit)? = null) = TranslatorRegistry.translateRegionsWithCache(
        items, LangCode.JA, LangCode.ZH_CN, config, offline, online, cache = cache,
        history = SlidingTranslationHistory(), onStageTiming = onStage
    )

    private fun request(vision: String? = null): TranslationRequest {
        val item = TranslationItem("r1", "おはようございます！")
        return TranslationRequest(listOf(item.text), LangCode.JA, LangCode.ZH_CN, items = listOf(item), visionImageDataUrl = vision)
    }

    private fun reply(content: String = """{"r1":"你好"}""") = MockResponse().setBody(JSONObject()
        .put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", content)))).toString())

    private fun error(code: Int, message: String) = MockResponse().setResponseCode(code)
        .setBody(JSONObject().put("error", JSONObject().put("message", message)).toString())

    private fun MockWebServer.nextBody() =
        JSONObject(requireNotNull(takeRequest(2, TimeUnit.SECONDS)).body.readUtf8())

    private companion object {
        const val SECRET = "synthetic-latency-test-key"
        const val IMAGE = "data:image/jpeg;base64,QUJD"
    }
}
