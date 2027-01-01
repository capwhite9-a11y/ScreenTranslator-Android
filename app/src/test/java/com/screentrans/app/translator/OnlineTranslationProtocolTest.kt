package com.screentrans.app.translator

import com.screentrans.app.model.GlossaryInjectMode
import com.screentrans.app.model.GlossaryTerm
import com.screentrans.app.model.LangCode
import com.screentrans.app.model.TranslationHistoryTurn
import com.screentrans.app.model.TranslationItem
import com.screentrans.app.model.TranslationRequest
import com.screentrans.app.model.TranslatorConfig
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OnlineTranslationProtocolTest {

    // ---- TranslationGlossary tests ----

    @Test
    fun parse_blankInputReturnsEmptyResult() {
        val result = TranslationGlossary.parse("   \n\t  ")
        assertTrue(result.terms.isEmpty())
        assertTrue(result.warnings.isEmpty())
        assertEquals("empty", result.detectedFormat)
    }

    @Test
    fun parse_sakuraFormatWithCommentsAndInlineNotes() {
        val raw = """
            # Character names
            // Another comment
            \\ Escaped comment
            太郎->太郎君 # 主角
            花子->小花
        """.trimIndent()
        val result = TranslationGlossary.parse(raw)
        assertEquals("sakura", result.detectedFormat)
        assertTrue(result.warnings.isEmpty())
        assertEquals(2, result.terms.size)
        assertEquals(GlossaryTerm("太郎", "太郎君", "主角"), result.terms[0])
        assertEquals(GlossaryTerm("花子", "小花", ""), result.terms[1])
    }

    @Test
    fun parse_tsvAndFourSpaceFormats() {
        val raw = "Shinji\t真嗣\t男主\nAsuka    明日香    女主"
        val result = TranslationGlossary.parse(raw)
        assertEquals("tsv", result.detectedFormat)
        assertTrue(result.warnings.isEmpty())
        assertEquals(
            listOf(
                GlossaryTerm("Shinji", "真嗣", "男主"),
                GlossaryTerm("Asuka", "明日香", "女主")
            ),
            result.terms
        )
    }

    @Test
    fun parse_jsonFormatSupportsStandardAndAliasKeys() {
        val raw = """
            [
              {"src": "NERV", "dst": "NERV机关", "info": "组织"},
              {"source": "EVA", "target": "初号机", "note": "机体"}
            ]
        """.trimIndent()
        val result = TranslationGlossary.parse(raw)
        assertEquals("json", result.detectedFormat)
        assertTrue(result.warnings.isEmpty())
        assertEquals(2, result.terms.size)
        assertEquals(GlossaryTerm("NERV", "NERV机关", "组织"), result.terms[0])
        assertEquals(GlossaryTerm("EVA", "初号机", "机体"), result.terms[1])
    }

    @Test
    fun parse_invalidJsonAndMalformedOrConflictingLinesWarnWithoutThrowing() {
        val badJson = TranslationGlossary.parse("[{\"src\": ")
        assertEquals("json", badJson.detectedFormat)
        assertTrue(badJson.terms.isEmpty())
        assertEquals(1, badJson.warnings.size)

        val raw = """
            Hero->英雄
            hero->勇者
            bad line without delimiter
            ->missing source
        """.trimIndent()
        val result = TranslationGlossary.parse(raw)
        assertEquals(1, result.terms.size)
        assertEquals("英雄", result.terms[0].target)
        assertEquals(3, result.warnings.size)
        assertTrue(result.warnings[0].contains("第 2 行"))
        assertTrue(result.warnings[1].contains("第 3 行"))
        assertTrue(result.warnings[2].contains("第 4 行"))
    }

    @Test
    fun selectForPage_respectsOffFullAndMatchingOnlyCaseInsensitive() {
        val terms = listOf(
            GlossaryTerm("Guild", "公会"),
            GlossaryTerm("Mana", "魔力"),
            GlossaryTerm("Potion", "药水")
        )
        assertTrue(TranslationGlossary.selectForPage(terms, GlossaryInjectMode.OFF, listOf("guild")).isEmpty())
        assertEquals(terms, TranslationGlossary.selectForPage(terms, GlossaryInjectMode.FULL, listOf("unrelated")))
        val matched = TranslationGlossary.selectForPage(
            terms = terms,
            mode = GlossaryInjectMode.MATCHING_ONLY,
            sourceTexts = listOf("Welcome to the GUILD hall!", "Need more potion.")
        )
        assertEquals(listOf(terms[0], terms[2]), matched)
    }

    @Test
    fun fingerprint_isStableAndSensitiveToChanges() {
        val termsA = listOf(GlossaryTerm("太郎", "太郎君", "主角"))
        val termsB = listOf(GlossaryTerm(" 太郎 ", "太郎君", " 主角 "))
        val termsC = listOf(GlossaryTerm("太郎", "阿太", "主角"))
        assertEquals("", TranslationGlossary.fingerprint(emptyList()))
        assertEquals(TranslationGlossary.fingerprint(termsA), TranslationGlossary.fingerprint(termsB))
        assertEquals(64, TranslationGlossary.fingerprint(termsA).length)
        assertNotEquals(TranslationGlossary.fingerprint(termsA), TranslationGlossary.fingerprint(termsC))
    }

    // ---- SlidingTranslationHistory tests ----

    @Test
    fun history_recordsChronologicallyAndExcludesCurrentPage() {
        val history = SlidingTranslationHistory(defaultMaxPages = 3, defaultTokenBudget = 4000)
        val p1 = listOf(TranslationItem("f1_r0", "おはよう"))
        val p2 = listOf(TranslationItem("f2_r0", "こんにちは"))
        history.recordPage("ja->zh-CN", "sig1", p1, mapOf("f1_r0" to "早上好"))
        history.recordPage("ja->zh-CN", "sig2", p2, mapOf("f2_r0" to "你好"))

        val full = history.snapshotForRequest("ja->zh-CN", currentPageSignature = "sig3")
        assertEquals(listOf("sig1", "sig2"), full.map { it.pageSignature })

        val withoutCurrent = history.snapshotForRequest("ja->zh-CN", currentPageSignature = "sig2")
        assertEquals(listOf("sig1"), withoutCurrent.map { it.pageSignature })
    }

    @Test
    fun history_deduplicatesRetranslatedPageAndSwitchesLangPairCleanly() {
        val history = SlidingTranslationHistory(defaultMaxPages = 3, defaultTokenBudget = 4000)
        val p1 = listOf(TranslationItem("f1_r0", "hello"))
        val p2 = listOf(TranslationItem("f2_r0", "world"))
        history.recordPage("en->zh-CN", "sig1", p1, mapOf("f1_r0" to "你好"))
        history.recordPage("en->zh-CN", "sig2", p2, mapOf("f2_r0" to "世界"))
        history.recordPage("en->zh-CN", "sig1", p1, mapOf("f1_r0" to "哈喽"))

        val afterUpdate = history.snapshotForRequest("en->zh-CN")
        assertEquals(listOf("sig2", "sig1"), afterUpdate.map { it.pageSignature })
        assertEquals("哈喽", afterUpdate.last().translations.first().text)

        // Switching language pair clears old history
        history.recordPage("ja->zh-CN", "sig3", listOf(TranslationItem("f3_r0", "はい")), mapOf("f3_r0" to "好的"))
        assertEquals(1, history.size())
        assertTrue(history.snapshotForRequest("en->zh-CN").isEmpty())
        assertEquals(listOf("sig3"), history.snapshotForRequest("ja->zh-CN").map { it.pageSignature })
    }

    @Test
    fun history_ignoresEmptyPagesAndEnforcesMaxPagesAndTokenBudget() {
        val history = SlidingTranslationHistory(defaultMaxPages = 2, defaultTokenBudget = 4000)
        history.recordPage("en->zh-CN", "empty1", listOf(TranslationItem("r0", "hi")), emptyMap())
        history.recordPage("en->zh-CN", "empty2", listOf(TranslationItem("r0", "hi")), mapOf("r0" to "   "))
        assertEquals(0, history.size())

        history.recordPage("en->zh-CN", "p1", listOf(TranslationItem("r1", "one")), mapOf("r1" to "一"))
        history.recordPage("en->zh-CN", "p2", listOf(TranslationItem("r2", "two")), mapOf("r2" to "二"))
        history.recordPage("en->zh-CN", "p3", listOf(TranslationItem("r3", "three")), mapOf("r3" to "三"))
        assertEquals(2, history.size())
        assertEquals(listOf("p2", "p3"), history.snapshotForRequest("en->zh-CN").map { it.pageSignature })

        // Token budget eviction keeps only most recent fitting page(s)
        val longText = "あ".repeat(220)
        val budgetHistory = SlidingTranslationHistory(defaultMaxPages = 6, defaultTokenBudget = 420)
        budgetHistory.recordPage("ja->zh-CN", "old", listOf(TranslationItem("r0", longText)), mapOf("r0" to longText))
        assertEquals(1, budgetHistory.size())
        budgetHistory.recordPage("ja->zh-CN", "new", listOf(TranslationItem("r1", "短い")), mapOf("r1" to "简短"))
        assertEquals(listOf("new"), budgetHistory.snapshotForRequest("ja->zh-CN").map { it.pageSignature })
    }

    // ---- OnlineTranslationContract tests ----

    @Test
    fun assembleOpenAiMessages_maintainsCacheFriendlyPrefixAcrossAppendedPages() {
        val glossary = listOf(GlossaryTerm("Senpai", "前辈", "称呼"))
        val turn1 = TranslationHistoryTurn(
            pageSignature = "p1",
            items = listOf(TranslationItem("f1_r0", "Good morning")),
            translations = listOf(TranslationItem("f1_r0", "早上好"))
        )
        val turn2 = TranslationHistoryTurn(
            pageSignature = "p2",
            items = listOf(TranslationItem("f2_r0", "Let's go, Senpai")),
            translations = listOf(TranslationItem("f2_r0", "走吧，前辈"))
        )
        val config = TranslatorConfig(
            historyContextEnabled = true,
            historyMaxPages = 3,
            glossaryMode = GlossaryInjectMode.FULL,
            structuredJsonOutput = true
        )

        val currentItems = listOf(TranslationItem("f3_r0", "Wait for me!"))
        val payload1 = OnlineTranslationContract.assembleOpenAiMessages(
            request = TranslationRequest(
                texts = currentItems.map { it.text },
                sourceLang = LangCode.EN,
                targetLang = LangCode.ZH_CN,
                items = currentItems,
                historyTurns = listOf(turn1),
                glossaryTerms = glossary,
                glossaryMode = GlossaryInjectMode.FULL
            ),
            alignedItems = currentItems,
            config = config
        )
        val payload2 = OnlineTranslationContract.assembleOpenAiMessages(
            request = TranslationRequest(
                texts = currentItems.map { it.text },
                sourceLang = LangCode.EN,
                targetLang = LangCode.ZH_CN,
                items = currentItems,
                historyTurns = listOf(turn1, turn2),
                glossaryTerms = glossary,
                glossaryMode = GlossaryInjectMode.FULL
            ),
            alignedItems = currentItems,
            config = config
        )

        assertNotNull(payload1.responseFormat)
        assertEquals("json_object", payload1.responseFormat?.optString("type"))
        assertEquals(1, payload1.includedHistoryPages)
        assertEquals(2, payload2.includedHistoryPages)
        assertEquals(1, payload1.matchedGlossaryCount)

        // Roles: system (contract) -> system (full glossary) -> user/assistant history -> user (current)
        assertEquals("system", payload2.messages.getJSONObject(0).getString("role"))
        assertEquals("system", payload2.messages.getJSONObject(1).getString("role"))
        assertEquals("user", payload2.messages.getJSONObject(2).getString("role"))
        assertEquals("assistant", payload2.messages.getJSONObject(3).getString("role"))
        assertEquals("user", payload2.messages.getJSONObject(4).getString("role"))
        assertEquals("assistant", payload2.messages.getJSONObject(5).getString("role"))
        assertEquals("user", payload2.messages.getJSONObject(6).getString("role"))

        // Prefix [0..3] must be byte-identical after appending turn2
        for (i in 0..3) {
            assertEquals(
                payload1.messages.getJSONObject(i).toString(),
                payload2.messages.getJSONObject(i).toString()
            )
        }
    }

    @Test
    fun assembleOpenAiMessages_matchingOnlyGlossaryGoesIntoVolatileUserPrompt() {
        val items = listOf(TranslationItem("f1_r0", "Grab the Sword!"))
        val request = TranslationRequest(
            texts = items.map { it.text },
            sourceLang = LangCode.EN,
            targetLang = LangCode.ZH_CN,
            items = items,
            glossary = mapOf("Shield" to "盾牌"),
            glossaryTerms = listOf(GlossaryTerm("Sword", "圣剑")),
            glossaryMode = GlossaryInjectMode.MATCHING_ONLY
        )
        val payload = OnlineTranslationContract.assembleOpenAiMessages(
            request = request,
            alignedItems = items,
            config = TranslatorConfig(historyContextEnabled = false, glossaryMode = GlossaryInjectMode.MATCHING_ONLY)
        )
        assertEquals(2, payload.messages.length()) // system + user (no glossary system message!)
        assertEquals(1, payload.matchedGlossaryCount)
        val userContent = payload.messages.getJSONObject(1).getString("content")
        assertTrue(userContent.contains("GLOSSARY:"))
        assertTrue(userContent.contains("Sword -> 圣剑"))
        assertFalse(userContent.contains("Shield"))
        assertFalse(payload.usedVision)
    }

    @Test
    fun assembleOpenAiMessages_buildsVisionContentOnlyWhenEnabledAndPresent() {
        val items = listOf(TranslationItem("f1_r0", "Hey!"))
        val dataUrl = "data:image/jpeg;base64,/9j/4AAQ"
        val request = TranslationRequest(
            texts = items.map { it.text },
            sourceLang = LangCode.EN,
            targetLang = LangCode.ZH_CN,
            items = items,
            visionImageDataUrl = dataUrl
        )
        val withVision = OnlineTranslationContract.assembleOpenAiMessages(
            request = request,
            alignedItems = items,
            config = TranslatorConfig(structuredJsonOutput = false),
            includeVision = true
        )
        assertTrue(withVision.usedVision)
        assertNull(withVision.responseFormat)
        val contentArray = withVision.messages.getJSONObject(1).get("content") as JSONArray
        assertEquals(2, contentArray.length())
        assertTrue(contentArray.getJSONObject(0).getString("text").contains("reading order"))
        assertTrue(contentArray.getJSONObject(0).getString("text").contains("original input id"))
        assertEquals(dataUrl, contentArray.getJSONObject(1).getJSONObject("image_url").getString("url"))

        val withoutVision = OnlineTranslationContract.assembleOpenAiMessages(
            request = request,
            alignedItems = items,
            config = TranslatorConfig(),
            includeVision = false
        )
        assertFalse(withoutVision.usedVision)
        assertTrue(withoutVision.messages.getJSONObject(1).get("content") is String)
    }

    @Test
    fun parseAndValidateResponse_supportsShapesRealignsOutOfOrderAndRejectsViolations() {
        val items = listOf(
            TranslationItem("f1_r0", "First"),
            TranslationItem("f1_r1", "Second")
        )

        // OBJECT_WITH_TRANSLATIONS_ARRAY out of order + markdown fence
        val fenced = "```json\n{\"translations\":[{\"id\":\"f1_r1\",\"translation\":\"第二\"},{\"id\":\"f1_r0\",\"translation\":\"第一\"}]}\n```"
        val objRes = OnlineTranslationContract.parseAndValidateResponse(fenced, 2, items).getOrThrow()
        assertEquals(ResponseShape.OBJECT_WITH_TRANSLATIONS_ARRAY, objRes.shape)
        assertEquals(listOf("第一", "第二"), objRes.translations)

        // LEGACY_ARRAY
        val arrJson = """[{"id":"f1_r1","translation":"二"},{"id":"f1_r0","translation":"一"}]"""
        val arrRes = OnlineTranslationContract.parseAndValidateResponse(arrJson, 2, items).getOrThrow()
        assertEquals(ResponseShape.LEGACY_ARRAY, arrRes.shape)
        assertEquals(listOf("一", "二"), arrRes.translations)

        // OBJECT_WITH_TRANSLATIONS_MAP
        val mapJson = """{"translations":{"f1_r0":"甲","f1_r1":"乙"}}"""
        val mapRes = OnlineTranslationContract.parseAndValidateResponse(mapJson, 2, items).getOrThrow()
        assertEquals(ResponseShape.OBJECT_WITH_TRANSLATIONS_MAP, mapRes.shape)
        assertEquals(listOf("甲", "乙"), mapRes.translations)

        // Direct ID_MAP for single item
        val singleMap = OnlineTranslationContract.parseAndValidateResponse(
            """{"f1_r0":"唯一"}""",
            1,
            listOf(items[0])
        ).getOrThrow()
        assertEquals(ResponseShape.ID_MAP, singleMap.shape)
        assertEquals(listOf("唯一"), singleMap.translations)

        // Strict bijection failures
        assertTrue(
            OnlineTranslationContract.parseAndValidateResponse(
                """{"translations":[{"id":"f1_r0","translation":"甲"},{"id":"f1_r0","translation":"乙"}]}""",
                2,
                items
            ).isFailure
        )
        assertTrue(
            OnlineTranslationContract.parseAndValidateResponse(
                """{"translations":[{"id":"f1_r0","translation":"甲"}]}""",
                2,
                items
            ).isFailure
        )
        assertTrue(
            OnlineTranslationContract.parseAndValidateResponse(
                """{"translations":[{"id":"f1_r0","translation":"甲"},{"id":"f1_r1","translation":"乙"},{"id":"f1_r9","translation":"幻觉"}]}""",
                2,
                items
            ).isFailure
        )
        assertTrue(
            OnlineTranslationContract.parseAndValidateResponse(
                """{"translations":[{"id":"f1_r0","translation":"甲"},{"id":"f1_r1","translation":"   "}]}""",
                2,
                items
            ).isFailure
        )

        // Legacy texts mode
        val legacyRes = OnlineTranslationContract.parseAndValidateResponse("""["A","B"]""", 2, null).getOrThrow()
        assertEquals(ResponseShape.STRING_ARRAY, legacyRes.shape)
        assertEquals(listOf("A", "B"), legacyRes.translations)
    }

    @Test
    fun errorClassifiers_detectContextFormatAndVisionErrors() {
        assertTrue(OnlineTranslationContract.isContextLengthError(400, "This model's maximum context length is 4096 tokens"))
        assertTrue(OnlineTranslationContract.isContextLengthError(413, "prompt is too long"))
        assertFalse(OnlineTranslationContract.isContextLengthError(500, "context_length"))

        assertTrue(OnlineTranslationContract.isResponseFormatUnsupportedError(400, "Unknown parameter: response_format"))
        assertTrue(OnlineTranslationContract.isResponseFormatUnsupportedError(422, "json_object is not supported"))
        assertFalse(OnlineTranslationContract.isResponseFormatUnsupportedError(404, "response_format"))

        assertTrue(OnlineTranslationContract.isVisionUnsupportedError(400, "Model does not support image input"))
        assertTrue(OnlineTranslationContract.isVisionUnsupportedError(422, "content must be a string"))
        assertFalse(OnlineTranslationContract.isVisionUnsupportedError(401, "vision"))
    }
}
