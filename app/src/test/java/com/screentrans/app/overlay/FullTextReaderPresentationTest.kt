package com.screentrans.app.overlay

import com.screentrans.app.model.LangCode
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.RegionStatus
import com.screentrans.app.model.TextRegion
import com.screentrans.app.model.TranslationItem
import com.screentrans.app.model.TranslationRequest
import com.screentrans.app.model.TranslatorConfig
import com.screentrans.app.translator.TranslationEngine
import com.screentrans.app.translator.TranslationMemoryCache
import com.screentrans.app.translator.TranslatorRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FullTextReaderPresentationTest {
    private val region = TextRegion(
        regionId = "body",
        frameId = 1L,
        rawOcrText = "raw",
        mergedSourceText = "merged",
        sourceBoundsInFrame = PixelBox(20, 20, 90, 90)
    )

    @Test
    fun filteredSnapshotDiscardsStaleDataAndShowsOnlyOcrAndReason() {
        val filtered = region.copy(
            status = RegionStatus.FILTERED_NON_BODY,
            fallbackReason = "页码",
            sentToTranslatorText = "stale input",
            rawTranslatedText = "stale output",
            translatedText = "stale translation",
            translationFromCache = true,
            translationEngineId = TranslatorRegistry.PROVIDER_ONLINE,
            columnTextsInOrder = listOf("one", "two")
        )
        val card = filtered.toReaderCard("online", 0, 0) { error("No diagnostics for filtered cards") }
        assertEquals(ReaderTranslationSource.FILTERED, card.source)
        assertEquals(listOf("OCR 原文" to "raw", "过滤原因" to "页码"), card.sections().map { it.label to it.value })
        assertTrue(card.sentToTranslatorText.isEmpty())
        assertTrue(card.translatedText.isEmpty())
        assertTrue(card.rawTranslatedText.isEmpty())
        assertTrue(card.engineLabel.isEmpty())
        assertTrue(card.mergedSourceText.isEmpty())
    }

    @Test
    fun legacyCardsCannotInferRequestFromMergedTextOrEngineLabel() {
        val card = region.copy(translatedText = "legacy").toReaderCard("在线 API", 0, 0) { "" }
        assertEquals(ReaderTranslationSource.UNKNOWN, card.source)
        assertTrue(card.sections().none { it.label.contains("输入") || it.value == "merged" })
    }

    @Test
    fun cachedAndReusedTranslationsDoNotClaimLiveEngineInputOrOutput() {
        for (cached in listOf(true, false)) {
            val card = region.copy(
                translatedText = "final",
                sentToTranslatorText = if (cached) "cache lookup" else "",
                rawTranslatedText = "old value",
                translationEngineId = TranslatorRegistry.PROVIDER_OFFLINE,
                translationFromCache = cached
            ).toReaderCard("offline", 0, 0) { "" }
            assertEquals(if (cached) ReaderTranslationSource.CACHE else ReaderTranslationSource.REUSED, card.source)
            assertTrue(card.sections().none { it.label.contains("输入") || it.label.contains("原始输出") })
            assertEquals("final", card.sections().single { it.label == "最终译文" }.value)
        }
    }

    @Test
    fun onlineAndOfflineCardInputsMatchRecordedEngineBatchesAfterCacheAndFiltering() = runBlocking {
        for (useOnline in listOf(true, false)) {
            val online = RecordingEngine(TranslatorRegistry.PROVIDER_ONLINE)
            val offline = RecordingEngine(TranslatorRegistry.PROVIDER_OFFLINE)
            val active = if (useOnline) online else offline
            val cache = TranslationMemoryCache()
            suspend fun translate(items: List<TranslationItem>) = TranslatorRegistry.translateRegionsWithCache(
                items, LangCode.JA, LangCode.ZH_CN,
                TranslatorConfig(enabled = useOnline, historyContextEnabled = false),
                offline, online, cache = cache
            ).getOrThrow()
            translate(listOf(TranslationItem("warmup", "previous")))
            active.received.clear()
            val page = listOf(
                region.copy(regionId = "page", status = RegionStatus.FILTERED_NON_BODY),
                region.copy(regionId = "cached", mergedSourceText = "previous"),
                region.copy(regionId = "fresh", mergedSourceText = "current"),
                region.copy(regionId = "reused", mergedSourceText = "current")
            )
            val items = page.filter { it.status != RegionStatus.FILTERED_NON_BODY }
                .map { TranslationItem(it.regionId, it.mergedSourceText) }
            val outcome = translate(items)
            val inputs = outcome.requestedInputsById
            val cards = page.associate { r ->
                r.regionId to r.copy(
                    translationEngineId = outcome.engineId,
                    sentToTranslatorText = inputs[r.regionId].orEmpty(),
                    translationFromCache = r.regionId in outcome.cachedRegionIds,
                    translatedText = outcome.translationsById[r.regionId].orEmpty()
                ).toReaderCard(outcome.engineLabel, 0, 0) { "" }
            }
            assertEquals(ReaderTranslationSource.FILTERED, cards.getValue("page").source)
            assertEquals(ReaderTranslationSource.CACHE, cards.getValue("cached").source)
            assertEquals(ReaderTranslationSource.REUSED, cards.getValue("reused").source)
            val source = if (useOnline) ReaderTranslationSource.ONLINE else ReaderTranslationSource.OFFLINE
            assertEquals(source, cards.getValue("fresh").source)
            val displayed = cards.mapNotNull { (id, card) ->
                card.sections().singleOrNull { it.label.endsWith("引擎输入") }?.let { id to it.value }
            }
            assertEquals(listOf("fresh" to "current"), displayed)
            assertEquals(active.received.map { it.regionId to it.text }, displayed)
        }
    }

    @Test
    fun filtersKeepReadingOrderAndExcludeFilteredCardsFromEveryCategoryExceptAll() {
        val body = region.copy(
            status = RegionStatus.TYPESET_READY, translatedText = "这里提到效果字旁注", fallbackReason = "  "
        ).toReaderCard("engine", 0, 0) { "" }
        val sfx = region.copy(
            status = RegionStatus.SFX_CAPTION, reOcrAttempted = true, fallbackReason = "保留线稿"
        ).toReaderCard("engine", 0, 0) { "" }
        val protectedBody = region.copy(
            status = RegionStatus.FALLBACK_COMPLEX_BG, fallbackReason = "复杂背景"
        ).toReaderCard("engine", 0, 0) { "" }
        val filtered = region.copy(status = RegionStatus.FILTERED_NON_BODY).toReaderCard("", 0, 0) { "" }
        val staleSfx = sfx.copy(source = ReaderTranslationSource.FILTERED)
        val cards = listOf(filtered, sfx, body, staleSfx, protectedBody)

        assertEquals(ReaderFilterCounts(5, 2, 1, 2, 2), countReaderCards(cards))
        assertEquals(cards, filterReaderCards(cards, ReaderFilterMode.ALL))
        assertEquals(listOf(body, protectedBody), filterReaderCards(cards, ReaderFilterMode.BODY_ONLY))
        assertEquals(listOf(sfx), filterReaderCards(cards, ReaderFilterMode.SFX_ONLY))
        assertEquals(listOf(sfx, protectedBody), filterReaderCards(cards, ReaderFilterMode.PROTECTED_ONLY))
        assertEquals(ReaderFilterCounts(0, 0, 0, 0, 0), countReaderCards(emptyList()))
        assertTrue(filterReaderCards(listOf(body, filtered), ReaderFilterMode.SFX_ONLY).isEmpty())
    }

    @Test
    fun translationsOnlyTrimAndSkipFilteredOrMissingTranslationsWithoutReordering() {
        val first = region.copy(translatedText = "  你好  ").toReaderCard("engine", 0, 0) { "" }
        val cards = listOf(
            first,
            first.copy(source = ReaderTranslationSource.FILTERED, translatedText = "水印"),
            first.copy(translatedText = " \n "),
            first.copy(translatedText = " 再见\n"),
            first
        )
        assertEquals("你好\n再见\n你好", formatCardsForCopy(cards, ReaderCopyFormat.TRANSLATIONS_ONLY, "engine"))
    }

    @Test
    fun bilingualCopyNumbersOnlyCopyableCardsAndTagsSfxWithAnOptionalHeader() {
        val first = region.copy(translatedText = "  你好 ").toReaderCard("engine", 0, 0) { "" }
        val sfx = region.copy(
            status = RegionStatus.SFX_CAPTION, rawOcrText = " ドン ", mergedSourceText = " ", translatedText = " 砰 "
        ).toReaderCard("engine", 0, 0) { "" }
        val cards = listOf(
            first,
            first.copy(source = ReaderTranslationSource.FILTERED),
            first.copy(mergedSourceText = "", rawOcrText = " ", translatedText = "\n"),
            sfx,
            first.copy(mergedSourceText = " source only ", translatedText = " "),
            first.copy(mergedSourceText = "", rawOcrText = "", translatedText = "仅译文")
        )
        val expected = "1. 原文：merged\n   译文：你好\n\n" +
            "2. 原文：ドン\n   译文：砰 [效果字]\n\n" +
            "3. 原文：source only\n   译文：\n\n" +
            "4. 原文：\n   译文：仅译文"
        assertEquals("[engine]\n$expected", formatCardsForCopy(cards, ReaderCopyFormat.BILINGUAL, " engine "))
        assertEquals(expected, formatCardsForCopy(cards, ReaderCopyFormat.BILINGUAL, "  "))
    }

    @Test
    fun emptyOrUncopyableCardsNeverProduceAHeaderOrPlaceholder() {
        val blank = region.copy(rawOcrText = " ", mergedSourceText = "\n").toReaderCard("engine", 0, 0) { "" }
        val filtered = blank.copy(source = ReaderTranslationSource.FILTERED, rawOcrText = "page", translatedText = "旧译文")
        for (format in ReaderCopyFormat.entries) {
            assertEquals("", formatCardsForCopy(emptyList(), format, "engine"))
            assertEquals("", formatCardsForCopy(listOf(blank, filtered), format, "engine"))
        }
        assertEquals("", formatSingleCardForCopy(blank, includeSource = true))
        assertEquals("", formatSingleCardForCopy(filtered, includeSource = true))
    }

    @Test
    fun singleCardCopiesTranslationOrBilingualTextAndFallsBackToMergedThenRawOcr() {
        val card = region.copy(
            rawOcrText = " raw ", mergedSourceText = " merged ", translatedText = " 译文\n"
        ).toReaderCard("engine", 0, 0) { "" }
        assertEquals("译文", formatSingleCardForCopy(card))
        assertEquals("原文：merged\n译文：译文", formatSingleCardForCopy(card, includeSource = true))
        val untranslated = card.copy(translatedText = "  ")
        assertEquals("merged", formatSingleCardForCopy(untranslated))
        val rawOnly = untranslated.copy(mergedSourceText = "\t")
        assertEquals("raw", formatSingleCardForCopy(rawOnly))
        assertEquals("原文：raw\n译文：", formatSingleCardForCopy(rawOnly, includeSource = true))
        assertEquals("raw", formatCardsForCopy(listOf(rawOnly, card), ReaderCopyFormat.SINGLE_CARD))
    }

    private class RecordingEngine(override val id: String) : TranslationEngine {
        override val displayName = id
        override val description = id
        val received = mutableListOf<TranslationItem>()
        override suspend fun translateBatch(
            request: TranslationRequest,
            config: TranslatorConfig
        ): Result<List<String>> {
            received.addAll(request.items)
            return Result.success(request.texts.map { "translated $it" })
        }
    }
}
