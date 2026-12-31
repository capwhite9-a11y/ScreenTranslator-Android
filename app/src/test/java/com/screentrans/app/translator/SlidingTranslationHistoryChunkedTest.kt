package com.screentrans.app.translator

import com.screentrans.app.model.TranslationHistoryTurn
import com.screentrans.app.model.TranslationItem
import com.screentrans.app.model.TranslatorConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SlidingTranslationHistoryChunkedTest {
    private val lang = "ja->zh-CN"

    private fun SlidingTranslationHistory.record(
        page: Int,
        pair: String = lang,
        source: String = "原文$page",
        translation: String = "译文$page",
        expectedGeneration: Long? = null
    ) {
        recordPage(
            pair, "p$page", listOf(TranslationItem("r", source)), mapOf("r" to translation),
            expectedGeneration = expectedGeneration
        )
    }

    private fun List<TranslationHistoryTurn>.signatures() = map { it.pageSignature }

    @Test
    fun defaultModeSlidesOnePageAtATime() {
        val history = SlidingTranslationHistory(3, 4000)
        assertEquals(HistoryEvictionMode.SLIDING, history.cacheStats().evictionMode)
        for (page in 1..7) {
            history.record(page)
            val first = (page - 2).coerceAtLeast(1)
            assertEquals((first..page).map { "p$it" }, history.snapshotForRequest(lang).signatures())
            assertEquals(first - 1, history.cacheStats().prefixResetCount)
            assertEquals(if (page <= 3) page else 1, history.cacheStats().consecutiveStableSnapshots)
        }
    }

    @Test
    fun chunkedGrowsThroughFiveAndResetsOnlyOnPagesSixAndTen() {
        val history = SlidingTranslationHistory.chunked()
        var previous = emptyList<TranslationHistoryTurn>()
        for (page in 1..10) {
            history.record(page)
            val snapshot = history.snapshotForRequest(lang)
            val (first, resets, streak) = when (page) {
                in 1..5 -> Triple(1, 0, page)
                in 6..9 -> Triple(5, 1, page - 5)
                else -> Triple(9, 2, 1)
            }
            assertEquals("page $page", (first..page).map { "p$it" }, snapshot.signatures())
            if (streak > 1) assertEquals(previous, snapshot.dropLast(1))
            assertEquals(snapshot.size, history.size())
            val stats = history.cacheStats()
            assertEquals(HistoryEvictionMode.CHUNKED_RESET, stats.evictionMode)
            assertEquals(page, stats.recordedPages)
            assertEquals(page, stats.totalSnapshots)
            assertEquals(resets, stats.prefixResetCount)
            assertEquals(streak, stats.consecutiveStableSnapshots)
            assertEquals(snapshot.size, stats.currentWindowPages)
            assertEquals(snapshot.sumOf { SlidingTranslationHistory.estimateTurnTokens(it) }, stats.currentEstimatedTokens)
            previous = snapshot
        }
    }

    @Test
    fun budgetEvictsOnlyWhatIsNecessaryAndRejectsOversizedTurn() {
        val history = SlidingTranslationHistory.chunked(tokenBudget = 300)
        val text = "あ".repeat(30) // 94 tokens per turn: three fit, four do not.
        for (page in 1..4) {
            history.record(page, source = text, translation = text)
            val snapshot = history.snapshotForRequest(lang)
            assertTrue(snapshot.sumOf { SlidingTranslationHistory.estimateTurnTokens(it) } <= 300)
            assertTrue(history.cacheStats().currentEstimatedTokens <= 300)
        }
        assertEquals(listOf("p2", "p3", "p4"), history.snapshotForRequest(lang).signatures())
        assertEquals(1, history.cacheStats().prefixResetCount)

        history.record(5, source = "あ".repeat(400))
        assertEquals(0, history.size())
        assertTrue(history.snapshotForRequest(lang).isEmpty())
        assertEquals(0, history.cacheStats().currentEstimatedTokens)
        assertEquals(0, history.cacheStats().consecutiveStableSnapshots)
        assertEquals(2, history.cacheStats().prefixResetCount)
    }

    @Test
    fun simultaneousPageAndBudgetOverflowCountsAsOneReset() {
        val history = SlidingTranslationHistory.chunked(tokenBudget = 300)
        for (page in 1..5) history.record(page)
        assertEquals(5, history.size())
        val text = "あ".repeat(130)
        history.record(6, source = text, translation = text)
        assertEquals(1, history.size())
        assertEquals(listOf("p6"), history.snapshotForRequest(lang).signatures())
        assertTrue(history.cacheStats().currentEstimatedTokens <= 300)
        assertEquals(1, history.cacheStats().prefixResetCount)
    }

    @Test
    fun languageSwitchRestartsPrefixEvenWithIdenticalSignature() {
        val history = SlidingTranslationHistory.chunked()
        history.record(1)
        repeat(2) { history.snapshotForRequest(lang) }
        assertEquals(2, history.cacheStats().consecutiveStableSnapshots)

        val other = "ko->zh-CN"
        history.record(1, pair = other, source = "안녕")
        assertEquals(0, history.cacheStats().consecutiveStableSnapshots)
        assertEquals("안녕", history.snapshotForRequest(other).single().items.single().text)
        assertEquals(1, history.cacheStats().consecutiveStableSnapshots)
        history.record(2, pair = other)
        history.record(3)
        assertEquals(listOf("p3"), history.snapshotForRequest(lang).signatures())
        assertTrue(history.snapshotForRequest(other).isEmpty())
        assertEquals(0, history.cacheStats().consecutiveStableSnapshots)
    }

    @Test
    fun clearResetsAllStatsAndRejectsOnlyStaleGeneration() {
        val history = SlidingTranslationHistory.chunked()
        val old = history.currentGeneration()
        for (page in 1..6) history.record(page)
        history.snapshotForRequest(lang)
        assertEquals(1, history.cacheStats().prefixResetCount)

        history.clear()
        assertEquals(old + 1, history.currentGeneration())
        val empty = HistoryCacheStats(HistoryEvictionMode.CHUNKED_RESET, 0, 0, 0, 0, 0, 0)
        assertEquals(empty, history.cacheStats())
        history.record(7, expectedGeneration = old)
        assertEquals(empty, history.cacheStats())
        history.record(5, expectedGeneration = history.currentGeneration())
        assertEquals(listOf("p5"), history.snapshotForRequest(lang).signatures())
        assertEquals(1, history.cacheStats().consecutiveStableSnapshots)
    }

    @Test
    fun zeroDisablesHistoryAndOneKeepsOnlyLatest() {
        val disabled = SlidingTranslationHistory.chunked(highWaterPages = 0)
        disabled.record(1)
        assertEquals(0, disabled.size())
        assertTrue(disabled.snapshotForRequest(lang).isEmpty())
        assertEquals(0, disabled.cacheStats().recordedPages)
        assertEquals(1, disabled.cacheStats().totalSnapshots)

        val single = SlidingTranslationHistory.chunked(highWaterPages = 1)
        single.record(1)
        single.record(2)
        assertEquals(listOf("p2"), single.snapshotForRequest(lang).signatures())
        assertEquals(1, single.cacheStats().prefixResetCount)
    }

    @Test
    fun lowWaterIsClampedBetweenOneAndHighWaterMinusOne() {
        for (low in listOf(0, 3, 99)) {
            val history = SlidingTranslationHistory.chunked(highWaterPages = 3, lowWaterPages = low)
            for (page in 1..4) history.record(page)
            val expected = if (low == 0) listOf("p4") else listOf("p3", "p4")
            assertEquals(expected, history.snapshotForRequest(lang).signatures())
            assertEquals(1, history.cacheStats().prefixResetCount)
        }
    }

    @Test
    fun duplicateMovesToEndWithoutTriggeringChunkReset() {
        val history = SlidingTranslationHistory.chunked()
        for (page in 1..5) history.record(page)
        repeat(2) { history.snapshotForRequest(lang) }
        history.record(2, translation = "修订")
        val updated = history.snapshotForRequest(lang)
        assertEquals(listOf("p1", "p3", "p4", "p5", "p2"), updated.signatures())
        assertEquals("修订", updated.last().translations.single().text)
        val stats = history.cacheStats()
        assertEquals(6, stats.recordedPages)
        assertEquals(0, stats.prefixResetCount)
        assertEquals(1, stats.consecutiveStableSnapshots)
        history.record(2, translation = " ")
        assertEquals(stats, history.cacheStats())
        assertEquals(updated, history.snapshotForRequest(lang))
    }

    @Test
    fun snapshotsTrackActualPrefixAfterExclusionWithoutMutatingWindow() {
        val history = SlidingTranslationHistory.chunked()
        for (page in 1..5) history.record(page)
        val full = history.snapshotForRequest(lang)
        val excluded = history.snapshotForRequest(lang, currentPageSignature = " p3 ")
        assertEquals(listOf("p1", "p2", "p4", "p5"), excluded.signatures())
        assertEquals(1, history.cacheStats().consecutiveStableSnapshots)
        assertEquals(excluded, history.snapshotForRequest(lang, currentPageSignature = "p3"))
        assertEquals(2, history.cacheStats().consecutiveStableSnapshots)
        assertEquals(full, history.snapshotForRequest(lang))
        assertEquals(1, history.cacheStats().consecutiveStableSnapshots)
        assertEquals(5, history.size())
        assertEquals(0, history.cacheStats().prefixResetCount)
    }

    @Test
    fun explicitRequestLimitsOverrideConstructorAndRespectGlobalCap() {
        val history = SlidingTranslationHistory(
            defaultMaxPages = 3, evictionMode = HistoryEvictionMode.CHUNKED_RESET, chunkedLowWaterPages = 2
        )
        val cap = TranslatorConfig.MAX_HISTORY_PAGES
        for (page in 1..cap + 1) {
            history.recordPage(lang, "p$page", listOf(TranslationItem("r", "あ")), mapOf("r" to "啊"), maxPages = 99)
            val snapshot = history.snapshotForRequest(lang, maxPages = 99)
            val first = if (page <= cap) 1 else cap
            assertEquals((first..page).map { "p$it" }, snapshot.signatures())
            if (page == cap) {
                assertEquals(snapshot.takeLast(3), history.snapshotForRequest(lang))
                assertEquals(snapshot.takeLast(5), history.snapshotForRequest(lang, maxPages = cap, tokenBudget = 256))
                assertEquals(cap, history.size())
            }
        }
        assertEquals(1, history.cacheStats().prefixResetCount)
    }
}
