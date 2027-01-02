package com.screentrans.app.overlay

import com.screentrans.app.model.PixelBox
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class SliceWindowHandoffTest {
    private val a = SliceIdentity(7, "caption", PixelBox(715, 267, 778, 302))
    private val b = SliceIdentity(7, "b", PixelBox(263, 194, 362, 367))
    private val c = SliceIdentity(7, "c", PixelBox(576, 714, 848, 791))

    @Test fun aNewCaptionCannotDisplaceBothStreamingWindows() {
        assertArrayEquals(intArrayOf(1, 2, 0), stableSliceOrder(listOf(b, c), listOf(a, b, c)))
        assertArrayEquals(intArrayOf(2, 1, 0), stableSliceOrder(listOf(c, b), listOf(a, b, c)))
        assertArrayEquals(intArrayOf(1, 0, 2), stableSliceOrder(listOf(b, c), listOf(c, b, a)))
    }

    @Test fun removedReflowedOrUnrelatedKeysNeverDisplaceAMatch() {
        val previous = listOf(b, c, a)
        assertArrayEquals(intArrayOf(1, 0), stableSliceOrder(previous, listOf(c, a)))
        assertArrayEquals(intArrayOf(0, 1), stableSliceOrder(previous, listOf(null, b.copy(frameId = 8))))
        assertArrayEquals(intArrayOf(0, 1), stableSliceOrder(previous, listOf(null, b.copy(bounds = a.bounds))))
        assertArrayEquals(intArrayOf(), stableSliceOrder(previous, emptyList()))
    }

    @Test fun fillingSlotsNeverLosesOrDuplicatesASpec() {
        for (size in 0..32) for (count in 0..32) {
            val old = List(size) { if (it % 3 == 1) null else b.copy(regionId = (it % 7).toString()) }
            val next = List(count) { if (it % 5 == 1) null else b.copy(regionId = (it % 7).toString()) }.reversed()
            assertEquals(next.indices.toList(), stableSliceOrder(old, next).sorted())
        }
    }
}
