package com.screentrans.app.overlay

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.screentrans.app.model.DebugPreviewStage
import com.screentrans.app.model.DisplayMode
import com.screentrans.app.model.InPlaceRenderFrame
import com.screentrans.app.model.InPlaceRenderItem
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.Point2i
import com.screentrans.app.model.RegionStatus
import com.screentrans.app.model.TranslatedOverlayBlock
import com.screentrans.app.translator.TranslationContentFilter
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 三窗口协同覆盖层（零阻断漫画阅读交互）：
 * 1. 主渲染层（本 View 自身）：全屏透传（FLAG_NOT_TOUCHABLE），单次 onDraw 以同一窗口原点原子绘制局部修复补丁、中文原位嵌字与同帧调试图层；
 * 2. 紧凑可点击顶部控制条窗口：独立 WRAP_CONTENT 窗口贴顶部安全区居中，仅控制条本身消费点击；
 * 3. 可滚动「横排全文」逐段原文对照模态窗口：仅用户主动点开时挂载，关闭即卸载不拦截任何阅读手势。
 */
class TranslationOverlayView(
    context: Context,
    private val onDismiss: () -> Unit,
    private val onToggleDisplayMode: ((DisplayMode) -> Unit)? = null,
    private val onToggleDebug: ((Boolean) -> Unit)? = null,
    private val onCycleDebugStage: (() -> Unit)? = null,
    private val diagnosticsSummaryProvider: (() -> String)? = null,
    private val onOpenFullTextReader: ((FullTextReaderSnapshot) -> Unit)? = null,
    private val rawOcrSummaryProvider: (() -> String)? = null,
    private val versionProvider: (() -> Pair<Long, Long>)? = null
) : FrameLayout(context) {

    private data class LegacyContent(
        val blocks: List<LayoutBlockInput>,
        val engineLabel: String
    )

    private data class CachedBitmap(val box: PixelBox, val bitmap: Bitmap)

    internal var onOccupiedScreenBoxesChanged: (() -> Unit)? = null

    private val density: Float get() = resources.displayMetrics.density
    private val screenLocation = IntArray(2)
    private var windowManager: WindowManager? = null
    private var mainAttached = false
    private var toolbarAttached = false
    private var readerAttached = false
    private var lastInsets: WindowInsets? = null

    private var currentFrame: InPlaceRenderFrame? = null
    private var pendingFrame: InPlaceRenderFrame? = null
    private var legacyContent: LegacyContent? = null
    private var pendingLegacyContent: LegacyContent? = null
    private var activePatches: List<CachedBitmap> = emptyList()
    private var debugOriginalRoiBitmaps: List<CachedBitmap> = emptyList()
    private var debugGlyphMaskBitmaps: List<CachedBitmap> = emptyList()

    private var planned: List<PlannedBlockLayout> = emptyList()
    private var plannedBounds: PixelBox? = null
    private var plannedDensity = 0f
    private var lastDebugHudBox: PixelBox? = null

    private var debugControlPinned = false
    private var debugPinnedFrameId = -1L
    private var debugOpaqueControlBitmap: Bitmap? = null

    private val patchPaint = Paint().apply {
        alpha = 255
        isFilterBitmap = false
        isDither = false
        xfermode = null
        colorFilter = null
    }.apply {
        alpha = 255
        xfermode = null
        colorFilter = null
    }
    private val patchDstRect = Rect()
    private val inPlaceTextPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        textAlign = Paint.Align.LEFT
    }
    private val cardFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cardTextPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val debugPath = Path()
    private val debugCyanStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xE500E5FF.toInt()
    }
    private val debugGreenStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xE500E676.toInt()
    }
    private val debugOrderStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = 0xFFFCD34D.toInt()
    }
    private val debugMagentaStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xCCFF00FF.toInt()
    }
    private val debugYellowStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xF0FFD600.toInt()
    }
    private val debugHudBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xCC0B1220.toInt()
    }
    private val debugHudTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFE2F1FF.toInt()
        textAlign = Paint.Align.LEFT
    }

    private val engineBadge = TextView(context).apply {
        textSize = 11f
        setTextColor(0xFFF1F5F9.toInt())
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(8), 0, dp(4), 0)
    }

    private val modeToggleButton = compactToolbarButton("嵌字") {
        val frame = currentFrame ?: return@compactToolbarButton
        val nextMode = if (frame.displayMode == DisplayMode.MANGA_INPLACE) {
            DisplayMode.COMPAT_CARD
        } else {
            DisplayMode.MANGA_INPLACE
        }
        val callback = onToggleDisplayMode
        if (callback != null) {
            callback(nextMode)
        } else {
            showInPlaceFrame(frame.copy(displayMode = nextMode))
        }
    }

    private val debugToggleButton = compactToolbarButton("调试") {
        val frame = currentFrame ?: return@compactToolbarButton
        val nextDebug = !frame.debugEnabled
        debugControlPinned = true
        debugPinnedFrameId = frame.frameId
        val callback = onToggleDebug
        if (callback != null) {
            callback(nextDebug)
        } else {
            showInPlaceFrame(frame.copy(debugEnabled = nextDebug))
        }
    }.apply {
        visibility = GONE
    }

    private val stageCycleButton = compactToolbarButton("层") {
        val frame = currentFrame?.takeIf { it.debugEnabled } ?: return@compactToolbarButton
        val callback = onCycleDebugStage
        if (callback != null) {
            callback()
        } else {
            showInPlaceFrame(frame.copy(debugPreviewStage = frame.debugPreviewStage.next()))
        }
    }.apply {
        visibility = GONE
        textSize = 11f
        setPadding(dp(5), dp(4), dp(5), dp(4))
    }

    private val fullTextButton = compactToolbarButton("横排全文") {
        openReader()
    }

    private val closeButton = compactToolbarButton("关闭") {
        dismissOverlay()
    }

    private val toolbarWindow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = GONE
        elevation = dp(4).toFloat()
        setPadding(dp(4), dp(3), dp(4), dp(3))
        background = rounded(0xEB111827.toInt(), 18, strokeColor = 0x38FFFFFF)
        addView(engineBadge, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(modeToggleButton, toolbarButtonLayoutParams())
        addView(debugToggleButton, toolbarButtonLayoutParams())
        addView(stageCycleButton, toolbarButtonLayoutParams())
        addView(fullTextButton, toolbarButtonLayoutParams())
        addView(closeButton, toolbarButtonLayoutParams())
    }

    private val toolbarParams = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        x = 0
        y = dp(32)
        windowAnimations = 0
        applyCutoutMode(this)
    }

    private val readerMetaHeader = TextView(context).apply {
        textSize = 12f
        setTextColor(0xFF94A3B8.toInt())
        setPadding(dp(14), dp(4), dp(14), dp(8))
    }

    private val readerCards = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(4), dp(12), dp(20))
    }

    private val readerScroll = ScrollView(context).apply {
        isFillViewport = true
        addView(readerCards, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    private val readerWindow = object : LinearLayout(context) {
        override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
            applyReaderSafePadding()
            return super.onApplyWindowInsets(insets)
        }
    }.apply {
        orientation = LinearLayout.VERTICAL
        isClickable = true
        setBackgroundColor(0xF50F172A.toInt())
        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(4))
            addView(
                modalActionButton("返回原位覆盖") { closeReader() },
                LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(6)
                }
            )
            addView(
                modalActionButton("关闭译文") { dismissOverlay() },
                LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(6)
                }
            )
        }
        addView(actions, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(readerMetaHeader, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(readerScroll, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
    }

    init {
        this.alpha = 1f
        toolbarWindow.viewTreeObserver.addOnPreDrawListener {
            onOccupiedScreenBoxesChanged?.invoke()
            true
        }
        setWillNotDraw(false)
        setBackgroundColor(Color.TRANSPARENT)
        visibility = GONE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun attachToWindow(wm: WindowManager) {
        if (windowManager != null) return
        val mainParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            alpha = 1f
            windowAnimations = 0
            applyCutoutMode(this)
        }
        wm.addView(this, mainParams)
        mainAttached = true
        windowManager = wm
        try {
            updateToolbarPosition(syncLayout = false)
            wm.addView(toolbarWindow, toolbarParams)
            toolbarAttached = true
        } catch (error: RuntimeException) {
            mainAttached = false
            windowManager = null
            runCatching { wm.removeViewImmediate(this) }
            throw error
        }
    }

    fun detachFromWindow(wm: WindowManager) {
        clearBlocks()
        detachReaderWindow(wm)
        if (toolbarAttached) {
            toolbarAttached = false
            runCatching { wm.removeViewImmediate(toolbarWindow) }
        }
        if (mainAttached) {
            mainAttached = false
            runCatching { wm.removeViewImmediate(this) }
        }
        windowManager = null
        lastInsets = null
    }

    fun showInPlaceFrame(frame: InPlaceRenderFrame, visibleForCapture: Boolean = true) {
        if (frame.items.isEmpty() && frame.compatBlocks.isEmpty()) {
            clearBlocks()
            return
        }
        if (readerAttached) {
            pendingFrame = frame
            pendingLegacyContent = null
            setVisibleForCapture(visibleForCapture)
            return
        }
        commitInPlaceFrame(frame)
        setVisibleForCapture(visibleForCapture)
    }

    fun showBlocks(blocks: List<TranslatedOverlayBlock>, engineLabel: String = "") {
        val next = LegacyContent(
            blocks = blocks.filter { it.translatedText.isNotBlank() }.map { block ->
                LayoutBlockInput(
                    id = block.id,
                    originalText = block.originalText,
                    translatedText = block.translatedText,
                    anchorBox = PixelBox.fromAndroidRect(block.boundingBox),
                    backgroundColor = block.backgroundColor,
                    textColor = block.textColor
                )
            },
            engineLabel = engineLabel
        )
        if (next.blocks.isEmpty()) {
            clearBlocks()
            return
        }
        if (readerAttached) {
            pendingLegacyContent = next
            pendingFrame = null
            setVisibleForCapture(true)
            return
        }
        commitLegacyContent(next)
        setVisibleForCapture(true)
    }

    fun clearBlocks() {
        visibility = GONE
        toolbarWindow.visibility = GONE
        readerWindow.visibility = GONE
        windowManager?.let(::detachReaderWindow)
        readerCards.removeAllViews()
        readerMetaHeader.text = ""
        currentFrame = null
        pendingFrame = null
        legacyContent = null
        pendingLegacyContent = null
        planned = emptyList()
        plannedBounds = null
        lastDebugHudBox = null
        debugControlPinned = false
        debugPinnedFrameId = -1L
        engineBadge.text = ""
        stageCycleButton.visibility = GONE
        recycleCachedBitmaps()
        onOccupiedScreenBoxesChanged?.invoke()
        invalidate()
    }

    fun setVisibleForCapture(visible: Boolean) {
        val hasContent = hasRenderableContent()
        if (!visible || !hasContent) {
            visibility = GONE
            toolbarWindow.visibility = GONE
            if (readerAttached) readerWindow.visibility = GONE
            onOccupiedScreenBoxesChanged?.invoke()
            return
        }
        if (readerAttached) {
            visibility = GONE
            toolbarWindow.visibility = GONE
            readerWindow.visibility = VISIBLE
        } else {
            updateToolbarPosition(syncLayout = true)
            visibility = VISIBLE
            toolbarWindow.visibility = VISIBLE
        }
        onOccupiedScreenBoxesChanged?.invoke()
    }

    fun isShowingOverlay(): Boolean {
        if (!hasRenderableContent()) return false
        val mainShowing = visibility == VISIBLE && isAttachedToWindow
        val readerShowing = readerAttached && readerWindow.visibility == VISIBLE && readerWindow.isAttachedToWindow
        return mainShowing || readerShowing
    }

    fun getOverlayWindowOrigin(): Point2i {
        getLocationOnScreen(screenLocation)
        return Point2i(screenLocation[0], screenLocation[1])
    }

    fun getOccupiedScreenBoxes(): List<PixelBox> {
        if (!isShowingOverlay()) return emptyList()
        if (readerAttached && readerWindow.visibility == VISIBLE) {
            return listOf(fullScreenBounds())
        }
        return buildList {
            if (toolbarAttached && toolbarWindow.visibility == VISIBLE) {
                viewBoxOnScreen(toolbarWindow).takeUnless { it.isEmpty }?.let(::add)
            }
            val frame = currentFrame
            if (frame != null && frame.displayMode == DisplayMode.MANGA_INPLACE) {
                for (item in frame.items) {
                    if (item.region.status == RegionStatus.TYPESET_READY) {
                        val rendered = listOfNotNull(item.patchScreenBox, item.screenTypesetBox)
                            .filterNot { it.isEmpty }
                            .reduceOrNull(PixelBox::union)
                        if (rendered != null) add(rendered)
                    }
                    if (frame.debugEnabled) {
                        listOfNotNull(
                            item.screenSourceBox,
                            item.screenBubbleBounds,
                            item.debugGlyphMaskBoundsInScreen,
                            item.screenTypesetBox
                        ).filterNot { it.isEmpty }.reduceOrNull(PixelBox::union)?.let(::add)
                    }
                }
                if (frame.debugEnabled) {
                    lastDebugHudBox?.takeUnless { it.isEmpty }?.let(::add)
                }
            } else {
                planned.forEach { add(it.box) }
                if (frame?.debugEnabled == true) {
                    for (item in frame.items) {
                        listOfNotNull(
                            item.screenSourceBox,
                            item.screenBubbleBounds,
                            item.debugGlyphMaskBoundsInScreen,
                            item.screenTypesetBox
                        ).filterNot { it.isEmpty }.reduceOrNull(PixelBox::union)?.let(::add)
                    }
                    lastDebugHudBox?.takeUnless { it.isEmpty }?.let(::add)
                }
            }
        }
    }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        if (lastInsets != insets) {
            lastInsets = insets
            updateToolbarPosition(syncLayout = true)
            plannedBounds = null
            requestLayout()
            invalidate()
        }
        return super.onApplyWindowInsets(insets)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        updateToolbarPosition(syncLayout = true)
        if (needsCompatLayout()) {
            ensureCompatLayout()
        }
    }

    override fun onDetachedFromWindow() {
        recycleCachedBitmaps()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val frame = currentFrame
        val legacy = legacyContent
        if (frame == null && legacy == null) return

        val origin = getOverlayWindowOrigin()
        canvas.save()
        canvas.translate(-origin.x.toFloat(), -origin.y.toFloat())
        try {
            if (frame != null) {
                if (frame.debugEnabled && frame.debugPreviewStage == DebugPreviewStage.ERASE_ONLY) {
                    lastDebugHudBox = null
                    drawInPlaceFrame(canvas, frame)
                    return
                }
                when (frame.displayMode) {
                    DisplayMode.MANGA_INPLACE -> drawInPlaceFrame(canvas, frame)
                    DisplayMode.COMPAT_CARD -> {
                        ensureCompatLayout()
                        drawCompatCards(canvas)
                    }
                }
                if (frame.debugEnabled) {
                    drawDebugLayer(canvas, frame, origin)
                } else {
                    lastDebugHudBox = null
                }
            } else if (legacy != null) {
                ensureCompatLayout()
                drawCompatCards(canvas)
                lastDebugHudBox = null
            }
        } finally {
            canvas.restore()
            onOccupiedScreenBoxesChanged?.invoke()
        }
    }

    private fun commitInPlaceFrame(frame: InPlaceRenderFrame) {
        replaceCachedBitmaps(frame)
        currentFrame = frame
        legacyContent = null
        planned = emptyList()
        plannedBounds = null
        lastDebugHudBox = null

        if (frame.debugEnabled) {
            debugControlPinned = true
            debugPinnedFrameId = frame.frameId
        } else if (frame.frameId != debugPinnedFrameId) {
            debugControlPinned = false
            debugPinnedFrameId = -1L
        }

        updateToolbarControls(
            engineLabel = frame.engineLabel,
            displayMode = frame.displayMode,
            debugEnabled = frame.debugEnabled,
            debugStage = frame.debugPreviewStage,
            showModeToggle = true,
            showDebugToggle = frame.debugEnabled || (debugControlPinned && frame.frameId == debugPinnedFrameId)
        )

        if (frame.displayMode == DisplayMode.COMPAT_CARD && width > 0 && height > 0) {
            ensureCompatLayout()
        } else {
            requestLayout()
        }
        invalidate()
    }

    private fun commitLegacyContent(next: LegacyContent) {
        recycleCachedBitmaps()
        currentFrame = null
        legacyContent = next
        planned = emptyList()
        plannedBounds = null
        lastDebugHudBox = null
        debugControlPinned = false
        debugPinnedFrameId = -1L

        updateToolbarControls(
            engineLabel = next.engineLabel,
            displayMode = DisplayMode.COMPAT_CARD,
            debugEnabled = false,
            showModeToggle = false,
            showDebugToggle = false
        )

        if (width > 0 && height > 0) {
            ensureCompatLayout()
        } else {
            requestLayout()
        }
        invalidate()
    }

    private fun replaceCachedBitmaps(frame: InPlaceRenderFrame) {
        val patches = mutableListOf<CachedBitmap>()
        val rois = mutableListOf<CachedBitmap>()
        val masks = mutableListOf<CachedBitmap>()
        try {
            if (frame.displayMode == DisplayMode.MANGA_INPLACE) {
                for (item in frame.items) {
                    val patch = item.patchArgb
                    val patchBox = item.patchScreenBox
                    if (item.region.status == RegionStatus.TYPESET_READY &&
                        patch != null && patchBox != null && !patchBox.isEmpty
                    ) {
                        patches.add(CachedBitmap(patchBox, patch.toAndroidBitmap()))
                    }
                    if (frame.debugEnabled) {
                        val roi = item.debugOriginalRoiArgb
                        val roiBox = item.debugOriginalRoiScreenBox
                        if (roi != null && roiBox != null && !roiBox.isEmpty) {
                            rois.add(CachedBitmap(roiBox, roi.toAndroidBitmap()))
                        }
                        val mask = item.debugGlyphMaskArgb
                        val maskBox = patchBox ?: item.debugGlyphMaskBoundsInScreen
                        if (mask != null && maskBox != null && !maskBox.isEmpty) {
                            masks.add(CachedBitmap(maskBox, mask.toAndroidBitmap()))
                        }
                    }
                }
            }
        } catch (error: Throwable) {
            recycleBitmaps(patches, rois, masks)
            throw error
        }
        recycleCachedBitmaps()
        activePatches = patches
        debugOriginalRoiBitmaps = rois
        debugGlyphMaskBitmaps = masks
    }

    private fun recycleCachedBitmaps() {
        recycleBitmaps(activePatches, debugOriginalRoiBitmaps, debugGlyphMaskBitmaps)
        activePatches = emptyList()
        debugOriginalRoiBitmaps = emptyList()
        debugGlyphMaskBitmaps = emptyList()
    }

    private fun recycleBitmaps(vararg layers: List<CachedBitmap>) {
        for (layer in layers) for (entry in layer) {
            if (!entry.bitmap.isRecycled) entry.bitmap.recycle()
        }
    }

    private fun drawBitmapLayer(canvas: Canvas, layer: List<CachedBitmap>) {
        for ((box, bitmap) in layer) {
            if (bitmap.isRecycled) continue
            patchDstRect.set(box.left, box.top, box.right, box.bottom)
            canvas.drawBitmap(bitmap, null, patchDstRect, patchPaint)
        }
    }

    private fun drawInPlaceFrame(canvas: Canvas, frame: InPlaceRenderFrame) {
        val stage = if (frame.debugEnabled) frame.debugPreviewStage else DebugPreviewStage.FINAL_TYPESET
        val layer = when (stage) {
            DebugPreviewStage.ORIGINAL_ROI -> debugOriginalRoiBitmaps
            DebugPreviewStage.GLYPH_MASK -> debugGlyphMaskBitmaps
            DebugPreviewStage.ERASE_ONLY, DebugPreviewStage.FINAL_TYPESET -> activePatches
        }
        drawBitmapLayer(canvas, layer)
        if (stage == DebugPreviewStage.ERASE_ONLY) {
            drawDebugOpaqueControlPatch(canvas)
        }
        if (stage != DebugPreviewStage.FINAL_TYPESET) return

        // 上层：气泡内直接排版中文（零卡片框、零阴影；高方差底色自动启用轻量反色描边）
        inPlaceTextPaint.clearShadowLayer()
        inPlaceTextPaint.textAlign = Paint.Align.LEFT
        for (item in frame.items) {
            if (item.region.status != RegionStatus.TYPESET_READY || item.lines.isEmpty()) continue
            inPlaceTextPaint.textSize = item.fontSizePx
            val strokeColor = item.textStrokeColor
            val strokeWidth = item.textStrokeWidthPx
            val clipBox = item.screenBubbleBounds?.takeUnless { it.isEmpty }
            if (clipBox != null) {
                canvas.save()
                canvas.clipRect(
                    (clipBox.left - 2).toFloat(),
                    (clipBox.top - 2).toFloat(),
                    (clipBox.right + 2).toFloat(),
                    (clipBox.bottom + 2).toFloat()
                )
            }
            for (line in item.lines) {
                if (strokeColor != null && strokeWidth > 0f) {
                    inPlaceTextPaint.style = Paint.Style.STROKE
                    inPlaceTextPaint.strokeWidth = strokeWidth
                    inPlaceTextPaint.strokeJoin = Paint.Join.ROUND
                    inPlaceTextPaint.color = strokeColor
                    canvas.drawText(line.text, line.xInScreen, line.baselineYInScreen, inPlaceTextPaint)
                }
                inPlaceTextPaint.style = Paint.Style.FILL
                inPlaceTextPaint.color = item.textColor
                canvas.drawText(line.text, line.xInScreen, line.baselineYInScreen, inPlaceTextPaint)
            }
            if (clipBox != null) {
                canvas.restore()
            }
        }
    }

    /**
     * 调试「仅擦字」对照用：通过与补丁完全相同的 drawBitmap(..., patchPaint) 渲染管线在左上安全角绘制一小块
     * 100% 不透明对照块（0xFFFF00FF），用于真机独立核验窗口/View/合成器本身是否存在全局 Alpha 透底。
     */
    private fun drawDebugOpaqueControlPatch(canvas: Canvas) {
        val control = debugOpaqueControlBitmap?.takeUnless { it.isRecycled } ?: run {
            Bitmap.createBitmap(intArrayOf(0xFFFF00FF.toInt(), 0xFFFF00FF.toInt(), 0xFFFF00FF.toInt(), 0xFFFF00FF.toInt()), 2, 2, Bitmap.Config.ARGB_8888)
                .also { debugOpaqueControlBitmap = it }
        }
        val safe = safeScreenBounds(fullScreenBounds())
        val size = dp(14)
        val left = safe.left + dp(8)
        val top = safe.top + dp(8)
        patchDstRect.set(left, top, left + size, top + size)
        canvas.drawBitmap(control, null, patchDstRect, patchPaint)
    }

    private fun drawCompatCards(canvas: Canvas) {
        for (layout in planned) {
            drawCompatBlock(canvas, layout)
        }
    }

    private fun drawCompatBlock(canvas: Canvas, layout: PlannedBlockLayout) {
        val box = layout.box
        val left = box.left.toFloat()
        val top = box.top.toFloat()
        val right = box.right.toFloat()
        val bottom = box.bottom.toFloat()
        val radius = minOf(6f * density, box.width / 4f, box.height / 4f)
        cardFillPaint.color = layout.backgroundColor
        canvas.drawRoundRect(left, top, right, bottom, radius, radius, cardFillPaint)
        canvas.save()
        canvas.clipRect(left, top, right, bottom)
        val step = lineHeight(layout.fontSizePx)
        cardTextPaint.color = layout.textColor
        cardTextPaint.textAlign = Paint.Align.LEFT
        val textTop = if (layout.overflowed) {
            top + layout.paddingPx
        } else {
            top + (box.height - step * layout.lines.size) / 2f
        }
        val baseline = textTop - cardTextPaint.fontMetrics.top
        layout.lines.forEachIndexed { index, line ->
            canvas.drawText(line, left + layout.paddingPx, baseline + index * step, cardTextPaint)
        }
        if (layout.overflowed) drawFullTextBadge(canvas, box)
        canvas.restore()
    }

    private fun drawFullTextBadge(canvas: Canvas, box: PixelBox) {
        val height = minOf(OverlayLayoutPlanner.overflowFooterHeightPx(density), box.height).toFloat()
        val inset = minOf(dp(3).toFloat(), height / 5f, box.width / 6f)
        cardTextPaint.textSize = maxOf(OverlayLayoutPlanner.MIN_READABLE_DP * density, OverlayLayoutPlanner.MIN_READABLE_DP)
        cardTextPaint.textAlign = Paint.Align.CENTER
        cardTextPaint.color = Color.WHITE
        val label = if (cardTextPaint.measureText("全文 ↗") + 4 * inset <= box.width) "全文 ↗" else "↗"
        val right = box.right - inset
        val left = maxOf(box.left + inset, right - cardTextPaint.measureText(label) - 2 * inset)
        val top = box.bottom - height + inset
        val bottom = box.bottom - inset
        cardFillPaint.color = 0xFF183A77.toInt()
        canvas.drawRoundRect(left, top, right, bottom, height / 3f, height / 3f, cardFillPaint)
        val baseline = (top + bottom - cardTextPaint.ascent() - cardTextPaint.descent()) / 2f
        canvas.drawText(label, (left + right) / 2f, baseline, cardTextPaint)
    }

    private fun drawColumnOrder(canvas: Canvas, boxes: List<PixelBox>) {
        val d = density
        for (i in 1 until boxes.size) {
            val from = boxes[i - 1]
            val to = boxes[i]
            if (from.isEmpty || to.isEmpty) continue
            val x = from.centerX.toFloat()
            val y = from.centerY.toFloat()
            val dx = to.centerX - x
            val dy = to.centerY - y
            val distance = hypot(dx, dy)
            if (distance < 1f) continue
            val head = minOf(5f * d, distance * 0.32f)
            val hx = head * dx / distance
            val hy = head * dy / distance
            val tipX = x + dx
            val tipY = y + dy
            canvas.drawLine(x, y, tipX, tipY, debugOrderStroke)
            canvas.drawLine(tipX, tipY, tipX - hx - hy * 0.6f, tipY - hy + hx * 0.6f, debugOrderStroke)
            canvas.drawLine(tipX, tipY, tipX - hx + hy * 0.6f, tipY - hy - hx * 0.6f, debugOrderStroke)
        }
        val fm = debugHudTextPaint.fontMetrics
        boxes.forEachIndexed { index, box ->
            if (box.isEmpty) return@forEachIndexed
            val label = "#${index + 1}"
            val halfWidth = debugHudTextPaint.measureText(label) / 2f + 2f * d
            val left = box.centerX - halfWidth
            val top = box.top.toFloat()
            canvas.drawRoundRect(
                left, top, box.centerX + halfWidth, top + fm.descent - fm.ascent + 2f * d,
                3f * d, 3f * d, debugHudBgPaint
            )
            canvas.drawText(label, left + 2f * d, top + d - fm.ascent, debugHudTextPaint)
        }
    }

    private fun drawDebugLayer(canvas: Canvas, frame: InPlaceRenderFrame, origin: Point2i) {
        val d = density
        debugCyanStroke.strokeWidth = 1.6f * d
        debugOrderStroke.strokeWidth = 1.6f * d
        debugGreenStroke.strokeWidth = 1.8f * d
        debugMagentaStroke.strokeWidth = 1.2f * d
        debugYellowStroke.strokeWidth = 1.6f * d
        debugYellowStroke.pathEffect = DashPathEffect(floatArrayOf(6f * d, 3f * d), 0f)
        debugHudTextPaint.textSize = 10f * d

        var typesetCount = 0
        var fallbackCount = 0

        for (item in frame.items) {
            if (item.region.status == RegionStatus.TYPESET_READY) typesetCount++ else fallbackCount++

            // 字形遮罩范围
            val glyphBox = (item.debugGlyphMaskBoundsInScreen ?: item.patchScreenBox)?.takeUnless { it.isEmpty }
            if (glyphBox != null) {
                canvas.drawRect(
                    glyphBox.left.toFloat(),
                    glyphBox.top.toFloat(),
                    glyphBox.right.toFloat(),
                    glyphBox.bottom.toFloat(),
                    debugMagentaStroke
                )
            }

            // 青色 OCR 原始映射多边形
            val poly = item.screenSourcePolygon
            if (poly.size >= 3) {
                debugPath.reset()
                debugPath.moveTo(poly[0].x.toFloat(), poly[0].y.toFloat())
                for (i in 1 until poly.size) {
                    debugPath.lineTo(poly[i].x.toFloat(), poly[i].y.toFloat())
                }
                debugPath.close()
                canvas.drawPath(debugPath, debugCyanStroke)
            } else if (!item.screenSourceBox.isEmpty) {
                val b = item.screenSourceBox
                canvas.drawRect(
                    b.left.toFloat(),
                    b.top.toFloat(),
                    b.right.toFloat(),
                    b.bottom.toFloat(),
                    debugCyanStroke
                )
            }

            // 绿色气泡内部区域框
            val bubble = item.screenBubbleBounds?.takeUnless { it.isEmpty }
            if (bubble != null) {
                canvas.drawRect(
                    bubble.left.toFloat(),
                    bubble.top.toFloat(),
                    bubble.right.toFloat(),
                    bubble.bottom.toFloat(),
                    debugGreenStroke
                )
            }

            // 黄色最终中文排版范围
            val typeset = item.screenTypesetBox?.takeUnless { it.isEmpty }
            if (typeset != null) {
                canvas.drawRect(
                    typeset.left.toFloat(),
                    typeset.top.toFloat(),
                    typeset.right.toFloat(),
                    typeset.bottom.toFloat(),
                    debugYellowStroke
                )
            }

            drawColumnOrder(canvas, item.screenColumnBoxesInOrder)

            // 仅显示区域 ID 与状态短码（严禁显示任何正文或密钥）
            val anchor = item.screenSourceBox
            if (!anchor.isEmpty) {
                val tag = "${item.region.regionId}[${debugStatusCode(item.region.status)}]"
                val tagPadH = 3f * d
                val tagPadV = 1.5f * d
                val fm = debugHudTextPaint.fontMetrics
                val tagW = debugHudTextPaint.measureText(tag) + 2f * tagPadH
                val tagH = (fm.bottom - fm.top) + 2f * tagPadV
                val tagLeft = anchor.left.toFloat()
                val tagTop = (anchor.top - tagH - 1f * d).coerceAtLeast(0f)
                canvas.drawRoundRect(
                    tagLeft,
                    tagTop,
                    tagLeft + tagW,
                    tagTop + tagH,
                    3f * d,
                    3f * d,
                    debugHudBgPaint
                )
                canvas.drawText(tag, tagLeft + tagPadH, tagTop + tagPadV - fm.top, debugHudTextPaint)
            }
        }

        // 顶部小 HUD：仅显示 frameId / 区域数 / captureSize / scale / crop（严禁正文或密钥）
        val meta = frame.meta
        val line1 = "${frame.debugPreviewStage.displayName} · F#${frame.frameId} · 区域:${frame.items.size}(嵌:$typesetCount/保:$fallbackCount) · Cap:${meta.captureWidth}x${meta.captureHeight}"
        val line2 = String.format(
            Locale.US,
            "Scale:%.3f,%.3f · Crop:%d,%d · Win:%d,%d",
            meta.scaleX,
            meta.scaleY,
            meta.cropLeft,
            meta.cropTop,
            origin.x,
            origin.y
        )
        val safe = safeScreenBounds(fullScreenBounds())
        val toolbarBox = if (toolbarAttached && toolbarWindow.visibility == VISIBLE) {
            viewBoxOnScreen(toolbarWindow)
        } else {
            PixelBox(0, 0, 0, 0)
        }
        val hudPadH = 8f * d
        val hudPadV = 5f * d
        val fm = debugHudTextPaint.fontMetrics
        val lineH = fm.bottom - fm.top
        val contentW = maxOf(debugHudTextPaint.measureText(line1), debugHudTextPaint.measureText(line2))
        val hudW = minOf(contentW + 2f * hudPadH, (safe.width - dp(12)).coerceAtLeast(dp(120)).toFloat())
        val hudH = lineH * 2f + 2f * d + 2f * hudPadV
        val hudLeft = (safe.centerX - hudW / 2f).coerceIn(
            (safe.left + dp(6)).toFloat(),
            (safe.right - hudW - dp(6)).coerceAtLeast((safe.left + dp(6)).toFloat())
        )
        val hudTop = if (!toolbarBox.isEmpty) {
            (toolbarBox.bottom + dp(6)).toFloat()
        } else {
            (safe.top + dp(52)).toFloat()
        }
        val hudRight = hudLeft + hudW
        val hudBottom = hudTop + hudH

        canvas.save()
        canvas.drawRoundRect(hudLeft, hudTop, hudRight, hudBottom, 8f * d, 8f * d, debugHudBgPaint)
        canvas.clipRect(hudLeft, hudTop, hudRight, hudBottom)
        canvas.drawText(line1, hudLeft + hudPadH, hudTop + hudPadV - fm.top, debugHudTextPaint)
        canvas.drawText(line2, hudLeft + hudPadH, hudTop + hudPadV + lineH + 2f * d - fm.top, debugHudTextPaint)
        canvas.restore()

        lastDebugHudBox = PixelBox(
            hudLeft.roundToInt(),
            hudTop.roundToInt(),
            ceil(hudRight).toInt(),
            ceil(hudBottom).toInt()
        )
    }

    private fun debugStatusCode(status: RegionStatus): String = when (status) {
        RegionStatus.TYPESET_READY -> "OK"
        RegionStatus.FALLBACK_UNRELIABLE_BUBBLE -> "BBL"
        RegionStatus.FALLBACK_UNRELIABLE_TEXT -> "TXT"
        RegionStatus.FALLBACK_COMPLEX_BG -> "BG"
        RegionStatus.FALLBACK_TEXT_OVERFLOW -> "OVF"
        RegionStatus.FALLBACK_TRANSLATION_FAILED -> "ERR"
        RegionStatus.FILTERED_NON_BODY -> "FLT"
    }

    private fun needsCompatLayout(): Boolean {
        val frame = currentFrame
        if (frame != null) return frame.displayMode == DisplayMode.COMPAT_CARD
        return legacyContent != null
    }

    private fun ensureCompatLayout() {
        val inputs = compatLayoutInputs()
        if (inputs.isEmpty()) {
            planned = emptyList()
            plannedBounds = null
            return
        }
        val full = fullScreenBounds()
        val safe = safeScreenBounds(full)
        val toolbarBox = if (toolbarAttached && toolbarWindow.visibility == VISIBLE) {
            viewBoxOnScreen(toolbarWindow)
        } else {
            PixelBox(0, 0, 0, 0)
        }
        val barBottom = if (!toolbarBox.isEmpty) toolbarBox.bottom else safe.top + dp(46)
        val textTop = (barBottom + dp(6)).coerceIn(safe.top, safe.bottom)
        val layoutBounds = PixelBox(safe.left, textTop, safe.right, safe.bottom)
        if (layoutBounds == plannedBounds && density == plannedDensity && planned.isNotEmpty()) return
        plannedBounds = layoutBounds
        plannedDensity = density
        planned = OverlayLayoutPlanner.plan(
            blocks = inputs,
            safeBounds = layoutBounds,
            density = density,
            measureWidth = { line, size ->
                cardTextPaint.textSize = size
                cardTextPaint.measureText(line)
            },
            lineHeight = ::lineHeight
        ).sortedBy { it.overflowed }
    }

    private fun compatLayoutInputs(): List<LayoutBlockInput> {
        val frame = currentFrame
        if (frame != null) {
            if (frame.compatBlocks.isNotEmpty()) {
                return frame.compatBlocks.filter { it.translatedText.isNotBlank() }.map { block ->
                    LayoutBlockInput(
                        id = block.id,
                        originalText = block.originalText,
                        translatedText = block.translatedText,
                        anchorBox = PixelBox.fromAndroidRect(block.boundingBox),
                        backgroundColor = block.backgroundColor,
                        textColor = block.textColor
                    )
                }
            }
            return frame.items.mapIndexedNotNull { index, item ->
                val text = item.region.translatedText
                if (text.isBlank()) return@mapIndexedNotNull null
                LayoutBlockInput(
                    id = index,
                    originalText = item.region.mergedSourceText.ifBlank { item.region.rawOcrText },
                    translatedText = text,
                    anchorBox = item.screenSourceBox,
                    backgroundColor = item.region.estimatedBgColor,
                    textColor = item.region.estimatedTextColor
                )
            }
        }
        return legacyContent?.blocks.orEmpty()
    }

    private fun updateToolbarControls(
        engineLabel: String,
        displayMode: DisplayMode,
        debugEnabled: Boolean,
        showModeToggle: Boolean,
        showDebugToggle: Boolean,
        debugStage: DebugPreviewStage = DebugPreviewStage.FINAL_TYPESET
    ) {
        val safeWidth = safeScreenBounds(fullScreenBounds()).width.coerceAtLeast(dp(300))
        val reservedForButtons = dp(if (debugEnabled) 272 else if (showDebugToggle) 248 else 204)
        engineBadge.maxWidth = (safeWidth - reservedForButtons).coerceIn(dp(24), dp(128))
        engineBadge.text = engineLabel.ifBlank { "屏幕译文" }

        modeToggleButton.visibility = if (showModeToggle) VISIBLE else GONE
        if (showModeToggle) {
            if (displayMode == DisplayMode.MANGA_INPLACE) {
                modeToggleButton.text = "嵌字"
                modeToggleButton.contentDescription = "当前漫画原位嵌字模式，点击切换为兼容悬浮卡片"
                modeToggleButton.setTextColor(Color.WHITE)
                modeToggleButton.background = ripplePill(0xFF2563EB.toInt())
            } else {
                modeToggleButton.text = "卡片"
                modeToggleButton.contentDescription = "当前兼容悬浮卡片模式，点击切换为漫画原位嵌字"
                modeToggleButton.setTextColor(0xFFFEF3C7.toInt())
                modeToggleButton.background = ripplePill(0xFFB45309.toInt())
            }
        }

        stageCycleButton.visibility = if (debugEnabled) VISIBLE else GONE
        stageCycleButton.text = "层:${debugStage.displayName}"
        debugToggleButton.visibility = if (showDebugToggle) VISIBLE else GONE
        if (showDebugToggle) {
            debugToggleButton.text = "调试"
            debugToggleButton.contentDescription = if (debugEnabled) {
                "坐标调试对照已开启，点击关闭"
            } else {
                "坐标调试对照已暂停，点击开启"
            }
            debugToggleButton.setTextColor(if (debugEnabled) 0xFFECFEFF.toInt() else 0xFFCBD5E1.toInt())
            debugToggleButton.background = ripplePill(
                if (debugEnabled) 0xFF0E7490.toInt() else 0xFF334155.toInt()
            )
        }
    }

    private fun updateToolbarPosition(syncLayout: Boolean) {
        val safe = safeScreenBounds(fullScreenBounds())
        val nextY = safe.top + dp(6)
        if (toolbarParams.y == nextY) return
        toolbarParams.y = nextY
        if (syncLayout && toolbarAttached && toolbarWindow.isAttachedToWindow) {
            windowManager?.let { wm ->
                runCatching { wm.updateViewLayout(toolbarWindow, toolbarParams) }
            }
        }
    }

    private fun openReader() {
        if (!hasRenderableContent()) return
        val externalOpener = onOpenFullTextReader
        if (externalOpener != null) {
            val snapshot = buildFullTextReaderSnapshot() ?: return
            visibility = GONE
            toolbarWindow.visibility = GONE
            onOccupiedScreenBoxesChanged?.invoke()
            externalOpener(snapshot)
            return
        }
        val wm = windowManager ?: return
        if (readerAttached) return
        populateReaderCards()
        applyReaderSafePadding()
        val readerParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            alpha = 1f
            windowAnimations = 0
            applyCutoutMode(this)
        }
        readerWindow.visibility = VISIBLE
        wm.addView(readerWindow, readerParams)
        readerAttached = true
        visibility = GONE
        toolbarWindow.visibility = GONE
        readerScroll.scrollTo(0, 0)
        onOccupiedScreenBoxesChanged?.invoke()
    }

    fun buildFullTextReaderSnapshot(): FullTextReaderSnapshot? {
        val (contentVersion, geometryVersion) = versionProvider?.invoke() ?: (0L to 0L)
        val timing = diagnosticsSummaryProvider?.invoke().orEmpty()
        val frame = currentFrame
        if (frame != null) {
            val engineName = frame.engineLabel.ifBlank { "屏幕译文" }
            val pageStats = buildPageStatsHeader(frame, engineName)
            val cards = frame.items.map { item ->
                val region = item.region
                FullTextReaderCard(
                    badgeText = buildString {
                        append("${region.regionId} · ${region.status.label}")
                        if (region.status != RegionStatus.FILTERED_NON_BODY) {
                            if (region.translationFromCache) {
                                append(" · 命中缓存")
                            } else if (region.translatedText.isNotBlank()) {
                                append(" · 实时翻译")
                            }
                        }
                        if (region.reOcrAttempted) {
                            append(if (region.reOcrImproved) " · 二次 OCR 已改善" else " · 二次 OCR 未改善")
                        }
                    },
                    badgeBgColor = statusBadgeBgColor(region.status),
                    badgeTextColor = statusBadgeTextColor(region.status),
                    rawOcrText = region.rawOcrText,
                    mergedSourceText = region.mergedSourceText,
                    translatedText = if (region.status == RegionStatus.FILTERED_NON_BODY) {
                        "（已过滤非正文，未发送翻译）"
                    } else {
                        region.translatedText
                    },
                    engineLabel = engineName,
                    fallbackReason = region.fallbackReason,
                    diagnosticsDetail = formatRegionDiagnostics(item),
                    columns = region.columnTextsInOrder,
                    sentToTranslatorText = region.sentToTranslatorText,
                    rawTranslatedText = region.rawTranslatedText,
                    fromCache = if (region.status == RegionStatus.FILTERED_NON_BODY) null else region.translationFromCache
                )
            }
            return FullTextReaderSnapshot(
                contentVersion = contentVersion,
                geometryVersion = geometryVersion,
                frameId = frame.frameId,
                engineLabel = engineName,
                pageStatsHeader = pageStats,
                timingSummary = timing,
                cards = cards
            )
        }
        val legacy = legacyContent ?: return null
        val engineName = legacy.engineLabel.ifBlank { "屏幕译文" }
        val cards = legacy.blocks.mapIndexed { index, block ->
            FullTextReaderCard(
                badgeText = "#${index + 1} · 兼容悬浮卡片",
                badgeBgColor = 0xFF1E3A5F.toInt(),
                badgeTextColor = 0xFFBFDBFE.toInt(),
                rawOcrText = block.originalText,
                mergedSourceText = block.originalText,
                translatedText = block.translatedText,
                engineLabel = engineName
            )
        }
        return FullTextReaderSnapshot(
            contentVersion = contentVersion,
            geometryVersion = geometryVersion,
            frameId = 0L,
            engineLabel = engineName,
            pageStatsHeader = "本次实际引擎：$engineName · 共 ${legacy.blocks.size} 处区域",
            timingSummary = timing,
            cards = cards
        )
    }

    private fun buildPageStatsHeader(frame: InPlaceRenderFrame, engineName: String): String {
        val totalCandidates = frame.items.size
        val recognizedCount = frame.items.count { it.region.mergedSourceText.isNotBlank() || it.region.rawOcrText.isNotBlank() }
        val filteredCount = frame.items.count { it.region.status == RegionStatus.FILTERED_NON_BODY }
        val translatedCount = TranslationContentFilter.countTranslatedSuccess(frame.items.map { it.region })
        val typesetCount = frame.items.count { it.region.status == RegionStatus.TYPESET_READY }
        val keptOriginalCount = (totalCandidates - filteredCount - typesetCount).coerceAtLeast(0)
        val bgProtectedCount = frame.items.count { it.region.status == RegionStatus.FALLBACK_COMPLEX_BG }
        val unreliableCount = frame.items.count { it.region.status == RegionStatus.FALLBACK_UNRELIABLE_BUBBLE }
        val unreliableTextCount = frame.items.count { it.region.status == RegionStatus.FALLBACK_UNRELIABLE_TEXT }
        val overflowCount = frame.items.count { it.region.status == RegionStatus.FALLBACK_TEXT_OVERFLOW }
        val failedCount = frame.items.count { it.region.status == RegionStatus.FALLBACK_TRANSLATION_FAILED }
        val rawSummary = rawOcrSummaryProvider?.invoke()?.takeIf { it.isNotBlank() }
        return buildString {
            append("本次实际引擎：$engineName\n")
            append("全页统计：检测候选 $totalCandidates · OCR 有结果 $recognizedCount · 过滤未送译 $filteredCount · 已翻译 $translatedCount · 已提交嵌字 $typesetCount · 保留原文 $keptOriginalCount\n")
            append("保留细分：背景保护 $bgProtectedCount · 边界不可靠 $unreliableCount · 文本质量 $unreliableTextCount · 空间不足 $overflowCount · 翻译失败 $failedCount")
            if (rawSummary != null) {
                append("\n$rawSummary")
            }
        }
    }

    private fun closeReader() {
        val wm = windowManager
        if (wm != null) {
            detachReaderWindow(wm)
        } else {
            readerAttached = false
        }
        readerCards.removeAllViews()
        val nextFrame = pendingFrame
        val nextLegacy = pendingLegacyContent
        pendingFrame = null
        pendingLegacyContent = null
        when {
            nextFrame != null -> commitInPlaceFrame(nextFrame)
            nextLegacy != null -> commitLegacyContent(nextLegacy)
        }
        setVisibleForCapture(true)
    }

    private fun detachReaderWindow(wm: WindowManager) {
        if (!readerAttached) return
        readerAttached = false
        readerWindow.visibility = GONE
        runCatching { wm.removeViewImmediate(readerWindow) }
    }

    private fun populateReaderCards() {
        readerCards.removeAllViews()
        val frame = currentFrame
        if (frame != null) {
            val engineName = frame.engineLabel.ifBlank { "屏幕译文" }
            val pageStats = buildPageStatsHeader(frame, engineName)
            readerMetaHeader.text = readerHeader(pageStats)
            frame.items.forEach { item ->
                val region = item.region
                val diagText = formatRegionDiagnostics(item)
                val card = buildComparisonCard(
                    badgeText = buildString {
                        append("${region.regionId} · ${region.status.label}")
                        if (region.translationFromCache) {
                            append(" · 命中缓存")
                        } else if (region.translatedText.isNotBlank()) {
                            append(" · 实时翻译")
                        }
                        if (region.reOcrAttempted) {
                            append(if (region.reOcrImproved) " · 二次 OCR 已改善" else " · 二次 OCR 未改善")
                        }
                    },
                    badgeBgColor = statusBadgeBgColor(region.status),
                    badgeTextColor = statusBadgeTextColor(region.status),
                    fallbackReason = region.fallbackReason,
                    diagnosticsDetail = diagText,
                    columns = region.columnTextsInOrder,
                    rawOcrText = region.rawOcrText,
                    mergedSourceText = region.mergedSourceText,
                    sentToTranslatorText = region.sentToTranslatorText,
                    rawTranslatedText = region.rawTranslatedText,
                    fromCache = region.translationFromCache,
                    translatedText = region.translatedText,
                    engineLabel = engineName
                )
                readerCards.addView(card, cardLayoutParams())
            }
            return
        }
        val legacy = legacyContent ?: return
        val engineName = legacy.engineLabel.ifBlank { "屏幕译文" }
        readerMetaHeader.text = readerHeader("本次实际引擎：$engineName · 共 ${legacy.blocks.size} 处区域")
        legacy.blocks.forEachIndexed { index, block ->
            val card = buildComparisonCard(
                badgeText = "#${index + 1} · 兼容悬浮卡片",
                badgeBgColor = 0xFF1E3A5F.toInt(),
                badgeTextColor = 0xFFBFDBFE.toInt(),
                rawOcrText = block.originalText,
                mergedSourceText = block.originalText,
                translatedText = block.translatedText,
                engineLabel = engineName
            )
            readerCards.addView(card, cardLayoutParams())
        }
    }

    private fun readerHeader(summary: String): String {
        val timing = diagnosticsSummaryProvider?.invoke()
        return if (timing.isNullOrBlank()) summary else "$summary\n$timing"
    }

    private fun formatRegionDiagnostics(item: InPlaceRenderItem): String {
        val r = item.region
        val d = r.diagnostics
        val src = r.sourceBoundsInFrame
        val glyphText = d?.glyphMaskBounds?.let { b ->
            "[${b.left},${b.top},${b.right},${b.bottom}] (${d.glyphMaskPixelCount}px)"
        } ?: "无"
        val typesetArea = d?.typesetAreaBounds?.let { b ->
            "[${b.left},${b.top},${b.right},${b.bottom}] (${b.width}x${b.height})"
        } ?: "无"
        val bgStats = if (d != null && d.validBgSampleCount > 0) {
            String.format(
                Locale.US,
                "采样 %dpx · 主色占比 %.1f%% · 亮度 %.1f · 方差 %.1f",
                d.validBgSampleCount,
                d.dominantColorRatio * 100f,
                d.bgLuminance,
                d.bgVariance
            )
        } else {
            "无有效背景采样"
        }
        val fontText = if (d != null) {
            String.format(Locale.US, "最小 %.1fpx · 最终 %.1fpx", d.minFontSizePx, d.finalFontSizePx)
        } else {
            String.format(Locale.US, "最终 %.1fpx", item.fontSizePx)
        }
        return buildString {
            append("原始坐标：[${src.left},${src.top},${src.right},${src.bottom}] (${src.width}x${src.height})\n")
            append("背景类型：${r.backgroundKind.name} · $bgStats\n")
            append("保护/判定：${d?.protectionReason?.ifBlank { "无" } ?: "无"}\n")
            append("字形遮罩：$glyphText · 可排版区：$typesetArea\n")
            append("字号：$fontText\n")
            append("结果说明：${d?.outcomeDetail?.ifBlank { r.status.label } ?: r.status.label}")
            d?.filterCategory?.takeIf { it.isNotBlank() }?.let {
                append("\n过滤分类：$it")
            }
            d?.boundaryEvidence?.takeIf { it.isNotBlank() }?.let {
                append("\n边界证据：$it")
            }
            d?.cropReason?.takeIf { it.isNotBlank() }?.let {
                append("\n裁剪原因：$it")
            }
            if (d != null && d.perLineAvailableWidthsPx.isNotEmpty()) {
                append("\n逐行可用宽(px)：${d.perLineAvailableWidthsPx.joinToString(",")}")
            }
            if (d != null && d.rawRecognizerLineCount > 0) {
                append("\n原始识别行数：${d.rawRecognizerLineCount}")
            }
            d?.mergeDecisionNote?.takeIf { it.isNotBlank() }?.let {
                append("\n分组判定：$it")
            }
            val inkRatio = d?.unrecognizedInkRatio?.takeIf { it > 0f } ?: r.unrecognizedInkRatio
            if (inkRatio > 0f) {
                append(String.format(Locale.US, "\n未识墨迹占比：%.1f%%", inkRatio * 100f))
            }
            d?.tracePipelineSummary?.takeIf { it.isNotBlank() }?.let {
                append("\n链路追踪：$it")
            }
        }
    }

    private fun buildComparisonCard(
        badgeText: String,
        badgeBgColor: Int,
        badgeTextColor: Int,
        rawOcrText: String,
        mergedSourceText: String,
        translatedText: String,
        engineLabel: String,
        fallbackReason: String? = null,
        diagnosticsDetail: String? = null,
        columns: List<String> = emptyList(),
        sentToTranslatorText: String = "",
        rawTranslatedText: String = "",
        fromCache: Boolean? = null
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(10), dp(12), dp(12))
        background = rounded(0xFF1E293B.toInt(), 12, strokeColor = 0x26FFFFFF)

        // 区域 ID + 处理状态徽章
        addView(
            TextView(context).apply {
                text = badgeText
                textSize = 11.5f
                setTextColor(badgeTextColor)
                setPadding(dp(8), dp(3), dp(8), dp(3))
                background = rounded(badgeBgColor, 8)
            },
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
        )

        if (!fallbackReason.isNullOrBlank()) {
            addSectionText(this, "保留原因", fallbackReason, 13f, 0xFFFDE68A.toInt(), 0xFF94A3B8.toInt())
        }
        if (!diagnosticsDetail.isNullOrBlank()) {
            addSectionText(this, "区域诊断详情", diagnosticsDetail, 11.5f, 0xFFBAE6FD.toInt(), 0xFF94A3B8.toInt())
        }
        if (columns.size > 1) {
            val ordered = columns.mapIndexed { index, text -> "#${index + 1} $text" }.joinToString("\n")
            addSectionText(this, "逐列 OCR（阅读顺序）", ordered, 13f, 0xFFCBD5E1.toInt(), 0xFF94A3B8.toInt())
        }
        addSectionText(this, "OCR 原文", rawOcrText.ifBlank { "（空）" }, 13f, 0xFFCBD5E1.toInt(), 0xFF94A3B8.toInt())
        val input = sentToTranslatorText.ifBlank { mergedSourceText }
        addSectionText(this, "实际送译输入", input.ifBlank { "（空）" }, 13.5f, 0xFFE2E8F0.toInt(), 0xFF94A3B8.toInt())
        if (rawTranslatedText.isNotBlank()) {
            addSectionText(this, "引擎原始输出", rawTranslatedText, 13.5f, 0xFFE2E8F0.toInt(), 0xFF94A3B8.toInt())
        }
        addSectionText(this, "最终译文", translatedText.ifBlank { "（未返回译文）" }, 16f, Color.WHITE, 0xFF93C5FD.toInt())

        val engineInfo = when (fromCache) {
            true -> "本次实际引擎：$engineLabel · 命中缓存"
            false -> "本次实际引擎：$engineLabel · 实时请求"
            null -> "本次实际引擎：$engineLabel"
        }
        addSectionText(this, "缓存/引擎", engineInfo, 11f, 0xFFCBD5E1.toInt(), 0xFF94A3B8.toInt())
    }

    private fun addSectionText(
        parent: LinearLayout,
        label: String,
        value: String,
        valueSizeSp: Float,
        valueColor: Int,
        labelColor: Int
    ) {
        parent.addView(
            TextView(context).apply {
                text = label
                textSize = 11f
                setTextColor(labelColor)
                setPadding(0, dp(8), 0, dp(2))
            },
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        )
        parent.addView(
            TextView(context).apply {
                text = value
                textSize = valueSizeSp
                setTextColor(valueColor)
                setLineSpacing(dp(2).toFloat(), 1f)
            },
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        )
    }

    private fun statusBadgeBgColor(status: RegionStatus): Int = when (status) {
        RegionStatus.TYPESET_READY -> 0xFF064E3B.toInt()
        RegionStatus.FALLBACK_TRANSLATION_FAILED -> 0xFF7F1D1D.toInt()
        RegionStatus.FILTERED_NON_BODY -> 0xFF334155.toInt()
        RegionStatus.FALLBACK_UNRELIABLE_BUBBLE,
        RegionStatus.FALLBACK_UNRELIABLE_TEXT,
        RegionStatus.FALLBACK_COMPLEX_BG,
        RegionStatus.FALLBACK_TEXT_OVERFLOW -> 0xFF78350F.toInt()
    }

    private fun statusBadgeTextColor(status: RegionStatus): Int = when (status) {
        RegionStatus.TYPESET_READY -> 0xFFA7F3D0.toInt()
        RegionStatus.FALLBACK_TRANSLATION_FAILED -> 0xFFFECACA.toInt()
        RegionStatus.FILTERED_NON_BODY -> 0xFFCBD5E1.toInt()
        RegionStatus.FALLBACK_UNRELIABLE_BUBBLE,
        RegionStatus.FALLBACK_UNRELIABLE_TEXT,
        RegionStatus.FALLBACK_COMPLEX_BG,
        RegionStatus.FALLBACK_TEXT_OVERFLOW -> 0xFFFDE68A.toInt()
    }

    private fun applyReaderSafePadding() {
        val full = fullScreenBounds()
        val safe = safeScreenBounds(full)
        readerWindow.setPadding(
            (safe.left - full.left).coerceAtLeast(0),
            (safe.top - full.top).coerceAtLeast(0),
            (full.right - safe.right).coerceAtLeast(0),
            (full.bottom - safe.bottom).coerceAtLeast(0)
        )
    }

    private fun hasRenderableContent(): Boolean = currentFrame != null || legacyContent != null

    private fun dismissOverlay() {
        clearBlocks()
        onDismiss()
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
    private fun safeScreenBounds(bounds: PixelBox): PixelBox {
        val full = fullScreenBounds()
        val insets = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager?.currentWindowMetrics?.windowInsets ?: rootWindowInsets
        } else {
            rootWindowInsets ?: lastInsets
        }
        val safe = if (insets == null) {
            full
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val system = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            PixelBox(
                full.left + system.left,
                full.top + system.top,
                full.right - system.right,
                full.bottom - system.bottom
            )
        } else {
            val cutout = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) insets.displayCutout else null
            PixelBox(
                full.left + maxOf(insets.stableInsetLeft, cutout?.safeInsetLeft ?: 0),
                full.top + maxOf(insets.stableInsetTop, cutout?.safeInsetTop ?: 0),
                full.right - maxOf(insets.stableInsetRight, cutout?.safeInsetRight ?: 0),
                full.bottom - maxOf(insets.stableInsetBottom, cutout?.safeInsetBottom ?: 0)
            )
        }
        return safe.intersect(bounds) ?: safe
    }

    private fun viewBoxOnScreen(view: View): PixelBox {
        if (!view.isAttachedToWindow || view.width <= 0 || view.height <= 0) {
            return PixelBox(0, 0, 0, 0)
        }
        view.getLocationOnScreen(screenLocation)
        val x = screenLocation[0]
        val y = screenLocation[1]
        return PixelBox(x, y, x + view.width, y + view.height)
    }

    private fun lineHeight(size: Float): Float {
        cardTextPaint.textSize = size
        val metrics = cardTextPaint.fontMetrics
        return ceil(maxOf(metrics.bottom - metrics.top, 1.25f * size))
    }

    private fun compactToolbarButton(label: String, action: () -> Unit): TextView = TextView(context).apply {
        text = label
        textSize = 12f
        setTextColor(0xFFDCE7FF.toInt())
        gravity = Gravity.CENTER
        isSingleLine = true
        isClickable = true
        isFocusable = true
        minHeight = dp(34)
        setPadding(dp(8), dp(4), dp(8), dp(4))
        background = ripplePill(0x28FFFFFF)
        setOnClickListener { action() }
    }

    private fun toolbarButtonLayoutParams() =
        LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(4)
        }

    private fun modalActionButton(label: String, action: () -> Unit) = Button(context).apply {
        text = label
        textSize = 13.5f
        isAllCaps = false
        setTextColor(0xFFE2EEFF.toInt())
        minHeight = dp(44)
        minimumHeight = dp(44)
        background = ripplePill(0xFF1E293B.toInt(), radiusDp = 10)
        setOnClickListener { action() }
    }

    private fun cardLayoutParams() =
        LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        }

    private fun applyCutoutMode(params: WindowManager.LayoutParams) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            params.setFitInsetsTypes(0)
            params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    private fun ripplePill(fillColor: Int, radiusDp: Int = 14): RippleDrawable =
        RippleDrawable(
            ColorStateList.valueOf(0x45FFFFFF),
            rounded(fillColor, radiusDp),
            rounded(Color.WHITE, radiusDp)
        )

    private fun dp(value: Int): Int = (value * density).roundToInt()

    private fun rounded(color: Int, radiusDp: Int, strokeColor: Int = Color.TRANSPARENT) =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != Color.TRANSPARENT) {
                setStroke(maxOf(1, dp(1)), strokeColor)
            }
        }
}
