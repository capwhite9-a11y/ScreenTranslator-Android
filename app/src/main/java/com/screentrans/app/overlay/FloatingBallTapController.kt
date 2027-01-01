package com.screentrans.app.overlay

internal interface TapDelayScheduler {
    fun nowMs(): Long
    fun schedule(delayMs: Long, action: () -> Unit): Cancellable

    fun interface Cancellable {
        fun cancel()
    }
}

/** All input and scheduled callbacks run on the same thread. */
internal class FloatingBallTapController(
    private val scheduler: TapDelayScheduler,
    private val onSingleTap: () -> Unit,
    private val onDoubleTap: () -> Unit,
    private val doubleTapTimeoutMs: Long = DEFAULT_DOUBLE_TAP_TIMEOUT_MS,
    private val canDoubleTap: () -> Boolean = { true }
) {
    companion object {
        const val DEFAULT_DOUBLE_TAP_TIMEOUT_MS = 240L
    }

    private var pending: TapDelayScheduler.Cancellable? = null
    private var deadlineMs = 0L

    fun onTapUp() {
        val hadPendingTap = pending != null
        // A pending gesture keeps the double-tap window chosen on its first tap.
        if (!hadPendingTap && !canDoubleTap()) {
            onSingleTap()
            return
        }
        val now = scheduler.nowMs()
        if (hadPendingTap) {
            cancel()
            if (now < deadlineMs) {
                onDoubleTap()
                return
            }
        }
        deadlineMs = now + doubleTapTimeoutMs
        pending = scheduler.schedule(doubleTapTimeoutMs) {
            pending = null
            onSingleTap()
        }
        // Input may arrive before an overdue timer. The first tap can hide the ball
        // synchronously, so register the new tap before delivering the old one.
        if (hadPendingTap) onSingleTap()
    }

    fun onLongPress() = cancel()
    fun onDragStarted() = cancel()
    fun onCancel() = cancel()

    fun cancel() {
        pending?.cancel()
        pending = null
    }
}

internal class FloatingBallVisibilityState(private val onHidden: () -> Unit = {}) {
    var visibleForCapture = true
        set(value) {
            field = value
            if (!value) onHidden()
        }
    var hiddenForScan = false
        set(value) {
            field = value
            if (value) onHidden()
        }

    val isEffectivelyVisible: Boolean get() = visibleForCapture && !hiddenForScan
}
