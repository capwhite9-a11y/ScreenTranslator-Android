package com.screentrans.app.ocr.comic

import com.screentrans.app.model.PixelBox
import org.junit.Assert.*
import org.junit.Test

class OcrStage1Test {
    private fun result(s: String, confidence: Float, margin: Float): CtcDecodeResult =
        CtcDecodeResult(s, s.mapIndexed { i, c -> CtcGlyph(c.toString(), confidence, margin, i, i) },
            confidence, confidence < 0.7f || margin < 0.15f)

    @Test fun correctedSmallKanaCanWinOnMarginWithoutChangingConfidentNeighbors() {
        val old = result("まつて", 0.6f, 0.1f)
        val next = result("まって", 0.75f, 0.55f)
        assertTrue(CtcPostProcessor.preferRetry(old, next))
        assertFalse(CtcPostProcessor.preferRetry(result("まって", 0.66f, 0.48f), result("まつて", 0.98f, 0.9f)))
        assertFalse(CtcPostProcessor.preferRetry(old, result("まて", 0.98f, 0.9f)))
        assertFalse(CtcPostProcessor.preferRetry(old, result("ままま", 0.99f, 0.98f)))
        assertFalse(CtcPostProcessor.preferRetry(old, result("？？？", 0.99f, 0.94f)))
    }

    @Test fun explicitKoreanSpaceSuppressesSpuriousBlankRunSplits() {
        val alphabet = listOf("가", "방", "안", "에", " ")
        fun decode(vararg labels: Int): String {
            val logits = FloatArray(labels.size * 6)
            labels.forEachIndexed { i, id -> logits[i * 6 + id] = 1f }
            return CtcPostProcessor.decodeGreedy(logits, labels.size, 6, alphabet,
                insertKoreanBlankSpaces = true, isProbabilities = true).text
        }
        assertEquals("가방 안에", decode(1, 0, 0, 0, 0, 2, 5, 3, 4))
        assertEquals("가방 안에", decode(1, 2, 0, 0, 0, 0, 3, 4))
    }

    @Test fun shortUncertainTailDoesNotEraseAConfidentReading() {
        val original = result("소리", 0.71f, 0.13f)
        assertFalse(CtcPostProcessor.preferRetry(original, result("소니", 0.97f, 0.9f)))
        assertTrue(CtcPostProcessor.preferRetry(result("소이", 0.32f, 0.05f), result("소리", 0.86f, 0.71f)))
    }

    @Test fun adaptiveCropStaysInsideRowAndColumnMidpoints() {
        val frame = PixelBox(0, 0, 400, 400)
        val vertical = PixelBox(100, 40, 160, 310)
        val before = PixelBox(20, 70, 98, 250)
        val after = PixelBox(101, 312, 158, 378)
        assertEquals(PixelBox(99, 34, 163, 311),
            CtcPostProcessor.retryCrop(vertical, listOf(vertical, before, after), frame))
        val horizontal = PixelBox(30, 120, 360, 160)
        val adjacent = PixelBox(30, 163, 360, 200)
        assertEquals(PixelBox(26, 118, 364, 161), CtcPostProcessor.retryCrop(horizontal, listOf(adjacent), frame))
        assertEquals(horizontal, CtcPostProcessor.retryCrop(horizontal, listOf(vertical), frame))
    }

    @Test fun lowContrastStretchIsBoundedAndLeavesBlankAndHighContrastUntouched() {
        val low = FloatArray(18) { if (it % 2 == 0) 0.2f else 0.5f }
        enhanceWeakLine(low)
        assertTrue(low[0] < 0.2f && low[1] > 0.5f && low.all { it in -1f..1f })
        val high = floatArrayOf(-1f, 1f, -1f, 1f, -1f, 1f)
        val blank = FloatArray(18) { 0.3f }
        for (samples in listOf(high, blank)) {
            val original = samples.copyOf()
            enhanceWeakLine(samples)
            assertArrayEquals(original, samples, 0f)
        }
    }
}
