package com.screentrans.app.translator

import com.screentrans.app.model.ApiProtocol
import com.screentrans.app.model.GlossaryInjectMode
import com.screentrans.app.model.GlossaryTerm
import com.screentrans.app.model.LangCode
import com.screentrans.app.model.TranslationItem
import com.screentrans.app.model.TranslationRequest
import com.screentrans.app.model.TranslatorConfig
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * P2 端到端接线回归测试：
 * 1. 自动术语草稿默认关闭且系统提示词前缀字节不变；开启后自动入队并过滤已存在正式术语与代词；
 * 2. 试译配置强制关闭 autoGlossaryExtractEnabled 与 historyChunkedResetEnabled，不污染草稿；
 * 3. 分块上下文重置通过 TranslatorRegistry 端到端生效，块内前缀稳定、超限回落低水位；
 * 4. 阅读页采纳草稿后下一页使用正式词条，清译文缓存时保留跨页历史。
 */
class P2EnhancementWiringTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun baseConfig(
        autoGlossaryExtractEnabled: Boolean = false,
        historyChunkedResetEnabled: Boolean = false,
        historyMaxPages: Int = 5,
        glossaryRawText: String = ""
    ) = TranslatorConfig(
        providerId = TranslatorRegistry.PROVIDER_ONLINE,
        enabled = true,
        protocol = ApiProtocol.OPENAI_COMPAT,
        endpointUrl = server.url("/v1/chat/completions").toString(),
        apiKey = "sk-test-p2-key",
        modelOrAppId = "deepseek-chat",
        structuredJsonOutput = true,
        historyContextEnabled = true,
        historyMaxPages = historyMaxPages,
        historyChunkedResetEnabled = historyChunkedResetEnabled,
        glossaryMode = GlossaryInjectMode.MATCHING_ONLY,
        glossaryRawText = glossaryRawText,
        autoGlossaryExtractEnabled = autoGlossaryExtractEnabled,
        visionContextEnabled = false
    )

    private fun openAiOkResponse(contentJson: String): MockResponse {
        val body = JSONObject()
            .put("model", "deepseek-chat")
            .put(
                "choices",
                JSONArray().put(
                    JSONObject().put(
                        "message",
                        JSONObject().put("content", contentJson)
                    )
                )
            )
            .toString()
        return MockResponse().setResponseCode(200).setBody(body)
    }

    private val dummyOffline = object : TranslationEngine {
        override val id = TranslatorRegistry.PROVIDER_OFFLINE
        override val displayName = "DummyOffline"
        override val description = "Test double"
        override fun isConfigured(config: TranslatorConfig) = true
        override suspend fun translateBatch(request: TranslationRequest, config: TranslatorConfig): Result<List<String>> =
            Result.success(request.texts.map { "OFFLINE:$it" })
    }

    @Test
    fun `auto glossary disabled by default keeps system prompt clean and ingests zero drafts`() = runBlocking {
        val responseContent = JSONObject()
            .put(
                "translations",
                JSONArray().put(JSONObject().put("id", "r1").put("translation", "爱丽丝走向王都"))
            )
            .put(
                "new_terms",
                JSONArray().put(JSONObject().put("src", "アリス").put("dst", "爱丽丝").put("note", "主角"))
            )
            .toString()
        server.enqueue(openAiOkResponse(responseContent))

        val store = GlossaryDraftStore()
        val cfg = baseConfig(autoGlossaryExtractEnabled = false)
        val outcome = TranslatorRegistry.translateRegionsWithCache(
            items = listOf(TranslationItem("r1", "アリスは王都へ向かった")),
            sourceLang = LangCode.JA,
            targetLang = LangCode.ZH_CN,
            onlineConfig = cfg,
            offline = dummyOffline,
            online = ConfigurableApiTranslator(defaultParseRetries = 0),
            history = SlidingTranslationHistory(),
            draftStore = store
        ).getOrThrow()

        val recorded = server.takeRequest()
        val reqBody = JSONObject(recorded.body.readUtf8())
        val systemContent = reqBody.getJSONArray("messages").getJSONObject(0).getString("content")

        assertFalse("默认关闭时系统提示词不得包含 new_terms", systemContent.contains("new_terms"))
        assertEquals(0, outcome.newGlossaryDraftCount)
        assertTrue("默认关闭时即使服务端返回 new_terms 也不得入队草稿", store.pendingDrafts().isEmpty())
    }

    @Test
    fun `auto glossary enabled injects prompt rule ingests filtered drafts and formats Sakura line`() = runBlocking {
        val responseContent = JSONObject()
            .put(
                "translations",
                JSONArray().put(JSONObject().put("id", "r1").put("translation", "爱丽丝前往王都"))
            )
            .put(
                "new_terms",
                JSONArray()
                    .put(JSONObject().put("src", "アリス").put("dst", "爱丽丝").put("note", "主角"))
                    .put(JSONObject().put("src", "王都").put("dst", "帝都").put("note", "已有词应过滤"))
                    .put(JSONObject().put("src", "私").put("dst", "我").put("note", "代词应过滤"))
            )
            .toString()
        server.enqueue(openAiOkResponse(responseContent))

        val store = GlossaryDraftStore()
        val cfg = baseConfig(
            autoGlossaryExtractEnabled = true,
            glossaryRawText = "王都->王都 # 正式词表已有"
        )
        val outcome = TranslatorRegistry.translateRegionsWithCache(
            items = listOf(TranslationItem("r1", "アリスは王都へ向かった")),
            sourceLang = LangCode.JA,
            targetLang = LangCode.ZH_CN,
            onlineConfig = cfg,
            offline = dummyOffline,
            online = ConfigurableApiTranslator(defaultParseRetries = 0),
            history = SlidingTranslationHistory(),
            draftStore = store
        ).getOrThrow()

        val recorded = server.takeRequest()
        val reqBody = JSONObject(recorded.body.readUtf8())
        val systemContent = reqBody.getJSONArray("messages").getJSONObject(0).getString("content")

        assertTrue("开启自动术语提取时系统提示词应包含 new_terms 协议", systemContent.contains("new_terms"))
        assertEquals(1, outcome.newGlossaryDraftCount)
        val pending = store.pendingDrafts()
        assertEquals(1, pending.size)
        assertEquals("アリス", pending[0].src)
        assertEquals("爱丽丝", pending[0].dst)

        val sakuraLine = store.acceptDraft("アリス")
        assertNotNull(sakuraLine)
        assertEquals("アリス->爱丽丝 # 主角", sakuraLine)
        assertEquals(1, TranslationGlossary.parse(sakuraLine!!).terms.size)
    }

    @Test
    fun appendSakuraGlossaryLine_startsEmptyGlossaryWithoutLeadingNewline() {
        val line = "アリス->爱丽丝 # 主角"
        assertEquals(line, TranslatorRegistry.appendSakuraGlossaryLine("", line))
        assertEquals(line, TranslatorRegistry.appendSakuraGlossaryLine(" \r\n\t ", line))
    }

    @Test
    fun appendSakuraGlossaryLine_preservesExistingTextAndAddsOneNewline() {
        val current = "# 地名\r\n王都\t帝都"
        val line = "アリス->爱丽丝"
        val updated = TranslatorRegistry.appendSakuraGlossaryLine(current, line)
        assertEquals("$current\n$line", updated)
        assertEquals(
            listOf(GlossaryTerm("王都", "帝都"), GlossaryTerm("アリス", "爱丽丝")),
            TranslationGlossary.parse(updated).terms
        )
    }

    @Test
    fun appendSakuraGlossaryLine_skipsOnlyExactWholeLinesAnywhere() {
        val line = "アリス->爱丽丝"
        val current = "王都->帝都\r\n$line\r\nルナ->露娜"
        assertEquals(current, TranslatorRegistry.appendSakuraGlossaryLine(current, line))
        val similar = "$line # 主角"
        assertEquals("$similar\n$line", TranslatorRegistry.appendSakuraGlossaryLine(similar, line))
    }

    @Test
    fun appendSakuraGlossaryLine_trimsTrailingWhitespaceEvenOnDuplicate() {
        val current = "王都->帝都"
        val padded = "$current  \r\n \t\n\n"
        val line = "アリス->爱丽丝"
        assertEquals("$current\n$line", TranslatorRegistry.appendSakuraGlossaryLine(padded, line))
        assertEquals(current, TranslatorRegistry.appendSakuraGlossaryLine(padded, current))
    }

    @Test
    fun invalidIgnoredAndClearedDraftsCannotProduceFormalLines() {
        val store = GlossaryDraftStore()
        val alice = GlossaryDraftCandidate("アリス", "爱丽丝")
        val luna = GlossaryDraftCandidate("ルナ", "露娜")
        store.ingestCandidates(listOf(luna, alice, alice))
        assertEquals(listOf(alice.src, luna.src), store.pendingDrafts().map { it.src })
        assertNull(store.acceptDraft(alice.src, editedDst = " "))
        assertNull(store.acceptDraft(alice.src, editedNote = "主角\nルナ->露娜"))
        assertEquals(2, store.pendingDrafts().size)
        assertTrue(store.ignoreDraft(luna.src))
        store.clearPending()
        assertNull(store.acceptDraft(alice.src))
        assertNull(store.acceptDraft(luna.src))
        assertEquals(GlossaryDraftStatus.IGNORED, store.allDrafts().single().status)
    }

    @Test
    fun acceptedDraftPreservesEnabledModesAndOtherSettings() {
        val store = GlossaryDraftStore()
        store.ingestCandidates(listOf(GlossaryDraftCandidate("アリス", "爱丽丝", "旧备注")))
        val line = requireNotNull(store.acceptDraft("アリス", editedNote = ""))
        assertEquals("アリス->爱丽丝", line)
        val cfg = baseConfig(autoGlossaryExtractEnabled = true, historyChunkedResetEnabled = true)
        for (mode in listOf(GlossaryInjectMode.MATCHING_ONLY, GlossaryInjectMode.FULL)) {
            val current = cfg.copy(glossaryMode = mode)
            val updated = TranslatorRegistry.withAcceptedGlossaryLine(current, line)
            assertEquals(current.copy(glossaryRawText = line), updated)
            assertEquals(updated, TranslatorRegistry.withAcceptedGlossaryLine(updated, line))
        }
    }

    @Test
    fun acceptedDraftRemainsReadableInExistingJsonGlossaries() {
        val store = GlossaryDraftStore()
        store.ingestCandidates(listOf(GlossaryDraftCandidate("アリス", "爱丽丝", "主角 \"Alice\"")))
        val line = requireNotNull(store.acceptDraft("アリス"))
        val existing = """{"source":"王都","target":"帝都","info":"地名","extra":42}"""
        val config = baseConfig(glossaryRawText = "[\n  $existing\n]\n")
        val updated = TranslatorRegistry.withAcceptedGlossaryLine(config, line)
        assertTrue(updated.glossaryRawText.contains(existing))
        val alice = GlossaryTerm("アリス", "爱丽丝", "主角 \"Alice\"")
        assertEquals(
            listOf(GlossaryTerm("王都", "帝都", "地名"), alice),
            TranslationGlossary.parse(updated.glossaryRawText).terms
        )
        assertEquals(updated, TranslatorRegistry.withAcceptedGlossaryLine(updated, line))
        val empty = TranslatorRegistry.withAcceptedGlossaryLine(config.copy(glossaryRawText = "[ ]"), line)
        assertEquals(listOf(alice), TranslationGlossary.parse(empty.glossaryRawText).terms)
    }

    @Test
    fun acceptedDraftEnablesMatchingOnNextPageAndCacheClearKeepsHistory() = runBlocking {
        val store = GlossaryDraftStore()
        val online = ConfigurableApiTranslator(defaultParseRetries = 0)
        val cfg = baseConfig(autoGlossaryExtractEnabled = true, glossaryRawText = "王都->帝都\n")
            .copy(glossaryMode = GlossaryInjectMode.OFF)
        suspend fun translatePage(id: String, text: String, config: TranslatorConfig) =
            TranslatorRegistry.translateRegionsWithCache(
                items = listOf(TranslationItem(id, text)),
                sourceLang = LangCode.JA,
                targetLang = LangCode.ZH_CN,
                onlineConfig = config,
                offline = dummyOffline,
                online = online,
                pageSignature = id,
                draftStore = store
            ).getOrThrow()

        server.enqueue(openAiOkResponse(
            """{"translations":[{"id":"p1","translation":"爱丽丝来了"}],
                "new_terms":[{"src":"アリス","dst":"爱丽丝"}]}"""
        ))
        server.enqueue(openAiOkResponse("""{"translations":[{"id":"p2","translation":"艾莉丝，等一下！"}]}"""))
        TranslatorRegistry.clearTranslationHistory()
        try {
            assertEquals(1, translatePage("p1", "アリスが来た", cfg).newGlossaryDraftCount)
            server.takeRequest()
            val line = requireNotNull(store.acceptDraft("アリス", " 艾莉丝 ", " 主角 "))
            val updated = TranslatorRegistry.withAcceptedGlossaryLine(cfg, line)
            assertEquals(GlossaryInjectMode.MATCHING_ONLY, updated.glossaryMode)
            assertEquals("王都->帝都\nアリス->艾莉丝 # 主角", updated.glossaryRawText)
            assertTrue(store.pendingDrafts().isEmpty())
            assertEquals(GlossaryDraftStatus.ACCEPTED, store.allDrafts().single().status)
            assertNull(store.acceptDraft("アリス"))

            TranslatorRegistry.clearCache()
            assertEquals(1, TranslatorRegistry.translationHistorySize())
            val next = translatePage("p2", "アリス、待って！", updated)
            assertEquals(1, next.historyPagesUsed)
            assertEquals(1, next.matchedGlossaryCount)
            val messages = JSONObject(server.takeRequest().body.readUtf8()).getJSONArray("messages")
            val last = messages.getJSONObject(messages.length() - 1).getString("content")
            assertTrue(last.contains("アリス -> 艾莉丝 (主角)"))
            assertFalse(last.contains("王都"))
        } finally {
            TranslatorRegistry.clearTranslationHistory()
        }
    }

    @Test
    fun `sampleConfig disables autoGlossaryExtractEnabled and historyChunkedResetEnabled`() {
        val raw = baseConfig(
            autoGlossaryExtractEnabled = true,
            historyChunkedResetEnabled = true,
            glossaryRawText = "アリス->爱丽丝"
        )
        val safe = ApiTestClient.sampleConfig(raw)
        assertFalse(safe.autoGlossaryExtractEnabled)
        assertFalse(safe.historyChunkedResetEnabled)
        assertFalse(safe.historyContextEnabled)
        assertFalse(safe.visionContextEnabled)
        assertEquals(GlossaryInjectMode.OFF, safe.glossaryMode)
        assertEquals("", safe.glossaryRawText)
    }

    @Test
    fun `chunked history reset via TranslatorRegistry preserves prefix in block and resets past maxPages`() = runBlocking {
        val history = SlidingTranslationHistory()
        val cfg = baseConfig(
            historyChunkedResetEnabled = true,
            historyMaxPages = 3
        )
        val online = ConfigurableApiTranslator(defaultParseRetries = 0)
        val cache = TranslationMemoryCache()

        // 连续翻译 4 页（maxPages = 3）：前 3 页块内稳定递增，第 4 页触发分块重置回低水位（1 页）
        for (page in 1..4) {
            val id = "p${page}_r1"
            val src = "セリフ第${page}ページ"
            val dst = "台词第${page}页"
            server.enqueue(
                openAiOkResponse(
                    JSONObject()
                        .put("translations", JSONArray().put(JSONObject().put("id", id).put("translation", dst)))
                        .toString()
                )
            )
            val result = TranslatorRegistry.translateRegionsWithCache(
                items = listOf(TranslationItem(id, src)),
                sourceLang = LangCode.JA,
                targetLang = LangCode.ZH_CN,
                onlineConfig = cfg,
                offline = dummyOffline,
                online = online,
                cache = cache,
                pageSignature = "sig_page_$page",
                history = history
            ).getOrThrow()
            assertEquals(dst, result.translationsById[id])
            if (page == 3) {
                assertEquals("第 3 页前应累积 2 页稳定前缀", 2, result.historyPagesUsed)
            }
            if (page == 4) {
                assertEquals("第 4 页前应累积 3 页稳定前缀", 3, result.historyPagesUsed)
            }
        }

        val stats = history.cacheStats()
        assertEquals(HistoryEvictionMode.CHUNKED_RESET, stats.evictionMode)
        assertEquals(4, stats.recordedPages)
        assertEquals("超过 maxPages=3 后应触发 1 次分块重置", 1, stats.prefixResetCount)
        assertEquals("分块重置后窗口应回落到 1 页低水位", 1, stats.currentWindowPages)
    }
}
