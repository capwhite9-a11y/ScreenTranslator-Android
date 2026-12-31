package com.screentrans.app.overlay

import com.screentrans.app.model.RegionStatus
import com.screentrans.app.model.TextRegion
import com.screentrans.app.translator.TranslatorRegistry

internal fun TextRegion.toReaderCard(
    engineLabel: String,
    badgeBgColor: Int,
    badgeTextColor: Int,
    diagnostics: () -> String
): FullTextReaderCard {
    val badge = "$regionId · ${status.label}"
    if (status == RegionStatus.FILTERED_NON_BODY) {
        // Discard unrelated fields at the snapshot boundary, including any stale translation.
        return FullTextReaderCard(
            badge, badgeBgColor, badgeTextColor, rawOcrText,
            mergedSourceText = "",
            translatedText = "",
            engineLabel = "",
            fallbackReason = fallbackReason?.takeIf { it.isNotBlank() } ?: "非正文",
            source = ReaderTranslationSource.FILTERED
        )
    }
    val source = when {
        translationFromCache -> ReaderTranslationSource.CACHE
        translationEngineId == null -> ReaderTranslationSource.UNKNOWN
        sentToTranslatorText.isBlank() && translatedText.isNotBlank() -> ReaderTranslationSource.REUSED
        sentToTranslatorText.isBlank() -> ReaderTranslationSource.UNKNOWN
        translationEngineId == TranslatorRegistry.PROVIDER_ONLINE -> ReaderTranslationSource.ONLINE
        translationEngineId == TranslatorRegistry.PROVIDER_OFFLINE -> ReaderTranslationSource.OFFLINE
        else -> ReaderTranslationSource.UNKNOWN
    }
    val requested = source == ReaderTranslationSource.ONLINE || source == ReaderTranslationSource.OFFLINE
    return FullTextReaderCard(
        badgeText = buildString {
            append("$badge · ${source.label}")
            if (reOcrAttempted) append(if (reOcrImproved) " · 二次 OCR 已改善" else " · 二次 OCR 未改善")
        },
        badgeBgColor = badgeBgColor,
        badgeTextColor = badgeTextColor,
        rawOcrText = rawOcrText,
        mergedSourceText = mergedSourceText,
        translatedText = translatedText,
        engineLabel = engineLabel,
        fallbackReason = fallbackReason,
        diagnosticsDetail = diagnostics(),
        columns = columnTextsInOrder,
        sentToTranslatorText = if (requested) sentToTranslatorText else "",
        rawTranslatedText = if (requested) rawTranslatedText else "",
        source = source
    )
}

internal data class ReaderSection(
    val label: String,
    val value: String,
    val sizeSp: Float = 13f,
    val color: Int = 0xFFCBD5E1.toInt(),
    val labelColor: Int = 0xFF94A3B8.toInt()
)

/** Both the activity and the overlay must report the same set of submitted regions. */
internal fun FullTextReaderCard.sections(): List<ReaderSection> = buildList {
    val ocr = ReaderSection("OCR 原文", rawOcrText.ifBlank { "（空）" })
    if (source == ReaderTranslationSource.FILTERED) {
        add(ocr)
        add(ReaderSection("过滤原因", fallbackReason ?: "非正文", color = 0xFFFDE68A.toInt()))
        return@buildList
    }
    if (!fallbackReason.isNullOrBlank()) {
        add(ReaderSection("保留原因", fallbackReason, color = 0xFFFDE68A.toInt()))
    }
    if (!diagnosticsDetail.isNullOrBlank()) {
        add(ReaderSection("区域诊断详情", diagnosticsDetail, 11.5f, 0xFFBAE6FD.toInt()))
    }
    if (columns.size > 1) {
        val ordered = columns.mapIndexed { i, text -> "#${i + 1} $text" }.joinToString("\n")
        add(ReaderSection("逐列 OCR（阅读顺序）", ordered))
    }
    add(ocr)
    if (source == ReaderTranslationSource.ONLINE || source == ReaderTranslationSource.OFFLINE) {
        if (sentToTranslatorText.isNotBlank()) {
            val label = if (source == ReaderTranslationSource.ONLINE) "在线引擎输入" else "离线引擎输入"
            add(ReaderSection(label, sentToTranslatorText, 13.5f, 0xFFE2E8F0.toInt()))
        }
        if (rawTranslatedText.isNotBlank()) {
            add(ReaderSection("引擎原始输出", rawTranslatedText, color = 0xFFE2E8F0.toInt()))
        }
    }
    add(ReaderSection("最终译文", translatedText.ifBlank { "（未返回译文）" }, 16f, -1, 0xFF93C5FD.toInt()))
    add(ReaderSection("译文来源", "${source.label} · $engineLabel", 11f))
}

internal enum class ReaderFilterMode(val label: String) {
    ALL("全部"),
    BODY_ONLY("正文"),
    SFX_ONLY("效果字"),
    PROTECTED_ONLY("未嵌字")
}

internal data class ReaderFilterCounts(
    val all: Int,
    val body: Int,
    val sfx: Int,
    val protectedCount: Int,
    val filtered: Int
)

// toReaderCard stores the region status in the badge, not in the OCR or translated text.
private val sfxBadgeLabels = setOf(RegionStatus.SFX_CAPTION.label.substringBefore('（'), "效果字", "效果")

private fun FullTextReaderCard.isSfx(): Boolean {
    val status = badgeText.substringAfter('·').substringBefore('·').substringBefore('（').trim()
    return status in sfxBadgeLabels
}

private fun FullTextReaderCard.matches(mode: ReaderFilterMode): Boolean {
    if (source == ReaderTranslationSource.FILTERED) return mode == ReaderFilterMode.ALL
    return when (mode) {
        ReaderFilterMode.ALL -> true
        ReaderFilterMode.BODY_ONLY -> !isSfx()
        ReaderFilterMode.SFX_ONLY -> isSfx()
        ReaderFilterMode.PROTECTED_ONLY -> !fallbackReason.isNullOrBlank()
    }
}

internal fun countReaderCards(cards: List<FullTextReaderCard>): ReaderFilterCounts {
    val filtered = cards.count { it.source == ReaderTranslationSource.FILTERED }
    val sfx = cards.count { it.matches(ReaderFilterMode.SFX_ONLY) }
    // Artwork preservation can overlap both body text and SFX.
    val protectedCount = cards.count { it.matches(ReaderFilterMode.PROTECTED_ONLY) }
    return ReaderFilterCounts(cards.size, cards.size - filtered - sfx, sfx, protectedCount, filtered)
}

internal fun filterReaderCards(
    cards: List<FullTextReaderCard>,
    mode: ReaderFilterMode
): List<FullTextReaderCard> = if (mode == ReaderFilterMode.ALL) cards else cards.filter { it.matches(mode) }

internal enum class ReaderCopyFormat { TRANSLATIONS_ONLY, BILINGUAL, SINGLE_CARD }

private fun FullTextReaderCard.copySourceText(): String = mergedSourceText.ifBlank { rawOcrText }.trim()

internal fun formatCardsForCopy(
    cards: List<FullTextReaderCard>,
    format: ReaderCopyFormat,
    engineHeader: String = ""
): String {
    val readable = cards.asSequence().filterNot { it.source == ReaderTranslationSource.FILTERED }
    return when (format) {
        ReaderCopyFormat.TRANSLATIONS_ONLY -> readable.map { it.translatedText.trim() }
            .filter { it.isNotEmpty() }.joinToString("\n")
        ReaderCopyFormat.SINGLE_CARD -> readable.map { formatSingleCardForCopy(it) }
            .firstOrNull { it.isNotEmpty() }.orEmpty()
        ReaderCopyFormat.BILINGUAL -> buildString {
            var number = 0
            for (card in readable) {
                val source = card.copySourceText()
                val translation = card.translatedText.trim()
                if (source.isEmpty() && translation.isEmpty()) continue
                if (number > 0) append("\n\n")
                else if (engineHeader.isNotBlank()) append("[${engineHeader.trim()}]\n")
                number++
                append("$number. 原文：$source\n   译文：$translation")
                if (card.isSfx()) append(" [效果字]")
            }
        }
    }
}

internal fun formatSingleCardForCopy(card: FullTextReaderCard, includeSource: Boolean = false): String {
    if (card.source == ReaderTranslationSource.FILTERED) return ""
    val translation = card.translatedText.trim()
    if (!includeSource) return translation.ifBlank { card.copySourceText() }
    val source = card.copySourceText()
    if (source.isEmpty() && translation.isEmpty()) return ""
    return "原文：$source\n译文：$translation"
}
