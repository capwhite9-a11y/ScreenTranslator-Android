package com.screentrans.app.capture

import com.screentrans.app.model.PixelBox
import com.screentrans.app.ocr.FrameDiffEngine
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureFrameGateTest {
    @org.junit.Test fun onlyNewUsablePostHideFramesCanSkipTheWait() {
        val gate = CaptureFrameGate()
        fun ready(time: Long, seq: Long = 9L, content: FrameContent = FrameContent.VISIBLE, cut: Long = 100L) =
            gate.usableDuringHide(cut, time, 200, seq, 8, content)
        check(!ready(150))
        check(!ready(150, content = FrameContent.BLACK))
        gate.onCleanFrameCaptured()
        check(ready(150))
        check(!ready(0) && !ready(99) && !ready(100) && !ready(201))
        check(!ready(150, 8) && !ready(150, cut = 0L))
        check(!ready(150, content = FrameContent.TRANSPARENT))
        check(ready(150, content = FrameContent.BLACK))
        gate.onReaderChanged()
        check(!ready(150))
        check(!ready(150, content = FrameContent.BLACK))
    }

    @Test
    fun coldCleanCaptureWaitsPastTransparentAndBlackBuffers() {
        val gate = CaptureFrameGate()
        val zero = plane(0, 0, 0, 0).content()
        val black = plane(0, 0, 0, 255).content()
        val page = plane(169, 169, 169, 255).content()

        assertEquals(FrameContent.TRANSPARENT, zero)
        assertEquals(FrameContent.BLACK, black)
        assertEquals(FrameContent.VISIBLE, page)
        for (blank in listOf(zero, black)) {
            gate.onImage(blank)
            assertFalse(gate.canFinishCleanCapture(blank, timedOut = false))
            assertFalse(gate.canDispatchFastSample(1, 10, blank))
        }
        gate.onImage(page)
        assertTrue(gate.canFinishCleanCapture(page, timedOut = false))
        gate.onCleanFrameCaptured()
        assertTrue(gate.canFinishCleanCapture(black, timedOut = false))
        gate.onReaderChanged()
        assertFalse(gate.canFinishCleanCapture(black, timedOut = false))
    }

    @Test
    fun timeoutReturnsOpaqueBlackPageButNeverTransparentBuffer() {
        val gate = CaptureFrameGate()
        assertFalse(gate.canFinishCleanCapture(FrameContent.TRANSPARENT, timedOut = true))
        assertTrue(gate.canFinishCleanCapture(FrameContent.BLACK, timedOut = true))
        gate.onCleanFrameCaptured()
        gate.discardFastSamplesThrough(2, 10)
        assertTrue(gate.canDispatchFastSample(3, 11, FrameContent.BLACK))
    }

    @Test
    fun fastResumeDiscardsConsumedCachedAndLateOldImagesButAdmitsRealChanges() {
        val gate = CaptureFrameGate()
        val engine = FrameDiffEngine()
        val page = plane(169, 169, 169, 255).sample()
        val black = plane(0, 0, 0, 255).sample()
        val bounds = PixelBox(0, 0, 2, 2)
        gate.onImage(FrameContent.VISIBLE)
        gate.onCleanFrameCaptured() // seq 2 was the clean frame, seq 3 arrived during the pause.
        engine.commitBaseline(page)
        gate.discardFastSamplesThrough(3, 100)

        assertFalse(gate.canDispatchFastSample(2, 90, FrameContent.VISIBLE))
        assertFalse(gate.canDispatchFastSample(3, 95, FrameContent.BLACK))
        assertFalse(gate.canDispatchFastSample(4, 99, FrameContent.BLACK))
        assertFalse(gate.canDispatchFastSample(5, 100, FrameContent.VISIBLE))
        assertFalse(gate.canDispatchFastSample(6, 101, FrameContent.TRANSPARENT))
        assertTrue(gate.canDispatchFastSample(7, 102, FrameContent.VISIBLE))
        assertFalse(engine.probeAgainstBaseline(page, bounds, emptyList()).changed)
        assertTrue(gate.canDispatchFastSample(8, 103, FrameContent.BLACK))
        val change = engine.probeAgainstBaseline(black, bounds, emptyList())
        assertTrue(change.changed)
        assertEquals(169.0 / 255, change.mad, 1e-9)
    }

    @Test
    fun ignoresPlanePaddingAndFindsDetailsBetweenSparseGridPoints() {
        val width = 19
        val height = 20
        val stride = width * 4 + 8
        val buffer = ByteBuffer.allocate(3 + (height - 1) * stride + width * 4)
        buffer.position(3)
        buffer.put(3 + width * 4, 127.toByte())
        val rgba = requireNotNull(RgbaPlane.wrap(buffer, width, height, 4, stride))
        assertEquals(FrameContent.TRANSPARENT, rgba.content())
        buffer.put(6, 255.toByte())
        assertEquals(FrameContent.BLACK, rgba.content())
        buffer.put(3, 5.toByte())
        assertEquals(FrameContent.VISIBLE, rgba.content())
        assertEquals(3, buffer.position())
    }

    private fun plane(r: Int, g: Int, b: Int, a: Int): RgbaPlane {
        val buffer = ByteBuffer.allocate(16)
        repeat(4) { buffer.put(r.toByte()).put(g.toByte()).put(b.toByte()).put(a.toByte()) }
        buffer.flip()
        return requireNotNull(RgbaPlane.wrap(buffer, 2, 2, 4, 8))
    }
}
