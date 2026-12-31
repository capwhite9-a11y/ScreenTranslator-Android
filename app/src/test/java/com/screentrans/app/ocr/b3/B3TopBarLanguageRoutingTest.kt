package com.screentrans.app.ocr.b3

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.ComicDetectorHints
import com.screentrans.app.model.DetectorLineHint
import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.LangCode
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.TextRegion
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class B3TopBarLanguageRoutingTest {
    private val jp = OcrModelFamily.JP_ZH_EN
    private val ko = OcrModelFamily.KO_EN
    private val frame = PixelBox(0, 0, 640, 960)
    // No full-width seam. ReaderViewport cannot remove the controls before detection.
    private val image = ArgbImage(frame.width, frame.height, IntArray(frame.width * frame.height) { -1 })
    private data class Line(val hint: DetectorLineHint, val jp: String, val ko: String)

    private class Driver(private val page: List<Line>) : B3ModelDriver {
        val calls = mutableListOf<Pair<OcrModelFamily, List<PixelBox>>>()
        override fun isB2Enabled() = true
        override fun availableFamilies() = setOf(OcrModelFamily.JP_ZH_EN, OcrModelFamily.KO_EN)
        override fun sharesDetector(a: OcrModelFamily, b: OcrModelFamily) = true

        override suspend fun detect(
            image: ArgbImage, bounds: PixelBox, family: OcrModelFamily, isStillValid: () -> Boolean
        ): B3DetectionOutput {
            val lines = page.map { it.hint }
            return B3DetectionOutput(ComicDetectorHints(lines = lines), lines, sharedDetector = true)
        }

        override suspend fun recognizeLines(
            image: ArgbImage, lines: List<DetectorLineHint>, family: OcrModelFamily, isStillValid: () -> Boolean
        ): B3RecognitionOutput {
            calls += family to lines.map { it.bounds }
            return B3RecognitionOutput(lines.map { line ->
                val item = page.single { it.hint.bounds == line.bounds }
                if (family == OcrModelFamily.KO_EN) item.ko else item.jp
            })
        }

        override suspend fun recognizeWithBaseFallback(
            image: ArgbImage, meta: FrameCaptureMetadata, script: OcrScript, isStillValid: () -> Boolean
        ): List<TextRegion> = error("Unexpected fallback")
    }

    private val buttons = listOf("编辑", "分享", "删除").mapIndexed { index, label ->
        val x = 20 + index * 180
        Line(DetectorLineHint(PixelBox(x, 60, x + 72, 88)), label, "")
    }
    private val counter = Line(DetectorLineHint(PixelBox(554, 62, 624, 88)), "1/12", "1/12")
    private val dialogue = Line(DetectorLineHint(PixelBox(124, 280, 374, 330)), "", "준비됐어?")
    private val effect = Line(DetectorLineHint(PixelBox(420, 600, 548, 684)), "口三", "두근")

    private suspend fun B3AutoOcrRouter.auto(
        bounds: PixelBox = frame, config: B3RouterConfig = B3RouterConfig()
    ) = routeFrame(image, FrameCaptureMetadata(1L, 0L, image.width, image.height, bounds),
        SourceScriptChoice.AUTO, LangCode.ZH_CN, config)

    @Test fun coldSamplesUseOriginalBodyIndicesAndRecoveredButtonsCannotWinPageVotes() = runBlocking {
        val driver = Driver(buttons + dialogue + counter + effect)
        val router = B3AutoOcrRouter(driver)
        val result = router.auto()
        val body = listOf(dialogue.hint.bounds, effect.hint.bounds)
        assertEquals(listOf(jp to body, ko to body), driver.calls.take(2))
        assertEquals(ko, result.summary.primaryFamily)
        assertEquals(DetectedRegionLanguage.KO, result.summary.dominantLanguage)
        assertFalse(result.summary.isMixedPage)
        assertEquals(ko, router.sessionMemory.snapshot().primaryFamily)
        assertEquals(0.96f, router.sessionMemory.snapshot().evidenceStrength, 0.001f)
        assertEquals(result.regions.size, result.assessmentsByRegionId.size)
        val edit = result.regions.single { "编辑" in it.mergedSourceText }
        assertEquals(DetectedRegionLanguage.ZH, result.assessmentsByRegionId.getValue(edit.regionId).language)
        assertTrue(result.regions.any { it.mergedSourceText == dialogue.ko })
        assertTrue(result.regions.any { it.mergedSourceText == effect.ko })
    }

    @Test fun oneSampleAndOneLocalRetryGoToDialogueBeforeHigherConfidenceControls() = runBlocking {
        val korean = dialogue.copy(hint = dialogue.hint.copy(confidence = 0.72f))
        val japanese = Line(DetectorLineHint(PixelBox(230, 520, 410, 560), confidence = 0.60f), "待って！", "")
        val driver = Driver(buttons + korean + japanese)
        val config = B3RouterConfig(sampleLineCount = 1, maxSecondaryReOcrLines = 1)
        val result = B3AutoOcrRouter(driver).auto(config = config)
        assertEquals(listOf(korean.hint.bounds), driver.calls.first().second)
        assertEquals(jp to listOf(japanese.hint.bounds), driver.calls.last())
        assertEquals(ko, result.summary.primaryFamily)
        assertTrue(result.summary.isMixedPage)
        assertTrue(result.regions.any { it.mergedSourceText == japanese.jp })
    }

    @Test fun chineseButtonsNeitherSuppressTheHotProbeNorVetoShortKoreanHits() = runBlocking {
        for (body in listOf(listOf(dialogue), listOf(dialogue, effect))) {
            val driver = Driver(buttons + body)
            val router = B3AutoOcrRouter(driver)
            router.sessionMemory.recordValidPage(jp, DetectedRegionLanguage.JA, 0.96f)
            val result = router.auto()
            assertTrue(result.summary.switchedThisPage)
            assertEquals(body.map { it.hint.bounds }, driver.calls.first { it.first == ko }.second)
            assertEquals(ko, result.summary.primaryFamily)
            assertEquals(DetectedRegionLanguage.KO, result.summary.dominantLanguage)
            assertEquals(ko, router.sessionMemory.snapshot().primaryFamily)
        }
    }

    @Test fun consecutiveKoreanPageCannotSwitchBackOnBlankToolbarReads() = runBlocking {
        val driver = Driver(buttons + dialogue)
        val router = B3AutoOcrRouter(driver)
        router.sessionMemory.recordValidPage(ko, DetectedRegionLanguage.KO, 0.94f)
        val result = router.auto()
        assertFalse(result.summary.switchedThisPage)
        assertEquals(0, result.summary.sampledLineCount)
        assertEquals(ko, result.summary.primaryFamily)
        assertFalse(result.summary.isMixedPage)
        assertEquals(2, router.sessionMemory.snapshot().consecutiveValidPages)
    }

    @Test fun japaneseColumnAndSharedKanjiKeepTheirJapaneseContext() = runBlocking {
        val column = Line(DetectorLineHint(PixelBox(480, 12, 521, 295)), "誰一人として", "")
        val word = Line(DetectorLineHint(PixelBox(205, 580, 255, 680)), "先生", "")
        val result = B3AutoOcrRouter(Driver(buttons + column + word)).auto()
        assertEquals(jp, result.summary.primaryFamily)
        assertEquals(DetectedRegionLanguage.JA, result.summary.dominantLanguage)
        assertFalse(result.summary.isMixedPage)
        val kanji = result.regions.single { it.mergedSourceText == "先生" }
        assertEquals(DetectedRegionLanguage.JA, result.assessmentsByRegionId.getValue(kanji.regionId).language)
    }

    @Test fun toolbarCannotMakeAmbiguousBodyKanjiSkipTranslation() = runBlocking {
        val word = Line(DetectorLineHint(PixelBox(205, 580, 255, 680)), "先生", "")
        val router = B3AutoOcrRouter(Driver(buttons + word))
        val result = router.auto()
        val kanji = result.regions.single { it.mergedSourceText == "先生" }
        assertEquals(RegionTranslationDecision.TRANSLATE, result.assessmentsByRegionId.getValue(kanji.regionId).decision)
        assertEquals(DetectedRegionLanguage.UNKNOWN, result.summary.dominantLanguage)
        assertFalse(router.sessionMemory.snapshot().hasActivePrior)
    }

    @Test fun allTopRowsRemainEligibleEvenAtBothCorners() = runBlocking {
        val title = buttons.first().copy(jp = "", ko = "갸웃?")
        val other = counter.copy(jp = "", ko = "두근")
        val driver = Driver(listOf(title, other))
        val result = B3AutoOcrRouter(driver).auto()
        assertEquals(2, result.summary.sampledLineCount)
        assertEquals(ko, result.summary.primaryFamily)
        assertEquals(setOf("갸웃?", "두근"), result.regions.map { it.mergedSourceText }.toSet())
    }

    @Test fun largeLetteringPreparedGlowAndBubbleAreEligibleAlongsideBodyText() = runBlocking {
        val large = Line(DetectorLineHint(PixelBox(12, 5, 193, 102)), "", "갸웃?")
        val glow = counter.copy(hint = counter.hint.copy(glowBounds = counter.hint.bounds, joinedFragments = true),
            jp = "", ko = "두근")
        val bubble = Line(DetectorLineHint(PixelBox(550, 4, 632, 32), bubbleId = 7), "", "네!")
        val page = listOf(large, glow, bubble, dialogue)
        val driver = Driver(page)
        val result = B3AutoOcrRouter(driver).auto()
        assertEquals(page.map { it.hint.bounds }, driver.calls.first { it.first == ko }.second)
        assertEquals(ko, result.summary.primaryFamily)
        assertTrue(result.regions.any { "갸웃?" in it.mergedSourceText })
    }

    @Test fun offsetViewportUsesItsOwnTopAndKeepsAnIsolatedCenteredCaption() = runBlocking {
        val bounds = PixelBox(80, 180, 560, 900)
        val control = Line(DetectorLineHint(PixelBox(90, 188, 165, 215)), "编辑", "")
        val caption = Line(DetectorLineHint(PixelBox(275, 235, 358, 262)), "", "안녕!")
        val driver = Driver(listOf(control, caption, dialogue))
        val result = B3AutoOcrRouter(driver).auto(bounds)
        assertEquals(listOf(caption.hint.bounds, dialogue.hint.bounds), driver.calls.first().second)
        assertEquals(DetectedRegionLanguage.KO, result.summary.dominantLanguage)
    }
}
