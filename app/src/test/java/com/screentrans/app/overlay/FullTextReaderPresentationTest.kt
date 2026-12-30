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
