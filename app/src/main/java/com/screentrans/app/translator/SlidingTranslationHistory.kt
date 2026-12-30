package com.screentrans.app.translator

import com.screentrans.app.model.TranslationHistoryTurn
import com.screentrans.app.model.TranslationItem
import com.screentrans.app.model.TranslatorConfig
import kotlin.math.ceil

/**
 * 线程安全的跨页滑动翻译历史窗口。
 *
 * - 仅保存同一语言对下的已完结非空翻译结果；语言对切换时自动清空旧历史。
 * - 按 `maxPages` 与估算 Token 预算双向淘汰最旧页面，并按时间正序（旧 → 新）输出快照以最大化 Prompt Cache 命中。
 */
class SlidingTranslationHistory(
    private val defaultMaxPages: Int = TranslatorConfig.DEFAULT_HISTORY_MAX_PAGES,
    private val defaultTokenBudget: Int = TranslatorConfig.DEFAULT_HISTORY_TOKEN_BUDGET
) {
    private var activeLangPairKey: String? = null
    private val window = ArrayList<TranslationHistoryTurn>()
    private var generation = 0L

    @Synchronized
    internal fun currentGeneration(): Long = generation

    @Synchronized
    fun recordPage(
        langPairKey: String,
        pageSignature: String,
        items: List<TranslationItem>,
        translationsById: Map<String, String>,
        maxPages: Int = defaultMaxPages,
        tokenBudget: Int = defaultTokenBudget,
        expectedGeneration: Long? = null
    ) {
        // 与 clear 共用同一把锁。旧请求仍可返回结果，但不能恢复已清空的历史。
        if (expectedGeneration != null && expectedGeneration != generation) return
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
            window.clear()
        }
        activeLangPairKey = normalizedLang

        val clampedMaxPages = maxPages.coerceIn(0, TranslatorConfig.MAX_HISTORY_PAGES)
        val clampedBudget = tokenBudget.coerceAtLeast(MIN_TOKEN_BUDGET)

        window.removeAll { it.pageSignature == normalizedSig }
        if (clampedMaxPages == 0) {
            window.clear()
            return
        }

        window.add(
            TranslationHistoryTurn(
                pageSignature = normalizedSig,
                items = validItems,
                translations = validTranslations
            )
        )

        var totalTokens = window.sumOf { estimateTurnTokens(it) }
        while (window.isNotEmpty() && (window.size > clampedMaxPages || totalTokens > clampedBudget)) {
            val evicted = window.removeAt(0)
            totalTokens -= estimateTurnTokens(evicted)
        }
    }

    @Synchronized
    fun snapshotForRequest(
        langPairKey: String,
        currentPageSignature: String? = null,
        maxPages: Int = defaultMaxPages,
        tokenBudget: Int = defaultTokenBudget
    ): List<TranslationHistoryTurn> {
        val normalizedLang = langPairKey.trim()
        val clampedMaxPages = maxPages.coerceIn(0, TranslatorConfig.MAX_HISTORY_PAGES)
        val clampedBudget = tokenBudget.coerceAtLeast(MIN_TOKEN_BUDGET)
        if (clampedMaxPages <= 0 || normalizedLang.isEmpty() || normalizedLang != activeLangPairKey) {
            return emptyList()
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
        return selectedReversed
    }

    @Synchronized
    fun clear() {
        generation++
        window.clear()
        activeLangPairKey = null
    }

    @Synchronized
    fun size(): Int = window.size

    companion object {
        private const val MIN_TOKEN_BUDGET = 256
        private const val TURN_FRAMING_TOKENS = 24
        private const val ITEM_FRAMING_TOKENS = 8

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
