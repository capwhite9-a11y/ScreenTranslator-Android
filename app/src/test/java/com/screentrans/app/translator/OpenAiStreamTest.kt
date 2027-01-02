package com.screentrans.app.translator

import com.screentrans.app.model.LangCode
import com.screentrans.app.model.TranslationHistoryTurn
import com.screentrans.app.model.TranslationItem
import com.screentrans.app.model.TranslationRequest
import com.screentrans.app.model.TranslatorConfig
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAiStreamTest {
    private val items = listOf(TranslationItem("r1", "また明日"), TranslationItem("r2", "おはよう"))
    private val request = TranslationRequest(items.map { it.text }, LangCode.JA, LangCode.ZH_CN, items = items)
    private val events = mutableListOf<String>()
    private val firstBubble = CompletableDeferred<Unit>()
    private val observer = object : TranslationStreamObserver {
        override suspend fun onBubble(id: String, text: String) {
            events.add("$id=$text")
            firstBubble.complete(Unit)
        }

        override suspend fun onRollback() {
            events.add("rollback")
        }
    }

    @After fun reset() = OnlineEndpointCapabilityCache.clearForTests()

    private fun config(url: String) = TranslatorConfig(
        enabled = true, endpointUrl = url, modelOrAppId = "test", apiKey = SECRET, timeoutMillis = 20_000
    )

    private suspend fun send(cfg: TranslatorConfig, retries: Int = 0, onAttempt: () -> Unit = {}) =
        ConfigurableApiTranslator(defaultParseRetries = retries).translateBatchWithContext(
            request, cfg, streamObserver = observer
        ) { onAttempt() }

    private fun withServer(test: suspend MockWebServer.(TranslatorConfig) -> Unit) = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            server.test(config(server.url("/v1/chat/completions").toString()))
        }
    }

    private fun stream(body: String) = MockResponse().setHeader("Content-Type", "text/event-stream")
        .setChunkedBody(body, 3)

    private fun ordinary() = MockResponse().setBody(JSONObject()
        .put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", VALID)))).toString())

    private fun event(fragment: String): String {
        val delta = JSONObject().put("content", fragment)
        val choices = JSONArray().put(JSONObject().put("index", 0).put("delta", delta))
        return "data: " + JSONObject().put("choices", choices) + "\n\n"
    }

    private fun MockWebServer.nextBody() =
        JSONObject(requireNotNull(takeRequest(2, TimeUnit.SECONDS)).body.readUtf8())

    // The TCP server physically cannot send the remaining bytes until a complete preview arrives.
    private fun gatedServer(cancel: Boolean) = runBlocking {
        val tail = if (cancel) "" else event(",\"r1\":\"明天见\"}") + DONE
        GatedEventServer(event("{\"r2\":\"早上好\""), tail).use { server ->
            val result = async { send(config(server.url)) }
            withTimeout(4_000) { firstBubble.await() }
            assertEquals(listOf("r2=早上好"), events)
            assertFalse(result.isCompleted)
            if (cancel) {
                withTimeout(2_000) { result.cancelAndJoin() }
                assertTrue(result.isCancelled)
                assertEquals(listOf("r2=早上好", "rollback"), events)
            } else {
                server.release.countDown()
                assertEquals(listOf("明天见", "早上好"), result.await().getOrThrow())
                assertEquals(listOf("r2=早上好", "r1=明天见"), events)
            }
        }
    }

    @Test fun firstBubbleArrivesBeforeRemainingBytesExist() = gatedServer(cancel = false)

    @Test fun blockedReadCancelsWithoutWaitingForSocketTimeoutAndRollsBackOnce() = gatedServer(cancel = true)

    @Test fun escapedQuotesUnicodeAndBracesAcrossDeltasAreDecodedOnce() = withServer { cfg ->
        val line = """{"r1":"\u660e\"天\\\n,}:🍎","r2":"早上好"}"""
        val split = line.substringBefore("🍎").map { it.toString() } + listOf("🍎", line.substringAfter("🍎"))
        val role = "data: {\"choices\":\r\ndata: [{\"delta\":{\"role\":\"assistant\",\"reasoning_content\":\"ignore\"}}]}\r\n\r\n"
        val stop = "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: {\"choices\":[]}\n\n"
        enqueue(stream("\uFEFF: keep-alive\r\n\r\n" + role + split.joinToString("") { event(it) } + stop + DONE))
        val value = "明\"天\\\n,}:🍎"
        assertEquals(listOf(value, "早上好"), send(cfg).getOrThrow())
        assertEquals(listOf("r1=$value", "r2=早上好"), events)
        assertTrue(nextBody().getBoolean("stream"))
    }

    @Test fun glossaryMetadataNeverBecomesAPreview() = withServer { cfg ->
        val body = """{"new_terms":[{"src":"a","dst":"甲","r1":"不要显示"}],"translations":$VALID}"""
        enqueue(stream(event(body) + DONE))
        var terms = emptyList<GlossaryDraftCandidate>()
        val result = ConfigurableApiTranslator().translateBatchWithContext(
            request, cfg.copy(autoGlossaryExtractEnabled = true),
            onExtractedTerms = { terms = it }, streamObserver = observer
        ) {}
        assertEquals(listOf("明天见", "早上好"), result.getOrThrow())
        assertEquals(listOf("r1=明天见", "r2=早上好"), events)
        assertEquals(listOf(GlossaryDraftCandidate("a", "甲")), terms)
    }

    @Test fun legacyRowsOnlyPublishAtObjectClose() = withServer { cfg ->
        val first = """{"translations":[{"text":"早上好","id":"r2"}"""
        val last = """,{"id":"r1","translation":"明天见"}]}"""
        enqueue(stream(event(first) + event(last) + DONE))
        assertEquals(listOf("明天见", "早上好"), send(cfg).getOrThrow())
        assertEquals(listOf("r2=早上好", "r1=明天见"), events)
    }

    @Test fun duplicateKeyInLegacyRowIsRejectedBeforePreview() = withServer { cfg ->
        val first = """[{"id":"r1","id":"r2","text":"duplicate"},"""
        enqueue(stream(event(first) + DONE))
        assertTrue(send(cfg).isFailure)
        assertTrue(events.isEmpty())
    }

    @Test fun thinkPrefixedOutputOnlyPassesThroughFinalValidation() = withServer { cfg ->
        val content = "<think>" + VALID + "</think>" + VALID
        enqueue(stream(event(content) + "data: {\"choices\":[{\"finish_reason\":\"stop\"}]}\n\n" + DONE))
        assertEquals(listOf("\u660e\u5929\u89c1", "\u65e9\u4e0a\u597d"), send(cfg).getOrThrow())
        assertTrue(events.isEmpty())
    }

    @Test fun truncatedWithoutDoneFailsEvenIfJsonLooksComplete() = withServer { cfg ->
        enqueue(stream(event(VALID)))
        assertTrue(send(cfg).isFailure)
        assertEquals(listOf("r1=明天见", "r2=早上好", "rollback"), events)
    }

    @Test fun malformedOrUnsafeSecondBubbleNeverPublishesOrLeaks() = withServer { cfg ->
        for (tail in listOf(
            "\"r2\":\"截断", "\"r2\":\" \"}", "\"r2\":42}", "\"r2\":\"$SECRET\"}",
            "\"r1\":\"重复\"}", "\"\\u00721\":\"重复\"}", "\"unknown\":\"幻觉\"}"
        )) {
            events.clear()
            enqueue(stream(event("{\"r1\":\"明天见\"," + tail) + DONE))
            val error = requireNotNull(send(cfg).exceptionOrNull())
            assertFalse(error.toString().contains(SECRET))
            assertFalse(error.toString().contains("明天见"))
            assertNull(error.cause)
            assertEquals(listOf("r1=明天见", "rollback"), events)
        }
    }

    @Test fun serverErrorsLengthAndGarbageRollbackBeforeNextAttempt() = withServer { cfg ->
        for (failure in listOf(
            "data: {\"error\":{\"message\":\"$SECRET\"}}\n\n", "data: bogus\n\n",
            "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"length\"}]}\n\n"
        )) {
            events.clear()
            enqueue(stream(event("{\"r1\":\"旧译文\",") + failure + DONE))
            enqueue(stream(event(VALID) + DONE))
            assertEquals(listOf("明天见", "早上好"), send(cfg, retries = 1) { events.add("request") }.getOrThrow())
            assertEquals(listOf("request", "r1=旧译文", "rollback", "request", "r1=明天见", "r2=早上好"), events)
        }
    }

    @Test fun twoPartialStreamsRollBackSixEachBeforeElevenItemFallback() = withServer { cfg ->
        val page = (1..11).map { TranslationItem("r$it", "明日は第${it}回") }
        val partial = (1..6).joinToString(",", "{", "}") { "\"r$it\":\"临时$it\"" }
        val cycle = (1..6).map { "r$it=临时$it" } + "rollback"
        val timings = mutableListOf<OnlineRequestStageTiming>()
        val offline = object : TranslationEngine {
            override val id = TranslatorRegistry.PROVIDER_OFFLINE
            override val displayName = "Offline"
            override val description = "Test"
            override suspend fun translateBatch(request: TranslationRequest, config: TranslatorConfig): Result<List<String>> {
                assertEquals(cycle + cycle, events)
                assertEquals("PARSE", timings.last().failureKind)
                assertEquals(2, timings.last().attemptCount)
                assertEquals(page.map { it.text }, request.texts)
                return Result.success(request.texts.indices.map { "本地$it" })
            }
        }
        repeat(2) { enqueue(stream(event(partial) + DONE)) }
        val outcome = TranslatorRegistry.translateRegionsWithCache(
            page, LangCode.JA, LangCode.ZH_CN, cfg, offline = offline,
            online = ConfigurableApiTranslator(defaultParseRetries = 1), cache = TranslationMemoryCache(),
            history = SlidingTranslationHistory(), streamObserver = observer, onStageTiming = timings::add
        ).getOrThrow()
        assertEquals(2, requestCount)
        assertEquals(cycle + cycle, events)
        assertTrue(outcome.usedOfflineFallback)
        assertEquals(page.indices.map { "本地$it" }, page.map { outcome.translationsById.getValue(it.regionId) })
    }

    @Test fun missingIdsRollbackThenRetryCurrentPageWithoutHistory() = withServer { cfg ->
        val turn = TranslationHistoryTurn("old", listOf(TranslationItem("old", "以前")),
            listOf(TranslationItem("old", "过去")))
        enqueue(stream(event("""{"r1":"旧译文"}""") + DONE))
        enqueue(stream(event(VALID) + DONE))
        val used = mutableListOf<Int>()
        val result = ConfigurableApiTranslator(defaultParseRetries = 1).translateBatchWithContext(
            request.copy(historyTurns = listOf(turn)),
            cfg.copy(historyContextEnabled = true, historyMaxPages = 2),
            streamObserver = observer
        ) { used += it.includedHistoryPages }
        assertEquals(listOf("明天见", "早上好"), result.getOrThrow())
        assertEquals(listOf("r1=旧译文", "rollback", "r1=明天见", "r2=早上好"), events)
        assertEquals(listOf(1, 0), used)
        assertEquals(2, requestCount)
        val first = nextBody().getJSONArray("messages")
        val second = nextBody().getJSONArray("messages")
        assertEquals(4, first.length())
        assertEquals(2, second.length())
        assertTrue(second.getJSONObject(0).getString("content").contains("Check all 2 current IDs"))
        assertEquals(first.getJSONObject(3).getString("content"), second.getJSONObject(1).getString("content"))
    }

    @Test fun invalidGlyphsAndCopiedKanaNeverPreviewOrPolluteTheNextPage() = withServer { cfg ->
        val cache = TranslationMemoryCache()
        val history = SlidingTranslationHistory()
        suspend fun translate() = TranslatorRegistry.translateRegionsWithCache(
            items, LangCode.JA, LangCode.ZH_CN, cfg.copy(historyContextEnabled = true, historyMaxPages = 2),
            offline = MlKitOfflineTranslator(), online = ConfigurableApiTranslator(defaultParseRetries = 1),
            cache = cache, history = history, streamObserver = observer
        ).getOrThrow()
        enqueue(stream(event("""{"r1":"また明日","r2":"…"}""") + DONE))
        val original = translate()
        assertEquals(mapOf("r1" to "また明日", "r2" to "…"), original.rawTranslationsById)
        assertTrue(events.isEmpty())
        assertEquals(1, requestCount)
        assertEquals(0, cache.size())
        assertEquals(0, history.size())
        enqueue(stream(event(VALID) + DONE))
        assertEquals(mapOf("r1" to "明天见", "r2" to "早上好"), translate().translationsById)
        assertEquals(listOf("r1=明天见", "r2=早上好"), events)
        assertEquals(2, requestCount)
        assertEquals(2, cache.size())
        assertEquals(1, history.size())
    }

    @Test fun explicitlyUnsupportedStreamFallsBackAndRemembersAfterSuccess() = withServer { cfg ->
        enqueue(MockResponse().setResponseCode(422).setBody("stream parameter unsupported"))
        repeat(2) { enqueue(ordinary()) }
        repeat(2) { assertEquals(listOf("明天见", "早上好"), send(cfg).getOrThrow()) }
        assertTrue(nextBody().getBoolean("stream"))
        repeat(2) { assertFalse(nextBody().has("stream")) }
        assertTrue(events.isEmpty())
    }

    @Test fun ignoredStreamFlagConsumesOrdinaryJsonWithoutSecondRequest() = withServer { cfg ->
        enqueue(ordinary())
        assertEquals(listOf("明天见", "早上好"), send(cfg).getOrThrow())
        assertTrue(nextBody().getBoolean("stream"))
        assertEquals(1, requestCount)
        assertTrue(events.isEmpty())
    }

    @Test fun noObserverPreservesNonStreamingProtocol() = withServer { cfg ->
        enqueue(ordinary())
        assertTrue(ConfigurableApiTranslator().translateBatch(request, cfg).isSuccess)
        assertFalse(nextBody().has("stream"))
    }

    private companion object {
        const val SECRET = "sse-test-secret"
        const val VALID = """{"r1":"明天见","r2":"早上好"}"""
        const val DONE = "data: [DONE]\n\n"
    }
}
