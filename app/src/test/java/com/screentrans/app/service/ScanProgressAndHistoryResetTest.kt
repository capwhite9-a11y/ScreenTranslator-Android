package com.screentrans.app.service

import com.screentrans.app.model.TranslationItem
import com.screentrans.app.ocr.b3.B3PageRouteSummary
import com.screentrans.app.ocr.b3.DetectedRegionLanguage
import com.screentrans.app.ocr.b3.OcrModelFamily
import com.screentrans.app.ocr.b3.OcrModelFamily.JP_ZH_EN
import com.screentrans.app.ocr.b3.OcrModelFamily.KO_EN
import com.screentrans.app.ocr.b3.OcrModelFamily.MLKIT_BASE
import com.screentrans.app.ocr.b3.SourceScriptChoice
import com.screentrans.app.service.ScanProgressStage.HIDDEN
import com.screentrans.app.service.ScanProgressStage.RECOGNIZING
import com.screentrans.app.service.ScanProgressStage.TRANSLATING
import com.screentrans.app.service.ScanProgressStage.TYPESETTING
import com.screentrans.app.translator.SlidingTranslationHistory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanProgressAndHistoryResetTest {
    private class FakeClock {
        private var now = 0L
        private var due = 0L
        var pending: (() -> Unit)? = null
            private set

        fun schedule(delayMs: Long, callback: () -> Unit): () -> Unit {
            check(pending == null)
            due = now + delayMs
            pending = callback
            return { if (pending === callback) pending = null }
        }

        fun advance(ms: Long) {
            now += ms
            if (now >= due) {
                val callback = pending
                pending = null
                callback?.invoke()
            }
        }
    }

    private val clock = FakeClock()
    private val events = mutableListOf<ScanProgressStage>()
    private val controller = ScanProgressStageController(clock::schedule) { events.add(it) }

    @Test
    fun noStageCanShowDuringCleanCaptureEvenAfterCancellation() {
        controller.onCleanCaptureStarted()
        controller.onFinished()
        for (stage in ScanProgressStage.entries) {
            controller.onStage(stage)
            clock.advance(1_000)
        }
        assertNull(clock.pending)
        assertTrue(events.isEmpty())
    }

    @Test
    fun delayStartsAtRecognitionAfterCapture() {
        controller.onCleanCaptureStarted()
        clock.advance(2_000)
        controller.onCleanCaptureCompleted()
        clock.advance(500)
        controller.onStage(RECOGNIZING)
        clock.advance(379)
        assertTrue(events.isEmpty())
        clock.advance(1)
        assertEquals(listOf(RECOGNIZING), events)
    }

    @Test
    fun pendingTranslationUsesOriginalDeadline() {
        controller.onStage(RECOGNIZING)
        clock.advance(300)
        controller.onStage(TRANSLATING)
        clock.advance(80)
        assertEquals(listOf(TRANSLATING), events)
    }

    @Test
    fun pendingTypesettingSkipsEarlierLabels() {
        controller.onStage(RECOGNIZING)
        controller.onStage(TRANSLATING)
        controller.onStage(TYPESETTING)
        clock.advance(380)
        assertEquals(listOf(TYPESETTING), events)
    }

    @Test
    fun visibleLabelsChangeImmediatelyAndFinishHidesOnce() {
        controller.onStage(RECOGNIZING)
        clock.advance(380)
        controller.onStage(TRANSLATING)
        controller.onStage(TRANSLATING)
        controller.onStage(TYPESETTING)
        controller.onFinished()
        controller.onFinished()
        assertEquals(listOf("正在识别…", "正在翻译…", "正在排版…", ""), events.map { it.label })
        assertNull(clock.pending)
    }

    @Test
    fun instantCacheHitDoesNotFlash() {
        controller.onStage(RECOGNIZING)
        controller.onStage(TRANSLATING)
        controller.onStage(TYPESETTING)
        clock.advance(379)
        controller.onFinished()
        assertNull(clock.pending)
        clock.advance(2_000)
        assertTrue(events.isEmpty())
    }

    @Test
    fun emptyOrFailedRecognitionHidesImmediately() {
        controller.onStage(RECOGNIZING)
        clock.advance(380)
        controller.onFinished()
        assertEquals(listOf(RECOGNIZING, HIDDEN), events)
    }

    @Test
    fun cancelledTranslationCannotBeRevivedByLateStages() {
        controller.onStage(RECOGNIZING)
        controller.onStage(TRANSLATING)
        clock.advance(8_000)
        controller.onFinished()
        controller.onStage(TRANSLATING)
        controller.onStage(TYPESETTING)
        clock.advance(1_000)
        assertEquals(listOf(TRANSLATING, HIDDEN), events)
    }

    @Test
    fun serviceStopDiscardsAlreadyQueuedCallback() {
        controller.onStage(RECOGNIZING)
        val queued = requireNotNull(clock.pending)
        controller.onFinished()
        queued()
        assertTrue(events.isEmpty())
        assertNull(clock.pending)
    }

    @Test
    fun newCaptureHidesVisiblePillBeforeAnyFrameCanBeTaken() {
        controller.onStage(RECOGNIZING)
        clock.advance(380)
        controller.onCleanCaptureStarted()
        assertEquals(listOf(RECOGNIZING, HIDDEN), events)
        controller.onStage(RECOGNIZING)
        clock.advance(2_000)
        assertEquals(HIDDEN, events.last())
    }

    @Test
    fun staleCallbackCannotShortenNewPagesDelay() {
        controller.onStage(RECOGNIZING)
        val stale = requireNotNull(clock.pending)
        clock.advance(350)
        controller.onCleanCaptureStarted()
        controller.onCleanCaptureCompleted()
        controller.onStage(RECOGNIZING)
        clock.advance(30)
        stale()
        assertTrue(events.isEmpty())
        clock.advance(350)
        assertEquals(listOf(RECOGNIZING), events)
    }

    @Test
    fun japaneseToKoreanAndBackResetsAtBothBoundaries() {
        val pages = listOf(JP_ZH_EN, JP_ZH_EN, KO_EN, KO_EN, JP_ZH_EN)
        assertEquals(listOf(false, true, false, true), pages.zipWithNext(::shouldResetHistoryOnLanguageFamilyChange))
    }

    @Test
    fun autoSourceHistoryOnlyIncludesEarlierPagesOfTheSameFamily() {
        val history = SlidingTranslationHistory(5, 4000)
        val pair = "auto->zh-CN"
        var previous: OcrModelFamily? = null
        fun page(id: String, family: OcrModelFamily): List<String> {
            if (shouldResetHistoryOnLanguageFamilyChange(previous, family)) history.clear()
            val context = history.snapshotForRequest(pair).map { it.pageSignature }
            history.recordPage(pair, id, listOf(TranslationItem("r", "原文$id")), mapOf("r" to "译文$id"))
            previous = family
            return context
        }
        assertTrue(page("ja1", JP_ZH_EN).isEmpty())
        assertEquals(listOf("ja1"), page("ja2", JP_ZH_EN))
        assertEquals(listOf("ja1", "ja2"), page("ja3", JP_ZH_EN))
        assertTrue(page("ko1", KO_EN).isEmpty())
        assertEquals(listOf("ko1"), page("ko2", KO_EN))
        assertTrue(page("ja4", JP_ZH_EN).isEmpty())
    }

    @Test
    fun sameFamilyReadingRetainsHistory() {
        for (family in listOf(JP_ZH_EN, KO_EN)) {
            repeat(3) { assertFalse(shouldResetHistoryOnLanguageFamilyChange(family, family)) }
        }
    }

    @Test
    fun firstPageAndUnclassifiedOrGenericRoutesNeverResetHistory() {
        for (family in OcrModelFamily.entries) {
            assertFalse(shouldResetHistoryOnLanguageFamilyChange(null, family))
            assertFalse(shouldResetHistoryOnLanguageFamilyChange(family, null))
            assertFalse(shouldResetHistoryOnLanguageFamilyChange(family, MLKIT_BASE))
            assertFalse(shouldResetHistoryOnLanguageFamilyChange(MLKIT_BASE, family))
        }
    }

    @Test
    fun unknownLanguageDoesNotOverwriteLastKnownFamily() {
        val summary = B3PageRouteSummary(
            SourceScriptChoice.AUTO, KO_EN, DetectedRegionLanguage.UNKNOWN,
            false, 0, 0, false, false, ""
        )
        assertNull(summary.translationHistoryFamily())
        val known = summary.copy(dominantLanguage = DetectedRegionLanguage.KO)
        assertEquals(KO_EN, known.translationHistoryFamily())
        assertNull(known.copy(primaryFamily = null).translationHistoryFamily())
        assertNull(known.copy(primaryFamily = MLKIT_BASE).translationHistoryFamily())
    }
}
