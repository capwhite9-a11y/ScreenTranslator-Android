package com.screentrans.app.overlay

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.TranslatedOverlayBlock
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

class TranslationOverlayView(context: Context, private val onDismiss: () -> Unit) : FrameLayout(context) {
    private data class Content(val blocks: List<LayoutBlockInput>, val engineLabel: String)

    private val density: Float get() = resources.displayMetrics.density
    private val screenLocation = IntArray(2)
    private var windowManager: WindowManager? = null
    private var content = Content(emptyList(), "")
    private var pendingContent: Content? = null
    private var planned = emptyList<PlannedBlockLayout>()
    private var plannedBounds: PixelBox? = null
    private var plannedDensity = 0f
    private var lastInsets: WindowInsets? = null
    private var readerIndex: Int? = null
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val blocksCanvas = BlocksCanvas()

    private val engine = TextView(context).apply {
        textSize = 12f
        setTextColor(Color.WHITE)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(10), 0, dp(4), 0)
    }

    private val toolbar = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        background = rounded(0xF0162033.toInt(), 12)
        addView(engine, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(actionButton("横排全文") { openReader() })
        addView(actionButton("关闭") { dismissOverlay() })
    }

    private val cards = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(8), dp(12), dp(16))
    }
    private val readerScroll = ScrollView(context).apply {
        isFillViewport = true
        addView(cards, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }
    private val reader = LinearLayout(context).apply {
        visibility = GONE
        orientation = LinearLayout.VERTICAL
        isClickable = true
        val actions = LinearLayout(context).apply {
            setPadding(dp(8), dp(4), dp(8), dp(4))
            addView(actionButton("返回原位覆盖") { closeReader() }, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(actionButton("关闭译文") { dismissOverlay() }, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        }
        addView(actions, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(readerScroll, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
    }

    init {
        visibility = GONE
        addView(blocksCanvas, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(toolbar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(reader, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun attachToWindow(wm: WindowManager) {
        if (windowManager != null) return
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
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
        wm.addView(this, params)
        windowManager = wm
    }

    fun detachFromWindow(wm: WindowManager) {
        clearBlocks()
        if (windowManager == null) return
        windowManager = null
        lastInsets = null
        wm.removeViewImmediate(this)
    }

    fun showBlocks(blocks: List<TranslatedOverlayBlock>, engineLabel: String = "") {
        // Keep upstream reading order, independent of any collision movement or draw order.
        val next = Content(blocks.filter { it.translatedText.isNotBlank() }.map { block ->
            LayoutBlockInput(
                block.id, block.originalText, block.translatedText, PixelBox.fromAndroidRect(block.boundingBox),
                block.backgroundColor, block.textColor
            )
        }, engineLabel)
        if (next.blocks.isEmpty()) {
            clearBlocks()
            return
        }
        if (reader.visibility == VISIBLE) {
            // A result already in flight can finish after the reader opened.
            pendingContent = next
        } else {
            displayContent(next)
        }
        setVisibleForCapture(true)
    }

    fun clearBlocks() {
        visibility = GONE
        content = Content(emptyList(), "")
        pendingContent = null
        planned = emptyList()
        plannedBounds = null
        readerIndex = null
        engine.text = ""
        cards.removeAllViews()
        setReaderVisible(false)
    }

    fun setVisibleForCapture(visible: Boolean) {
        visibility = if (visible && content.blocks.isNotEmpty()) VISIBLE else GONE
    }

    fun isShowingOverlay(): Boolean = visibility == VISIBLE && isAttachedToWindow

    fun getOccupiedScreenBoxes(): List<PixelBox> {
        if (!isShowingOverlay()) return emptyList()
        if (reader.visibility == VISIBLE) return listOf(fullScreenBounds())
        return buildList {
            viewBoxOnScreen(toolbar).takeUnless { it.isEmpty }?.let { add(it) }
            planned.forEach { add(it.box) }
        }
    }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        if (lastInsets != insets) {
            lastInsets = insets
            requestLayout()
        }
        return super.onApplyWindowInsets(insets)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        blocksCanvas.layout(0, 0, width, height)
        val windowBox = viewBoxOnScreen(this)
        val safe = safeScreenBounds(windowBox)
        if (reader.visibility == VISIBLE) {
            reader.measure(exactly(safe.width), exactly(safe.height))
            reader.layout(safe.left - windowBox.left, safe.top - windowBox.top,
                safe.right - windowBox.left, safe.bottom - windowBox.top)
            readerIndex?.let { index ->
                readerScroll.scrollTo(0, cards.getChildAt(index)?.top ?: 0)
                readerIndex = null
            }
            return
        }
        val gutter = minOf(dp(6), safe.width / 4, safe.height / 4)
        val toolbarWidth = safe.width - 2 * gutter
        toolbar.measure(exactly(toolbarWidth), MeasureSpec.makeMeasureSpec(safe.height - gutter, MeasureSpec.AT_MOST))
        val barLeft = safe.left - windowBox.left + gutter
        val barTop = safe.top - windowBox.top + gutter
        toolbar.layout(barLeft, barTop, barLeft + toolbarWidth, barTop + toolbar.measuredHeight)
        val textTop = (windowBox.top + toolbar.bottom + gutter).coerceAtMost(safe.bottom)
        val layoutBounds = PixelBox(safe.left, textTop, safe.right, safe.bottom)
        if (layoutBounds != plannedBounds || density != plannedDensity) {
            plannedBounds = layoutBounds
            plannedDensity = density
            planned = OverlayLayoutPlanner.plan(
                content.blocks, layoutBounds, density,
                measureWidth = { line, size ->
                    textPaint.textSize = size
                    textPaint.measureText(line)
                },
                lineHeight = ::lineHeight
            ).sortedBy { it.overflowed }
            blocksCanvas.invalidate()
        }
    }

    @Suppress("DEPRECATION")
    private fun fullScreenBounds(): PixelBox {
        val wm = windowManager ?: return viewBoxOnScreen(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return PixelBox.fromAndroidRect(wm.currentWindowMetrics.bounds)
        }
        val size = Point()
        wm.defaultDisplay.getRealSize(size)
        return PixelBox(0, 0, size.x, size.y)
    }

    @Suppress("DEPRECATION")
    private fun safeScreenBounds(windowBox: PixelBox): PixelBox {
        val full = fullScreenBounds()
        val insets = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager?.currentWindowMetrics?.windowInsets ?: rootWindowInsets
        } else rootWindowInsets
        val safe = if (insets == null) full else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val system = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            PixelBox(full.left + system.left, full.top + system.top, full.right - system.right, full.bottom - system.bottom)
        } else {
            val cutout = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) insets.displayCutout else null
            PixelBox(
                full.left + maxOf(insets.stableInsetLeft, cutout?.safeInsetLeft ?: 0),
                full.top + maxOf(insets.stableInsetTop, cutout?.safeInsetTop ?: 0),
                full.right - maxOf(insets.stableInsetRight, cutout?.safeInsetRight ?: 0),
                full.bottom - maxOf(insets.stableInsetBottom, cutout?.safeInsetBottom ?: 0)
            )
        }
        return safe.intersect(windowBox) ?: windowBox
    }

    private fun displayContent(next: Content) {
        content = next
        engine.text = next.engineLabel.ifBlank { "屏幕译文" }
        planned = emptyList()
        plannedBounds = null
        requestLayout()
        blocksCanvas.invalidate()
    }

    private fun openReader(block: PlannedBlockLayout? = null) {
        if (content.blocks.isEmpty() || reader.visibility == VISIBLE) return
        cards.removeAllViews()
        content.blocks.forEachIndexed { index, input ->
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(12))
                background = rounded(0xFF24324B.toInt(), 12)
                addView(TextView(context).apply {
                    text = (index + 1).toString()
                    textSize = 12f
                    setTextColor(0xFFAFC7FA.toInt())
                })
                addView(TextView(context).apply {
                    text = input.translatedText
                    textSize = 16f
                    setTextColor(Color.WHITE)
                    setPadding(0, dp(4), 0, 0)
                    setLineSpacing(dp(3).toFloat(), 1f)
                }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            }
            cards.addView(card, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            })
        }
        readerIndex = block?.let { hit -> content.blocks.indexOfFirst { it.id == hit.id } }?.coerceAtLeast(0) ?: 0
        setReaderVisible(true)
    }

    private fun closeReader() {
        setReaderVisible(false)
        cards.removeAllViews()
        readerIndex = null
        pendingContent?.let(::displayContent)
        pendingContent = null
    }

    private fun setReaderVisible(visible: Boolean) {
        reader.visibility = if (visible) VISIBLE else GONE
        toolbar.visibility = if (visible) GONE else VISIBLE
        blocksCanvas.visibility = if (visible) GONE else VISIBLE
        setBackgroundColor(if (visible) 0xFF111B2D.toInt() else Color.TRANSPARENT)
    }

    private fun dismissOverlay() {
        clearBlocks()
        onDismiss()
    }

    private fun viewBoxOnScreen(view: View): PixelBox {
        view.getLocationOnScreen(screenLocation)
        val x = screenLocation[0]
        val y = screenLocation[1]
        return PixelBox(x, y, x + view.width, y + view.height)
    }

    private fun lineHeight(size: Float): Float {
        textPaint.textSize = size
        val metrics = textPaint.fontMetrics
        return ceil(maxOf(metrics.bottom - metrics.top, 1.25f * size))
    }

    private fun actionButton(label: String, action: () -> Unit) = Button(context).apply {
        text = label
        textSize = 13f
        isAllCaps = false
        setTextColor(0xFFD4E3FF.toInt())
        minWidth = dp(48)
        minimumWidth = dp(48)
        minHeight = dp(48)
        minimumHeight = dp(48)
        setPadding(dp(8), 0, dp(8), 0)
        background = RippleDrawable(ColorStateList.valueOf(0x40FFFFFF), null, rounded(Color.WHITE, 8))
        setOnClickListener { action() }
    }

    private fun exactly(size: Int): Int = MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY)
    private fun dp(value: Int): Int = (value * density).roundToInt()

    private fun rounded(color: Int, radiusDp: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
    }

    private inner class BlocksCanvas : View(this@TranslationOverlayView.context) {
        private val tapSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
        private var downX = 0f
        private var downY = 0f
        private var tap = false

        init {
            isClickable = true
            contentDescription = "原位译文，点击空白处关闭译文"
        }

        override fun onDraw(canvas: Canvas) {
            val screen = viewBoxOnScreen(this)
            canvas.save()
            canvas.translate(-screen.left.toFloat(), -screen.top.toFloat())
            for (layout in planned) drawBlock(canvas, layout)
            canvas.restore()
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    tap = true
                }
                MotionEvent.ACTION_MOVE -> if (moved(event)) tap = false
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> tap = false
                MotionEvent.ACTION_UP -> {
                    if (tap && !moved(event)) {
                        val screen = viewBoxOnScreen(this)
                        val x = event.x + screen.left
                        val y = event.y + screen.top
                        val hit = planned.lastOrNull { (x >= it.box.left && x < it.box.right) &&
                            (y >= it.box.top && y < it.box.bottom) }
                        if (hit == null) performClick() else if (hit.overflowed) openReader(hit)
                    }
                    tap = false
                }
            }
            return true
        }

        private fun moved(event: MotionEvent): Boolean =
            abs(event.x - downX) > tapSlop || abs(event.y - downY) > tapSlop

        override fun performClick(): Boolean {
            super.performClick()
            dismissOverlay()
            return true
        }
    }

    private fun drawBlock(canvas: Canvas, layout: PlannedBlockLayout) {
        val box = layout.box
        val left = box.left.toFloat()
        val top = box.top.toFloat()
        val right = box.right.toFloat()
        val bottom = box.bottom.toFloat()
        val radius = minOf(6f * density, box.width / 4f, box.height / 4f)
        fill.color = layout.backgroundColor
        canvas.drawRoundRect(left, top, right, bottom, radius, radius, fill)
        canvas.save()
        canvas.clipRect(left, top, right, bottom)
        val step = lineHeight(layout.fontSizePx)
        textPaint.color = layout.textColor
        textPaint.textAlign = Paint.Align.LEFT
        val textTop = if (layout.overflowed) top + layout.paddingPx else top + (box.height - step * layout.lines.size) / 2f
        val baseline = textTop - textPaint.fontMetrics.top
        layout.lines.forEachIndexed { index, line ->
            canvas.drawText(line, left + layout.paddingPx, baseline + index * step, textPaint)
        }
        if (layout.overflowed) drawFullTextBadge(canvas, box)
        canvas.restore()
    }

    private fun drawFullTextBadge(canvas: Canvas, box: PixelBox) {
        val height = minOf(OverlayLayoutPlanner.overflowFooterHeightPx(density), box.height).toFloat()
        val inset = minOf(dp(3).toFloat(), height / 5f, box.width / 6f)
        textPaint.textSize = maxOf(OverlayLayoutPlanner.MIN_READABLE_DP * density, OverlayLayoutPlanner.MIN_READABLE_DP)
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.color = Color.WHITE
        val label = if (textPaint.measureText("全文 ↗") + 4 * inset <= box.width) "全文 ↗" else "↗"
        val right = box.right - inset
        val left = maxOf(box.left + inset, right - textPaint.measureText(label) - 2 * inset)
        val top = box.bottom - height + inset
        val bottom = box.bottom - inset
        fill.color = 0xFF183A77.toInt()
        canvas.drawRoundRect(left, top, right, bottom, height / 3f, height / 3f, fill)
        val baseline = (top + bottom - textPaint.ascent() - textPaint.descent()) / 2f
        canvas.drawText(label, (left + right) / 2f, baseline, textPaint)
    }
}
