package com.screentrans.app.ocr.comic

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.DetectorLineHint
import com.screentrans.app.model.Mask2D
import com.screentrans.app.model.PixelBox
import org.junit.Assert.*
import org.junit.Test

class V5PostFilterTest {
    private val frame = ComicRetryFrame(PixelBox(0, 0, 800, 1000))
    private val tiny = DetectorLineHint(PixelBox(0, 0, 14, 14), confidence = 0.99f)
    private val column = PixelBox(20, 0, 60, 100)

    private fun result(text: String, c: Float) = CtcDecodeResult(text,
        text.mapIndexed { i, ch -> CtcGlyph(ch.toString(), c, c, i, i) }, c, c < 0.7f)

    @Test fun mixedScriptRetryCannotReplaceJapanesePhrase() {
        assertFalse(CtcPostProcessor.preferRetry(result("人として", 0.38f), result("スNSC", 0.96f)))
        assertTrue(CtcPostProcessor.preferRetry(result("スNSC", 0.18f), result("誰一人として", 0.99f)))
        assertFalse(CtcPostProcessor.preferRetry(result("スNSC", 0.18f), result("人WS", 0.34f)))
    }

    @Test fun ordinaryLatinAndExistingAcronymsRemainEligible() {
        assertTrue(CtcPostProcessor.preferRetry(result("PC使お", 0.32f), result("PC使う", 0.97f)))
        assertTrue(CtcPostProcessor.preferRetry(result("BO0M", 0.42f), result("BOOM", 0.94f)))
        assertTrue(CtcPostProcessor.weakMixedColumn(result("人WS", 0.34f), column))
        assertFalse(CtcPostProcessor.weakMixedColumn(result("PC使う", 0.94f), column))
        assertFalse(CtcPostProcessor.weakMixedColumn(result("BOOM", 0.25f), column))
        assertFalse(CtcPostProcessor.weakMixedColumn(result("人WS", 0.34f), tiny.bounds))
    }

    @Test fun correctKoreanTokenIsNotSplitOnOneStepOfJitter() {
        val labels = IntArray(22)
        listOf(2, 7, 11, 17, 21).forEachIndexed { i, t -> labels[t] = i + 1 }
        val logits = FloatArray(labels.size * 6) { if (labels[it / 6] == it % 6) 1f else 0f }
        val decoded = CtcPostProcessor.decodeGreedy(logits, labels.size, 6,
            listOf("준", "비", "됐", "어", "?"), insertKoreanBlankSpaces = true, isProbabilities = true)
        assertEquals("준비됐어?", decoded.text)
    }

    @Test fun screenToneIsLiftedOnlyOnLightPaperWithInk() {
        val plane = FloatArray(20) { if (it == 0) -0.9f else if (it < 5) 0.2f else 0.9f }
        val data = plane + plane + plane
        assertTrue(reduceScreenTone(data))
        assertEquals(-1f, data[0], 0f)
        assertEquals(1f, data[1], 0f)
        for (value in listOf(-0.9f, 0.82f)) {
            val flat = FloatArray(60) { value }
            assertFalse(reduceScreenTone(flat))
            assertTrue(flat.all { it == value })
        }
    }

    @Test fun noiseNeedsWeakFinalReadAndExtremeGeometry() {
        assertTrue(ComicLineFilter.isNoise(tiny, result("↑", 0.28f), 768))
        assertTrue(ComicLineFilter.isNoise(tiny.copy(bounds = PixelBox(0, 0, 30, 460)), result("a-", 0.28f), 768))
        assertFalse(ComicLineFilter.isNoise(tiny, result("t", 0.60f), 768))
        assertFalse(ComicLineFilter.isNoise(tiny.copy(bounds = column), result("1", 0.12f), 768))
        assertFalse(ComicLineFilter.isNoise(tiny, result("+", 0.32f), 320))
    }

    @Test fun shortEffectsAndPreparedCropsAreProtected() {
        for (s in listOf("ド", "ッ", "光", "쿵", "두근", "ㅋ", "?!", "！", "…", "...", "♪", "BOOM", "OK", "ー")) {
            assertFalse(s, ComicLineFilter.isNoise(tiny, result(s, 0.15f), 768))
        }
        assertFalse(ComicLineFilter.isNoise(tiny.copy(supplementalGlow = true), result("1", 0.15f), 768))
        assertFalse(ComicLineFilter.isNoise(tiny.copy(glowBounds = column), result("1", 0.15f), 768))
    }

    @Test fun sameTextOnlyCollapsesInsideTheSameOverlappingBubble() {
        val a = DetectorLineHint(column, bubbleId = 1, confidence = 0.8f)
        val b = a.copy(bounds = PixelBox(21, 0, 61, 100), confidence = 0.94f)
        val c = a.copy(bounds = PixelBox(61, 0, 101, 100))
        val lines = listOf(a, b, c, a.copy(bubbleId = 2), a)
        assertEquals(listOf("", "쿵", "쿵", "쿵", "쾅"),
            ComicLineFilter.deduplicate(lines, listOf("쿵", "쿵", "쿵", "쿵", "쾅")))
    }

    @Test fun joinsOneColumnInSpatialOrderAndPreservesBothMasks() {
        fun part(b: PixelBox, strength: Int) = DetectorLineHint(b,
            glyphMask = Mask2D(b.left, b.top, b.width, b.height, ByteArray(b.width * b.height) { strength.toByte() }))
        val bottom = part(PixelBox(21, 95, 59, 145), 220)
        val top = part(column, 150)
        val other = part(PixelBox(80, 10, 120, 180), 80)
        val joined = ComicLineFilter.joinColumns(listOf(bottom, other, top), frame)
        assertEquals(2, joined.size)
        assertSame(other, joined.last())
        assertEquals(PixelBox(20, 0, 60, 145), joined[0].bounds)
        assertEquals(setOf(joined[0].bounds), frame.joinedColumns)
        val mask = joined[0].glyphMask!!
        assertEquals(150, mask.alphaAt(25, 20))
        assertEquals(220, mask.alphaAt(25, 97))
        assertEquals(220, mask.alphaAt(25, 140))
        assertEquals(0, mask.alphaAt(20, 140))
    }

    @Test fun independentEffectsDifferentBubblesAndPreparedLinesDoNotJoin() {
        val a = DetectorLineHint(column)
        val b = DetectorLineHint(PixelBox(21, 95, 59, 145))
        for (c in listOf(b.copy(bubbleId = 3), b.copy(supplementalGlow = true),
            b.copy(bounds = PixelBox(21, 110, 59, 155)), b.copy(bounds = PixelBox(40, 95, 80, 145)))) {
            assertEquals(listOf(a, c), ComicLineFilter.joinColumns(listOf(a, c), frame))
        }
        val short = b.copy(bounds = PixelBox(20, 55, 60, 100))
        assertEquals(2, ComicLineFilter.joinColumns(listOf(short, b), frame).size)
        assertTrue(frame.joinedColumns.isEmpty())
    }

    @Test fun anyBorderInkPreventsTrimming() {
        val im = ArgbImage(100, 100, IntArray(10000) { -1 })
        assertEquals(PixelBox(24, 0, 56, 100), ComicLineFilter.trimPaper(im, column))
        im.pixels[5058] = 0xff000000.toInt()
        assertEquals(column, ComicLineFilter.trimPaper(im, column))
    }
}
