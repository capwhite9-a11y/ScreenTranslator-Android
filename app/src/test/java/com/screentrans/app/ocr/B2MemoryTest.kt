package com.screentrans.app.ocr

import com.screentrans.app.ocr.comic.CtcPostProcessor
import com.screentrans.app.ocr.comic.DetectorWorkspace
import com.screentrans.app.ocr.comic.FloatArrayPool
import com.screentrans.app.ocr.comic.detachedOutputData
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import org.junit.Assert.*
import org.junit.Test

class B2MemoryTest {
    @Test fun detachedFullArrayIsReused() {
        val values = floatArrayOf(9f, 8f)
        assertSame(values, detachedOutputData(FloatBuffer.wrap(values)))
    }

    @Test fun viewsAndDirectBuffersRespectRangeAndPosition() {
        val raw = floatArrayOf(7f, 1f, 2f, 8f)
        val window = FloatBuffer.wrap(raw, 1, 2)
        val direct = ByteBuffer.allocateDirect(8).asFloatBuffer().apply { put(1f); put(2f); flip() }
        for (buffer in listOf(window, window.slice(), window.asReadOnlyBuffer(), direct)) {
            val before = buffer.position()
            assertArrayEquals(floatArrayOf(1f, 2f), detachedOutputData(buffer), 0f)
            assertEquals(before, buffer.position())
        }
    }

    @Test fun batchedDecodePreservesGlyphsMarginsAndRetryFlags() {
        val a = floatArrayOf(.05f,.90f,.05f, .9f,.1f,0f, .3f,.1f,.6f)
        val b = floatArrayOf(.9f,.1f,0f, .01f,.01f,.98f, .01f,.01f,.98f)
        val data = a + b
        val alphabet = listOf("가", "回")
        for (prob in listOf(true, false)) {
            listOf(a, b).forEachIndexed { i, row ->
                assertEquals(CtcPostProcessor.decodeGreedy(row, 3, 3, alphabet, 0, true, prob),
                    CtcPostProcessor.decodeBatchItem(data, i * row.size, 3, 3, alphabet, 0, true, prob))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            CtcPostProcessor.decodeBatchItem(data, 10, 3, 3, alphabet, 0, false, true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            CtcPostProcessor.decodeGreedy(data, 3, 3, alphabet)
        }
    }

    @Test fun detectorDropsPreviousSizeAndCanTrimWhileInputIsBorrowed() {
        val workspace = DetectorWorkspace(8)
        val old = workspace.tensor(8)
        assertSame(old, workspace.tensor(8))
        val active = workspace.tensor(4)
        active[0] = 23f
        assertNotSame(old, workspace.tensor(8))
        val current = workspace.tensor(4)
        current[0] = 34f
        workspace.clear()
        assertNotSame(current, workspace.tensor(4))
        assertEquals(34f, current[0], 0f)
        assertEquals(23f, active[0], 0f)
    }

    @Test fun trimFreesPoolBudgetWithoutTouchingActiveBuffers() {
        val pool = FloatArrayPool(maxTotalFloats = 4)
        val active = pool.acquire(4)
        active[0] = 42f
        val idle = pool.acquire(4)
        pool.release(idle)
        pool.clear()
        assertNotSame(idle, pool.acquire(4))
        assertEquals(42f, active[0], 0f)
        pool.release(active)
        assertSame(active, pool.acquire(4))
    }
}
