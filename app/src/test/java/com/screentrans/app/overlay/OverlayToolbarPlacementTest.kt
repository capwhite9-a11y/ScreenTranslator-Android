package com.screentrans.app.overlay

import com.screentrans.app.model.PixelBox
import org.junit.Assert.assertEquals
import org.junit.Test

class OverlayToolbarPlacementTest {
    private val safe = PixelBox(20, 40, 420, 840)
    private val center = PixelBox(160, 40, 280, 80)
    private val left = PixelBox(20, 40, 140, 80)
    private val right = PixelBox(300, 40, 420, 80)
    private val bottom = PixelBox(160, 800, 280, 840)

    private fun choose(vararg text: PixelBox) =
        OverlayToolbarPlacement.chooseBounds(safe, 120, 40, text.toList())

    @Test fun defaultsToTopCenterWhenEmptyOrOnlyTouchingText() {
        assertEquals(center, choose())
        assertEquals(center, choose(left, right, PixelBox(160, 80, 280, 160)))
    }

    @Test fun triesBothTopEdgesBeforeTheBottom() {
        val narration = PixelBox(150, 20, 290, 120)
        assertEquals(left, choose(narration))
        assertEquals(right, choose(narration, left))
        assertEquals(left, choose(narration, right))
    }

    @Test fun fullWidthNarrationLeavesReadingSpaceAboveBottomToolbar() {
        val header = PixelBox(0, 0, 440, 140)
        assertEquals(bottom, choose(header))
        assertEquals(PixelBox(20, 800, 420, 840),
            OverlayToolbarPlacement.chooseBounds(safe, 500, 40, listOf(header)))
    }

    @Test fun allBlockedChoosesSmallestSumOfIntersectionAreas() {
        // Left has two 400 px² intersections. Right has one of 600 px².
        val first = PixelBox(0, 50, 60, 60)
        val second = PixelBox(100, 70, 140, 90)
        val caption = PixelBox(300, 60, 330, 85)
        assertEquals(right, choose(center, first, second, caption, bottom))
        assertEquals(bottom, choose(center, first, second, caption, PixelBox(160, 800, 170, 810)))
    }

    @Test fun equalOverlapKeepsPriorityAndOddSizesStayInsideSafeArea() {
        assertEquals(center, choose(safe))
        assertEquals(PixelBox(159, 40, 280, 81),
            OverlayToolbarPlacement.chooseBounds(safe, 121, 41, emptyList()))
        assertEquals(safe, OverlayToolbarPlacement.chooseBounds(safe, 500, 900, listOf(safe)))
    }
}
