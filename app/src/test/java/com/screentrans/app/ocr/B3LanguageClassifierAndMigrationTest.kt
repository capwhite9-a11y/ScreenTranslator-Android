package com.screentrans.app.ocr

import android.content.SharedPreferences
import com.screentrans.app.model.LangCode
import com.screentrans.app.model.OcrScript
import com.screentrans.app.ocr.b3.B3LanguageClassifier
import com.screentrans.app.ocr.b3.DetectedRegionLanguage
import com.screentrans.app.ocr.b3.LanguagePreferenceMigration
import com.screentrans.app.ocr.b3.OcrModelFamily
import com.screentrans.app.ocr.b3.PageScriptContext
import com.screentrans.app.ocr.b3.RegionTranslationDecision
import com.screentrans.app.ocr.b3.SourceScriptChoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class B3LanguageClassifierAndMigrationTest {

    @Test
    fun sourceScriptChoiceMappingsAndLookupsMatchContract() {
        assertEquals("auto", SourceScriptChoice.AUTO.id)
        assertEquals("自动识别（推荐）", SourceScriptChoice.AUTO.displayName)
        assertNull(SourceScriptChoice.AUTO.toManualOcrScript())
        assertEquals(LangCode.AUTO, SourceScriptChoice.AUTO.toTranslationSourceLang())

        assertEquals(OcrScript.LATIN, SourceScriptChoice.LATIN.toManualOcrScript())
        assertEquals(LangCode.EN, SourceScriptChoice.LATIN.toTranslationSourceLang())
        assertEquals(OcrScript.CHINESE, SourceScriptChoice.CHINESE.toManualOcrScript())
        assertEquals(LangCode.ZH_CN, SourceScriptChoice.CHINESE.toTranslationSourceLang())
        assertEquals(OcrScript.JAPANESE, SourceScriptChoice.JAPANESE.toManualOcrScript())
        assertEquals(LangCode.JA, SourceScriptChoice.JAPANESE.toTranslationSourceLang())
        assertEquals(OcrScript.KOREAN, SourceScriptChoice.KOREAN.toManualOcrScript())
        assertEquals(LangCode.KO, SourceScriptChoice.KOREAN.toTranslationSourceLang())

        assertEquals(SourceScriptChoice.AUTO, SourceScriptChoice.fromId(null))
        assertEquals(SourceScriptChoice.AUTO, SourceScriptChoice.fromId("unknown_id"))
        assertEquals(SourceScriptChoice.KOREAN, SourceScriptChoice.fromId("KOREAN"))
        assertEquals(SourceScriptChoice.JAPANESE, SourceScriptChoice.fromId("japanese"))

        assertEquals(SourceScriptChoice.LATIN, SourceScriptChoice.fromOcrScript(OcrScript.LATIN))
        assertEquals(SourceScriptChoice.CHINESE, SourceScriptChoice.fromOcrScript(OcrScript.CHINESE))
        assertEquals(SourceScriptChoice.JAPANESE, SourceScriptChoice.fromOcrScript(OcrScript.JAPANESE))
        assertEquals(SourceScriptChoice.KOREAN, SourceScriptChoice.fromOcrScript(OcrScript.KOREAN))
    }

    @Test
    fun ocrModelFamilyPrimaryScriptMatchesContract() {
        assertEquals(OcrScript.JAPANESE, OcrModelFamily.JP_ZH_EN.primaryOcrScript())
        assertEquals(OcrScript.KOREAN, OcrModelFamily.KO_EN.primaryOcrScript())
        assertEquals(OcrScript.LATIN, OcrModelFamily.MLKIT_BASE.primaryOcrScript())
    }

    @Test
    fun migrationFreshInstallDefaultsToAuto() {
        assertEquals(
            SourceScriptChoice.AUTO,
            LanguagePreferenceMigration.resolveSourceChoice(null, null)
        )
        assertEquals(
            SourceScriptChoice.AUTO,
            LanguagePreferenceMigration.resolveSourceChoice("", "  ")
        )

        val prefs = InMemorySharedPreferences()
        val choice = LanguagePreferenceMigration.migrateAndRead(prefs)
        assertEquals(SourceScriptChoice.AUTO, choice)
        assertEquals("auto", prefs.getString(LanguagePreferenceMigration.KEY_SOURCE_CHOICE, null))
        assertEquals(1, prefs.getInt(LanguagePreferenceMigration.KEY_MIGRATION_VERSION, 0))
    }

    @Test
    fun migrationPreservesLegacyManualOcrScriptChoice() {
        assertEquals(
            SourceScriptChoice.KOREAN,
            LanguagePreferenceMigration.resolveSourceChoice(null, "KOREAN")
        )
        assertEquals(
            SourceScriptChoice.JAPANESE,
            LanguagePreferenceMigration.resolveSourceChoice(null, "JAPANESE")
        )
        assertEquals(
            SourceScriptChoice.CHINESE,
            LanguagePreferenceMigration.resolveSourceChoice(null, "CHINESE")
        )
        assertEquals(
            SourceScriptChoice.LATIN,
            LanguagePreferenceMigration.resolveSourceChoice(null, "LATIN")
        )

        val prefs = InMemorySharedPreferences(
            mutableMapOf(LanguagePreferenceMigration.KEY_LEGACY_OCR_SCRIPT to "KOREAN")
        )
        val firstRead = LanguagePreferenceMigration.migrateAndRead(prefs)
        val secondRead = LanguagePreferenceMigration.migrateAndRead(prefs)

        assertEquals(SourceScriptChoice.KOREAN, firstRead)
        assertEquals(SourceScriptChoice.KOREAN, secondRead)
        assertEquals("korean", prefs.getString(LanguagePreferenceMigration.KEY_SOURCE_CHOICE, null))
        assertEquals(1, prefs.getInt(LanguagePreferenceMigration.KEY_MIGRATION_VERSION, 0))
        assertEquals(1, prefs.applyCount)
    }

    @Test
    fun migrationRespectsExplicitNewChoiceOverLegacyAndIsIdempotent() {
        val prefs = InMemorySharedPreferences(
            mutableMapOf(
                LanguagePreferenceMigration.KEY_SOURCE_CHOICE to "auto",
                LanguagePreferenceMigration.KEY_LEGACY_OCR_SCRIPT to "JAPANESE",
                LanguagePreferenceMigration.KEY_MIGRATION_VERSION to 1
            )
        )
        val choice = LanguagePreferenceMigration.migrateAndRead(prefs)
        assertEquals(SourceScriptChoice.AUTO, choice)
        assertEquals(0, prefs.applyCount)
    }

    @Test
    fun mixedPageClassifiesAllLanguagesAndJapaneseContextSenseiForTargetZhCn() {
        val pageTexts = listOf(
            "おはよう！",
            "안녕하세요!",
            "HELLO!",
            "这是一段简体中文说明。",
            "先生"
        )

        val (dominant, assessments) = B3LanguageClassifier.classifyPage(
            texts = pageTexts,
            targetLang = LangCode.ZH_CN,
            smartSkipTarget = true
        )

        assertEquals(DetectedRegionLanguage.MIXED, dominant)
        assertEquals(5, assessments.size)

        // 0: おはよう！ -> JA, TRANSLATE
        assertEquals(DetectedRegionLanguage.JA, assessments[0].language)
        assertEquals(RegionTranslationDecision.TRANSLATE, assessments[0].decision)
        assertEquals(LangCode.JA, assessments[0].effectiveSourceLang)
        assertTrue(assessments[0].confidence >= 0.85f)

        // 1: 안녕하세요! -> KO, TRANSLATE
        assertEquals(DetectedRegionLanguage.KO, assessments[1].language)
        assertEquals(RegionTranslationDecision.TRANSLATE, assessments[1].decision)
        assertEquals(LangCode.KO, assessments[1].effectiveSourceLang)
        assertTrue(assessments[1].confidence >= 0.85f)

        // 2: HELLO! -> EN, TRANSLATE
        assertEquals(DetectedRegionLanguage.EN, assessments[2].language)
        assertEquals(RegionTranslationDecision.TRANSLATE, assessments[2].decision)
        assertEquals(LangCode.EN, assessments[2].effectiveSourceLang)
        assertTrue(assessments[2].confidence >= 0.85f)

        // 3: confirmed Chinese -> ZH, SKIP_ALREADY_TARGET
        assertEquals(DetectedRegionLanguage.ZH, assessments[3].language)
        assertEquals(RegionTranslationDecision.SKIP_ALREADY_TARGET, assessments[3].decision)
        assertEquals(LangCode.ZH_CN, assessments[3].effectiveSourceLang)
        assertTrue(assessments[3].confidence >= 0.85f)

        // 4: 先生 on Japanese-kana page -> JA (0.72), TRANSLATE (never skipped!)
        assertEquals(DetectedRegionLanguage.JA, assessments[4].language)
        assertEquals(0.72f, assessments[4].confidence, 0.001f)
        assertEquals(RegionTranslationDecision.TRANSLATE, assessments[4].decision)
        assertEquals(LangCode.JA, assessments[4].effectiveSourceLang)
    }

    @Test
    fun pureHanPhrasesWithJapaneseContextNeverSkippedWhenTargetZhCn() {
        val phrases = listOf("世界", "学校", "先生", "東京", "大丈夫")
        val kanaPageCtx = PageScriptContext(pageHasKana = true)
        val jaSessionCtx = PageScriptContext(sessionDominantLanguage = DetectedRegionLanguage.JA)

        for (phrase in phrases) {
            for (ctx in listOf(kanaPageCtx, jaSessionCtx)) {
                val res = B3LanguageClassifier.classifyRegion(phrase, ctx, LangCode.ZH_CN, smartSkipTarget = true)
                assertEquals("phrase=$phrase", DetectedRegionLanguage.JA, res.language)
                assertEquals("phrase=$phrase", 0.72f, res.confidence, 0.001f)
                assertEquals("phrase=$phrase", LangCode.JA, res.effectiveSourceLang)
                assertEquals("phrase=$phrase", RegionTranslationDecision.TRANSLATE, res.decision)
            }
        }
    }

    @Test
    fun pureHanPhrasesWithoutContextReturnUnknownAndNeverSkip() {
        val phrases = listOf("世界", "学校", "先生", "東京", "大丈夫")
        val emptyCtx = PageScriptContext()

        for (phrase in phrases) {
            val res = B3LanguageClassifier.classifyRegion(phrase, emptyCtx, LangCode.ZH_CN, smartSkipTarget = true)
            assertEquals("phrase=$phrase", DetectedRegionLanguage.UNKNOWN, res.language)
            assertEquals("phrase=$phrase", 0.45f, res.confidence, 0.001f)
            assertEquals("phrase=$phrase", LangCode.AUTO, res.effectiveSourceLang)
            assertEquals("phrase=$phrase", RegionTranslationDecision.TRANSLATE, res.decision)
        }
    }

    @Test
    fun pureHanWithClearSimplifiedChinesePageContextClassifiedAsZh() {
        val zhPageCtx = PageScriptContext(
            pageHasKana = false,
            pageHasSimplifiedChineseOnly = true,
            sessionDominantLanguage = DetectedRegionLanguage.UNKNOWN
        )
        val res = B3LanguageClassifier.classifyRegion("世界", zhPageCtx, LangCode.ZH_CN, smartSkipTarget = true)
        assertEquals(DetectedRegionLanguage.ZH, res.language)
        assertTrue(res.confidence >= 0.85f)
        assertEquals(LangCode.ZH_CN, res.effectiveSourceLang)
        assertEquals(RegionTranslationDecision.SKIP_ALREADY_TARGET, res.decision)
    }

    @Test
    fun smartSkipTargetEnglishSkipsOnlyConfirmedEnglish() {
        val (dominant, assessments) = B3LanguageClassifier.classifyPage(
            texts = listOf("HELLO!", "おはよう！", "안녕하세요!", "这是一段中文"),
            targetLang = LangCode.EN,
            smartSkipTarget = true
        )
        assertEquals(DetectedRegionLanguage.MIXED, dominant)
        assertEquals(RegionTranslationDecision.SKIP_ALREADY_TARGET, assessments[0].decision)
        assertEquals(RegionTranslationDecision.TRANSLATE, assessments[1].decision)
        assertEquals(RegionTranslationDecision.TRANSLATE, assessments[2].decision)
        assertEquals(RegionTranslationDecision.TRANSLATE, assessments[3].decision)
    }

    @Test
    fun smartSkipTargetJapaneseSkipsConfirmedKanaButNotAmbiguousPureHan() {
        val (dominant, assessments) = B3LanguageClassifier.classifyPage(
            texts = listOf("おはよう！", "先生", "HELLO!", "안녕하세요!"),
            targetLang = LangCode.JA,
            smartSkipTarget = true
        )
        assertEquals(DetectedRegionLanguage.MIXED, dominant)
        // おはよう！ -> confirmed JA -> SKIP_ALREADY_TARGET
        assertEquals(DetectedRegionLanguage.JA, assessments[0].language)
        assertEquals(RegionTranslationDecision.SKIP_ALREADY_TARGET, assessments[0].decision)
        // 先生 -> conf 0.72 < 0.85 -> TRANSLATE (conservative)
        assertEquals(DetectedRegionLanguage.JA, assessments[1].language)
        assertEquals(RegionTranslationDecision.TRANSLATE, assessments[1].decision)
        // HELLO! / 안녕하세요! -> TRANSLATE
        assertEquals(RegionTranslationDecision.TRANSLATE, assessments[2].decision)
        assertEquals(RegionTranslationDecision.TRANSLATE, assessments[3].decision)
    }

    @Test
    fun smartSkipTargetKoreanSkipsConfirmedKorean() {
        val resKo = B3LanguageClassifier.classifyRegion(
            text = "안녕하세요!",
            pageContext = PageScriptContext(pageHasHangul = true),
            targetLang = LangCode.KO,
            smartSkipTarget = true
        )
        assertEquals(DetectedRegionLanguage.KO, resKo.language)
        assertEquals(RegionTranslationDecision.SKIP_ALREADY_TARGET, resKo.decision)

        val resJa = B3LanguageClassifier.classifyRegion(
            text = "おはよう！",
            pageContext = PageScriptContext(pageHasKana = true, pageHasHangul = true),
            targetLang = LangCode.KO,
            smartSkipTarget = true
        )
        assertEquals(RegionTranslationDecision.TRANSLATE, resJa.decision)
    }

    @Test
    fun smartSkipTargetTraditionalChineseConvertsSimplifiedButSkipsTraditional() {
        val simplified = B3LanguageClassifier.classifyRegion(
            text = "这是一段简体中文。",
            pageContext = PageScriptContext(pageHasSimplifiedChineseOnly = true),
            targetLang = LangCode.ZH_TW,
            smartSkipTarget = true
        )
        assertEquals(DetectedRegionLanguage.ZH, simplified.language)
        assertEquals(RegionTranslationDecision.TRANSLATE, simplified.decision)
        assertEquals(LangCode.ZH_CN, simplified.effectiveSourceLang)

        val traditional = B3LanguageClassifier.classifyRegion(
            text = "你們好嗎？",
            pageContext = PageScriptContext(),
            targetLang = LangCode.ZH_TW,
            smartSkipTarget = true
        )
        assertEquals(DetectedRegionLanguage.ZH, traditional.language)
        assertTrue(traditional.confidence >= 0.85f)
        assertEquals(RegionTranslationDecision.SKIP_ALREADY_TARGET, traditional.decision)
    }

    @Test
    fun smartSkipDisabledNeverSkipsTargetLanguage() {
        val zh = B3LanguageClassifier.classifyRegion(
            text = "这是一段简体中文。",
            pageContext = PageScriptContext(pageHasSimplifiedChineseOnly = true),
            targetLang = LangCode.ZH_CN,
            smartSkipTarget = false
        )
        assertEquals(DetectedRegionLanguage.ZH, zh.language)
        assertEquals(RegionTranslationDecision.TRANSLATE, zh.decision)

        val en = B3LanguageClassifier.classifyRegion(
            text = "HELLO!",
            pageContext = PageScriptContext(),
            targetLang = LangCode.EN,
            smartSkipTarget = false
        )
        assertEquals(DetectedRegionLanguage.EN, en.language)
        assertEquals(RegionTranslationDecision.TRANSLATE, en.decision)

        val ja = B3LanguageClassifier.classifyRegion(
            text = "おはよう！",
            pageContext = PageScriptContext(pageHasKana = true),
            targetLang = LangCode.JA,
            smartSkipTarget = false
        )
        assertEquals(DetectedRegionLanguage.JA, ja.language)
        assertEquals(RegionTranslationDecision.TRANSLATE, ja.decision)
    }

    @Test
    fun halfWidthKatakanaAndHangulJamoAreRecognizedAccurately() {
        val halfWidthTexts = listOf("ｵﾊﾖｳ!", "ｶﾞｯｺｳ")
        val jaCtx = B3LanguageClassifier.buildPageContext(halfWidthTexts)
        assertTrue(jaCtx.pageHasKana)
        assertFalse(jaCtx.pageHasHangul)

        val halfWidthAssessment = B3LanguageClassifier.classifyRegion(
            text = "ｵﾊﾖｳ!",
            pageContext = jaCtx,
            targetLang = LangCode.ZH_CN
        )
        assertEquals(DetectedRegionLanguage.JA, halfWidthAssessment.language)
        assertTrue(halfWidthAssessment.confidence >= 0.85f)
        assertEquals(LangCode.JA, halfWidthAssessment.effectiveSourceLang)
        assertEquals(RegionTranslationDecision.TRANSLATE, halfWidthAssessment.decision)

        val jamoCtx = B3LanguageClassifier.buildPageContext(listOf("ㅋㅋㅋ"))
        assertTrue(jamoCtx.pageHasHangul)
        val jamoAssessment = B3LanguageClassifier.classifyRegion(
            text = "ㅋㅋㅋ",
            pageContext = jamoCtx,
            targetLang = LangCode.ZH_CN
        )
        assertEquals(DetectedRegionLanguage.KO, jamoAssessment.language)
        assertTrue(jamoAssessment.confidence >= 0.85f)
        assertEquals(LangCode.KO, jamoAssessment.effectiveSourceLang)
    }

    @Test
    fun dialogueWithYearsAmountsUnitsNeverSkippedWhileBareNumbersAndPunctuationSkipped() {
        val zhContext = PageScriptContext(pageHasSimplifiedChineseOnly = true)
        val keepTexts = listOf("2026年", "1000円", "50%", "$20")
        for (text in keepTexts) {
            val res = B3LanguageClassifier.classifyRegion(
                text = text,
                pageContext = zhContext,
                targetLang = LangCode.ZH_CN,
                smartSkipTarget = true
            )
            assertEquals("text=$text should never be skipped", RegionTranslationDecision.TRANSLATE, res.decision)
        }

        val skipTexts = listOf("42", "12 / 30", "...", "!?", "！？", "   ")
        for (text in skipTexts) {
            val res = B3LanguageClassifier.classifyRegion(
                text = text,
                pageContext = PageScriptContext(),
                targetLang = LangCode.ZH_CN,
                smartSkipTarget = true
            )
            assertEquals("text=$text should be non-translatable", RegionTranslationDecision.SKIP_NON_TRANSLATABLE, res.decision)
            assertEquals(LangCode.AUTO, res.effectiveSourceLang)
        }
    }

    @Test
    fun supplementaryCjkExtensionCodePointIsScannedWithoutCorruptingSurrogates() {
        // U+20000 (CJK Unified Ideographs Extension B)
        val extBHan = String(Character.toChars(0x20000))
        val res = B3LanguageClassifier.classifyRegion(
            text = extBHan,
            pageContext = PageScriptContext(pageHasKana = true),
            targetLang = LangCode.ZH_CN
        )
        assertEquals(DetectedRegionLanguage.JA, res.language)
        assertEquals(RegionTranslationDecision.TRANSLATE, res.decision)
        assertEquals(LangCode.JA, res.effectiveSourceLang)
    }

    @Test
    fun simplifiedOnlySetExcludesJapaneseJoyoKanjiAndEffectiveSourceLangAlwaysValid() {
        val japaneseJoyoKanji =
            "見開進来去点問聞誰何私僕人大中日木本学校先生世界東京丈夫内熱親軽清切千前後新古高低長短" +
                "没着会里那机将尽据猫暖潜浅窃区却声湿寿枢殊属数双税随写宝国体"
        var i = 0
        while (i < japaneseJoyoKanji.length) {
            val cp = japaneseJoyoKanji.codePointAt(i)
            val ch = String(Character.toChars(cp))
            assertFalse(
                "Japanese Joyo kanji '$ch' must NOT be in strict simplified-only set",
                B3LanguageClassifier.isSimplifiedChineseOnlyChar(cp)
            )
            i += Character.charCount(cp)
        }

        val validSourceLangs = setOf(LangCode.JA, LangCode.KO, LangCode.ZH_CN, LangCode.EN, LangCode.AUTO)
        val samples = listOf(
            "おはよう！",
            "안녕하세요!",
            "HELLO!",
            "这是中文",
            "世界",
            "おはよう Hello world",
            "Привет",
            "50%",
            "42",
            "..."
        )
        for (sample in samples) {
            val res = B3LanguageClassifier.classifyRegion(sample, PageScriptContext(), LangCode.ZH_CN)
            assertTrue(
                "effectiveSourceLang=${res.effectiveSourceLang} for '$sample' must be valid",
                res.effectiveSourceLang in validSourceLangs
            )
        }
    }

    private class InMemorySharedPreferences(
        private val map: MutableMap<String, Any?> = mutableMapOf()
    ) : SharedPreferences {
        var applyCount: Int = 0
            private set

        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(key: String?, defValue: String?): String? =
            (map[key] as? String) ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (map[key] as? MutableSet<String>) ?: defValues

        override fun getInt(key: String?, defValue: Int): Int =
            (map[key] as? Int) ?: defValue

        override fun getLong(key: String?, defValue: Long): Long =
            (map[key] as? Long) ?: defValue

        override fun getFloat(key: String?, defValue: Float): Float =
            (map[key] as? Float) ?: defValue

        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            (map[key] as? Boolean) ?: defValue

        override fun contains(key: String?): Boolean = map.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor {
                if (key != null) pending[key] = values
                return this
            }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            override fun remove(key: String?): SharedPreferences.Editor {
                if (key != null) removals.add(key)
                return this
            }

            override fun clear(): SharedPreferences.Editor {
                clearAll = true
                return this
            }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                applyCount++
                if (clearAll) map.clear()
                for (key in removals) map.remove(key)
                map.putAll(pending)
            }
        }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }
}
