package com.screentrans.app.translator

import com.screentrans.app.model.*
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OnlineRecoveryTest {
    private val items = listOf(TranslationItem("f26_r1", "また明日"), TranslationItem("f26_r0", "おはよう"))
    private val request = TranslationRequest(items.map { it.text }, LangCode.JA, LangCode.ZH_CN, items = items)
    private val events = CopyOnWriteArrayList<String>()
    private val stages = CopyOnWriteArrayList<OnlineRequestStageTiming>()
    private val calls = CopyOnWriteArrayList<HttpSample>()
    private val cache = TranslationMemoryCache()
    private val history = SlidingTranslationHistory()
    private val observer = object : TranslationStreamObserver {
        override suspend fun onBubble(id: String, text: String) { events.add("$id=$text") }
        override suspend fun onRollback() { events.add("rollback") }
    }
    private val offline = object : TranslationEngine {
        override val id = TranslatorRegistry.PROVIDER_OFFLINE
        override val displayName = "offline"
        override val description = ""
        override suspend fun translateBatch(request: TranslationRequest, config: TranslatorConfig): Result<List<String>> =
            error("online-only attempted offline")
    }
    private fun local(block: suspend MockWebServer.(TranslatorConfig) -> Unit) = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            server.block(TranslatorConfig(enabled = true, modelOrAppId = "local-test", timeoutMillis = 2000L,
                endpointUrl = server.url("/v1/chat/completions").toString(), earlyTranslationEnabled = true,
                onlineOnlyEnabled = true, historyContextEnabled = true))
        }
    }
    private fun reply(json: String) = MockResponse().setBody(JSONObject().put("choices", JSONArray().put(
        JSONObject().put("message", JSONObject().put("content", json)))).toString())
    private fun event(json: String) = "data: " + JSONObject().put("choices", JSONArray().put(
        JSONObject().put("delta", JSONObject().put("content", json)))) + "\n\n"
    private suspend fun page(c: TranslatorConfig, retries: Int = 0) = withContext(HttpTimings(false, calls::add)) {
        TranslatorRegistry.translateRegionsWithCache(
            items, LangCode.JA, LangCode.ZH_CN, c, offline, ConfigurableApiTranslator(retries),
            cache = cache, history = history, streamObserver = observer, onStageTiming = stages::add
        )
    }

    @Test fun compactIdsStayInjectiveAndHistoryIsNotMutated() {
        val ids = listOf(0, 1, 25, 26, 676, 123456789, Long.MAX_VALUE).flatMap { n ->
            listOf(1, 12, 123).map { slot -> TranslationItem("f${n}_r$slot", "test") }
        }
        val all = request.copy(items = ids, texts = ids.map { it.text })
        val compressed = requireNotNull(CompactPageIds.create(all)).request.items
        assertEquals(ids.size, compressed.map { it.regionId }.toSet().size)
        assertTrue(compressed.zip(ids).all { (a, b) -> a.regionId.length < b.regionId.length })
        assertNull(CompactPageIds.create(request.copy(visionImageDataUrl = "test")))
        assertNull(CompactPageIds.create(request.copy(items = listOf(items.first(), items.first()))))
        for (bad in listOf("f00_r1", "f1_r01", "x", "BA0", "f1_r-1", "f9999999999999999999_r1")) {
            assertNull(CompactPageIds.create(request.copy(items = listOf(items[0].copy(regionId = bad), items[1]))))
        }
        val previous = items.map { it.copy(regionId = it.regionId.replace("26", "25")) }
        val turn = TranslationHistoryTurn("old", previous, previous)
        val map = requireNotNull(CompactPageIds.create(request.copy(historyTurns = listOf(turn))))
        assertEquals("Z1", map.request.historyTurns.single().items.first().regionId)
        assertEquals("f25_r1", turn.items.first().regionId)
        assertNull(CompactPageIds.create(request.copy(historyTurns = listOf(turn.copy(items = items)))))
    }

    @Test fun compactSseRestoresOutOfOrderIdsAndMeasuresOneCall() = local { config ->
        enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setChunkedBody(
            event("""{"BA0":"早上好","BA1":"明天见"}""") + "data: [DONE]\n\n", 5))
        val answer = page(config).getOrThrow()
        assertEquals(mapOf("f26_r0" to "早上好", "f26_r1" to "明天见"), answer.translationsById)
        assertEquals(listOf("f26_r0=早上好", "f26_r1=明天见"), events.toList())
        assertFalse(answer.usedOfflineFallback)
        val sample = calls.single()
        assertTrue(sample.stream && sample.completed && sample.headersNs!! in sample.startNs..sample.endNs)
        assertEquals(6, sample.idChars)
        assertFalse(takeRequest().body.readUtf8().contains("f26_r"))
        assertEquals(2, cache.size())
        assertEquals(1, history.size())
    }

    @Test fun staleCompactKeyRollsBackAndNeverFallsBack() = local { config ->
        enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
            event("""{"BA0":"早上好","Z1":"明天见"}""") + "data: [DONE]\n\n"))
        assertTrue(page(config).isFailure)
        assertEquals(listOf("f26_r0=早上好", "rollback"), events.toList())
        assertEquals(1, requestCount)
        assertEquals(0, cache.size())
        assertEquals(0, history.size())
    }

    @Test fun realSocketTimeoutRollsBackThenOnlyRetriesSmallerOnlineParts() = local { config ->
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                if (body.contains("BA1") && body.contains("BA0")) {
                    val part = event("""{"BA1":"稍后见",""")
                    return MockResponse().setHeader("Content-Type", "text/event-stream")
                        .setBody(part + "data: [DONE]\n\n").throttleBody(part.toByteArray().size.toLong(), 3, TimeUnit.SECONDS)
                }
                return if (body.contains("BA1")) reply("""{"BA1":"明天见"}""").setBodyDelay(60L, TimeUnit.MILLISECONDS)
                    else reply("""{"BA0":"早上好"}""")
            }
        }
        val r = page(config).getOrThrow()
        assertFalse(r.usedOfflineFallback)
        assertEquals(mapOf("f26_r1" to "明天见", "f26_r0" to "早上好"), r.translationsById)
        assertEquals(listOf("f26_r1=稍后见", "rollback"), events.toList())
        assertEquals(3, requestCount)
        assertEquals(3, calls.size)
        assertEquals(2, calls.count { it.count == 1 && it.completed })
        assertEquals(1, stages.count { it.phase == "API_ONLINE_RECOVERY" })
        assertEquals(2, cache.size())
        assertEquals(1, history.size())
    }

    @Test fun permanentTimeoutBoundedAndNoPartialWrite() = local { config ->
        repeat(5) { enqueue(MockResponse().setResponseCode(504)) }
        val failure = page(config).exceptionOrNull()
        assertTrue(failure is TranslationException.NetworkError)
        assertTrue(TranslationFeedback.isSafe(failure!!.message.orEmpty()))
        assertTrue(requestCount in 2..3)
        assertEquals(0, history.size())
        assertEquals(0, cache.size())
        assertTrue(events.isEmpty())
    }

    @Test fun noRetryForAuthOrRateLimit() = local { config ->
        for (code in listOf(401, 403, 429)) {
            enqueue(MockResponse().setResponseCode(code))
            assertTrue(page(config).isFailure)
        }
        assertEquals(3, requestCount)
        assertEquals(0, history.size())
    }

    @Test fun truncatedStreamRecoversWithPlainJsonAndSameIds() = local { config ->
        enqueue(MockResponse().setBody(event("""{"BA1":"临时值",""")))
        enqueue(reply("""{"BA0":"早安","BA1":"明天见"}"""))
        val answer = page(config, 1).getOrThrow()
        assertEquals(mapOf("f26_r0" to "早安", "f26_r1" to "明天见"), answer.translationsById)
        assertFalse(answer.usedOfflineFallback)
        assertEquals(listOf("f26_r1=临时值", "rollback"), events.toList())
        assertEquals(listOf(true, false), calls.map { it.stream })
        assertTrue(calls.all { it.status == 200 && it.failure == null })
        assertEquals(2, requestCount)
        assertTrue(JSONObject(takeRequest().body.readUtf8()).optBoolean("stream"))
        assertFalse(JSONObject(takeRequest().body.readUtf8()).optBoolean("stream"))
        assertEquals(2, cache.size())
        assertEquals(1, history.size())
    }

    @Test fun truncatedJsonEnvelopeCanRecoverOnce() = local { config ->
        enqueue(MockResponse().setBody("""{"choices":["""))
        enqueue(reply("""{"BA0":"早安","BA1":"明天见"}"""))
        assertFalse(page(config, 1).getOrThrow().usedOfflineFallback)
        assertEquals(2, requestCount)
        assertEquals(listOf(true, false), calls.map { it.stream })
    }

    @Test fun failedSecondAttemptWithMissingIdIsNotSuccess() = local { config ->
        enqueue(MockResponse().setBody(event("""{"BA1":"临时值",""")))
        enqueue(reply("""{"BA0":"早安"}"""))
        assertTrue(page(config, 1).isFailure)
        assertEquals(listOf("f26_r1=临时值", "rollback"), events.toList())
        assertEquals(2, requestCount)
        assertEquals(0, cache.size())
        assertEquals(0, history.size())
    }

    @Test fun refusalOrHttpErrorsAreNotReplayed() = local { config ->
        val rejected = listOf(
            MockResponse().setBody("data: " + """{"choices":[{"delta":{"refusal":"no"}}]}""" + "\n\n"),
            MockResponse().setBody("""{"choices":[{"message":{"refusal":"no","content":""}}]}"""),
            MockResponse().setBody("""{"choices":[{"finish_reason":"content_filter","message":{"content":""}}]}"""),
            MockResponse().setBody("""{"error":{"code":429}}"""),
            MockResponse().setResponseCode(403),
            MockResponse().setResponseCode(429)
        )
        for ((index, response) in rejected.withIndex()) {
            enqueue(response)
            assertTrue(page(config, 1).isFailure)
            assertEquals(index + 1, requestCount)
        }
        assertEquals(listOf(200, 200, 200, 200, 403, 429), calls.map { it.status })
        assertEquals(0, cache.size())
        assertEquals(0, history.size())
    }

    @Test fun contactLineNeverSharesTheBodyParagraphOrGoesOnline() {
        val contact = "mail : person+test ＠ example . org"
        val body = "本日もありがとうございました"
        val items = listOf(TranslationItem("a", body), TranslationItem("b", contact))
        val allowed = TranslationContentFilter.filterOutboundItems(items).allowedItems
        assertEquals(listOf("a"), allowed.map { it.regionId })
        val rows = (0..5).map {
            val top = 70 + it * 21
            OcrBlockInfo(it, if (it == 5) contact else body + it,
                PixelBox(44, top, 380, top + 29), confidence = .98f)
        }
        val result = com.screentrans.app.ocr.TextBlockMerger.groupStructuredBlocks(rows, 1L, 900, 1600)
        assertEquals(listOf(5, 1), result.map { it.sourceLineBoxesInFrame.size })
        assertFalse(result.first().rawOcrText.contains("＠"))
        assertTrue(result.last().rawOcrText.contains("＠"))
    }

    @Test fun simultaneousTimeoutsOfConfirmedHeadAndTailRecoverIndependently() = local { config ->
        val source = TextRegion(items[0].regionId, 26L, items[0].text, items[0].text,
            sourceBoundsInFrame = PixelBox(20, 100, 47, 200))
        val countHead = java.util.concurrent.atomic.AtomicInteger()
        val countTail = java.util.concurrent.atomic.AtomicInteger()
        val started = java.util.concurrent.CountDownLatch(2)
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val json = JSONObject(request.body.readUtf8())
                val messages = json.getJSONArray("messages")
                val last = JSONObject(messages.getJSONObject(messages.length()-1).getString("content"))
                val entries = last.getJSONArray("items")
                if (entries.length() != 1) return MockResponse().setResponseCode(400)
                val id = entries.getJSONObject(0).getString("id")
                val index = if (id == "BA1") countHead.incrementAndGet() else countTail.incrementAndGet()
                if (index == 1) {
                    started.countDown()
                    if (!started.await(1500, TimeUnit.MILLISECONDS)) return MockResponse().setResponseCode(400)
                    return MockResponse().setResponseCode(504)
                }
                return reply(JSONObject().put(id, if (id == "BA1") "明天见" else "早上好").toString())
            }
        }
        val headRequest = request.copy(items = items.take(1), texts = request.texts.take(1))
        val failed = kotlinx.coroutines.CompletableDeferred(
            Result.failure<List<String>>(TranslationException.ApiError(504, "test")))
        val work = EarlyTranslation(headRequest, config, history.currentGeneration(), listOf(source), failed)
        val confirmed = requireNotNull(work.confirm(listOf(source), items, mapOf(source.regionId to LangCode.JA)))
        val answer = withContext(confirmed) { page(config, 1).getOrThrow() }
        assertEquals(mapOf("f26_r0" to "早上好", "f26_r1" to "明天见"), answer.translationsById)
        assertFalse(answer.usedOfflineFallback)
        assertEquals(2, countHead.get())
        assertEquals(2, countTail.get())
        assertEquals(2, stages.count { it.phase == "API_ONLINE_RECOVERY" })
        assertEquals(2, calls.count { it.status == 504 })
        assertEquals(2, calls.count { it.status == 200 })
        assertEquals(2, cache.size())
        assertEquals(1, history.size())
    }

    @Test fun incompleteOnlineSettingsDoNotSelectOfflineEngine() = local { config ->
        val result = page(config.copy(modelOrAppId = ""), 1)
        assertTrue(result.isFailure)
        assertTrue(TranslationFeedback.isSafe(result.exceptionOrNull()!!.message.orEmpty()))
        assertEquals(0, requestCount)
        assertEquals(0, cache.size())
        assertEquals(0, history.size())
    }

    @Test fun explicitServerQuotaErrorInSseDoesNotCostARetry() = local { config ->
        enqueue(MockResponse().setBody("data: " + """{"error":{"type":"insufficient_quota"}}""" + "\n\n"))
        assertTrue(page(config, 1).isFailure)
        assertEquals(1, requestCount)
        assertEquals(0, cache.size())
    }

    @Test fun invalidatedPageDoesNotRetryOrCommit() = runBlocking {
        val error = Result.failure<List<String>>(TranslationException.ApiError(408, "test"))
        var valid = true
        var sent = 0
        try {
            OnlineRecovery().recover(error, request, { valid }, { _, _ -> valid = false }) {
                sent++
                Result.success(listOf("不会使用"))
            }
            fail()
        } catch (_: CancellationException) {}
        assertEquals(0, sent)
    }

    @Test fun failedSubsetOnlyOnceNoImageNoHistory() = runBlocking {
        val failure = Result.failure<List<String>>(TranslationException.ApiError(408, "test"))
        val recovery = OnlineRecovery()
        val single = request.copy(items = items.take(1), texts = request.texts.take(1), visionImageDataUrl = "private",
            historyTurns = listOf(TranslationHistoryTurn("old", items, items)))
        var retryCount = 0
        repeat(2) {
            assertTrue(recovery.recover(failure, single, { true }, { _, _ -> }) {
                assertNull(it.visionImageDataUrl)
                assertTrue(it.historyTurns.isEmpty())
                assertEquals(1, it.items.size)
                retryCount++
                failure
            }.isFailure)
        }
        assertEquals(1, retryCount)
    }

    @Test fun orderedTextBlocksInJsonOrSseStillRequireCorrectIds() = local { config ->
        val blocks = JSONArray().put(JSONObject().put("type", "text").put("text", """{"BA1":"明天见","""))
            .put(JSONObject().put("type", "output_text").put("text", """"BA0":"早上好"}"""))
        fun envelope(key: String) = JSONObject().put("choices", JSONArray().put(JSONObject()
            .put(key, JSONObject().put("content", blocks)))).toString()
        enqueue(MockResponse().setBody(envelope("message")))
        enqueue(MockResponse().setBody("data: " + envelope("delta") + "\n\ndata: [DONE]\n\n"))
        for (i in 1..2) {
            val answer = page(config, 1).getOrThrow()
            assertEquals(mapOf("f26_r1" to "明天见", "f26_r0" to "早上好"), answer.translationsById)
            assertFalse(answer.usedOfflineFallback)
            assertEquals(i, requestCount)
            cache.clear()
        }
        blocks.put(JSONObject().put("type", "refusal").put("refusal", "blocked"))
        enqueue(MockResponse().setBody(envelope("message")))
        assertTrue(page(config, 1).isFailure)
        assertEquals(3, requestCount)
        assertEquals(0, cache.size())
    }

    @Test fun unknownBlocksAndMissingIdsCannotMaskIncompleteTranslation() = local { config ->
        for (kind in listOf("tool_call", "reasoning", "text")) {
            val blocks = JSONArray().put(JSONObject().put("type", kind).put("text", """{"BA0":"早上好"}"""))
            val message = JSONObject().put("content", blocks)
            enqueue(MockResponse().setBody(JSONObject().put("choices", JSONArray().put(JSONObject()
                .put("message", message))).toString()))
            assertTrue(page(config).isFailure)
        }
        assertEquals(3, requestCount)
        assertEquals(0, history.size())
        assertEquals(0, cache.size())
    }

    @Test fun explicitSizeRejectionSplitsOnlyFailedInputAndRestoresOrder() = local { config ->
        for (code in listOf(400, 413)) {
            var count = 0
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = request.body.readUtf8()
                    if (body.contains("BA1") && body.contains("BA0")) {
                        count++
                        return MockResponse().setResponseCode(code)
                            .setBody(if (code == 400) """{"error":{"code":"context_length_exceeded"}}""" else "")
                    }
                    if (body.contains("data:image") || body.contains("oldPage") || body.contains("\"stream\":true"))
                        return MockResponse().setResponseCode(403)
                    return if (body.contains("BA1")) reply("""{"BA1":"明天见"}""")
                        else reply("""{"BA0":"早上好"}""")
                }
            }
            val output = page(config.copy(historyContextEnabled = false), 1).getOrThrow()
            assertEquals(1, count)
            assertFalse(output.usedOfflineFallback)
            assertEquals(mapOf("f26_r1" to "明天见", "f26_r0" to "早上好"), output.translationsById)
            cache.clear()
        }
        assertEquals(6, requestCount)
        assertEquals(2, stages.count { it.phase == "API_ONLINE_RECOVERY" })
    }

    @Test fun badInputAndAnUnsplittableOversizeRequestAreNotRepeated() = local { config ->
        enqueue(MockResponse().setResponseCode(400).setBody("invalid request"))
        assertTrue(page(config, 1).isFailure)
        enqueue(MockResponse().setResponseCode(413))
        val result = TranslatorRegistry.translateRegionsWithCache(items.take(1), LangCode.JA, LangCode.ZH_CN,
            config, offline, ConfigurableApiTranslator(1), history = history)
        assertTrue(result.isFailure)
        assertEquals(2, requestCount)
        assertEquals(0, history.size())
    }
}
