package com.screentrans.app.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Build
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import com.screentrans.app.model.PixelBox

class RegionSelectionOverlayView(
    context: Context,
    private val onSelectionConfirmed: (PixelBox) -> Unit,
    private val onSelectionCancelled: () -> Unit
) : View(context) {
    private val dp = resources.displayMetrics.density
    private val scrim = Paint().apply { color = 0x88000000.toInt() }
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF38BDF8.toInt()
        strokeWidth = 3f * dp
        style = Paint.Style.STROKE
    }
    private val handle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = border.color }
    private val badge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xED111827.toInt() }
    private val hint = "拖动框选局部翻译 · 轻点取消"
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textAlign = Paint.Align.CENTER
        textSize = 13f * dp
    }
    private val halfBadgeWidth = label.measureText(hint) / 2 + 12f * dp
    private val location = IntArray(2)
    private val selection = RectF()
    private var startX = 0f
    private var startY = 0f
    private var owner: WindowManager? = null
    private var unregisterBack: (() -> Unit)? = null
    private var finished = false

    init {
        isFocusableInTouchMode = true
        contentDescription = hint
    }

    fun attachToWindow(wm: WindowManager) {
        if (owner != null) return
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            windowAnimations = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setFitInsetsTypes(0)
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        finished = false
        selection.setEmpty()
        try {
            wm.addView(this, params)
            owner = wm
            requestFocus()
        } catch (_: RuntimeException) {
            runCatching { wm.removeViewImmediate(this) }
            owner = null
            finish(null)
        }
    }

    fun detachFromWindow(wm: WindowManager) {
        val manager = owner ?: return
        finished = true
        owner = null
        runCatching { manager.removeViewImmediate(this) }
            .onFailure { if (parent != null) runCatching { wm.removeView(this) } }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            findOnBackInvokedDispatcher()?.let { dispatcher ->
                val callback = OnBackInvokedCallback { finish(null) }
                dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
                unregisterBack = { dispatcher.unregisterOnBackInvokedCallback(callback) }
            }
        }
    }

    override fun onDetachedFromWindow() {
        unregisterBack?.invoke()
        unregisterBack = null
        super.onDetachedFromWindow()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode != KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) finish(null)
        return true
    }

    private fun finish(box: PixelBox?) {
        if (finished) return
        finished = true
        if (box == null) onSelectionCancelled() else onSelectionConfirmed(box)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (finished) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.x
                startY = event.y
            }
            MotionEvent.ACTION_MOVE -> {
                selection.set(startX, startY, event.x.coerceIn(0f, width.toFloat()), event.y.coerceIn(0f, height.toFloat()))
                selection.sort()
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                getLocationOnScreen(location)
                val x = location[0]
                val y = location[1]
                finish(RegionSelectionPolicy.normalizeScreenSelection(
                    startX + x, startY + y, event.x + x, event.y + y,
                    PixelBox(x, y, x + width, y + height)
                ))
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> finish(null)
        }
        return true
    }

    @Suppress("DEPRECATION")
    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val box = selection
        if (box.isEmpty) {
            canvas.drawRect(0f, 0f, w, h, scrim)
        } else {
            canvas.drawRect(0f, 0f, w, box.top, scrim)
            canvas.drawRect(0f, box.bottom, w, h, scrim)
            canvas.drawRect(0f, box.top, box.left, box.bottom, scrim)
            canvas.drawRect(box.right, box.top, w, box.bottom, scrim)
            canvas.drawRect(box, border)
            val radius = 5f * dp
            canvas.drawCircle(box.left, box.top, radius, handle)
            canvas.drawCircle(box.right, box.top, radius, handle)
            canvas.drawCircle(box.left, box.bottom, radius, handle)
            canvas.drawCircle(box.right, box.bottom, radius, handle)
        }
        val cx = w / 2
        val cy = (rootWindowInsets?.systemWindowInsetTop ?: 0) + 26f * dp
        val r = 16f * dp
        if (!box.isEmpty && box.intersects(cx - halfBadgeWidth, cy - r, cx + halfBadgeWidth, cy + r)) return
        canvas.drawRoundRect(cx - halfBadgeWidth, cy - r, cx + halfBadgeWidth, cy + r, r, r, badge)
        canvas.drawText(hint, cx, cy - (label.ascent() + label.descent()) / 2, label)
    }
}
