package com.screentrans.app.overlay

import com.screentrans.app.model.PixelBox
import com.screentrans.app.overlay.RegionSelectionPolicy.isSelectionOverlapSignificant
import com.screentrans.app.overlay.RegionSelectionPolicy.mapScreenSelectionToFrame
import com.screentrans.app.overlay.RegionSelectionPolicy.normalizeScreenSelection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RegionSelectionPolicyTest {
    private val screen = PixelBox(0, 0, 400, 800)
    private val selection = PixelBox(20, 40, 180, 240)
    private val region = PixelBox(0, 0, 100, 100)

    @Test fun forwardDragPreservesCoordinates() {
        assertEquals(selection, normalizeScreenSelection(20f, 40f, 180f, 240f, screen))
    }

    @Test fun reverseDragsNormalizeBothAxesIndependently() {
        assertEquals(selection, normalizeScreenSelection(180f, 240f, 20f, 40f, screen))
        assertEquals(selection, normalizeScreenSelection(20f, 240f, 180f, 40f, screen))
        assertEquals(selection, normalizeScreenSelection(180f, 40f, 20f, 240f, screen))
    }

    @Test fun clampsBeforeCheckingMinimumSize() {
        assertEquals(screen, normalizeScreenSelection(-80f, -90f, 500f, 920f, screen))
        assertNull(normalizeScreenSelection(-100f, 0f, 35f, 200f, screen))
    }

    @Test fun cancelsTapAndThinSelections() {
        assertNull(normalizeScreenSelection(10f, 10f, 10f, 10f, screen))
        assertNull(normalizeScreenSelection(0f, 0f, 35.9f, 200f, screen))
        assertNull(normalizeScreenSelection(0f, 0f, 200f, 35f, screen))
    }

    @Test fun acceptsExactlyThirtySixPixelsPerSide() {
        assertEquals(PixelBox(10, 20, 46, 56), normalizeScreenSelection(10f, 20f, 46f, 56f, screen))
    }

    @Test fun mapsIdentityAndIndependentAxisScales() {
        assertEquals(selection, mapScreenSelectionToFrame(selection, 400, 800, screen))
        assertEquals(PixelBox(10, 10, 90, 60), mapScreenSelectionToFrame(selection, 200, 200, screen))
    }

    @Test fun mapsOffsetScreenAndClipsFrameEdges() {
        val offset = PixelBox(10, 20, 410, 820)
        assertEquals(PixelBox(5, 10, 85, 110), mapScreenSelectionToFrame(selection, 200, 400, offset))
        assertEquals(PixelBox(0, 0, 200, 400), mapScreenSelectionToFrame(
            PixelBox(-5, 0, 600, 900), 200, 400, offset
        ))
        assertNull(mapScreenSelectionToFrame(PixelBox(400, 0, 600, 200), 200, 400, screen))
    }

    @Test fun acceptsSmallOverlapContainingCenter() {
        assertTrue(isSelectionOverlapSignificant(region, PixelBox(49, 49, 51, 51)))
    }

    @Test fun areaThresholdIsInclusiveAndRelativeToRegion() {
        assertTrue(isSelectionOverlapSignificant(region, PixelBox(65, 0, 150, 100)))
        assertFalse(isSelectionOverlapSignificant(region, PixelBox(66, 0, 150, 100)))
        assertFalse(isSelectionOverlapSignificant(region, PixelBox(150, 150, 220, 220)))
    }

    @Test fun emptyBoundsAndInvalidFrameSizesAreRejected() {
        val empty = PixelBox(50, 50, 50, 80)
        assertNull(normalizeScreenSelection(0f, 0f, 100f, 100f, empty))
        assertNull(mapScreenSelectionToFrame(selection, 100, 100, empty))
        assertNull(mapScreenSelectionToFrame(empty, 100, 100, screen))
        assertNull(mapScreenSelectionToFrame(selection, 0, 100, screen))
        assertNull(mapScreenSelectionToFrame(selection, 100, -1, screen))
        assertFalse(isSelectionOverlapSignificant(empty, region))
        assertFalse(isSelectionOverlapSignificant(region, empty))
    }
}
