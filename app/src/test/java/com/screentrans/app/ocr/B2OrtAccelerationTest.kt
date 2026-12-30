package com.screentrans.app.ocr

import com.screentrans.app.ocr.comic.DirectFloatBufferPool
import com.screentrans.app.ocr.comic.OrtReflectionSession
import com.screentrans.app.ocr.comic.OrtRuntimeProbe
import java.nio.ByteOrder
import java.nio.FloatBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class B2OrtAccelerationTest {
    @get:Rule val temp = TemporaryFolder()
    private val pool = DirectFloatBufferPool()

    private fun assertContents(expected: FloatArray, buffer: FloatBuffer) {
        assertEquals(0, buffer.position())
        assertEquals(expected.size, buffer.limit())
        val actual = FloatArray(expected.size)
        buffer.get(actual)
        assertArrayEquals(expected, actual, 0f)
    }

    @Test fun preparesDirectNativeOrderInput() {
        val values = floatArrayOf(-2.5f, 0f, 0.25f, 17f)
        val buffer = pool.prepare(values)
        assertTrue(buffer.isDirect)
        assertEquals(ByteOrder.nativeOrder(), buffer.order())
        assertContents(values, buffer)
    }

    @Test fun reusesConsumedBufferAndResetsLimitForEachSize() {
        val first = pool.prepare(floatArrayOf(1f, 2f, 3f))
        first.get()
        for (values in listOf(floatArrayOf(4f, 5f, 6f), floatArrayOf(7f), floatArrayOf(8f, 9f))) {
            val next = pool.prepare(values)
            assertSame(first, next)
            assertContents(values, next)
        }
    }

    @Test fun growsToFitLargerInput() {
        val first = pool.prepare(floatArrayOf(1f))
        val values = FloatArray(257) { it * -0.5f }
        val larger = pool.prepare(values)
        assertNotSame(first, larger)
        assertTrue(larger.isDirect)
        assertContents(values, larger)
        assertSame(larger, pool.prepare(values))
    }

    @Test fun aboveCapUsesHeapWithoutReplacingCachedBuffer() {
        val bounded = DirectFloatBufferPool(maxCapFloats = 2)
        val cached = bounded.prepare(floatArrayOf(1f, 2f))
        assertTrue(cached.isDirect)
        val values = floatArrayOf(3f, 4f, 5f)
        val oversized = bounded.prepare(values)
        assertFalse(oversized.isDirect)
        assertContents(values, oversized)
        assertSame(cached, bounded.prepare(floatArrayOf(6f)))
    }

    @Test fun clearDiscardsCachedStorage() {
        val first = pool.prepare(floatArrayOf(1f))
        pool.clear()
        val second = pool.prepare(floatArrayOf(2f))
        assertNotSame(first, second)
        assertEquals(1f, first.get(0), 0f)
        assertContents(floatArrayOf(2f), second)
    }

    @Test fun emptyInputHidesPreviousValues() {
        val first = pool.prepare(floatArrayOf(1f))
        val empty = pool.prepare(floatArrayOf())
        assertSame(first, empty)
        assertContents(floatArrayOf(), empty)
    }

    @Test fun unavailableNativeRuntimeWithXnnpackThrowsStateException() {
        val file = temp.newFile("detector.ort")
        assertFalse(OrtRuntimeProbe.inspect().available)
        assertThrows(IllegalStateException::class.java) {
            OrtReflectionSession.open(file, useXnnpack = true).close()
        }
    }
}
