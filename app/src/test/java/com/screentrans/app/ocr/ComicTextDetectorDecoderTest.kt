package com.screentrans.app.ocr

import com.screentrans.app.ocr.comic.ComicPackConfig
import com.screentrans.app.ocr.comic.ComicTextDetectorDecoder
import com.screentrans.app.ocr.comic.DetectorTensorOutput
import com.screentrans.app.ocr.comic.OrtFloatTensorResult
import org.junit.Assert.*
import org.junit.Test

class ComicTextDetectorDecoderTest {
    private val config = ComicPackConfig(dbNetUnclipRatio = 0f)
    private val block = anchors(32f, 32f, 40f, 40f, 0.9f, 0.8f, 0.1f)

    private fun anchors(vararg data: Float) =
        OrtFloatTensorResult(data, longArrayOf(1, (data.size / 7).toLong(), 7))

    private fun map(channels: Int, width: Int = 64, height: Int = 64) =
        OrtFloatTensorResult(FloatArray(width * height * channels),
            longArrayOf(1, channels.toLong(), height.toLong(), width.toLong()))

    private fun OrtFloatTensorResult.paint(
        left: Int, top: Int, right: Int, bottom: Int, value: Float = 0.9f
    ) = apply {
        val width = shape[3].toInt()
        for (y in top until bottom) data.fill(value, y * width + left, y * width + right)
    }

    private fun decode(vararg heads: OrtFloatTensorResult) =
        ComicTextDetectorDecoder.decode(heads.toList(), 64, config)

    private fun DetectorTensorOutput.assertBox(
        i: Int, id: Int, left: Float, top: Float, right: Float, bottom: Float, score: Float
    ) {
        assertEquals(id, classIds[i])
        assertArrayEquals(floatArrayOf(left, top, right, bottom, score),
            floatArrayOf(lefts[i], tops[i], rights[i], bottoms[i], scores[i]), 0.00001f)
    }

    @Test fun standardOrderUsesSegForMaskAndDetForLines() {
        val seg = map(1, 32, 16).paint(2, 3, 6, 8)
        val result = decode(block, seg, map(2).paint(16, 16, 48, 40))
        assertEquals(2, result.count)
        result.assertBox(0, 0, 16f, 16f, 48f, 40f, 0.9f)
        result.assertBox(1, 1, 12f, 12f, 52f, 52f, 0.72f)
        assertSame(seg.data, result.textMaskProb)
        assertEquals(32, result.maskWidth)
        assertEquals(16, result.maskHeight)
    }

    @Test fun allSixPermutationsProduceIdenticalArrays() {
        val seg = map(1).paint(22, 22, 42, 42)
        val det = map(2).paint(20, 20, 26, 26)
        val expected = decode(block, seg, det)
        for (actual in listOf(decode(block, det, seg), decode(det, seg, block),
            decode(det, block, seg), decode(seg, block, det), decode(seg, det, block))) {
            assertEquals(expected.count, actual.count)
            assertArrayEquals(expected.classIds, actual.classIds)
            assertArrayEquals(expected.lefts, actual.lefts, 0f)
            assertArrayEquals(expected.tops, actual.tops, 0f)
            assertArrayEquals(expected.rights, actual.rights, 0f)
            assertArrayEquals(expected.bottoms, actual.bottoms, 0f)
            assertArrayEquals(expected.scores, actual.scores, 0f)
            assertArrayEquals(expected.textMaskProb, actual.textMaskProb, 0f)
            assertEquals(expected.maskWidth, actual.maskWidth)
            assertEquals(expected.maskHeight, actual.maskHeight)
        }
    }

    @Test fun blockOnlyClipsCoordinatesAndKeepsHighestProductAfterNms() {
        val result = decode(anchors(
            6f, 55f, 20f, 24f, 1f, 0.6f, 0.2f,
            5f, 56f, 20f, 24f, 0.8f, 0.1f, 0.9f,
            40f, 20f, 12f, 12f, 0.5f, 0.7f, 0.1f
        ))
        assertEquals(2, result.count)
        result.assertBox(0, 1, 0f, 44f, 15f, 64f, 0.72f)
        result.assertBox(1, 0, 0f, 44f, 15f, 64f, 0.684f)
        assertNull(result.textMaskProb)
    }

    @Test fun thresholdPlaneCannotGenerateLinesOrLeakIntoFallbackMask() {
        val det = map(2, 16, 16)
        det.data.fill(1f, 256)
        val result = decode(det)
        assertEquals(0, result.count)
        assertArrayEquals(FloatArray(256), result.textMaskProb, 0f)
        assertEquals(16, result.maskWidth)
        assertEquals(16, result.maskHeight)
    }

    @Test fun tinyFragmentStillRescuesSfxUsingScaledSegAndFourInputPixelMargin() {
        val seg = map(1, 32, 16).paint(11, 5, 21, 11, 0.30f).paint(0, 0, 3, 3)
        val result = decode(block, seg, map(2).paint(22, 20, 27, 25))
        assertEquals(3, result.count)
        result.assertBox(0, 0, 22f, 20f, 27f, 25f, 0.9f)
        result.assertBox(1, 1, 12f, 12f, 52f, 52f, 0.72f)
        result.assertBox(2, 0, 18f, 16f, 46f, 48f, 0.684f)
    }

    @Test fun tighteningNeedsFifteenPercentBeforeAddingMargin() {
        val seg = map(1).paint(20, 20, 40, 31)
        decode(block, seg, map(2)).assertBox(1, 0, 12f, 12f, 52f, 52f, 0.684f)
        seg.paint(20, 31, 40, 32)
        decode(block, seg, map(2)).assertBox(1, 0, 16f, 16f, 44f, 36f, 0.684f)
    }

    @Test fun twoLinesCoveringExactlyThirtyPercentSuppressRescue() {
        val det = map(2).paint(16, 16, 46, 24).paint(16, 30, 46, 38)
        val result = decode(block, det)
        assertEquals(3, result.count)
        assertArrayEquals(intArrayOf(0, 0, 1), result.classIds)
    }

    @Test fun overlappingExpandedLinesCountOnceForRescue() {
        val blk = anchors(32f, 32f, 24f, 24f, 1f, 1f, 0f)
        val det = map(2).paint(28, 26, 36, 30).paint(28, 31, 36, 35)
        // After expansion each line is 12x8, but their union is only 12x13 of 24x24.
        val result = ComicTextDetectorDecoder.decode(listOf(blk, det), 64,
            config.copy(dbNetUnclipRatio = 1.5f))
        assertEquals(4, result.count)
        result.assertBox(3, 0, 20f, 20f, 44f, 44f, 0.95f)
    }

    @Test fun nonSquareLineMapScalesEachAxisIndependently() {
        val det = map(2, 32, 16).paint(5, 3, 22, 11)
        val result = decode(det)
        assertEquals(1, result.count)
        result.assertBox(0, 0, 10f, 12f, 44f, 44f, 0.9f)
        assertArrayEquals(det.data.copyOf(512), result.textMaskProb, 0f)
    }

    @Test fun segmentationAloneSuppliesBothLinesAndMaskDespiteTruncatedDet() {
        val seg = map(1).paint(8, 12, 30, 20)
        val result = decode(OrtFloatTensorResult(FloatArray(1), longArrayOf(1, 2, 64, 64)), seg)
        assertEquals(1, result.count)
        result.assertBox(0, 0, 8f, 12f, 30f, 20f, 0.9f)
        assertSame(seg.data, result.textMaskProb)
    }

    @Test fun rejectsNonFiniteRowsAndBoxesTooSmallAfterClipping() {
        val result = decode(anchors(
            12f, 12f, 8f, 8f, Float.NaN, 1f, 0f,
            12f, 12f, 8f, 8f, 1f, 1f, Float.NaN,
            Float.NaN, 12f, 8f, 8f, 1f, 1f, 0f,
            12f, 12f, Float.POSITIVE_INFINITY, 8f, 1f, 1f, 0f,
            12f, 12f, 8f, 3f, 1f, 1f, 0f,
            -2f, 12f, 8f, 8f, 1f, 1f, 0f
        ))
        assertEquals(0, result.count)
        assertEquals(0, decode(anchors()).count)
    }

    @Test fun lateHighScoreSurvivesCandidateCapOnFullAnchorGrid() {
        val data = FloatArray(64512 * 6)
        val row = floatArrayOf(20f, 20f, 8f, 8f, 0.5f, 1f)
        for (i in 0 until 513) row.copyInto(data, i * 6)
        floatArrayOf(40f, 40f, 8f, 8f, 1f, 1f).copyInto(data, data.size - 6)
        val head = OrtFloatTensorResult(data, longArrayOf(1, 64512, 6))
        val result = decode(head)
        assertEquals(4, result.count)
        result.assertBox(0, 1, 36f, 36f, 44f, 44f, 1f)
        val strict = ComicTextDetectorDecoder.decode(listOf(head), 64,
            config.copy(ctdBlockScoreThreshold = 0.6f))
        assertEquals(2, strict.count)
    }

    @Test(expected = IllegalArgumentException::class)
    fun emptyOutputsAreRejected() {
        decode()
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidShapesAloneAreRejected() {
        decode(map(3), OrtFloatTensorResult(FloatArray(7), longArrayOf(1, Long.MAX_VALUE, 7)))
    }
}
