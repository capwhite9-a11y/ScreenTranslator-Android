package com.screentrans.app.translator

import com.screentrans.app.translator.MlKitOfflineTranslator.Companion.normalizeOfflineSourceText
import org.junit.Assert.assertEquals
import org.junit.Test

class OfflinePunctuationNormalizationTest {
    @Test
    fun separatesBothSentencesInReportedBubble() {
        assertEquals(
            "なんでもない！ 急に虫が飛んできてびっくりしただけだから！",
            normalizeOfflineSourceText("なんでもない!急に虫が飛んできてびっくりしただけだから!", "ja")
        )
    }

    @Test
    fun separatesConsecutiveQuestions() {
        assertEquals("大丈夫？ 本当に行けるの？", normalizeOfflineSourceText("大丈夫?本当に行けるの?", "ja"))
    }

    @Test
    fun insertsOneSpaceAfterEntireRun() {
        assertEquals("なんだって！？ 本当か！", normalizeOfflineSourceText("なんだって!?本当か!", "ja"))
    }

    @Test
    fun keepsClosingQuoteAttached() {
        assertEquals("「本当か！」と叫んだ", normalizeOfflineSourceText("「本当か!」と叫んだ", "ja"))
    }

    @Test
    fun preservesExistingSpacing() {
        val text = "大丈夫？ 本当！？\n行こう！"
        assertEquals(text, normalizeOfflineSourceText(text, "ja"))
    }

    @Test
    fun leavesEnglishAloneEvenWithJapaneseSource() {
        val text = "Wait! What? Really?!"
        assertEquals(text, normalizeOfflineSourceText(text, "en"))
        assertEquals(text, normalizeOfflineSourceText(text, "ja"))
    }

    @Test
    fun preservesUrlsIncludingCjkPaths() {
        for (url in listOf("https://comic.example.com/p?id=1", "https://comic.example.com/漫画?id=1")) {
            assertEquals(url, normalizeOfflineSourceText(url, "ja"))
        }
    }

    @Test
    fun separatesChineseDialogue() {
        assertEquals("没关系！ 突然飞来一只虫子！", normalizeOfflineSourceText("没关系!突然飞来一只虫子!", "zh"))
    }

    @Test
    fun detectsKanaOnRightEvenWithEnglishSource() {
        assertEquals("OK！？ カナ", normalizeOfflineSourceText("OK!?カナ", "en"))
    }

    @Test
    fun separatesLettersAndDigitsAfterFullWidthRuns() {
        assertEquals("行こう！ A？ 2", normalizeOfflineSourceText("行こう！A？2", "ja"))
    }
}
