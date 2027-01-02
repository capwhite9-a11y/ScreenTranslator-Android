package com.screentrans.app.translator

import com.screentrans.app.model.LangCode
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.TextRegion
import com.screentrans.app.model.TranslationItem
import com.screentrans.app.model.TranslatorConfig
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Real request assembly, SSE, join, repair and memory. All HTTP routes use a loopback server. */
class EarlyTailQualityRepairTest {
    private enum class Case { ACCEPT_BOTH, REJECT_NEW_LOOP, MISSING_FIRST }

    private val source = TextRegion(
        "p1", 73L, "いこう", "いこう", sourceBoundsInFrame = PixelBox(10, 10, 50, 60)
    )
    private val speculative = TranslationItem("p1", source.rawOcrText)
    private val head = speculative.copy(regionId = "r9")
    private val tail = TranslationItem("r2", "もう少し待ってください")
    private val good = TranslationItem("r3", "今日は青い空")
    private val kana = "ゆこう"
    private val loop = "再等等".repeat(4)
    private val badRetry = "再等会".repeat(4)

    private fun reply(vararg entries: Pair<String, String>): MockResponse {
        val content = JSONObject(mapOf(*entries)).toString()
        val message = JSONObject().put("content", content)
        val choices = JSONArray().put(JSONObject().put("message", message))
        return MockResponse().setBody(JSONObject().put("choices", choices).toString())
    }

    private fun stream(vararg entries: Pair<String, String>): MockResponse {
        val content = JSONObject(mapOf(*entries)).toString()
        val delta = JSONObject().put("content", content)
        val choices = JSONArray().put(JSONObject().put("delta", delta))
        val event = JSONObject().put("choices", choices)
        return MockResponse().setHeader("Content-Type", "text/event-stream")
            .setChunkedBody("data: $event\n\ndata: [DONE]\n\n", 7)
    }

    private fun MockWebServer.nextIds(): List<String> {
        val body = requireNotNull(takeRequest(3, TimeUnit.SECONDS)).body.readUtf8()
        val messages = JSONObject(body).getJSONArray("messages")
        val prompt = messages.getJSONObject(messages.length() - 1).getString("content")
        val items = JSONObject(prompt).getJSONArray("items")
        return (0 until items.length()).map { items.getJSONObject(it).getString("id") }
    }

    @Test fun headAndTailShareOneQualityPassAfterIdRebinding() = runCase(Case.ACCEPT_BOTH)

    @Test fun acceptedHeadDoesNotMakeASecondRunawayTailReusable() = runCase(Case.REJECT_NEW_LOOP)

    @Test fun missingTailItemConsumesBudgetBeforeQualityReview() = runCase(Case.MISSING_FIRST)

    private fun runCase(case: Case) = runBlocking {
        val scope = this
        val missing = case == Case.MISSING_FIRST
        val allAccepted = case == Case.ACCEPT_BOTH
        val cache = TranslationMemoryCache()
        val history = SlidingTranslationHistory()
        val stages = CopyOnWriteArrayList<OnlineRequestStageTiming>()
        val previews = CopyOnWriteArrayList<String>()
        val observer = object : TranslationStreamObserver {
            override suspend fun onBubble(id: String, text: String) {
                previews.add("$id=$text")
            }
            override suspend fun onRollback() {
                previews.add("rollback")
            }
        }
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val config = TranslatorConfig(
                enabled = true, endpointUrl = server.url("/v1/chat/completions").toString(),
                modelOrAppId = "local", apiKey = "local-test", timeoutMillis = 3000L,
                earlyTranslationEnabled = true, repairTranslationEnabled = true,
                historyContextEnabled = true, historyMaxPages = 2
            )
            server.enqueue(reply("p1" to kana))
            if (missing) {
                // The intact SSE subset is rolled back before the missing ID is requested.
                server.enqueue(stream("r3" to "今天晴朗"))
                server.enqueue(reply("r2" to loop))
            } else {
                server.enqueue(stream("r2" to loop, "r3" to "今天晴朗"))
                server.enqueue(reply("r2" to (if (allAccepted) "请稍等" else badRetry), "r9" to "走吧"))
            }
            // Fail an unexpected fourth call promptly, even when it never reaches the parser.
            server.enqueue(MockResponse().setResponseCode(503))

            val work = requireNotNull(TranslatorRegistry.beginEarly(
                scope, listOf(source), listOf(speculative), LangCode.JA, LangCode.ZH_CN,
                TranslatorRegistry.PROVIDER_AUTO, config, { true }, { stages.add(it) }, history, cache
            ))
            // Establish request order using the actual HTTP boundary, not a sleep.
            assertEquals(listOf("p1"), server.nextIds())
            assertEquals(0, history.size())
            assertEquals(0, cache.size())
            val final = listOf(head, tail, good)
            val confirmed = requireNotNull(work.confirm(
                listOf(source.copy(regionId = "r9")), final, mapOf("r9" to LangCode.JA)
            ))
            val page = withContext(confirmed) {
                TranslatorRegistry.translateRegionsWithCache(
                    final, LangCode.JA, LangCode.ZH_CN, config,
                    offline = MlKitOfflineTranslator(), online = ConfigurableApiTranslator(1),
                    history = history, cache = cache, streamObserver = observer,
                    onStageTiming = { stages.add(it) }
                ).getOrThrow()
            }
            assertFalse(page.usedOfflineFallback)
            assertEquals(3, server.requestCount)
            assertEquals(listOf("r2", "r3"), server.nextIds())
            assertEquals(if (missing) listOf("r2") else listOf("r9", "r2"), server.nextIds())

            val ends = stages.filter { it.phase == "API_RESPONSE_RECEIVED" }
            assertEquals(2, ends.size)
            assertEquals(1, ends.single { it.head }.attemptCount)
            assertEquals(2, ends.single { !it.head }.attemptCount)
            assertEquals(3, ends.sumOf { it.attemptCount })
            assertEquals(if (missing) 4 else 5, ends.sumOf { requireNotNull(it.attemptedItems) })
            assertEquals(1, stages.single { it.phase == "EARLY_TRANSLATION_REUSED" }.itemCount)
            val supplement = stages.single { it.phase == "API_REPAIR_MISSING" || it.phase == "API_REPAIR_QUALITY" }
            assertEquals(if (missing) "API_REPAIR_MISSING" else "API_REPAIR_QUALITY", supplement.phase)
            assertTrue(supplement.success)
            assertEquals(if (missing) 1 else 2, supplement.itemCount)
            val decision = stages.single { it.phase == "API_REPAIR_DECISION" }
            assertEquals(2, decision.itemCount)
            val accepted = when (case) {
                Case.ACCEPT_BOTH -> 2
                Case.REJECT_NEW_LOOP -> 1
                Case.MISSING_FIRST -> 0
            }
            assertEquals(accepted, decision.acceptedCount)
            assertEquals(if (missing) setOf("r9") else emptySet<String>(), page.unresolvedKanaRegionIds)
            assertEquals("今天晴朗", page.translationsById["r3"])
            assertEquals(if (missing) kana else "走吧", page.rawTranslationsById["r9"])
            assertEquals(if (allAccepted) "请稍等" else loop, page.rawTranslationsById["r2"])
            assertFalse(page.rawTranslationsById.containsKey("p1"))
            val expectedPreview = when (case) {
                Case.ACCEPT_BOTH -> listOf("r3=今天晴朗", "r9=走吧", "r2=请稍等")
                Case.REJECT_NEW_LOOP -> listOf("r3=今天晴朗", "r9=走吧")
                Case.MISSING_FIRST -> listOf("r3=今天晴朗", "rollback")
            }
            assertEquals(expectedPreview, previews)
            val savedIds = when (case) {
                Case.ACCEPT_BOTH -> setOf("r9", "r2", "r3")
                Case.REJECT_NEW_LOOP -> setOf("r9", "r3")
                Case.MISSING_FIRST -> setOf("r3")
            }
            assertEquals(savedIds.size, cache.size())
            assertEquals(1, history.size())
            val pair = LangCode.JA.code + "->" + LangCode.ZH_CN.code
            val saved = history.snapshotForRequest(pair).single()
            assertEquals(savedIds, saved.items.map { it.regionId }.toSet())
            assertEquals(savedIds, saved.translations.map { it.regionId }.toSet())
        }
    }
}
