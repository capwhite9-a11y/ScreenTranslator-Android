package com.screentrans.app.translator

import com.screentrans.app.model.LangCode
import com.screentrans.app.model.TranslationItem
import com.screentrans.app.model.TranslationRequest
import com.screentrans.app.model.TranslatorConfig
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OnlinePageRepairTest {
    private val original = listOf(TranslationItem("r1", "また明日"), TranslationItem("r2", "おはよう"))
    private val request = TranslationRequest(original.map { it.text }, LangCode.JA, LangCode.ZH_CN, items = original)
    private val events = mutableListOf<String>()
    private val observer = object : TranslationStreamObserver {
        override suspend fun onBubble(id: String, text: String) { events.add("$id=$text") }
        override suspend fun onRollback() { events.add("rollback") }
    }
    private fun local(block: suspend MockWebServer.(TranslatorConfig) -> Unit) = runBlocking {
        MockWebServer().use { s ->
            s.start(InetAddress.getByName("127.0.0.1"), 0)
            s.block(TranslatorConfig(enabled = true, endpointUrl = s.url("/v1/chat/completions").toString(),
                modelOrAppId = "local", apiKey = "private-test", repairTranslationEnabled = true))
        }
    }
    private fun reply(json: String) = MockResponse().setBody(JSONObject().put("choices", JSONArray().put(
        JSONObject().put("message", JSONObject().put("content", json)))).toString())
    private fun stream(json: String) = MockResponse().setHeader("Content-Type", "text/event-stream").setChunkedBody(
        "data: " + JSONObject().put("choices", JSONArray().put(JSONObject().put("delta",
            JSONObject().put("content", json)))) + "\n\ndata: [DONE]\n\n", 5)
    private fun MockWebServer.lastMessage(): String {
        val req = JSONObject(requireNotNull(takeRequest(2, TimeUnit.SECONDS)).body.readUtf8())
        val messages = req.getJSONArray("messages")
        return messages.getJSONObject(messages.length() - 1).getString("content")
    }
    private suspend fun translate(c: TranslatorConfig, cache: TranslationMemoryCache, history: SlidingTranslationHistory) =
        TranslatorRegistry.translateRegionsWithCache(
            original, LangCode.JA, LangCode.ZH_CN, c, offline = MlKitOfflineTranslator(),
            online = ConfigurableApiTranslator(1), cache = cache, history = history, streamObserver = observer
        ).getOrThrow()

    @Test fun namesSharedHanAndVeryShortEffectsAreNotRewritten() {
        for (s in listOf("王", "山田", "大丈夫", "OK", "ドン", "ミカ", "リア", "カナコ", "あっ", "!!", "김민수")) {
            assertFalse(s, OnlinePageRepair.needsRepair(s, s, LangCode.ZH_CN))
        }
        assertTrue(OnlinePageRepair.needsRepair("おはよう！", "おはよう", LangCode.ZH_CN))
        assertTrue(OnlinePageRepair.needsRepair("안녕하세요", "안녕하세요", LangCode.ZH_TW))
        assertTrue(OnlinePageRepair.needsRepair("あ", "…", LangCode.ZH_CN))
        assertFalse(OnlinePageRepair.needsRepair("おはよう", "おはよう", LangCode.EN))
        assertFalse(OnlinePageRepair.needsRepair("タイムは2.5", "タイムは25", LangCode.ZH_CN))
        assertTrue(OnlinePageRepair.needsRepair("ここで", "在<unk>里", LangCode.ZH_CN))
    }

    @Test fun actualAttemptSizesCountOnlyTheRepairedSubset() = local { c ->
        enqueue(stream("""{"r2":"早上好"}"""))
        enqueue(reply("""{"r1":"明天见"}"""))
        val counts = mutableListOf<Int>()
        val page = ConfigurableApiTranslator(1).translateBatchWithContext(
            request, c, onHttpAttempt = { counts += it }, streamObserver = observer
        ) {}.getOrThrow()
        assertEquals(listOf("明天见", "早上好"), page)
        assertEquals(listOf(2, 1), counts)
        assertEquals(2, requestCount)
    }

    @Test fun onlyMissingIdsAreRetriedAfterRollback() = local { c ->
        enqueue(stream("""{"r2":"早上好"}"""))
        enqueue(reply("""{"r1":"明天见"}"""))
        val cache = TranslationMemoryCache()
        val history = SlidingTranslationHistory()
        val page = translate(c, cache, history)
        assertEquals(mapOf("r1" to "明天见", "r2" to "早上好"), page.translationsById)
        assertEquals(listOf("r2=早上好", "rollback"), events)
        assertEquals(2, cache.size())
        assertEquals(1, history.size())
        assertEquals(2, requestCount)
        assertTrue(lastMessage().contains("r2"))
        val last = lastMessage()
        assertFalse(last.contains("r2"))
        assertTrue(last.contains("r1"))
    }

    @Test fun properlyClosedLegacyRowsCanBeRepaired() = local { c ->
        enqueue(reply("""[{"id":"r1","translation":"明天见"}]"""))
        enqueue(reply("""{"r2":"早"}"""))
        val page = translate(c, TranslationMemoryCache(), SlidingTranslationHistory())
        assertEquals(listOf("明天见", "早"), page.translationsById.values.toList())
        lastMessage()
        assertFalse(lastMessage().contains("r1"))
    }

    @Test fun partialResponseCannotSmuggleUnknownDuplicateOrUnsafeEntries() = local { c ->
        for (raw in listOf("""{"r1":"好","r1":"坏"}""", """{"r9":"坏"}""", """{"r1":"private-test"}""",
            """{"r1":"好",""", """{"r1":"好"}trash""", """{"r1":""}""", """["好"]""")) {
            assertNull(OnlinePageRepair.missing(raw, request, c, null))
        }
        assertEquals(0, requestCount)
    }

    @Test fun copiedDialogueGetsOneRetryAndFinalResultIsCachedOnce() = local { c ->
        enqueue(stream("""{"r1":"また明日","r2":"早安"}"""))
        enqueue(reply("""{"r1":"明天见"}"""))
        val cache = TranslationMemoryCache()
        val history = SlidingTranslationHistory()
        val page = translate(c, cache, history)
        assertEquals(listOf("r2=早安", "r1=明天见"), events)
        assertEquals("明天见", page.translationsById["r1"])
        assertEquals(2, cache.size())
        assertEquals(1, history.size())
        assertEquals(page.translationsById, translate(c, cache, history).translationsById)
        assertEquals(2, requestCount)
        lastMessage()
        assertFalse(lastMessage().contains("おはよう"))
    }

    @Test fun noGlyphAndCopiedDialogueShareOneCallAndNoRecursiveRetry() = local { c ->
        enqueue(stream("""{"r1":"また明日","r2":"…"}"""))
        enqueue(reply("""{"r2":"早安","r1":"また明日"}"""))
        val cache = TranslationMemoryCache()
        val page = translate(c, cache, SlidingTranslationHistory())
        assertEquals("早安", page.translationsById["r2"])
        assertEquals(1, cache.size())
        assertEquals(listOf("r2=早安"), events)
        assertEquals(2, requestCount)
    }

    @Test fun failedOptionalPassDoesNotEraseGoodBubblesOrLearnBadOnes() = local { c ->
        enqueue(stream("""{"r1":"また明日","r2":"早上好"}"""))
        enqueue(MockResponse().setResponseCode(503))
        val cache = TranslationMemoryCache()
        val page = translate(c, cache, SlidingTranslationHistory())
        assertEquals("早上好", page.translationsById["r2"])
        assertEquals(1, cache.size())
        assertEquals(listOf("r2=早上好"), events)
        assertFalse(page.usedOfflineFallback)
        assertEquals(2, requestCount)
    }

    @Test fun incompleteRepairCannotCommitAndHasNoThirdRequest() = local { c ->
        enqueue(stream("""{"r1":"明天见"}"""))
        enqueue(reply("""{"r1":"重复的编号"}"""))
        val result = ConfigurableApiTranslator(1).translateBatchWithContext(request, c, streamObserver = observer) {}
        assertTrue(result.isFailure)
        assertEquals(listOf("r1=明天见", "rollback"), events)
        assertEquals(2, requestCount)
    }

    @Test fun distinguishTransportSuccessAndAcceptedFixes() = local { c ->
        val timings = mutableListOf<OnlineRequestStageTiming>()
        enqueue(reply("""{"r1":"<unk>","r2":"おはよう"}"""))
        enqueue(reply("""{"r2":"おはよう！","r1":"明天见"}"""))
        val cache = TranslationMemoryCache()
        val page = TranslatorRegistry.translateRegionsWithCache(
            original, LangCode.JA, LangCode.ZH_CN, c, offline = MlKitOfflineTranslator(),
            online = ConfigurableApiTranslator(1), cache = cache, history = SlidingTranslationHistory(),
            onStageTiming = { timings.add(it) }
        ).getOrThrow()
        assertEquals("明天见", page.translationsById["r1"])
        assertEquals("おはよう", page.translationsById["r2"])
        assertEquals(1, cache.size())
        assertEquals(2, requestCount)
        assertTrue(timings.single { it.phase == "API_REPAIR_QUALITY" }.success)
        val decision = timings.single { it.phase == "API_REPAIR_DECISION" }
        assertEquals(2, decision.itemCount)
        assertEquals(1, decision.acceptedCount)
    }

    @Test fun stalePageDoesNotStartRepair() = local { c ->
        var cancelled = false
        try {
            OnlinePageRepair.improve(request, c, listOf("また明日", "早"), { false }, null) { _, _ -> fail() }
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertEquals(0, requestCount)
    }
}
