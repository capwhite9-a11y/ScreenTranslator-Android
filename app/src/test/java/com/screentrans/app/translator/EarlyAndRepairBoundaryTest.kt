package com.screentrans.app.translator

import com.screentrans.app.model.LangCode
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.TextRegion
import com.screentrans.app.model.TranslationItem
import com.screentrans.app.model.TranslationRequest
import com.screentrans.app.model.TranslatorConfig
import java.net.InetAddress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class EarlyAndRepairBoundaryTest {
    private val config = TranslatorConfig(
        enabled = true, endpointUrl = "http://127.0.0.1:1/v1/chat/completions",
        modelOrAppId = "test-local", earlyTranslationEnabled = true,
        repairTranslationEnabled = true, historyContextEnabled = true, historyMaxPages = 2
    )
    private val frame = TextRegion("a", 71, "これは青い", "これは青い",
        sourceBoundsInFrame = PixelBox(10, 20, 50, 80))
    private val first = TranslationItem(frame.regionId, frame.rawOcrText)
    private val other = TranslationItem("b", "これは赤い")
    private val response = CompletableDeferred<Result<List<String>>>()

    private fun request(vararg items: TranslationItem) = TranslationRequest(
        items.map { it.text }, LangCode.JA, LangCode.ZH_CN, items = items.toList())

    private fun confirmed() = requireNotNull(
        EarlyTranslation(request(first), config, 36L, listOf(frame), response)
            .confirm(listOf(frame), listOf(first), mapOf(first.regionId to LangCode.JA))
    )

    @Test fun independentlyCancelledHeadRetriesOnlyConfirmedHeadAndKeepsGoodTail() = runBlocking {
        val calls = mutableListOf<List<String>>()
        val result = withTimeout(3000) {
            confirmed().join(request(other, first), config, 36L, null) { part, _ ->
                calls.add(part.items.map { it.regionId })
                when (part.items) {
                    listOf(other) -> {
                        response.cancel()
                        Result.success(listOf("这是红色"))
                    }
                    listOf(first) -> Result.success(listOf("这是蓝色"))
                    else -> error("Do not repeat the successful tail")
                }
            }
        }
        assertEquals(listOf("这是红色", "这是蓝色"), result.getOrThrow())
        assertEquals(listOf(listOf("b"), listOf("a")), calls)
    }

    @Test fun cancellingTheWholePageMustNotResendTheHead() = runBlocking {
        val tailStarted = CompletableDeferred<Unit>()
        val calls = mutableListOf<String>()
        val page = async {
            confirmed().join(request(other, first), config, 36L, null) { part, _ ->
                calls.add(part.items.single().regionId)
                tailStarted.complete(Unit)
                Result.success(listOf("这是红色"))
            }
        }
        withTimeout(3000) {
            tailStarted.await()
            page.cancelAndJoin()
        }
        response.cancel()
        assertTrue(page.isCancelled)
        assertEquals(listOf("b"), calls)
    }

    @Test fun failedHeadRetriesWhileTailIsStillInFlight() = runBlocking {
        val retryStarted = CompletableDeferred<Unit>()
        val result = withTimeout(3000) {
            confirmed().join(request(first, other), config, 36L, null) { part, _ ->
                if (part.items.single() == other) {
                    response.complete(Result.failure(TranslationException.NetworkError("local")))
                    retryStarted.await()
                    Result.success(listOf("红色"))
                } else {
                    assertEquals(listOf(first), part.items)
                    retryStarted.complete(Unit)
                    Result.success(listOf("蓝色"))
                }
            }
        }
        assertEquals(listOf("蓝色", "红色"), result.getOrThrow())
    }

    @Test fun exactlyOneParallelClaimCanSpendTheRepairBudget() = runBlocking {
        val budget = PageRepairBudget(null)
        val claims = List(16) { async(kotlinx.coroutines.Dispatchers.Default) { budget.tryClaim() } }
        assertEquals(1, claims.count { it.await() })
    }

    private fun reply(entries: Map<String, String>) = MockResponse().setBody(
        JSONObject().put("choices", JSONArray().put(JSONObject().put(
            "message", JSONObject().put("content", JSONObject(entries).toString())
        ))).toString()
    )

    @Test fun missingItemEchoUsesNoThirdRequestOrCacheOrHistorySlotForEcho() = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            server.enqueue(reply(mapOf("b" to "这是红色")))
            server.enqueue(reply(mapOf("a" to first.text)))
            // A third request must fail the count assertion without timing out the test.
            server.enqueue(MockResponse().setResponseCode(503))
            val c = config.copy(endpointUrl = server.url("/v1/chat/completions").toString(),
                earlyTranslationEnabled = false, timeoutMillis = 2500L)
            val cache = TranslationMemoryCache()
            val history = SlidingTranslationHistory()
            val result = TranslatorRegistry.translateRegionsWithCache(
                listOf(first, other), LangCode.JA, LangCode.ZH_CN, c,
                offline = MlKitOfflineTranslator(), online = ConfigurableApiTranslator(1),
                cache = cache, history = history
            ).getOrThrow()
            assertFalse(result.usedOfflineFallback)
            assertEquals("这是红色", result.translationsById["b"])
            assertEquals(1, cache.size())
            assertEquals(1, history.size())
            val pair = LangCode.JA.code + "->" + LangCode.ZH_CN.code
            val turn = history.snapshotForRequest(pair).single()
            assertEquals(listOf("b"), turn.items.map { it.regionId })
            assertEquals(listOf("b"), turn.translations.map { it.regionId })
            assertEquals(2, server.requestCount)
        }
    }
}

