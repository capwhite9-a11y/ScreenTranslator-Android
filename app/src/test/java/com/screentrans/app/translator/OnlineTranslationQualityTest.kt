package com.screentrans.app.translator

import com.screentrans.app.model.LangCode
import org.junit.Assert.*
import org.junit.Test

class OnlineTranslationQualityTest {
    @Test fun preserveTheOriginalForNoOpsAndPunctuationOnlyResults() {
        assertEquals("译文与原文相同", translationDisplayIssue(" A\nB", "a  b"))
        assertEquals("译文与原文相同", translationDisplayIssue("東京", "東京"))
        assertEquals("无有效译文字形", translationDisplayIssue("おはよう", "…？！"))
        assertEquals("无有效译文字形", translationDisplayIssue("来て", "来\u0000"))
        assertNull(translationDisplayIssue("ドン", "砰"))
        assertNull(translationDisplayIssue("三", "3"))
        assertNull(translationDisplayIssue("来て", "快\n来"))
        assertNull(translationDisplayIssue("名前", "\uD842\uDFB7"))
    }

    @Test fun keepNamesAndSignsButDoNotRememberLikelyFailedChineseTranslations() {
        for (word in listOf("Alice", "ABC", "東京", "！？", "…", "7")) {
            assertTrue(reusableOnlineTranslation(word, word, LangCode.ZH_CN))
        }
        for (word in listOf("今日は", "カッ", "ﾊｲ", "안녕")) {
            assertFalse(reusableOnlineTranslation(word, word, LangCode.ZH_TW))
        }
        assertTrue(reusableOnlineTranslation("カッ", "カッ", LangCode.JA))
        assertTrue(reusableOnlineTranslation("カッ", "咔", LangCode.ZH_CN))
        assertFalse(reusableOnlineTranslation("カッ", "…", LangCode.ZH_CN))
    }

    @Test fun placeholdersAreNeverDisplayedOrRememberedEvenIfTheyContainLetters() {
        for (result in listOf(" <UnK> ", "来<UnK>吧", "你\uFFFD好", "\uFFFD", "** * ** * 甲", "＊＊ ＊ ＊＊ ＊ 乙")) {
            assertTrue(isTranslationPlaceholder(result))
            assertNotNull(translationDisplayIssue("来て", result))
            assertFalse(reusableOnlineTranslation("来て", result, LangCode.ZH_CN))
            assertFalse(reusableOnlineTranslation("来て", result, LangCode.JA))
        }
        for (result in listOf("砰！", "A**B", "2 * 3", "星******光", "※ 注意")) {
            assertFalse(isTranslationPlaceholder(result))
            assertNull(translationDisplayIssue("来て", result))
            assertTrue(reusableOnlineTranslation("来て", result, LangCode.ZH_TW))
        }
    }

    @Test fun punctuationAndWhitespaceEditsDoNotTurnAnEchoIntoATranslation() {
        for ((src, result) in listOf(
            "「行こう！」" to "行 こう…", "ドン" to "ドン！", "ﾊｲ｡" to "ﾊｲ",
            "안녕?" to "안녕！", "응" to "응…", "가\n나" to "가나"
        )) {
            assertTrue(isKanaHangulPunctuationEcho(src, result))
            assertEquals("译文与原文相同", translationDisplayIssue(src, result))
            assertFalse(reusableOnlineTranslation(src, result, LangCode.ZH_CN))
            assertFalse(reusableOnlineTranslation(src, result, LangCode.ZH_TW))
        }
    }

    @Test fun protectRealChangesNamesAndNumericPunctuation() {
        for ((src, result) in listOf(
            "ドン" to "咚！", "ドン" to "ドーン", "Aさん" to "A先生",
            "가 2.5" to "가 25", "3" to "3！", "東京" to "東京！", "Alice" to "Alice?"
        )) {
            assertFalse(isKanaHangulPunctuationEcho(src, result))
            assertNull(translationDisplayIssue(src, result))
            assertTrue(reusableOnlineTranslation(src, result, LangCode.ZH_CN))
        }
        assertTrue(reusableOnlineTranslation("ドン", "ドン！", LangCode.JA))
    }
}
