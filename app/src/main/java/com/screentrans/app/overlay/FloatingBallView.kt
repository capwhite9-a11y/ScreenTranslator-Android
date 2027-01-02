package com.screentrans.app.overlay

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.SmartIdleDelay
import com.screentrans.app.model.TranslationTriggerMode
import kotlin.math.roundToInt

internal fun TranslationTriggerMode.feedbackLabel(idleDelayMs: Long): String {
    if (this == TranslationTriggerMode.MANUAL) return displayName
    val seconds = (SmartIdleDelay.sanitizeMillis(idleDelayMs) / 1000.0).toString().removeSuffix(".0")
    return "$displayName（${seconds}秒）"
}

class FloatingBallView(
    context: Context,
    private val onSingleTap: () -> Unit,
    private val onDoubleTap: () -> Unit = {},
    private val onToggleAuto: () -> Unit,
    private val onCloseRequest: () -> Unit,
    private val canDoubleTap: () -> Boolean = { true }
) : FrameLayout(context) {

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    private val tapController = FloatingBallTapController(
        scheduler = object : TapDelayScheduler {
            private val handler = Handler(Looper.getMainLooper())

            override fun nowMs() = SystemClock.uptimeMillis()

            override fun schedule(delayMs: Long, action: () -> Unit): TapDelayScheduler.Cancellable {
                val callback = Runnable { action() }
                handler.postDelayed(callback, delayMs)
                return TapDelayScheduler.Cancellable { handler.removeCallbacks(callback) }
            }
        },
        onSingleTap = onSingleTap,
        onDoubleTap = onDoubleTap,
        canDoubleTap = canDoubleTap
    )
    private val visibilityState = FloatingBallVisibilityState(::cancelInteraction)
    private var lastKnownBounds = PixelBox(0, 0, 0, 0)

    private val ball = TextView(context).apply {
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        textSize = 21f
        paint.isFakeBoldText = true
        elevation = dp(4).toFloat()
        setOnClickListener { tapController.onTapUp() }
        setOnLongClickListener {
            tapController.onLongPress()
            onToggleAuto()
            true
        }
    }
    private val pulse = ObjectAnimator.ofFloat(ball, View.ALPHA, 1f, 0.48f).apply {
        duration = 500L
        repeatMode = ValueAnimator.REVERSE
        repeatCount = ValueAnimator.INFINITE
    }

    private val params = WindowManager.LayoutParams(
        dp(82), dp(66),
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT
    ).apply {
        // Drag deltas and edge positions use physical screen coordinates.
        gravity = Gravity.TOP or Gravity.LEFT
        windowAnimations = 0
    }
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val limits = Point()
    private val screenLocation = IntArray(2)
    private var manager: WindowManager? = null
    private var downX = 0f
    private var downY = 0f
    private var startX = 0
    private var startY = 0
    private var dragging = false
    private var dockRight = true
    private var busy = false

    internal var interacting = false
        private set

    init {
        addView(ball, LayoutParams(dp(52), dp(52), Gravity.CENTER_VERTICAL).apply {
            leftMargin = dp(5)
        })
        val close = TextView(context).apply {
            text = "×"
            contentDescription = "停止屏幕翻译"
            gravity = Gravity.CENTER
            textSize = 18f
            setTextColor(Color.WHITE)
            elevation = dp(5).toFloat()
            background = circle(0xFF334155.toInt(), 0xFF1E293B.toInt())
            setOnClickListener {
                tapController.cancel()
                onCloseRequest()
            }
        }
        addView(close, LayoutParams(dp(28), dp(28), Gravity.TOP).apply {
            topMargin = dp(3)
            leftMargin = dp(51)
        })
        setAutoMode(false)
    }

    private fun circle(top: Int, bottom: Int) =
        GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(top, bottom)).apply {
            shape = GradientDrawable.OVAL
            setStroke(dp(1), 0xCFFFFFFF.toInt())
        }

    fun setBusy(busy: Boolean) {
        if (this.busy == busy) return
        this.busy = busy
        syncPulse()
    }

    private fun syncPulse() {
        if (busy && visibilityState.isEffectivelyVisible) {
            if (!pulse.isStarted) pulse.start()
        } else {
            pulse.cancel()
            ball.alpha = 1f
        }
    }

    fun setAutoMode(enabled: Boolean) {
        setTriggerMode(if (enabled) TranslationTriggerMode.SMART_IDLE else TranslationTriggerMode.MANUAL)
    }

    fun setTriggerMode(mode: TranslationTriggerMode, idleDelayMs: Long = SmartIdleDelay.DEFAULT_MILLIS) {
        val smart = mode == TranslationTriggerMode.SMART_IDLE
        ball.text = if (smart) "智" else "译"
        ball.background = if (smart) {
            circle(0xFF10B981.toInt(), 0xFF047857.toInt())
        } else {
            circle(0xFF3B82F6.toInt(), 0xFF4338CA.toInt())
        }
        ball.contentDescription = if (smart) {
            "${mode.feedbackLabel(idleDelayMs)}，点按立即翻译，双击显隐选项栏，长按切回手动模式，拖动调整位置"
        } else {
            "手动翻译模式，点按立即翻译，双击显隐选项栏，长按切换智能停留翻译，拖动调整位置"
        }
    }

    fun setVisibleForCapture(visible: Boolean) {
        visibilityState.visibleForCapture = visible
        applyVisibility()
    }

    fun setHiddenForScan(hidden: Boolean) {
        visibilityState.hiddenForScan = hidden
        applyVisibility()
    }

    fun isHiddenForScan(): Boolean = visibilityState.hiddenForScan

    private fun applyVisibility() {
        val target = if (visibilityState.isEffectivelyVisible) VISIBLE else GONE
        if (visibility == target) return
        if (target == GONE) getScreenBounds()
        visibility = target
        if (target == VISIBLE) getScreenBounds()
        syncPulse()
    }

    fun getScreenBounds(): PixelBox {
        if (!isAttachedToWindow || !isShown || windowVisibility != VISIBLE || width <= 0 || height <= 0) {
            return PixelBox(0, 0, 0, 0)
        }
        getLocationOnScreen(screenLocation)
        val (left, top) = screenLocation
        lastKnownBounds = PixelBox(left, top, left + width, top + height)
        return lastKnownBounds
    }

    fun getLastKnownScreenBounds(): PixelBox =
        if (visibilityState.isEffectivelyVisible) getScreenBounds() else lastKnownBounds

    fun attachToWindow(wm: WindowManager) {
        if (manager != null) return
        updateLimits(wm)
        params.x = limits.x
        params.y = limits.y / 3
        wm.addView(this, params)
        manager = wm
    }

    fun detachFromWindow(wm: WindowManager) {
        cancelInteraction()
        setBusy(false)
        if (manager == null) return
        manager = null
        wm.removeViewImmediate(this)
    }

    override fun onDetachedFromWindow() {
        cancelInteraction()
        setBusy(false)
        super.onDetachedFromWindow()
    }

    private fun cancelInteraction() {
        tapController.cancel()
        cancelPendingInputEvents()
        interacting = false
        dragging = false
    }

    @Suppress("DEPRECATION")
    private fun updateLimits(wm: WindowManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = wm.currentWindowMetrics
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            limits.set(
                metrics.bounds.width() - insets.left - insets.right,
                metrics.bounds.height() - insets.top - insets.bottom
            )
        } else {
            wm.defaultDisplay.getSize(limits)
        }
        limits.x = (limits.x - params.width).coerceAtLeast(0)
        limits.y = (limits.y - params.height).coerceAtLeast(0)
    }

    /** Called while the scan has the ball hidden. Keep its dock unless that
     * entire edge is occupied. LayoutParams coordinates exclude system insets. */
    internal fun avoidText(boxes: List<PixelBox>) {
        val wm = manager ?: return
        if (interacting || boxes.isEmpty()) return
        val current = getLastKnownScreenBounds()
        if (current.isEmpty) return
        updateLimits(wm)
        val dx = current.left - params.x
        val dy = current.top - params.y
        val bounds = PixelBox(dx, dy, dx + limits.x + current.width, dy + limits.y + current.height)
        val target = FloatingBallPlacement.avoid(current, bounds, boxes, dp(4))
        if (target != current) {
            dockRight = target.left - dx >= limits.x / 2
            moveTo(target.left - dx, target.top - dy)
        }
    }

    private fun moveTo(x: Int, y: Int) {
        val wm = manager ?: return
        params.x = x.coerceIn(0, limits.x)
        params.y = y.coerceIn(0, limits.y)
        if (isAttachedToWindow) wm.updateViewLayout(this, params)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val wm = manager ?: return
        updateLimits(wm)
        moveTo(if (dockRight) limits.x else 0, params.y)
    }

    // Interception sends CANCEL to the pressed child before dragging, including the close button.
    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            downX = event.rawX
            downY = event.rawY
            startX = params.x
            startY = params.y
            dragging = false
        } else if (event.actionMasked == MotionEvent.ACTION_MOVE) {
            val dx = event.rawX - downX
            val dy = event.rawY - downY
            if (!dragging && dx * dx + dy * dy > slop * slop) {
                dragging = true
                tapController.onDragStarted()
            }
        }
        return dragging
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) interacting = true
        val handled = super.dispatchTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> if (dragging) {
                moveTo(startX + (event.rawX - downX).roundToInt(),
                    startY + (event.rawY - downY).roundToInt())
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (event.actionMasked == MotionEvent.ACTION_CANCEL) tapController.onCancel()
                interacting = false
                if (dragging) {
                    dockRight = params.x >= limits.x / 2
                    moveTo(if (dockRight) limits.x else 0, params.y)
                    dragging = false
                }
            }
        }
        if (!handled && event.actionMasked == MotionEvent.ACTION_DOWN) interacting = false
        return handled || dragging
    }
}
