package com.screentrans.app.service

import com.screentrans.app.translator.RegionTranslationOutcome

/** Only fixed UI labels are retained. A result never applies to settings saved later. */
internal data class TranslationStatus(private val revision: Long, private val label: String) {
    fun labelFor(currentRevision: Long): String? = label.takeIf { revision == currentRevision && it.isNotBlank() }
}

/** A source label by itself cannot distinguish a cache-only page from a new API call. */
internal fun RegionTranslationOutcome.cacheLabel(): String? = when {
    cachedRegionIds.isEmpty() -> null
    requestedInputsById.isEmpty() && translationsById.isNotEmpty() &&
        cachedRegionIds.containsAll(translationsById.keys) -> "全部来自缓存"
    else -> "缓存${cachedRegionIds.size}处"
}
