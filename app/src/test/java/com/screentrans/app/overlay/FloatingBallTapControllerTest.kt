package com.screentrans.app.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FloatingBallTapControllerTest {
    private class FakeClock : TapDelayScheduler {
        private class Task(val due: Long, val action: () -> Unit)

        private val tasks = mutableListOf<Task>()
        private var now = 0L
        val pendingCount get() = tasks.size
        var scheduledCount = 0
            private set

        override fun nowMs() = now

        override fun schedule(delayMs: Long, action: () -> Unit): TapDelayScheduler.Cancellable {
            scheduledCount++
            val task = Task(now + delayMs, action)
            tasks.add(task)
            return TapDelayScheduler.Cancellable { tasks.remove(task) }
        }

        fun advance(ms: Long, dispatch: Boolean = true) {
            now += ms
            if (!dispatch) return
            while (true) {
                val next = tasks.minByOrNull { it.due } ?: return
                if (next.due > now) return
                tasks.remove(next)
                next.action()
            }
        }
    }

    private val clock = FakeClock()
    private val events = mutableListOf<String>()
    private val taps = FloatingBallTapController(clock, { events.add("single") }, { events.add("double") })
    private val visibility = FloatingBallVisibilityState(taps::cancel)

    private fun controller(canDoubleTap: () -> Boolean) = FloatingBallTapController(
        clock, { events.add("single") }, { events.add("double") }, canDoubleTap = canDoubleTap
    )

    @Test fun noOverlayScansImmediatelyWithoutScheduling() {
        controller { false }.onTapUp()
        assertEquals(0L, clock.nowMs())
        assertEquals(listOf("single"), events)
        assertEquals(0, clock.scheduledCount)
        clock.advance(1000)
        assertEquals(listOf("single"), events)
    }

    @Test fun overlayAppearingRestoresDoubleTapAndSingleTapTimeout() {
        var showing = false
        val controller = controller { showing }
        controller.onTapUp()
        showing = true
        controller.onTapUp()
        clock.advance(239)
        assertEquals(listOf("single"), events)
        controller.onTapUp()
        assertEquals(listOf("single", "double"), events)
        controller.onTapUp()
        clock.advance(239)
        assertEquals(listOf("single", "double"), events)
        clock.advance(1)
        assertEquals(listOf("single", "double", "single"), events)
    }

    @Test fun overlayDisappearingDuringPendingTapDoesNotReplaySingle() {
        var showing = true
        val controller = controller { showing }
        controller.onTapUp()
        clock.advance(100)
        showing = false
        controller.onTapUp()
        assertEquals(0, clock.pendingCount)
        clock.advance(1000)
        assertEquals(listOf("double"), events)
        controller.onTapUp()
        assertEquals(listOf("double", "single"), events)
    }

    @Test fun singleTapFiresExactlyOnceAfter240Ms() {
        taps.onTapUp()
        clock.advance(239)
        assertTrue(events.isEmpty())
        clock.advance(1)
        assertEquals(listOf("single"), events)
        clock.advance(1000)
        assertEquals(listOf("single"), events)
    }

    @Test fun doubleTapImmediatelyReplacesPendingSingle() {
        taps.onTapUp()
        clock.advance(239)
        taps.onTapUp()
        assertEquals(listOf("double"), events)
        assertEquals(0, clock.pendingCount)
        clock.advance(1000)
        assertEquals(listOf("double"), events)
    }

    @Test fun tapsOutsideWindowProduceTwoSingles() {
        taps.onTapUp()
        clock.advance(241)
        taps.onTapUp()
        assertEquals(listOf("single"), events)
        clock.advance(240)
        assertEquals(listOf("single", "single"), events)
    }

    @Test fun delayedTimerDoesNotExtendDoubleTapWindow() {
        taps.onTapUp()
        clock.advance(240, dispatch = false)
        taps.onTapUp()
        assertEquals(listOf("single"), events)
        clock.advance(240)
        assertEquals(listOf("single", "single"), events)
    }

    @Test fun thirdTapStartsItsOwnWindow() {
        taps.onTapUp()
        clock.advance(60)
        taps.onTapUp()
        clock.advance(60)
        taps.onTapUp()
        clock.advance(239)
        assertEquals(listOf("double"), events)
        clock.advance(1)
        assertEquals(listOf("double", "single"), events)
        clock.advance(1000)
        assertEquals(listOf("double", "single"), events)
    }

    private fun assertInterruptCancelsTap(interrupt: () -> Unit) {
        taps.onTapUp()
        clock.advance(50)
        interrupt()
        assertEquals(0, clock.pendingCount)
        clock.advance(1000)
        assertTrue(events.isEmpty())
    }

    @Test fun dragCancelsPendingTap() = assertInterruptCancelsTap(taps::onDragStarted)

    @Test fun longPressCancelsPendingTap() = assertInterruptCancelsTap(taps::onLongPress)

    @Test fun systemCancelClearsPendingTap() = assertInterruptCancelsTap(taps::onCancel)

    @Test fun scanHidingCancelsPendingTap() = assertInterruptCancelsTap {
        visibility.hiddenForScan = true
        visibility.hiddenForScan = false
    }

    @Test fun captureHidingCancelsPendingTap() = assertInterruptCancelsTap {
        visibility.visibleForCapture = false
        visibility.visibleForCapture = true
    }

    @Test fun repeatedDetachCleanupCancelsPendingTap() = assertInterruptCancelsTap {
        taps.cancel()
        taps.cancel()
    }

    @Test fun tapAfterCancellationStartsFreshWindow() {
        taps.onTapUp()
        clock.advance(100)
        taps.onCancel()
        taps.onTapUp()
        clock.advance(140)
        assertTrue(events.isEmpty())
        clock.advance(100)
        assertEquals(listOf("single"), events)
    }

    @Test fun visibilityRequiresBothCaptureAndScanToAllowDisplay() {
        assertTrue(visibility.visibleForCapture)
        assertFalse(visibility.hiddenForScan)
        assertTrue(visibility.isEffectivelyVisible)
        visibility.visibleForCapture = false
        assertFalse(visibility.isEffectivelyVisible)
        visibility.hiddenForScan = true
        assertFalse(visibility.isEffectivelyVisible)
        visibility.visibleForCapture = true
        assertFalse(visibility.isEffectivelyVisible)
        visibility.hiddenForScan = false
        assertTrue(visibility.isEffectivelyVisible)
    }

    @Test fun captureRestorationCannotRevealBallDuringScan() {
        visibility.hiddenForScan = true
        assertFalse(visibility.isEffectivelyVisible)
        visibility.visibleForCapture = false
        assertFalse(visibility.isEffectivelyVisible)
        visibility.visibleForCapture = true
        assertTrue(visibility.hiddenForScan)
        assertFalse(visibility.isEffectivelyVisible)
        visibility.hiddenForScan = false
        assertTrue(visibility.isEffectivelyVisible)
    }

    @Test fun scanCompletionCannotRevealBallDuringCapture() {
        visibility.visibleForCapture = false
        visibility.hiddenForScan = true
        visibility.hiddenForScan = false
        assertFalse(visibility.isEffectivelyVisible)
        visibility.visibleForCapture = true
        assertTrue(visibility.isEffectivelyVisible)
    }
}
