package com.screentrans.app.translator

import com.screentrans.app.model.GlossaryInjectMode
import com.screentrans.app.model.LangCode
import com.screentrans.app.model.TranslationItem
import com.screentrans.app.model.TranslationRequest
import com.screentrans.app.model.TranslatorConfig
import java.net.InetAddress
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Synthetic regression cases. Only the loopback MockWebServer receives requests. */
class OnlineQualityRepairRegressionTest {
    private val dialogue = TranslationItem("a", "いこう")
    private val phrase = TranslationItem("b", "もう少し待ってください")
    private val other = TranslationItem("c", "今日は青い空")
    private val changedKana = "ゆこう"
    private val repeated = "再等等".repeat(4)

    @Test fun changedThreeKanaWithoutHanIsACandidateOnlyForChinese() {
        assertFalse(isKanaHangulPunctuationEcho(dialogue.text, changedKana))
        for (target in listOf(LangCode.ZH_CN, LangCode.ZH_TW)) {
            assertTrue(OnlinePageRepair.needsRepair(dialogue.text, changedKana, target))
            assertTrue(OnlinePageRepair.needsRepair(phrase.text, repeated, target))
            assertFalse(OnlinePageRepair.needsRepair(dialogue.text, "走吧", target))
        }
        for (target in listOf(LangCode.EN, LangCode.JA)) {
            assertFalse(OnlinePageRepair.needsRepair(dialogue.text, changedKana, target))
            assertFalse(OnlinePageRepair.needsRepair(phrase.text, repeated, target))
        }
    }

    @Test fun changedShortSoundsNamesAndNumericSeparatorsStayProtected() {
        for ((src, dst) in listOf(
            "ドン" to "ドーン", "ドーン" to "ドン", "ゴーー" to "ゴゴ", "あーあ" to "ああ", "あっ" to "あぁ", "カッ" to "キッ", "ミカ" to "ミカ",
            "カナコ" to "カナコ", "カナコ" to "カナカ", "ガタン" to "ガタンッ", "キラキラ" to "キラリ", "山田" to "山田", "OK" to "OK",
            "タイムは2.5" to "タイムは25", "いいね" to "真好！"
        )) {
            assertFalse(src, OnlinePageRepair.needsRepair(src, dst, LangCode.ZH_CN))
        }
    }

    @Test fun repeatedPhraseBoundariesMatchTheFinalLayoutGuard() {
        fun repair(result: String) = OnlinePageRepair.needsRepair(phrase.text, result, LangCode.ZH_CN)
        val sequence = "甲乙丙丁戊己庚辛壬癸春夏秋"
        for (width in 2..12) {
            val unit = sequence.take(width)
            val prefix = if (width == 2) "请留意，" else ""
            assertTrue("unit length $width", repair(prefix + unit.repeat(4)))
            assertTrue("embedded $width", repair("前文" + unit.repeat(4) + "后文"))
        }
        assertTrue(repair("等……".repeat(4)))
        assertTrue(repair("再等一下 ".repeat(4).trim()))
        assertFalse(repair("等一下" + "等等".repeat(4))) // 11 characters in total
        assertFalse(repair("稍等片刻".repeat(3))) // 12 characters but only three runs
        assertFalse(repair(sequence.repeat(4))) // period 13 exceeds the upper bound
    }

    private fun local(block: suspend MockWebServer.(TranslatorConfig) -> Unit) = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            server.block(TranslatorConfig(
                enabled = true, endpointUrl = server.url("/v1/chat/completions").toString(),
                modelOrAppId = "local", apiKey = "local-test", timeoutMillis = 2500L,
                repairTranslationEnabled = true, earlyTranslationEnabled = false,
                historyContextEnabled = true, historyMaxPages = 2
            ))
        }
    }

    private fun reply(vararg pairs: Pair<String, String>): MockResponse {
        val content = JSONObject(mapOf(*pairs)).toString()
        val message = JSONObject().put("content", content)
        val choices = JSONArray().put(JSONObject().put("message", message))
        return MockResponse().setBody(JSONObject().put("choices", choices).toString())
    }

    private fun stream(vararg pairs: Pair<String, String>): MockResponse {
        val content = JSONObject(linkedMapOf(*pairs)).toString()
        val delta = JSONObject().put("content", content)
        val choices = JSONArray().put(JSONObject().put("delta", delta))
        val event = JSONObject().put("choices", choices)
        return MockResponse().setHeader("Content-Type", "text/event-stream")
            .setChunkedBody("data: $event\n\ndata: [DONE]\n\n", 7)
    }

    private val stages = mutableListOf<OnlineRequestStageTiming>()
    private val cache = TranslationMemoryCache()
    private val history = SlidingTranslationHistory()
    private val previews = mutableListOf<Pair<String, String>>()
    private val observer = object : TranslationStreamObserver {
        override suspend fun onBubble(id: String, text: String) {
            previews.add(id to text)
        }

        override suspend fun onRollback() {
            previews.clear()
        }
    }

    private suspend fun translate(c: TranslatorConfig, vararg items: TranslationItem) =
        TranslatorRegistry.translateRegionsWithCache(
            items.toList(), LangCode.JA, LangCode.ZH_CN, c,
            offline = MlKitOfflineTranslator(), online = ConfigurableApiTranslator(1),
            cache = cache, history = history, streamObserver = observer,
            onStageTiming = { stages.add(it) }
        ).getOrThrow()

    @Test fun bothDefectsShareOneSubsetRequestAndOnlyAcceptedPreviews() = local { config ->
        enqueue(stream("a" to changedKana, "b" to repeated, "c" to "今天晴朗"))
        enqueue(reply("b" to "请稍等", "a" to "走吧"))
        enqueue(MockResponse().setResponseCode(503))
        val page = translate(config, dialogue, phrase, other)
        assertFalse(page.usedOfflineFallback)
        assertEquals(mapOf("a" to "走吧", "b" to "请稍等", "c" to "今天晴朗"), page.translationsById)
        assertEquals(listOf("c" to "今天晴朗", "a" to "走吧", "b" to "请稍等"), previews)
        val end = stages.single { it.phase == "API_RESPONSE_RECEIVED" }
        assertEquals(2, end.attemptCount)
        assertEquals(5, end.attemptedItems)
        assertEquals(2, stages.single { it.phase == "API_REPAIR_QUALITY" }.itemCount)
        assertEquals(2, stages.single { it.phase == "API_REPAIR_DECISION" }.acceptedCount)
        assertEquals(3, cache.size())
        assertEquals(1, history.size())
        assertEquals(2, requestCount)
    }

    @Test fun rejectionOfAnotherLoopDoesNotDiscardItsValidSiblingOrPolluteMemory() = local { config ->
        val secondLoop = "再等会".repeat(4)
        enqueue(stream("a" to changedKana, "b" to repeated))
        enqueue(reply("a" to "走吧", "b" to secondLoop))
        enqueue(MockResponse().setResponseCode(503))
        val page = translate(config, dialogue, phrase)
        assertEquals("走吧", page.translationsById["a"])
        assertNotEquals(secondLoop, page.translationsById["b"])
        assertEquals(listOf("a" to "走吧"), previews)
        assertTrue(stages.single { it.phase == "API_REPAIR_QUALITY" }.success)
        val decision = stages.single { it.phase == "API_REPAIR_DECISION" }
        assertEquals(2, decision.itemCount)
        assertEquals(1, decision.acceptedCount)
        assertEquals(1, cache.size())
        val pair = LangCode.JA.code + "->" + LangCode.ZH_CN.code
        val saved = history.snapshotForRequest(pair).single()
        assertEquals(listOf("a"), saved.items.map { it.regionId })
        assertEquals(listOf("a"), saved.translations.map { it.regionId })
        assertEquals(2, requestCount)
    }

    @Test fun exactGlossaryProtectionDoesNotSpendTheQualityBudget() = local { config ->
        val items = listOf(dialogue, phrase)
        val request = TranslationRequest(
            items.map { it.text }, LangCode.JA, LangCode.ZH_TW,
            glossary = items.associate { it.text to it.text }, items = items
        )
        val responses = listOf(changedKana, repeated)
        enqueue(MockResponse().setResponseCode(503))
        val result = OnlinePageRepair.improve(request, config, responses, { true }, null) { _, _ -> fail() }
        assertEquals(responses, result)
        assertEquals(0, requestCount)
    }

    @Test fun standaloneGlossarySpellingStreamsAndCachesWithDialogueMarks() = local { config ->
        val withGlossary = config.copy(
            glossaryMode = GlossaryInjectMode.MATCHING_ONLY, glossaryRawText = "いこう->ゆこう"
        )
        val term = TranslationItem("a", "「いこう！」")
        enqueue(stream("a" to "ゆこう！"))
        enqueue(MockResponse().setResponseCode(503))
        val first = translate(withGlossary, term)
        assertTrue(first.unresolvedKanaRegionIds.isEmpty())
        assertEquals(listOf("a" to "ゆこう！"), previews)
        assertEquals(1, cache.size())
        assertEquals(1, history.size())
        val again = translate(withGlossary, term)
        assertEquals(setOf("a"), again.cachedRegionIds)
        assertTrue(again.unresolvedKanaRegionIds.isEmpty())
        assertTrue(stages.none { it.phase.startsWith("API_REPAIR_") })
        assertEquals(1, requestCount)
    }

    @Test fun glossaryDoesNotExemptTheRestOfASentenceOrAPlaceholder() {
        val mapping = mapOf("いこう" to "ゆこう")
        fun review(src: String, dst: String) = OnlinePageRepair.needsRepair(src, dst, LangCode.ZH_CN, mapping)
        assertFalse(review("いこう", "ゆこう"))
        assertTrue(review("いこう", "いける"))
        assertTrue(review("いこうよ", "ゆこう"))
        assertTrue(review("いこう", "ゆこうよ"))
        assertTrue(review("いこう", "<unk>"))
        assertTrue(review("いこう", repeated))
    }

    @Test fun disabledRepairNeverAddsAnHttpAttempt() = local { config ->
        enqueue(reply("a" to changedKana, "b" to repeated))
        enqueue(MockResponse().setResponseCode(503))
        val page = translate(config.copy(repairTranslationEnabled = false), dialogue, phrase)
        assertFalse(page.usedOfflineFallback)
        assertEquals(1, requestCount)
        assertFalse(stages.any { it.phase.startsWith("API_REPAIR_") })
        assertTrue(page.unresolvedKanaRegionIds.isEmpty())
        val end = stages.single { it.phase == "API_RESPONSE_RECEIVED" }
        assertEquals(1, end.attemptCount)
        assertEquals(2, end.attemptedItems)
    }

    @Test fun aMissingIdRepairLeavesNoBudgetForAnotherQualityRequest() = local { config ->
        enqueue(reply("a" to changedKana))
        enqueue(reply("b" to "请稍等"))
        enqueue(MockResponse().setResponseCode(503))
        val page = translate(config, dialogue, phrase)
        assertFalse(page.usedOfflineFallback)
        assertEquals("请稍等", page.translationsById["b"])
        assertEquals(setOf("a"), page.unresolvedKanaRegionIds)
        assertEquals(changedKana, page.rawTranslationsById["a"])
        assertEquals(1, stages.single { it.phase == "API_REPAIR_MISSING" }.itemCount)
        assertFalse(stages.any { it.phase == "API_REPAIR_QUALITY" })
        assertEquals(0, stages.single { it.phase == "API_REPAIR_DECISION" }.acceptedCount)
        assertEquals(1, cache.size())
        val end = stages.single { it.phase == "API_RESPONSE_RECEIVED" }
        assertEquals(2, end.attemptCount)
        assertEquals(3, end.attemptedItems)
        assertEquals(2, requestCount)
    }
}
