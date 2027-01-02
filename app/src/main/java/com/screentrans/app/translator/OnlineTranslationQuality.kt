package com.screentrans.app.translator

import com.screentrans.app.model.LangCode

// Repeated isolated mask tokens can come from unknown words in a translation chain.
// Ordinary punctuation, short effects and Latin target languages remain valid.
internal fun isTranslationPlaceholder(text: String): Boolean {
    val value = text.trim()
    if (value.contains("<unk>", ignoreCase = true) || '\uFFFD' in value) return true
    if (value.none { it == '*' || it == '＊' || it == '\uFFFD' }) return false
    var masks = 0
    var groups = 0
    var ink = 0
    var masking = false
    for (c in value) {
        if (!c.isWhitespace()) ink++
        val mask = c == '*' || c == '＊' || c == '\uFFFD'
        if (mask) {
            masks++
            if (!masking) groups++
        }
        masking = mask
    }
    return groups >= 4 && masks >= 6 && masks * 2 >= ink
}

private fun Char.isKanaOrHangul(): Boolean =
    this in 'ぁ'..'ゖ' || this in 'ァ'..'ヺ' || this in 'ｦ'..'ﾝ' || this in '가'..'힣' ||
        this in 'ᄀ'..'ᇿ' || this in 'ㄱ'..'ㆎ'

// Keep symbols, prolonged sound marks and numeric separators. Only dialogue punctuation
// and OCR whitespace may disappear from the comparison, never from the actual text.
private const val DIALOGUE_PUNCTUATION = ".,!?:;。、，！？：；…‥⋯・･｡､〜～~「」『』【】（）()[]〈〉《》“”‘’—–-"

private fun String.withoutDialoguePunctuation(): String = filterIndexed { i, c ->
    !c.isWhitespace() && (c !in DIALOGUE_PUNCTUATION ||
        (getOrNull(i - 1)?.isDigit() == true && getOrNull(i + 1)?.isDigit() == true))
}

internal fun isKanaHangulPunctuationEcho(source: String, translation: String): Boolean =
    source.any(Char::isKanaOrHangul) &&
        source.withoutDialoguePunctuation().equals(translation.withoutDialoguePunctuation(), ignoreCase = true)

/** Keep the original artwork for no-op results. The full text reader still gets the raw result. */
internal fun translationDisplayIssue(source: String, translation: String): String? {
    val text = TranslationMemoryCache.normalize(translation)
    return when {
        isTranslationPlaceholder(translation) -> "译文含占位符"
        text.equals(TranslationMemoryCache.normalize(source), ignoreCase = true) ||
            isKanaHangulPunctuationEcho(source, translation) -> "译文与原文相同"
        text.any(Char::isISOControl) || !text.hasWordGlyph() -> "无有效译文字形"
        else -> null
    }
}

private fun String.hasWordGlyph(): Boolean = indices.any { Character.isLetterOrDigit(codePointAt(it)) }

/** Shared Han names, acronyms and literal punctuation may legitimately survive translation.
 * Do not teach the next request to copy untranslated kana/Hangul or erase a word entirely.
 */
internal fun reusableOnlineTranslation(source: String, translation: String, target: LangCode): Boolean {
    if (translation.isBlank() || isTranslationPlaceholder(translation)) return false
    if (target != LangCode.ZH_CN && target != LangCode.ZH_TW) return true
    val text = TranslationMemoryCache.normalize(translation)
    if (text.any(Char::isISOControl) || (!text.hasWordGlyph() && source.hasWordGlyph())) return false
    return !isKanaHangulPunctuationEcho(source, translation)
}

/** Shared by final layout and the optional quality pass. Arguments have no whitespace. */
internal fun hasRunawayTranslation(source: String, result: String): Boolean =
    hasRunawayRepetition(result) ||
        (source.length >= 6 && result.length >= 80 && result.length.toLong() > source.length * 8L)

private fun hasRunawayRepetition(text: String): Boolean {
    if (text.length < 12) return false
    val maxUnit = minOf(12, text.length / 4)
    for (unitLen in 2..maxUnit) {
        val limit = text.length - unitLen * 4
        for (start in 0..limit) {
            var allMatch = true
            for (rep in 1 until 4) {
                if (!text.regionMatches(start, text, start + rep * unitLen, unitLen)) {
                    allMatch = false
                    break
                }
            }
            if (allMatch) return true
        }
    }
    return false
}
