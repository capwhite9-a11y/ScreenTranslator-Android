package com.screentrans.app.inpaint

import com.screentrans.app.model.Mask2D
import com.screentrans.app.model.PixelBox
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BubbleWrapRegressionTest {
    private val phrase = "春夏秋冬东西南北"

    private fun layout(
        text: String, w: Int, h: Int, irregular: Boolean = false,
        vertical: Boolean = false, occupied: List<PixelBox> = emptyList()
    ): BubbleTypesetResult {
        val mask = Mask2D(7, 11, w, h, ByteArray(w * h) { i ->
            val inset = if (irregular) abs(i / w - h / 2) / 2 else 0
            if (i % w in inset until w - inset) (-1).toByte() else 0
        })
        return BubbleTypesetter.typeset(
            text, mask, -1, 1.5f, { s, px -> s.length * px }, { it * 1.25f },
            preferVertical = vertical, occupiedText = occupied
        ).also {
            assertTrue(it.reason, it.fit)
            assertEquals(30f, it.fontSizePx, 0f)
        }
    }

    @Test fun irregularLongBubblePreservesLineBreaksAndBounds() {
        val text = phrase.repeat(11) + "日"
        val result = layout(text, 665, 243, irregular = true)
        assertEquals(text.chunked(18), result.lines.map { it.text })
        assertEquals(PixelBox(68, 38, 611, 225), result.typesetBoundsInFrame)
    }

    @Test fun interiorSpacesAreKeptButNeverCarriedAcrossBreaks() {
        val result = layout("甲  乙  丙   丁  戊   己  庚   辛  壬  癸", 198, 155)
        assertEquals(listOf("甲 乙", "丙 丁 戊", "己 庚", "辛 壬 癸"), result.lines.map { it.text })
    }

    @Test fun verticalColumnsUseGlyphStepsAndPreserveOrder() {
        val text = phrase.repeat(3)
        val result = layout(text, 120, 425, vertical = true)
        assertTrue(result.lines.all { it.isVertical })
        assertEquals(text.chunked(12), result.lines.map { it.text })
        assertEquals(PixelBox(32, 25, 102, 422), result.typesetBoundsInFrame)
    }

    @Test fun equalWidthsStillCheckOccupancyAtEachPosition() {
        val result = layout("春夏秋冬", 200, 164, occupied = listOf(PixelBox(7, 70, 207, 115)))
        assertEquals(PixelBox(46, 26, 168, 67), result.typesetBoundsInFrame)
    }
}
