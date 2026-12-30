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
