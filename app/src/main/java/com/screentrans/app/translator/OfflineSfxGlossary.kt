package com.screentrans.app.translator

import com.screentrans.app.model.LangCode
import com.screentrans.app.model.RegionRole
import com.screentrans.app.model.TextRegion

/** Exact whole effects only. Keep the engine output and cache unchanged for diagnostics. */
internal class OfflineSfxGlossary(load: () -> String) {
    private val entries by lazy {
        TranslationGlossary.parse(load()).terms.associate { it.source to it.target }
    }

    fun lookup(region: TextRegion, target: LangCode, engine: String?): String? {
        if (target != LangCode.ZH_CN || engine != TranslatorRegistry.PROVIDER_OFFLINE ||
            region.role != RegionRole.SFX_OR_DISPLAY || (region.confidence ?: 1f) < 0.42f) return null
        val source = region.mergedSourceText.ifBlank { region.rawOcrText }.trim()
        val word = source.takeWhile { it in '가'..'힣' }
        val suffix = source.drop(word.length)
        if (word.isEmpty() || suffix.length > 3 || suffix.any { it !in "!?！？…~" }) return null
        val translation = entries[word] ?: return null
        return translation + suffix.replace('?', '？').replace('!', '！')
    }
}
