package com.screentrans.app.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.TextView
import com.screentrans.app.model.PixelBox
import kotlin.math.roundToInt

/** 独立的小窗口，只在纯净抓屏结束后显示。 */
internal class ScanProgressPillView(context: Context) : TextView(context) {
    private val empty = PixelBox(0, 0, 0, 0)
    private val location = IntArray(2)
    private var lastKnown = empty
    private var attached = false

    init {
        visibility = GONE
        isClickable = false
        isFocusable = false
        gravity = Gravity.CENTER
        setSingleLine()
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        setTextColor(Color.WHITE)
        setPadding(dp(10), dp(4), dp(10), dp(4))
        background = GradientDrawable().apply {
            cornerRadius = dp(24).toFloat()
            setColor(0xff161923.toInt())
        }
        val dot = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setSize(dp(4), dp(4))
            setColor(0xff83f5d5.toInt())
        }
        setCompoundDrawablesRelativeWithIntrinsicBounds(dot, null, null, null)
        compoundDrawablePadding = dp(5)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    fun attachToWindow(wm: WindowManager) {
        if (attached) return
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(6)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setFitInsetsTypes(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                setFitInsetsIgnoringVisibility(true)
            } else {
                val statusBar = resources.getIdentifier("status_bar_height", "dimen", "android")
                if (statusBar != 0) y += resources.getDimensionPixelSize(statusBar)
            }
            // 窗口本身也保持半透明，避免高版本系统拦截穿透到下层应用的触摸。
            alpha = 0.78f
            windowAnimations = 0
        }
        wm.addView(this, params)
        attached = true
    }

    fun detachFromWindow(wm: WindowManager) {
        if (!attached) return
        hide()
        wm.removeViewImmediate(this)
        attached = false
        lastKnown = empty
    }

    fun showStage(label: String) {
        text = label
        visibility = VISIBLE
    }

    fun hide() {
        getScreenBounds()
        visibility = GONE
    }

    fun getScreenBounds(): PixelBox {
        if (!isAttachedToWindow || !isShown || windowVisibility != VISIBLE || width <= 0 || height <= 0) {
            return empty
        }
        getLocationOnScreen(location)
        val (x, y) = location
        lastKnown = PixelBox(x, y, x + width, y + height)
        return lastKnown
    }

    fun getLastKnownScreenBounds(): PixelBox = lastKnown
}
