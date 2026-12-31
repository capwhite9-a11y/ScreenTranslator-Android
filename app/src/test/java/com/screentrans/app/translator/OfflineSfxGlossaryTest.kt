package com.screentrans.app.translator

import com.screentrans.app.model.*
import org.junit.Assert.*
import org.junit.Test

class OfflineSfxGlossaryTest {
    private val glossary = OfflineSfxGlossary { "쿵\t咚\n콜록\t咳咳" }
    private val source = TextRegion("id", 1, "쿵!", "쿵!", sourceBoundsInFrame = PixelBox(0,0,60,60),
        role = RegionRole.SFX_OR_DISPLAY)
    private val offline = TranslatorRegistry.PROVIDER_OFFLINE

    @Test fun matchesOnlyWholeEffectsAndKeepsPunctuation() {
        assertEquals("咚！", glossary.lookup(source, LangCode.ZH_CN, offline))
        assertEquals("咳咳", glossary.lookup(source.copy(mergedSourceText = "콜록"), LangCode.ZH_CN, offline))
        for (text in listOf("쿵쿵", "쿵! 콜록", "쿵123", "안녕")) {
            assertNull(glossary.lookup(source.copy(mergedSourceText = text), LangCode.ZH_CN, offline))
        }
    }

    @Test fun neverOverridesDialogueOnlineOrOtherLanguages() {
        assertNull(glossary.lookup(source.copy(role = RegionRole.DIALOGUE), LangCode.ZH_CN, offline))
        assertNull(glossary.lookup(source.copy(confidence = 0.2f), LangCode.ZH_CN, offline))
        assertNull(glossary.lookup(source, LangCode.ZH_CN, TranslatorRegistry.PROVIDER_ONLINE))
        assertNull(glossary.lookup(source, LangCode.JA, offline))
    }
}
