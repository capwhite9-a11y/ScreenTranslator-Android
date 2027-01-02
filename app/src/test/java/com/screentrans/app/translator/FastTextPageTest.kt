package com.screentrans.app.translator

import com.screentrans.app.model.*
import com.screentrans.app.service.PageHttpStatus
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class FastTextPageTest {
    private val items = (1..22).map { TranslationItem("f22_r$it", "Sample phrase $it") }
    private val page = TranslationRequest(items.map { it.text }, LangCode.EN, LangCode.ZH_CN, items = items)
    private val config = TranslatorConfig(enabled = true, fastTextEnabled = true, onlineOnlyEnabled = true,
        modelOrAppId = "local", visionContextEnabled = true, historyMaxPages = 3, autoGlossaryExtractEnabled = true)
    private val history = SlidingTranslationHistory()
    private val cache = TranslationMemoryCache()
    private val stages = CopyOnWriteArrayList<OnlineRequestStageTiming>()
    private val offlineCalls = AtomicInteger()
    private val offline = object : TranslationEngine {
        override val id = TranslatorRegistry.PROVIDER_OFFLINE
        override val displayName = "offline"
        override val description = ""
        override suspend fun translateBatch(request: TranslationRequest, config: TranslatorConfig): Result<List<String>> {
            offlineCalls.incrementAndGet()
            return Result.success(request.texts.map { "本地" })
        }
    }

    private fun local(dispatch: (JSONObject) -> MockResponse,
        block: suspend MockWebServer.(TranslatorConfig) -> Unit) = runBlocking {
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = dispatch(JSONObject(request.body.readUtf8()))
            }
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            server.block(config.copy(endpointUrl = server.url("/v1/chat/completions").toString(), timeoutMillis = 3000))
        }
    }

    private suspend fun execute(c: TranslatorConfig, input: List<TranslationItem> = items,
        observer: TranslationStreamObserver? = null) = TranslatorRegistry.translateRegionsWithCache(
        input, LangCode.EN, LangCode.ZH_CN, c, offline, ConfigurableApiTranslator(0),
        cache = cache, history = history, streamObserver = observer, visionImageDataUrl = "data:image/jpeg;base64,TEST",
        onStageTiming = stages::add
    )

    private fun parts(body: JSONObject): JSONArray {
        val messages = body.getJSONArray("messages")
        return JSONObject(messages.getJSONObject(messages.length() - 1).getString("content")).getJSONArray("items")
    }
    private fun reply(items: JSONArray, sse: Boolean = false): MockResponse {
        val answer = JSONObject()
        for (i in items.length() - 1 downTo 0) {
            val row = items.getJSONObject(i)
            answer.put(row.getString("id"), "译文" + row.getString("text").substringAfterLast(" "))
        }
        val choice = JSONObject().put(if (sse) "delta" else "message", JSONObject().put("content", answer.toString()))
        val data = JSONObject().put("choices", JSONArray().put(choice)).toString()
        return if (sse) MockResponse().setBody("data: $data\n\ndata: [DONE]\n\n") else MockResponse().setBody(data)
    }

    @Test fun optInOnlyPreservesLanguageAndHistoryChoices() {
        for (c in listOf(config.copy(fastTextEnabled = false), config.copy(enabled = false),
            config.copy(protocol = ApiProtocol.DEEPL), config.copy(protocol = ApiProtocol.CUSTOM_JSON))) {
            assertSame(c, FastTextPage.effective(c))
        }
        assertFalse(FastTextPage.effective(config.copy(historyContextEnabled = false)).historyContextEnabled)
        assertFalse(FastTextPage.effective(config.copy(historyMaxPages = 0)).historyContextEnabled)
        assertTrue(FastTextPage.effective(config).requiresOnlineTranslation)
        assertFalse(FastTextPage.effective(config.copy(onlineOnlyEnabled = false)).requiresOnlineTranslation)
    }

    @Test fun onlyDenseRequestsAreSplitIntoContiguousWeightedHalves() {
        assertFalse(FastTextPage.shouldSplit(items.take(13)))
        assertTrue(FastTextPage.shouldSplit(items.take(14)))
        val long = items.take(6).map { it.copy(text = "long ".repeat(10)) }
        assertTrue(FastTextPage.shouldSplit(long))
        assertFalse(FastTextPage.shouldSplit(long.take(1)))
        val skewed = listOf(long[0].copy(text = "a".repeat(300))) + items
        val halves = balancedHalves(skewed)
        assertEquals(skewed, halves.flatten())
        assertEquals(2, halves.size)
        assertTrue(halves.first().size < 5)
    }

    @Test fun densePageIsConcurrentUsesOnePriorAndNoImageThenAllFromCache() {
        val both = CountDownLatch(2)
        val bodies = CopyOnWriteArrayList<JSONObject>()
        val emitted = CopyOnWriteArrayList<String>()
        val observer = object : TranslationStreamObserver {
            override suspend fun onBubble(id: String, text: String) { emitted.add("$id=$text") }
            override suspend fun onRollback() { emitted.add("rollback") }
        }
        repeat(3) { i ->
            val id = "f${i}_r1"
            history.recordPage("en->zh-CN", "prior$i", listOf(TranslationItem(id, "Past line $i")), mapOf(id to "前文$i"))
        }
        local({ body ->
            bodies.add(body)
            both.countDown()
            if (!both.await(2, TimeUnit.SECONDS)) MockResponse().setResponseCode(500)
            else reply(parts(body), true)
        }) { c ->
            val input = items + items[0].copy(regionId = "f22_r23") + TranslationItem("f22_r24", "JMCOMIC")
            val out = execute(c, input, observer).getOrThrow()
            assertEquals(2, requestCount)
            assertEquals(0, offlineCalls.get())
            assertEquals(1, out.historyPagesUsed)
            assertFalse(out.usedVisionContext)
            assertFalse(out.attemptedVisionContext)
            assertEquals(1, history.size())
            assertEquals(setOf("f22_r24"), out.blockedRegionIds)
            assertEquals(23, out.translationsById.size)
            assertEquals("译文1", out.translationsById["f22_r23"])
            assertEquals(23, emitted.size)
            for (i in 1..22) assertTrue("f22_r$i=译文$i" in emitted)
            for (b in bodies) {
                assertTrue(b.getBoolean("stream"))
                assertEquals(4, b.getJSONArray("messages").length())
                assertFalse("data:image" in b.toString() || "JMCOMIC" in b.toString() || "new_terms" in b.toString())
            }
            assertEquals(22, stages.last().itemCount)
            assertEquals(2, stages.last().attemptCount)
            val again = execute(c, input).getOrThrow()
            assertEquals(23, again.cachedRegionIds.size)
            assertEquals(2, requestCount)
        }
    }

    @Test fun onlyCacheMissesDetermineTheNextBatchSize() = local({ reply(parts(it)) }) { c ->
        execute(c, items.take(11)).getOrThrow()
        val out = execute(c).getOrThrow()
        assertEquals(2, requestCount)
        assertEquals(11, out.cachedRegionIds.size)
        assertEquals(11, stages.last().itemCount)
    }

    @Test fun onlyTimedOutHalfIsRetried() {
        val n = AtomicInteger()
        local({ body ->
            val group = parts(body)
            if (group.getJSONObject(0).getString("text").endsWith(" 1") && n.incrementAndGet() == 1)
                MockResponse().setResponseCode(504)
            else reply(group)
        }) { c ->
            val out = execute(c).getOrThrow()
            assertEquals(22, out.translationsById.size)
            assertEquals(3, requestCount)
            assertEquals(0, offlineCalls.get())
            assertEquals(1, stages.count { it.phase == "API_ONLINE_RECOVERY" })
        }
    }

    @Test fun rateLimitRollsBackAndDoesNotCommitTheSuccessfulSibling() {
        val limited = java.util.concurrent.atomic.AtomicBoolean(true)
        val started = CountDownLatch(1)
        val events = CopyOnWriteArrayList<String>()
        val observer = object : TranslationStreamObserver {
            override suspend fun onBubble(id: String, text: String) { events.add(id); started.countDown() }
            override suspend fun onRollback() { events.add("rollback") }
        }
        local({ body ->
            val group = parts(body)
            if (limited.get() && group.getJSONObject(0).getString("text").endsWith(" 1")) {
                started.await(2, TimeUnit.SECONDS)
                MockResponse().setResponseCode(429)
            } else reply(group, true)
        }) { c ->
            val result = execute(c, observer = observer)
            assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("限流"))
            assertEquals("rollback", events.last())
            assertEquals(0, history.size())
            assertEquals(0, offlineCalls.get())
            assertEquals(2, requestCount)
            limited.set(false)
            assertTrue(execute(c, observer = observer).getOrThrow().cachedRegionIds.isEmpty())
            assertEquals(4, requestCount)
        }
    }

    @Test fun optionalFallbackReplacesWholePageOnce() = local({ MockResponse().setResponseCode(401) }) { c ->
        val out = execute(c.copy(onlineOnlyEnabled = false)).getOrThrow()
        assertTrue(out.usedOfflineFallback)
        assertEquals(setOf("本地"), out.translationsById.values.toSet())
        assertEquals(1, offlineCalls.get())
        assertEquals(0, history.size())
    }

    @Test fun cancelledPageStopsBothRequests() = runBlocking {
        val both = CompletableDeferred<Unit>()
        val started = AtomicInteger()
        val stopped = AtomicInteger()
        val job = launch {
            FastTextPage.translate(page, null) { _, _ ->
                if (started.incrementAndGet() == 2) both.complete(Unit)
                try { awaitCancellation() } finally { stopped.incrementAndGet() }
            }
        }
        withTimeout(2000) { both.await(); job.cancelAndJoin() }
        assertEquals(2, stopped.get())
    }

    @Test fun networkDurationDoesNotDoubleCountParallelTimeAndDoesNotAcceptRawFailureText() {
        val stats = PageHttpStatus()
        assertNull(stats.label())
        val sample = HttpSample(0L, 5_000_000L, null, 11, false, false, false, 0, 0, "TIMEOUT", true, true)
        stats.record(sample)
        stats.record(sample.copy(startNs = 2_000_000, endNs = 6_000_000, failure = null, status = 200))
        assertEquals("请求2次 · 6毫秒 · 等待响应头时超时", stats.label())
        val failure = TranslationFeedback.onlineOnlyFailure(TranslationException.ApiError(504, "sensitive"))
        assertTrue(TranslationFeedback.isSafe(TranslationFeedback.withTimeoutDetail(failure.message, stats.timeout)))
        assertEquals(TranslationFeedback.NETWORK_FAILED, TranslationFeedback.withTimeoutDetail("sensitive", stats.timeout))
    }
}
