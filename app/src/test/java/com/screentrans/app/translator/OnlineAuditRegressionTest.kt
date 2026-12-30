package com.screentrans.app.translator

import com.screentrans.app.model.*
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OnlineAuditRegressionTest {
    private val online = ConfigurableApiTranslator(defaultParseRetries = 1)
    private val offline = object : TranslationEngine {
        override val id = TranslatorRegistry.PROVIDER_OFFLINE
        override val displayName = "local"
        override val description = "Test double"
        override suspend fun translateBatch(request: TranslationRequest, config: TranslatorConfig) =
            Result.success(request.texts.map { "offline" })
    }

    private fun withServer(test: suspend MockWebServer.(TranslatorConfig) -> Unit) = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val config = TranslatorConfig(
                enabled = true, endpointUrl = "http://127.0.0.1:" + server.port + "/v1/chat/completions",
                authMode = AuthMode.NONE, modelOrAppId = "test", timeoutMillis = 3000L
            )
            server.test(config)
        }
    }

    private fun reply(content: String): MockResponse {
        val message = JSONObject().put("content", content)
        val choices = JSONArray().put(JSONObject().put("message", message))
        return MockResponse().setBody(JSONObject().put("choices", choices).toString())
    }

    private fun errorReply(message: String) = MockResponse().setResponseCode(400)
        .setBody(JSONObject().put("error", JSONObject().put("message", message)).toString())

    private fun MockWebServer.nextBody() =
        JSONObject(requireNotNull(takeRequest(2, TimeUnit.SECONDS)).body.readUtf8())

    private suspend fun page(
        config: TranslatorConfig,
        items: List<TranslationItem>,
        cache: TranslationMemoryCache = TranslationMemoryCache(),
        history: SlidingTranslationHistory = SlidingTranslationHistory(),
        vision: String? = null
    ) = TranslatorRegistry.translateRegionsWithCache(
        items = items, sourceLang = LangCode.AUTO, targetLang = LangCode.ZH_CN, onlineConfig = config,
        online = online, offline = offline, history = history, visionImageDataUrl = vision,
        cache = cache, pageSignature = "current"
    ).getOrThrow()

    @Test fun wildcardBindsTranslationToItsParentId() = withServer { config ->
        val custom = config.copy(
            protocol = ApiProtocol.CUSTOM_JSON, requestBodyTemplate = """{"items":{{items_json}}}""",
            responseJsonPath = "translations[*].text"
        )
        enqueue(MockResponse().setBody("""{"translations":[{"id":"r2","text":"再见"},{"id":"r1","text":"你好"}]}"""))
        val outcome = page(custom, listOf(TranslationItem("r1", "Hello."), TranslationItem("r2", "Goodbye.")))
        val sent = nextBody().getJSONArray("items")
        assertEquals(listOf("r1", "r2"), List(sent.length()) { sent.getJSONObject(it).getString("id") })
        assertEquals(mapOf("r1" to "你好", "r2" to "再见"), outcome.translationsById)
        assertFalse(outcome.usedOfflineFallback)
    }

    @Test fun wildcardRejectsInvalidOrIncompleteRegionSetsAndPreservesTextOnlyOrder() {
        val r1 = """{"id":"r1","text":"甲"}"""
        val path = "translations[*].text"
        val ids = listOf("r1", "r2")
        for (other in listOf(
            "", ",$r1", """,{"id":"r3","text":"乙"}""", """,{"text":"乙"}""",
            """,{"id":"r2","text":" "}""", """,{"id":"r2","text":null}""", """,{"id":"r2"}"""
        )) {
            val body = """{"translations":[$r1$other]}"""
            assertThrows(body, TranslationException.ParseError::class.java) {
                ConfigurableApiTranslator.extractByPath(body, path, 2, ids)
            }
        }
        val ordered = """{"translations":[{"text":"甲"},{"text":"乙"}]}"""
        assertEquals(listOf("甲", "乙"), ConfigurableApiTranslator.extractByPath(ordered, path, 2, emptyList()))
    }

    @Test fun draftAndProductionBothRejectPlainTextDespiteHttpSuccess() = withServer { config ->
        repeat(3) { enqueue(reply("图书馆九点开门。")) }
        val draft = ApiTestClient.testTranslate(config)
        assertFalse(draft.success)
        assertEquals(200, draft.httpStatus)
        assertEquals(1, requestCount)
        assertEquals(ApiTestErrorCategory.PARSE_OR_EMPTY_RESPONSE, draft.errorCategory)
        val item = TranslationItem("r1", ApiTestClient.DEFAULT_TEST_SAMPLE_TEXT)
        assertTrue(page(config, listOf(item)).usedOfflineFallback)
        assertEquals(3, requestCount)
    }

    @Test fun draftOnlyUsesSampleInEveryGlossaryMode() = withServer { config ->
        for (mode in listOf(GlossaryInjectMode.OFF, GlossaryInjectMode.MATCHING_ONLY, GlossaryInjectMode.FULL)) {
            enqueue(reply("""{"translations":[{"id":"item_0","translation":"图书馆九点开门。"}]}"""))
            val draft = config.copy(
                glossaryMode = mode, glossaryRawText = "library->测试词条 # 私有备注\nAlice->爱丽丝",
                visionContextEnabled = true, historyContextEnabled = true
            )
            assertTrue(ApiTestClient.testTranslate(draft, translator = online).success)
            val body = nextBody()
            val messages = body.getJSONArray("messages")
            assertEquals(2, messages.length())
            val items = JSONObject(messages.getJSONObject(1).getString("content")).getJSONArray("items")
            assertEquals(1, items.length())
            assertEquals("item_0", items.getJSONObject(0).getString("id"))
            assertEquals(ApiTestClient.DEFAULT_TEST_SAMPLE_TEXT, items.getJSONObject(0).getString("text"))
            for (marker in listOf("测试词条", "私有备注", "Alice", "image_url")) {
                assertFalse(body.toString().contains(marker))
            }
        }
    }

    @Test fun bubbleDateSurvivesOnWireButUnverifiedCounterCannotReuseCache() = withServer { config ->
        val w = 420
        val frame = FrameCaptureMetadata(5L, 1L, w, w, PixelBox(0, 0, w, w))
        val pixels = IntArray(w * w) { 0xff707070.toInt() }
        for (y in 138..278) for (x in 100..280) {
            pixels[y * w + x] = if (y in 142..274 && x in 104..276) -1 else 0xff101010.toInt()
        }
        fun region(id: String, text: String, bounds: PixelBox) = TextRegion(
            regionId = id, frameId = 5L, rawOcrText = text, mergedSourceText = text,
            sourceBoundsInFrame = bounds
        )
        val date = region("d", "5/13", PixelBox(155, 194, 225, 222))
        val line = region("r1", "Good morning!", PixelBox(60, 60, 245, 88))
        val footer = region("footer", "5/13", PixelBox(330, 390, 401, 412))
        val result = TranslationContentFilter.filterRegionsForTranslation(
            listOf(line, date, footer), frame, image = ArgbImage(w, w, pixels)
        )
        assertEquals(setOf("r1", "d"), result.translatableIds)
        val items = result.translationItems()
        val cache = TranslationMemoryCache()
        enqueue(reply("""{"translations":[{"id":"d","translation":"5月13日"},{"id":"r1","translation":"早上好"}]}"""))
        val first = page(config, items, cache)
        assertFalse(first.usedOfflineFallback)
        val content = nextBody().getJSONArray("messages").getJSONObject(1).getString("content")
        val sent = JSONObject(content).getJSONArray("items")
        assertEquals(2, sent.length())
        assertEquals("d", sent.getJSONObject(1).getString("id"))
        assertEquals("5/13", sent.getJSONObject(1).getString("text"))
        assertEquals("5月13日", first.translationsById["d"])
        val hit = page(config, items.takeLast(1), cache)
        assertEquals(setOf("d"), hit.cachedRegionIds)
        assertEquals("5月13日", hit.translationsById["d"])
        val blocked = page(config, listOf(TranslationItem("unverified", "5/13")), cache)
        assertEquals(setOf("unverified"), blocked.blockedRegionIds)
        assertTrue(blocked.cachedRegionIds.isEmpty())
        assertTrue(blocked.translationsById.isEmpty())
        assertEquals(1, requestCount)
    }

    @Test fun mixedRequestsCannotRestoreFilteredContentOnFallbackOrViaAnImage() = withServer { config ->
        val items = listOf(TranslationItem("p", "5/13"), TranslationItem("d", "Good morning!"))
        val image = "data:image/jpeg;base64,QUJD"
        val request = TranslationRequest(
            texts = items.map { it.text }, items = items, sourceLang = LangCode.AUTO,
            targetLang = LangCode.ZH_CN, visionImageDataUrl = image
        )
        assertNull(TranslationContentFilter.sanitizeRequestForOnline(request).request.visionImageDataUrl)
        enqueue(errorReply("invalid model"))
        val result = page(config.copy(visionContextEnabled = true), items, vision = image)
        val messages = nextBody().getJSONArray("messages")
        assertFalse(messages.toString().contains("image_url"))
        assertFalse(messages.toString().contains("5/13"))
        assertTrue(result.usedOfflineFallback)
        assertEquals(setOf("p"), result.blockedRegionIds)
        assertEquals(mapOf("d" to "Good morning!"), result.requestedInputsById)
        assertEquals(mapOf("d" to "offline"), result.translationsById)
    }

    @Test fun blankEntriesNeverEnterMemoryOrReplaceAnExistingTranslation() {
        val cache = TranslationMemoryCache()
        cache.put("local", "en", "zh", "Hello", " ")
        assertEquals(0, cache.size())
        cache.put("local", "en", "zh", "Hello", "你好")
        cache.put("local", "en", "zh", "Hello", "")
        assertEquals("你好", cache.get("local", "en", "zh", "Hello"))
    }

    @Test fun retryReportsOnlyContextInSuccessfulPayload() = withServer { config ->
        val history = SlidingTranslationHistory()
        history.recordPage(
            LangCode.AUTO.code + "->" + LangCode.ZH_CN.code, "prior",
            listOf(TranslationItem("p", "Good morning.")), mapOf("p" to "早上好。")
        )
        enqueue(errorReply("This model does not support image input"))
        enqueue(errorReply("This model's maximum context length is 1024 tokens"))
        enqueue(reply("""{"translations":[{"id":"r1","translation":"图书馆九点开门。"}]}"""))
        val result = page(
            config.copy(visionContextEnabled = true, historyContextEnabled = true, historyMaxPages = 2),
            listOf(TranslationItem("r1", ApiTestClient.DEFAULT_TEST_SAMPLE_TEXT)),
            history = history, vision = "data:image/jpeg;base64,QUJD"
        )
        val attempts = List(3) {
            val messages = nextBody().getJSONArray("messages")
            messages.length() to messages.toString().contains("image_url")
        }
        assertEquals(listOf(4 to true, 4 to false, 2 to false), attempts)
        assertTrue(result.attemptedVisionContext)
        assertEquals(1, result.attemptedHistoryPages)
        assertFalse(result.usedVisionContext)
        assertEquals(0, result.historyPagesUsed)
        assertFalse(result.usedOfflineFallback)
    }

    @Test fun arrowInTsvNoteIsLiteralEvenInMixedFile() {
        val parsed = TranslationGlossary.parse("Alice\t爱丽丝\tA -> B\nBob->鲍勃 # 人名")
        assertEquals(listOf(GlossaryTerm("Alice", "爱丽丝", "A -> B"), GlossaryTerm("Bob", "鲍勃", "人名")), parsed.terms)
    }

    @Test fun clearingHistoryWhileWaitingInvalidatesOnlyTheOldWriter() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val received = mutableListOf<List<String>>()
        val engine = object : TranslationEngine {
            override val id = TranslatorRegistry.PROVIDER_ONLINE
            override val displayName = "local"
            override val description = "Test double"
            override suspend fun translateBatch(request: TranslationRequest, config: TranslatorConfig): Result<List<String>> {
                received += request.historyTurns.map { it.pageSignature }
                if (received.size == 1) {
                    started.complete(Unit)
                    resume.await()
                }
                return Result.success(request.texts.map { "译文" })
            }
        }
        val config = TranslatorConfig(
            enabled = true, authMode = AuthMode.NONE, endpointUrl = "http://127.0.0.1:1",
            modelOrAppId = "local", historyContextEnabled = true, historyMaxPages = 2
        )
        suspend fun send(sig: String) = TranslatorRegistry.translateRegionsWithCache(
            items = listOf(TranslationItem(sig, "Sample $sig.")), sourceLang = LangCode.AUTO,
            targetLang = LangCode.ZH_CN, onlineConfig = config, online = engine,
            offline = offline, pageSignature = sig
        ).getOrThrow()
        TranslatorRegistry.clearTranslationHistory()
        try {
            withTimeout(3000) {
                val inFlight = async { send("old") }
                started.await()
                TranslatorRegistry.clearTranslationHistory()
                assertEquals(0, TranslatorRegistry.translationHistorySize())
                resume.complete(Unit)
                assertFalse(inFlight.await().usedOfflineFallback)
                assertEquals(0, TranslatorRegistry.translationHistorySize())
                send("next")
                assertTrue(received.last().isEmpty())
                assertEquals(1, TranslatorRegistry.translationHistorySize())
                send("last")
                assertEquals(listOf("next"), received.last())
            }
        } finally {
            TranslatorRegistry.clearTranslationHistory()
        }
    }
}
