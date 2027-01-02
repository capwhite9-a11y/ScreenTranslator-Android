package com.screentrans.app.translator

import com.screentrans.app.model.LangCode
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.TextRegion
import com.screentrans.app.model.TranslationItem
import com.screentrans.app.model.TranslationRequest
import com.screentrans.app.model.TranslatorConfig
import com.screentrans.app.ocr.b3.EarlyOcrRead
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class EarlyTranslationTest {
    private val c = TranslatorConfig(enabled = true, modelOrAppId = "local",
        endpointUrl = "http://127.0.0.1:1/v1/chat/completions", earlyTranslationEnabled = true)
    private val region = TextRegion("p1", 123, "こんにちは", "こんにちは", sourceBoundsInFrame = PixelBox(10,10,50,50))
    private val early = TranslationItem("p1", region.rawOcrText)
    private val late = early.copy(regionId = "r9")
    private val other = TranslationItem("r4", "また明日")
    private fun request(vararg items: TranslationItem) = TranslationRequest(
        items.map { it.text }, LangCode.JA, LangCode.ZH_CN, items = items.toList())
    private val answers = CompletableDeferred<Result<List<String>>>()
    private fun trial() = EarlyTranslation(request(early), c, 9, listOf(region), answers)
    private fun confirm() = requireNotNull(trial().confirm(listOf(region.copy(regionId = late.regionId)),
        listOf(late, other), mapOf("r9" to LangCode.JA)))
    private val events = mutableListOf<String>()
    private val observer = object : TranslationStreamObserver {
        override suspend fun onBubble(id: String, text: String) { events.add("$id=$text") }
        override suspend fun onRollback() { events.add("rollback") }
    }

    @Test fun headAndTailNeverBlockEachOtherAndRenumberingIsSafe() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val preview = CompletableDeferred<Unit>()
        val sink = object : TranslationStreamObserver by observer {
            override suspend fun onBubble(id: String, text: String) {
                observer.onBubble(id, text)
                if (id == "r9") preview.complete(Unit)
            }
        }
        val result = async {
            confirm().join(request(other, late), c, 9, sink) { part, s ->
                assertEquals(listOf(other), part.items)
                requireNotNull(s).onAttemptStart()
                entered.complete(Unit)
                release.await()
                s.onBubble("r4", "明天见")
                Result.success(listOf("明天见"))
            }
        }
        withTimeout(2000) {
            entered.await()
            answers.complete(Result.success(listOf("你好")))
            preview.await()
            assertEquals(listOf("r9=你好"), events)
            release.complete(Unit)
            assertEquals(listOf("明天见","你好"), result.await().getOrThrow())
        }
    }

    @Test fun expiredFrameDifferentBoundsReadingsAndLanguageCannotBind() {
        val same = region.copy(regionId = "r9")
        for (bad in listOf(same.copy(frameId = 124), same.copy(rawOcrText = "おはよう"),
            same.copy(sourceBoundsInFrame = PixelBox(11,10,50,50)), same.copy(sourceLineBoxesInFrame = emptyList()))) {
            assertNull(trial().confirm(listOf(bad), listOf(late), mapOf("r9" to LangCode.JA)))
        }
        assertNull(trial().confirm(listOf(same), listOf(late), mapOf("r9" to LangCode.KO)))
        assertNull(trial().confirm(listOf(same), listOf(late.copy(text = "新しい")), mapOf("r9" to LangCode.JA)))
        assertTrue(answers.isCancelled)
    }

    @Test fun closePendingLinesAreNotShippedAlone() {
        assertFalse(EarlyOcrRead.separated(region, listOf(PixelBox(51, 10, 80, 50))))
        assertTrue(EarlyOcrRead.separated(region, listOf(PixelBox(220, 300, 250, 350))))
    }

    @Test fun onlyEarlyItemsNeedNoSecondCall() = runBlocking {
        answers.complete(Result.success(listOf("你好")))
        val result = confirm().join(request(late), c, 9, observer) { _, _ -> error("duplicate request") }
        assertEquals(listOf("你好"), result.getOrThrow())
        assertEquals(listOf("r9=你好"), events)
    }

    @Test fun tailRetryReplaysOnlyCompletedHeadInNewAttempt() = runBlocking {
        answers.complete(Result.success(listOf("你好")))
        val first = CompletableDeferred<Unit>()
        val sink = object : TranslationStreamObserver by observer {
            override suspend fun onBubble(id: String, text: String) {
                observer.onBubble(id, text)
                if (id == "r9") first.complete(Unit)
            }
        }
        val result = confirm().join(request(late, other), c, 9, sink) { _, preview ->
            val s = requireNotNull(preview)
            s.onAttemptStart()
            withTimeout(2000) { first.await() }
            s.onBubble("r4","旧")
            s.onRollback()
            s.onAttemptStart()
            s.onBubble("r4","新")
            Result.success(listOf("新"))
        }
        assertEquals(listOf("r9=你好","r4=旧","rollback","r9=你好","r4=新"), events)
        assertEquals(listOf("你好","新"), result.getOrThrow())
    }

    @Test fun failedHeadRetriesOnlyItsUncachedItems() = runBlocking {
        answers.complete(Result.failure(TranslationException.NetworkError("offline")))
        val calls = mutableListOf<List<TranslationItem>>()
        val result = confirm().join(request(late, other), c, 9, null) { part, _ ->
            calls.add(part.items)
            Result.success(listOf(if (part.items.first() == late) "你好" else "明天见"))
        }
        assertEquals(listOf(listOf(other), listOf(late)), calls)
        assertEquals(listOf("你好", "明天见"), result.getOrThrow())
    }

    @Test fun historyResetDiscardsSpeculationAndSendsTheWholePage() = runBlocking {
        val result = confirm().join(request(late, other), c, 10, observer) { part, _ ->
            assertEquals(listOf(late, other), part.items)
            Result.success(listOf("现在", "明天"))
        }
        assertTrue(answers.isCancelled)
        assertEquals(listOf("现在", "明天"), result.getOrThrow())
    }

    @Test fun mixedPageReusesHeadOnlyWithCurrentExplicitSourceHistory() = runBlocking {
        val mixed = request(late, other).copy(sourceLang = LangCode.AUTO,
            historyTurns = listOf(com.screentrans.app.model.TranslationHistoryTurn("prev", listOf(other), listOf(other))))
        answers.complete(Result.success(listOf("你好")))
        val joined = confirm().join(mixed, c, 9, null, verifySourceHistory = { head ->
            head.sourceLang == LangCode.JA && head.historyTurns.isEmpty()
        }) { rest, _ ->
            assertEquals(listOf(other), rest.items)
            assertEquals(mixed.historyTurns, rest.historyTurns)
            Result.success(listOf("明天见"))
        }
        assertEquals(listOf("你好", "明天见"), joined.getOrThrow())
        val rejected = confirm().join(mixed, c, 9, null, verifySourceHistory = { false }) { all, _ ->
            assertEquals(mixed, all)
            Result.success(listOf("重新", "明天见"))
        }
        assertEquals("重新", rejected.getOrThrow().first())
    }

    @Test fun changedEndpointOrTargetNeverReusesResults() = runBlocking {
        val result = confirm().join(request(late, other).copy(targetLang = LangCode.EN),
            c.copy(modelOrAppId = "other"), 9, observer) { part, _ ->
            assertEquals(2, part.items.size)
            Result.success(listOf("Hello","Tomorrow"))
        }
        assertEquals("Hello", result.getOrThrow().first())
        assertTrue(answers.isCancelled)
    }

    @Test fun visionDraftsOrDisabledNeverSend() = runBlocking {
        for (cfg in listOf(c.copy(visionContextEnabled = true), c.copy(autoGlossaryExtractEnabled = true),
            c.copy(earlyTranslationEnabled = false), c.copy(enabled = false))) {
            assertNull(TranslatorRegistry.beginEarly(this, listOf(region), listOf(early), LangCode.JA, LangCode.ZH_CN,
                TranslatorRegistry.PROVIDER_AUTO, cfg, { true }, { fail() }))
        }
        assertNull(TranslatorRegistry.beginEarly(this, listOf(region), listOf(early), LangCode.JA, LangCode.ZH_CN,
            TranslatorRegistry.PROVIDER_AUTO, c, { false }, { fail() }))
    }

    @Test fun emptyMixedHistoryStillRequiresAnExplicitSourceCheck() = runBlocking {
        answers.complete(Result.success(listOf("你好")))
        val mixed = request(late).copy(sourceLang = LangCode.AUTO)
        var verified = false
        val result = confirm().join(mixed, c, 9, null, verifySourceHistory = {
            verified = true
            false
        }) { part, _ ->
            assertEquals(mixed, part)
            Result.success(listOf("重查"))
        }
        assertTrue(verified)
        assertEquals(listOf("重查"), result.getOrThrow())
    }

    @Test fun headOnlyPageRetainsItsRealHistoryUsageWithoutAnExtraCall() = runBlocking {
        val scope = this
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val cfg = c.copy(endpointUrl = server.url("/v1/chat/completions").toString(),
                historyContextEnabled = true, historyMaxPages = 2)
            server.enqueue(MockResponse().setBody(JSONObject().put("choices", JSONArray().put(
                JSONObject().put("message", JSONObject().put("content", """{"p1":"你好"}""")))).toString()))
            val hist = SlidingTranslationHistory()
            val pair = LangCode.JA.code + "->" + LangCode.ZH_CN.code
            hist.recordPage(pair, "past", listOf(other), mapOf("r4" to "明天见"))
            val cache = TranslationMemoryCache()
            val work = requireNotNull(TranslatorRegistry.beginEarly(scope, listOf(region), listOf(early), LangCode.JA,
                LangCode.ZH_CN, TranslatorRegistry.PROVIDER_AUTO, cfg, { true }, {}, hist, cache))
            val match = requireNotNull(work.confirm(listOf(region), listOf(early), mapOf("p1" to LangCode.JA),
                sourceSignature = { "current" }))
            val events = mutableListOf<OnlineRequestStageTiming>()
            val result = withContext(match) {
                TranslatorRegistry.translateRegionsWithCache(listOf(early), LangCode.JA, LangCode.ZH_CN, cfg,
                    offline = MlKitOfflineTranslator(), online = ConfigurableApiTranslator(1),
                    history = hist, cache = cache, streamObserver = observer,
                    onStageTiming = { events.add(it) }).getOrThrow()
            }
            assertEquals(1, server.requestCount)
            assertEquals(1, result.historyPagesUsed)
            assertEquals(1, result.attemptedHistoryPages)
            assertEquals(1, events.single { it.phase == "EARLY_TRANSLATION_REUSED" }.itemCount)
            assertEquals("current", match.sourcePageSignature)
        }
    }

    @Test fun realHttpStartsDuringOcrAndOnlyFinalPageCommitsCacheAndHistory() = runBlocking {
        val scope = this
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val cfg = c.copy(endpointUrl = server.url("/v1/chat/completions").toString())
            fun reply(s: String) = MockResponse().setBody(JSONObject().put("choices", JSONArray().put(
                JSONObject().put("message", JSONObject().put("content", s)))).toString())
            server.enqueue(reply("""{"p1":"你好"}"""))
            server.enqueue(reply("""{"r4":"明天见"}"""))
            val hist = SlidingTranslationHistory()
            val cache = TranslationMemoryCache()
            val work = requireNotNull(TranslatorRegistry.beginEarly(scope, listOf(region), listOf(early), LangCode.JA,
                LangCode.ZH_CN, TranslatorRegistry.PROVIDER_AUTO, cfg, { true }, {}, hist, cache))
            val body = requireNotNull(server.takeRequest(3, TimeUnit.SECONDS)).body.readUtf8()
            assertTrue(body.contains("こんにちは"))
            assertFalse(body.contains("また明日"))
            assertEquals(0, hist.size())
            assertEquals(0, cache.size())
            val final = listOf(late, other, late.copy(regionId = "r10"))
            val match = requireNotNull(work.confirm(listOf(region.copy(regionId = "r9")), final, mapOf("r9" to LangCode.JA)))
            val result = withContext(match) {
                TranslatorRegistry.translateRegionsWithCache(final, LangCode.JA, LangCode.ZH_CN, cfg,
                    offline = MlKitOfflineTranslator(), online = ConfigurableApiTranslator(1),
                    history = hist, cache = cache, streamObserver = observer).getOrThrow()
            }
            assertEquals(mapOf("r9" to "你好", "r4" to "明天见", "r10" to "你好"), result.translationsById)
            val tail = requireNotNull(server.takeRequest(3, TimeUnit.SECONDS)).body.readUtf8()
            assertTrue(tail.contains("また明日"))
            assertFalse(tail.contains("こんにちは"))
            assertEquals(2, server.requestCount)
            assertEquals(2, cache.size())
            assertEquals(1, hist.size())
            assertNull(TranslatorRegistry.beginEarly(scope, listOf(region), listOf(early), LangCode.JA, LangCode.ZH_CN,
                TranslatorRegistry.PROVIDER_AUTO, cfg, { true }, { fail() }, hist, cache))
        }
    }
}
