package com.screentrans.app.translator

import com.screentrans.app.model.TranslationHistoryTurn
import com.screentrans.app.model.TranslationItem
import com.screentrans.app.model.TranslatorConfig
import kotlin.math.ceil

enum class HistoryEvictionMode { SLIDING, CHUNKED_RESET }

/** 自上次 clear 起的统计。重译计作一次写入，单次写入因页数或预算淘汰多页也只计一次重置。 */
data class HistoryCacheStats(
    val evictionMode: HistoryEvictionMode,
    val recordedPages: Int,
    val prefixResetCount: Int,
    val consecutiveStableSnapshots: Int,
    val totalSnapshots: Int,
    val currentWindowPages: Int,
    val currentEstimatedTokens: Int
)

/**
 * 线程安全的跨页滑动翻译历史窗口。
 *
 * - 仅保存同一语言对下的已完结非空翻译结果；语言对切换时自动清空旧历史。
 * - 默认逐页滑动；分块模式仅在超过 `maxPages` 时回落到低水位，块内按时间正序追加。
 * - 两种模式都优先保证估算 Token 预算，必要时继续淘汰最旧页面。
 */
class SlidingTranslationHistory @JvmOverloads constructor(
    private val defaultMaxPages: Int = TranslatorConfig.DEFAULT_HISTORY_MAX_PAGES,
    private val defaultTokenBudget: Int = TranslatorConfig.DEFAULT_HISTORY_TOKEN_BUDGET,
    private var evictionMode: HistoryEvictionMode = HistoryEvictionMode.SLIDING,
    private val chunkedLowWaterPages: Int = DEFAULT_CHUNKED_LOW_WATER_PAGES
) {
    private var activeLangPairKey: String? = null
    private val window = ArrayList<TranslationHistoryTurn>()
    private var generation = 0L
    private var recordedPages = 0
    private var prefixResetCount = 0
    private var consecutiveStableSnapshots = 0
    private var totalSnapshots = 0
    private var previousSignatures: List<String> = emptyList()

    @Synchronized
    internal fun currentGeneration(): Long = generation

    @Synchronized
    fun setEvictionMode(mode: HistoryEvictionMode) {
        evictionMode = mode
    }

    @Synchronized
    fun recordPage(
        langPairKey: String,
        pageSignature: String,
        items: List<TranslationItem>,
        translationsById: Map<String, String>,
        maxPages: Int = defaultMaxPages,
        tokenBudget: Int = defaultTokenBudget,
        expectedGeneration: Long? = null,
        evictionMode: HistoryEvictionMode = this.evictionMode,
        chunkedLowWaterPages: Int = this.chunkedLowWaterPages
    ) {
        // 与 clear 共用同一把锁。旧请求仍可返回结果，但不能恢复已清空的历史。
        if (expectedGeneration != null && expectedGeneration != generation) return
        this.evictionMode = evictionMode
        val normalizedLang = langPairKey.trim()
        val normalizedSig = pageSignature.trim()
        if (normalizedLang.isEmpty() || normalizedSig.isEmpty() || items.isEmpty()) return

        val validItems = ArrayList<TranslationItem>(items.size)
        val validTranslations = ArrayList<TranslationItem>(items.size)
        for (item in items) {
            if (item.regionId.isBlank() || item.text.isBlank()) continue
            val translated = translationsById[item.regionId]
            if (translated.isNullOrBlank()) continue
            validItems.add(item)
            validTranslations.add(TranslationItem(regionId = item.regionId, text = translated))
        }
        if (validItems.isEmpty()) return

        if (activeLangPairKey != null && activeLangPairKey != normalizedLang) {
            resetWindow()
        }
        activeLangPairKey = normalizedLang

        val clampedMaxPages = maxPages.coerceIn(0, TranslatorConfig.MAX_HISTORY_PAGES)
        val clampedBudget = tokenBudget.coerceAtLeast(MIN_TOKEN_BUDGET)

        if (clampedMaxPages == 0) {
            resetWindow()
            return
        }

        window.removeAll { it.pageSignature == normalizedSig }
        window.add(
            TranslationHistoryTurn(
                pageSignature = normalizedSig,
                items = validItems,
                translations = validTranslations
            )
        )
        recordedPages++

        val sizeBeforeEviction = window.size
        if (window.size > clampedMaxPages) {
            val keepPages = when (evictionMode) {
                HistoryEvictionMode.SLIDING -> clampedMaxPages
                HistoryEvictionMode.CHUNKED_RESET ->
                    chunkedLowWaterPages.coerceIn(1, (clampedMaxPages - 1).coerceAtLeast(1))
            }
            window.subList(0, window.size - keepPages).clear()
        }
        var totalTokens = window.sumOf { estimateTurnTokens(it) }
        while (window.isNotEmpty() && totalTokens > clampedBudget) {
            val evicted = window.removeAt(0)
            totalTokens -= estimateTurnTokens(evicted)
        }
        if (window.size < sizeBeforeEviction) prefixResetCount++
    }

    @Synchronized
    fun snapshotForRequest(
        langPairKey: String,
        currentPageSignature: String? = null,
        maxPages: Int = defaultMaxPages,
        tokenBudget: Int = defaultTokenBudget,
        recordStats: Boolean = true
    ): List<TranslationHistoryTurn> {
        val normalizedLang = langPairKey.trim()
        val clampedMaxPages = maxPages.coerceIn(0, TranslatorConfig.MAX_HISTORY_PAGES)
        val clampedBudget = tokenBudget.coerceAtLeast(MIN_TOKEN_BUDGET)
        if (clampedMaxPages <= 0 || normalizedLang.isEmpty() || normalizedLang != activeLangPairKey) {
            return if (recordStats) trackSnapshot(emptyList()) else emptyList()
        }

        val excludedSig = currentPageSignature?.trim()?.takeIf { it.isNotEmpty() }
        val selectedReversed = ArrayList<TranslationHistoryTurn>(clampedMaxPages)
        var usedTokens = 0

        for (index in window.lastIndex downTo 0) {
            if (selectedReversed.size >= clampedMaxPages) break
            val turn = window[index]
            if (excludedSig != null && turn.pageSignature == excludedSig) continue
            val turnTokens = estimateTurnTokens(turn)
            if (usedTokens + turnTokens > clampedBudget) break
            selectedReversed.add(turn)
            usedTokens += turnTokens
        }

        selectedReversed.reverse()
        return if (recordStats) trackSnapshot(selectedReversed) else selectedReversed
    }

    private fun trackSnapshot(selected: List<TranslationHistoryTurn>): List<TranslationHistoryTurn> {
        totalSnapshots++
        val signatures = selected.map { it.pageSignature }
        val previous = previousSignatures
        consecutiveStableSnapshots = when {
            signatures.isEmpty() -> 0
            previous.isNotEmpty() && previous.size <= signatures.size &&
                previous.indices.all { previous[it] == signatures[it] } -> consecutiveStableSnapshots + 1
            else -> 1
        }
        previousSignatures = signatures
        return selected
    }

    @Synchronized
    fun cacheStats(): HistoryCacheStats = HistoryCacheStats(
        evictionMode = evictionMode,
        recordedPages = recordedPages,
        prefixResetCount = prefixResetCount,
        consecutiveStableSnapshots = consecutiveStableSnapshots,
        totalSnapshots = totalSnapshots,
        currentWindowPages = window.size,
        currentEstimatedTokens = window.sumOf { estimateTurnTokens(it) }
    )

    private fun resetWindow() {
        window.clear()
        previousSignatures = emptyList()
        consecutiveStableSnapshots = 0
    }

    @Synchronized
    fun clear() {
        generation++
        resetWindow()
        activeLangPairKey = null
        recordedPages = 0
        prefixResetCount = 0
        totalSnapshots = 0
    }

    @Synchronized
    fun size(): Int = window.size

    companion object {
        const val DEFAULT_CHUNKED_HIGH_WATER_PAGES = 5
        const val DEFAULT_CHUNKED_LOW_WATER_PAGES = 2
        private const val MIN_TOKEN_BUDGET = 256
        private const val TURN_FRAMING_TOKENS = 24
        private const val ITEM_FRAMING_TOKENS = 8

        fun chunked(
            highWaterPages: Int = DEFAULT_CHUNKED_HIGH_WATER_PAGES,
            lowWaterPages: Int = DEFAULT_CHUNKED_LOW_WATER_PAGES,
            tokenBudget: Int = TranslatorConfig.DEFAULT_HISTORY_TOKEN_BUDGET
        ): SlidingTranslationHistory = SlidingTranslationHistory(
            defaultMaxPages = highWaterPages,
            defaultTokenBudget = tokenBudget,
            evictionMode = HistoryEvictionMode.CHUNKED_RESET,
            chunkedLowWaterPages = lowWaterPages
        )

        /**
         * 轻量级保守 Token 估算：无需外部 tokenizer 依赖。
         * CJK / 假名 / 韩文约 0.85 token/字符，其余字符约 1/3.5 token/字符，非空字符串至少 1。
         */
        fun estimateTokens(text: String): Int {
            if (text.isBlank()) return 0
            var cjkCount = 0
            var otherCount = 0
            for (ch in text) {
                if (isCjkOrWideChar(ch)) {
                    cjkCount++
                } else {
                    otherCount++
                }
            }
            return ceil(cjkCount * 0.85 + otherCount / 3.5).toInt().coerceAtLeast(1)
        }

        fun estimateTurnTokens(turn: TranslationHistoryTurn): Int {
            var total = TURN_FRAMING_TOKENS
            for (item in turn.items) {
                total += ITEM_FRAMING_TOKENS + estimateTokens(item.regionId) + estimateTokens(item.text)
            }
            for (tr in turn.translations) {
                total += ITEM_FRAMING_TOKENS + estimateTokens(tr.regionId) + estimateTokens(tr.text)
            }
            return total
        }

        private fun isCjkOrWideChar(ch: Char): Boolean {
            val code = ch.code
            return code in 0x3000..0x30FF || // CJK symbols, Hiragana, Katakana
                code in 0x3130..0x318F || // Hangul Compatibility Jamo
                code in 0x3400..0x4DBF || // CJK Extension A
                code in 0x4E00..0x9FFF || // CJK Unified Ideographs
                code in 0xAC00..0xD7AF || // Hangul Syllables
                code in 0xF900..0xFAFF || // CJK Compatibility Ideographs
                code in 0xFF00..0xFFEF    // Halfwidth and Fullwidth Forms
        }
    }
}
