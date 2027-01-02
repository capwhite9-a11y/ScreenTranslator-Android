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
import android.hardware.input.InputManager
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
import android.widget.Toast
import com.screentrans.app.capture.FrameCoordinateMapper
import com.screentrans.app.inpaint.BubbleTypesetter
import com.screentrans.app.model.DebugPreviewStage
import com.screentrans.app.model.DisplayMode
import com.screentrans.app.model.InPlaceRenderFrame
import com.screentrans.app.model.InPlaceRenderItem
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.Point2i
import com.screentrans.app.model.RegionStatus
import com.screentrans.app.model.TranslatedOverlayBlock
import com.screentrans.app.translator.TranslationContentFilter
import java.util.IdentityHashMap
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 三窗口协同覆盖层（零阻断漫画阅读交互）：
 * 1. 主渲染层（本 View 自身）：全屏透传（FLAG_NOT_TOUCHABLE），单次 onDraw 以同一窗口原点原子绘制局部修复补丁、中文原位嵌字与同帧调试图层；
 * 2. 顶部选项栏窗口：新译文默认隐藏，双击悬浮球切换显隐，展开时自动避让嵌字与旁注，仅选项栏本身消费点击；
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

    private sealed class SliceRenderSpec(val windowBox: PixelBox) {
        class InPlaceItem(
            windowBox: PixelBox,
            val item: InPlaceRenderItem,
            val patch: CachedBitmap?,
            val maskClip: Path?
        ) : SliceRenderSpec(windowBox)

        class CompatCard(
            windowBox: PixelBox,
            val layout: PlannedBlockLayout
        ) : SliceRenderSpec(windowBox)
    }

    private inner class BubbleSliceView(context: Context) : View(context) {
        var spec: SliceRenderSpec? = null

        init {
            alpha = 1f
            setBackgroundColor(Color.TRANSPARENT)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = GONE
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val current = spec ?: return
            // A delayed WindowManager relocation can report the previous screen position
            // even after a draw at the new size. This surface always owns the local pixels
            // of its current spec. Never translate them with a previous window's origin.
            val box = current.windowBox
            canvas.save()
            canvas.translate(-box.left.toFloat(), -box.top.toFloat())
            try {
                when (current) {
                    is SliceRenderSpec.InPlaceItem -> drawSingleInPlaceItem(canvas, current)
                    is SliceRenderSpec.CompatCard -> drawCompatBlock(canvas, current.layout)
                }
            } finally {
                canvas.restore()
            }
        }
    }

    private class BubbleSliceHost(
        val view: BubbleSliceView,
        val params: WindowManager.LayoutParams,
        var attached: Boolean = false,
        var identity: SliceIdentity? = null
    )

    private fun SliceRenderSpec.identity(): SliceIdentity? {
        val region = (this as? SliceRenderSpec.InPlaceItem)?.item?.region ?: return null
        return SliceIdentity(region.frameId, region.regionId, windowBox)
    }

    internal var onOccupiedScreenBoxesChanged: (() -> Unit)? = null
    var onRegionSelectRequest: (() -> Unit)? = null

    private val density: Float get() = resources.displayMetrics.density
    private val screenLocation = IntArray(2)
    private var windowManager: WindowManager? = null
    private var mainWindowParams: WindowManager.LayoutParams? = null
    private var mainAttached = false
    private val toolbarController = OverlayToolbarVisibilityController()
    private var toolbarAttached = false
    private var pendingToolbarBox: PixelBox? = null
    private var readerAttached = false
    private var lastInsets: WindowInsets? = null
    private val bubbleSlicePool = mutableListOf<BubbleSliceHost>()
    private val streamingWindows = StreamingBubbleWindows<CachedBitmap>(MAX_TIGHT_SLICE_WINDOWS)

    private var currentFrame: InPlaceRenderFrame? = null
    private var pendingFrame: InPlaceRenderFrame? = null
    private var legacyContent: LegacyContent? = null
    private var pendingLegacyContent: LegacyContent? = null
    private var activePatches: List<CachedBitmap> = emptyList()
    private var activePatchesByItemIndex: Map<Int, CachedBitmap> = emptyMap()
    private var textMaskClips: Map<InPlaceRenderItem, Path> = emptyMap()
    private var debugOriginalRoiBitmaps: List<CachedBitmap> = emptyList()
    private var debugGlyphMaskBitmaps: List<CachedBitmap> = emptyList()

    private var planned: List<PlannedBlockLayout> = emptyList()
    private var plannedBounds: PixelBox? = null
    private var plannedDensity = 0f
    private var lastDebugHudBox: PixelBox? = null

    private var debugControlPinned = false
    private var debugPinnedFrameId = -1L
    private var debugOpaqueControlBitmap: Bitmap? = null
    private var fullEngineLabel = ""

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
        isFakeBoldText = true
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
        setOnClickListener {
            val detail = fullEngineLabel.ifBlank { text?.toString().orEmpty() }
            if (detail.isNotBlank()) {
                Toast.makeText(context, "当前引擎：$detail", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * 一键暂隐译层：保留顶部迷你控制条，立刻隐藏所有译文窗口（含 Android 12+ 紧贴气泡窗），
     * 解决手指恰好落在大尺寸气泡内起滑时的系统遮挡问题，再点「译文」零耗时恢复。
     */
    private val peekToggleButton = compactToolbarButton("原图") {
        togglePeekHidden()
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

    private val regionSelectBtn = compactToolbarButton("框选") {
        onRegionSelectRequest?.invoke()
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
        addView(peekToggleButton, toolbarButtonLayoutParams())
        addView(modeToggleButton, toolbarButtonLayoutParams())
        addView(debugToggleButton, toolbarButtonLayoutParams())
        addView(stageCycleButton, toolbarButtonLayoutParams())
        addView(fullTextButton, toolbarButtonLayoutParams())
        addView(regionSelectBtn, toolbarButtonLayoutParams())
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
        // With tight bubble windows the main view can be GONE during a rotation.
        toolbarWindow.setOnApplyWindowInsetsListener { view, insets ->
            updateToolbarPosition(syncLayout = true)
            view.onApplyWindowInsets(insets)
        }
        toolbarWindow.viewTreeObserver.addOnPreDrawListener {
            pendingToolbarBox = null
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
        mainWindowParams = mainParams
        mainAttached = true
        windowManager = wm
        try {
            updateToolbarPosition(syncLayout = false)
            wm.addView(toolbarWindow, toolbarParams)
            toolbarAttached = true
        } catch (error: RuntimeException) {
            mainAttached = false
            mainWindowParams = null
            windowManager = null
            runCatching { wm.removeViewImmediate(this) }
            throw error
        }
    }

    fun detachFromWindow(wm: WindowManager) {
        clearBlocks()
        detachAllSliceWindows(wm)
        detachReaderWindow(wm)
        if (toolbarAttached) {
            toolbarAttached = false
            runCatching { wm.removeViewImmediate(toolbarWindow) }
        }
        if (mainAttached) {
            mainAttached = false
            runCatching { wm.removeViewImmediate(this) }
        }
        mainWindowParams = null
        windowManager = null
        lastInsets = null
    }

    /**
     * 调用方已在主线程检查任务版本。已有稳定译层时保持其可见，避免在原有窗口上重复擦字。
     * 临时窗口与整页复用同一窗口池，每次仅安装新到达的一项，最终提交前不开放全文阅读。
     */
    internal fun appendStreamingBubble(frame: InPlaceRenderFrame): Boolean {
        val wm = windowManager ?: return false
        if (!mainAttached || readerAttached || hasRenderableContent()) return false
        val installed = try {
            streamingWindows.append(frame, fullScreenBounds()) { index, item, box ->
                val clip = buildTextMaskClip(item, FrameCoordinateMapper(frame.meta))
                if (clip?.isEmpty == true) return@append null
                val patch = CachedBitmap(requireNotNull(item.patchScreenBox), requireNotNull(item.patchArgb).toAndroidBitmap())
                val spec = SliceRenderSpec.InPlaceItem(box, item, patch, clip)
                if (installSliceWindow(wm, index, spec)) patch else {
                    patch.bitmap.recycle()
                    null
                }
            }
        } catch (_: RuntimeException) {
            // 屏幕或窗口权限变化时保留原图，正常的整页提交仍可继续。
            false
        }
        if (installed) onOccupiedScreenBoxesChanged?.invoke()
        return installed
    }

    internal fun rollbackStreamingBubbles() {
        if (!streamingWindows.active) return
        releaseStreamingWindows()
        onOccupiedScreenBoxesChanged?.invoke()
    }

    private fun releaseStreamingWindows() {
        if (!streamingWindows.active) return
        hideAllSliceWindows(clearSpecs = true)
        streamingWindows.clear { it.bitmap.recycle() }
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
        releaseStreamingWindows()
        hideAllSliceWindows(clearSpecs = true)
        bubbleSlicePool.forEach { it.identity = null }
        toolbarController.onCleared()
        hideToolbarWindow()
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
        fullEngineLabel = ""
        engineBadge.text = ""
        updatePeekToggleUi()
        stageCycleButton.visibility = GONE
        recycleCachedBitmaps()
        onOccupiedScreenBoxesChanged?.invoke()
        invalidate()
    }

    fun setVisibleForCapture(visible: Boolean) {
        // 纯净截图是下一次任务的边界，不可在截图结束后恢复旧任务的临时项。
        if (!visible) releaseStreamingWindows()
        if (streamingWindows.active) return
        val hasContent = hasRenderableContent()
        if (toolbarController.shouldShowToolbar(visible, hasContent, readerAttached)) {
            updatePeekToggleUi()
            toolbarWindow.visibility = VISIBLE
            updateToolbarPosition(syncLayout = true)
        } else {
            hideToolbarWindow()
        }
        if (!visible || !hasContent) {
            visibility = GONE
            hideAllSliceWindows(clearSpecs = false)
            if (readerAttached) readerWindow.visibility = GONE
            onOccupiedScreenBoxesChanged?.invoke()
            return
        }
        if (readerAttached) {
            visibility = GONE
            hideAllSliceWindows(clearSpecs = false)
            readerWindow.visibility = VISIBLE
        } else {
            // 选项栏位置确定后再排版，主窗口和独立气泡窗口使用同一份卡片坐标。
            if (needsCompatLayout()) ensureCompatLayout()
            if (toolbarController.peekHidden) {
                visibility = GONE
                hideAllSliceWindows(clearSpecs = false)
            } else if (shouldUseTightSliceWindows() && syncTightSliceWindows()) {
                visibility = GONE
            } else {
                hideAllSliceWindows(clearSpecs = false)
                syncMainWindowAlphaForTouchPassThrough()
                visibility = VISIBLE
            }
            invalidate()
        }
        onOccupiedScreenBoxesChanged?.invoke()
    }

    /**
     * 切换顶部选项栏显示/隐藏。
     * @return true=切换为显示，false=切换为隐藏，null=当前无译文或正处于全文阅读器状态无法切换
     */
    fun toggleToolbarVisibility(): Boolean? {
        val visible = toolbarController.toggleToolbar(hasRenderableContent(), readerAttached) ?: return null
        if (needsCompatLayout()) plannedBounds = null
        // 同步重排、刷新窗口并通知快速翻页排除区变化。
        setVisibleForCapture(true)
        return visible
    }

    fun isToolbarVisible(): Boolean =
        toolbarAttached && toolbarWindow.visibility == VISIBLE && toolbarWindow.isAttachedToWindow

    private fun hideToolbarWindow() {
        toolbarWindow.visibility = GONE
        pendingToolbarBox = null
    }

    private fun togglePeekHidden() {
        val hasContent = hasRenderableContent()
        if (!hasContent) return
        toolbarController.togglePeekHidden(hasContent)
        setVisibleForCapture(true)
    }

    private fun updatePeekToggleUi() {
        if (toolbarController.peekHidden) {
            peekToggleButton.text = "译文"
            peekToggleButton.contentDescription = "已暂隐译层以查看原图或直接翻页，点击恢复译文"
            peekToggleButton.setTextColor(Color.WHITE)
            peekToggleButton.background = ripplePill(0xFF0F766E.toInt())
        } else {
            peekToggleButton.text = "原图"
            peekToggleButton.contentDescription = "暂隐译层查看原图或在大气泡内直接滑动翻页"
            peekToggleButton.setTextColor(0xFFE2E8F0.toInt())
            peekToggleButton.background = ripplePill(0xFF334155.toInt())
        }
    }

    fun isShowingOverlay(): Boolean {
        // addView 完成到首帧绘制之间也必须立刻排除气泡区域，防止误判翻页。
        if (streamingWindows.active) return true
        if (!hasRenderableContent()) return false
        val mainShowing = visibility == VISIBLE && isAttachedToWindow
        // addView has accepted a visible slice before the first traversal sets
        // isAttachedToWindow. Keep the page listener alive across that gap.
        val sliceShowing = bubbleSlicePool.any { it.attached && it.view.visibility == VISIBLE && it.view.spec != null }
        val readerShowing = readerAttached && readerWindow.visibility == VISIBLE && readerWindow.isAttachedToWindow
        return mainShowing || sliceShowing || isToolbarVisible() || readerShowing
    }

    fun getOverlayWindowOrigin(): Point2i {
        getLocationOnScreen(screenLocation)
        return Point2i(screenLocation[0], screenLocation[1])
    }

    // WindowManager commits the move asynchronously. Exclude the target immediately,
    // then use the actual screen coordinates from the toolbar's next pre-draw.
    private fun toolbarBoxOnScreen(): PixelBox = pendingToolbarBox ?: viewBoxOnScreen(toolbarWindow)

    /**
     * 仅返回自有 UI 控件（控制条、调试 HUD），不包含漫画气泡译文框。
     * 用于纯净截图后的内容过滤，避免二次点击翻译时把已恢复显示的旧译文气泡误过滤为自有浮层。
     */
    fun getChromeScreenBoxes(): List<PixelBox> {
        if (!isShowingOverlay()) return emptyList()
        if (readerAttached && readerWindow.visibility == VISIBLE) {
            return listOf(fullScreenBounds())
        }
        return buildList {
            if (toolbarAttached && toolbarWindow.visibility == VISIBLE) {
                toolbarBoxOnScreen().takeUnless { it.isEmpty }?.let(::add)
            }
            if (currentFrame?.debugEnabled == true) {
                lastDebugHudBox?.takeUnless { it.isEmpty }?.let(::add)
            }
        }
    }

    fun getOccupiedScreenBoxes(): List<PixelBox> {
        if (streamingWindows.active) return streamingWindows.occupiedBoxes()
        if (!isShowingOverlay()) return emptyList()
        if (readerAttached && readerWindow.visibility == VISIBLE) {
            return listOf(fullScreenBounds())
        }
        return buildList {
            if (toolbarAttached && toolbarWindow.visibility == VISIBLE) {
                toolbarBoxOnScreen().takeUnless { it.isEmpty }?.let(::add)
            }
            val frame = currentFrame
            if (frame != null && frame.displayMode == DisplayMode.MANGA_INPLACE) {
                for (item in frame.items) {
                    if (item.region.status.drawsTextIn(frame.displayMode)) {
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
                frame?.items?.forEach { item ->
                    if (item.region.status == RegionStatus.SFX_CAPTION) item.screenTypesetBox?.let(::add)
                }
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
        releaseStreamingWindows()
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
                        frame.items.forEach { if (it.region.status == RegionStatus.SFX_CAPTION) drawSingleInPlaceText(canvas, it) }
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
        releaseStreamingWindows()
        currentFrame = frame
        legacyContent = null
        planned = emptyList()
        plannedBounds = null
        lastDebugHudBox = null
        toolbarController.onInPlaceFrameCommitted(frame.frameId)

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

        if (frame.displayMode != DisplayMode.COMPAT_CARD || width <= 0 || height <= 0) {
            requestLayout()
        }
        invalidate()
    }

    private fun commitLegacyContent(next: LegacyContent) {
        releaseStreamingWindows()
        recycleCachedBitmaps()
        toolbarController.onLegacyContentCommitted()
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

        if (width <= 0 || height <= 0) {
            requestLayout()
        }
        invalidate()
    }

    private fun replaceCachedBitmaps(frame: InPlaceRenderFrame) {
        val patches = mutableListOf<CachedBitmap>()
        val patchesByIndex = mutableMapOf<Int, CachedBitmap>()
        val clips = IdentityHashMap<InPlaceRenderItem, Path>()
        val mapper = FrameCoordinateMapper(frame.meta)
        val rois = mutableListOf<CachedBitmap>()
        val masks = mutableListOf<CachedBitmap>()
        try {
            if (frame.displayMode == DisplayMode.MANGA_INPLACE) {
                frame.items.forEachIndexed { index, item ->
                    val patch = item.patchArgb
                    val patchBox = item.patchScreenBox
                    if (item.region.status == RegionStatus.TYPESET_READY &&
                        patch != null && patchBox != null && !patchBox.isEmpty
                    ) {
                        val cached = CachedBitmap(patchBox, patch.toAndroidBitmap())
                        patches.add(cached)
                        patchesByIndex[index] = cached
                        buildTextMaskClip(item, mapper)?.let { clips[item] = it }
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
        activePatchesByItemIndex = patchesByIndex
        textMaskClips = clips
        debugOriginalRoiBitmaps = rois
        debugGlyphMaskBitmaps = masks
    }

    private fun recycleCachedBitmaps() {
        recycleBitmaps(activePatches, debugOriginalRoiBitmaps, debugGlyphMaskBitmaps)
        activePatches = emptyList()
        activePatchesByItemIndex = emptyMap()
        textMaskClips = emptyMap()
        debugOriginalRoiBitmaps = emptyList()
        debugGlyphMaskBitmaps = emptyList()
        debugOpaqueControlBitmap?.takeUnless { it.isRecycled }?.recycle()
        debugOpaqueControlBitmap = null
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
        for (item in frame.items) {
            drawSingleInPlaceText(canvas, item)
        }
    }

    private fun drawSingleInPlaceItem(canvas: Canvas, spec: SliceRenderSpec.InPlaceItem) {
        val patch = spec.patch
        if (patch != null && !patch.bitmap.isRecycled) {
            patchDstRect.set(patch.box.left, patch.box.top, patch.box.right, patch.box.bottom)
            canvas.drawBitmap(patch.bitmap, null, patchDstRect, patchPaint)
        }
        drawSingleInPlaceText(canvas, spec.item, spec.maskClip)
    }

    // 字体的实际墨迹和反色描边可能伸出测量框。每帧只为排版框附近建立一次裁剪路径，
    // 保留遮罩内部的孔洞和分镜线，连续完整行合成一个矩形。
    private fun buildTextMaskClip(item: InPlaceRenderItem, mapper: FrameCoordinateMapper): Path? {
        val mask = item.region.bubbleMask ?: return null
        val bounds = item.region.typesetBoundsInFrame ?: return null
        val margin = ceil(minOf(bounds.width, bounds.height) * 0.2f).toInt().coerceAtLeast(1)
        val box = bounds.expand(margin, margin).intersect(mask.bounds) ?: return null
        val path = Path()
        fun addRun(left: Int, top: Int, right: Int, bottom: Int) {
            val (l, t) = mapper.rawFramePointToScreen(left.toFloat(), top.toFloat())
            val (r, b) = mapper.rawFramePointToScreen(right.toFloat(), bottom.toFloat())
            path.addRect(l, t, r, b, Path.Direction.CW)
        }
        var fullStart = box.top
        for (y in box.top until box.bottom) {
            var x = box.left
            while (x < box.right && mask.isInside(x, y)) x++
            if (x == box.right) continue
            if (fullStart < y) addRun(box.left, fullStart, box.right, y)
            fullStart = y + 1
            if (x > box.left) addRun(box.left, y, x, y + 1)
            while (x < box.right) {
                while (x < box.right && !mask.isInside(x, y)) x++
                val start = x
                while (x < box.right && mask.isInside(x, y)) x++
                if (x > start) addRun(start, y, x, y + 1)
            }
        }
        if (fullStart < box.bottom) addRun(box.left, fullStart, box.right, box.bottom)
        return path
    }

    private fun drawSingleInPlaceText(
        canvas: Canvas,
        item: InPlaceRenderItem,
        maskClip: Path? = textMaskClips[item]
    ) {
        if (item.lines.isEmpty() || (item.region.status != RegionStatus.TYPESET_READY &&
                !item.region.status.isTextOnly)) return
        inPlaceTextPaint.clearShadowLayer()
        inPlaceTextPaint.textSize = item.fontSizePx
        val metrics = if (item.lines.any { it.isVertical }) inPlaceTextPaint.fontMetrics else null
        val strokeColor = item.textStrokeColor
        val strokeWidth = item.textStrokeWidthPx
        val clipBox = (if (item.region.status.isTextOnly) {
            item.screenTypesetBox
        } else item.screenBubbleBounds)?.takeUnless { it.isEmpty }
        if (maskClip != null) {
            canvas.save()
            canvas.clipPath(maskClip)
        } else if (clipBox != null) {
            canvas.save()
            canvas.clipRect(
                (clipBox.left - 2).toFloat(),
                (clipBox.top - 2).toFloat(),
                (clipBox.right + 2).toFloat(),
                (clipBox.bottom + 2).toFloat()
            )
        }
        for (line in item.lines) {
            val glyphs = if (line.isVertical) BubbleTypesetter.graphemes(line.text) else null
            inPlaceTextPaint.textAlign = if (line.isVertical) Paint.Align.CENTER else Paint.Align.LEFT
            // CENTER 由 Paint 按每个字形的实际宽度对齐，不能再减去半个 measureText。
            val centerX = line.xInScreen + line.widthPx * 0.5f
            val firstBaseline = if (line.isVertical && metrics != null) {
                BubbleTypesetter.centeredVerticalBaseline(
                    line.baselineYInScreen, line.charStepPx, metrics.ascent, metrics.descent
                )
            } else line.baselineYInScreen
            fun drawLine() {
                if (glyphs == null) {
                    canvas.drawText(line.text, line.xInScreen, firstBaseline, inPlaceTextPaint)
                    return
                }
                glyphs.forEachIndexed { index, glyph ->
                    val baseline = firstBaseline + index * line.charStepPx
                    canvas.drawText(glyph, centerX, baseline, inPlaceTextPaint)
                }
            }
            if (strokeColor != null && strokeWidth > 0f) {
                inPlaceTextPaint.style = Paint.Style.STROKE
                inPlaceTextPaint.strokeWidth = strokeWidth
                inPlaceTextPaint.strokeJoin = Paint.Join.ROUND
                inPlaceTextPaint.color = strokeColor
                drawLine()
            }
            inPlaceTextPaint.style = Paint.Style.FILL
            inPlaceTextPaint.color = item.textColor
            drawLine()
        }
        if (maskClip != null || clipBox != null) {
            canvas.restore()
        }
    }

    /**
     * Android 12+ (API 31+) 对 alpha > 0.80 的全屏 TYPE_APPLICATION_OVERLAY 会触发 Untrusted Touch 拦截，
     * 导致底层阅读器完全无法滑动/翻页。正常模式下将每个气泡拆分为紧贴气泡边界的独立不透明窗口（alpha=1.0），
     * 既保证原位擦字 100% 不透底，又让气泡外绝大多数画面的滑动与点击彻底无阻穿透。
     */
    private fun shouldUseTightSliceWindows(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            windowManager != null &&
            currentFrame?.debugEnabled != true

    private fun buildTightSliceSpecs(): List<SliceRenderSpec> {
        val screen = fullScreenBounds()
        val frame = currentFrame
        val specs = mutableListOf<SliceRenderSpec>()
        if (frame != null) {
            frame.items.forEachIndexed { index, item ->
                if (!item.region.status.drawsTextIn(frame.displayMode)) return@forEachIndexed
                val patch = activePatchesByItemIndex[index]
                if (patch == null && item.lines.isEmpty()) return@forEachIndexed
                val windowBox = item.sliceBounds(patch?.box, screen) ?: return@forEachIndexed
                specs.add(SliceRenderSpec.InPlaceItem(windowBox, item, patch, textMaskClips[item]))
            }
        }
        if (needsCompatLayout()) {
            return specs + planned.mapNotNull { layout ->
                val windowBox = layout.box.expand(2, 2).intersect(screen) ?: return@mapNotNull null
                if (windowBox.isEmpty) null else SliceRenderSpec.CompatCard(windowBox, layout)
            }
        }
        return specs
    }

    private fun syncTightSliceWindows(): Boolean {
        val wm = windowManager ?: return false
        val specs = buildTightSliceSpecs()
        if (specs.size > MAX_TIGHT_SLICE_WINDOWS) return false
        val order = stableSliceOrder(bubbleSlicePool.map { it.identity }, specs.map { it.identity() })
        for (i in specs.indices) {
            if (!installSliceWindow(wm, i, specs[order[i]])) {
                hideAllSliceWindows(clearSpecs = true)
                return false
            }
        }
        for (i in specs.size until bubbleSlicePool.size) {
            val host = bubbleSlicePool[i]
            host.view.spec = null
            host.view.visibility = GONE
        }
        return true
    }

    private fun installSliceWindow(wm: WindowManager, i: Int, spec: SliceRenderSpec): Boolean {
        val box = spec.windowBox
        val host = if (i < bubbleSlicePool.size) {
            bubbleSlicePool[i]
        } else {
            val params = WindowManager.LayoutParams(
                box.width,
                box.height,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                // These are absolute screen coordinates, including on RTL devices.
                gravity = Gravity.TOP or Gravity.LEFT
                x = box.left
                y = box.top
                alpha = 1f
                windowAnimations = 0
                applyCutoutMode(this)
            }
            BubbleSliceHost(BubbleSliceView(context), params).also(bubbleSlicePool::add)
        }
        val changed = host.params.x != box.left || host.params.y != box.top ||
            host.params.width != box.width || host.params.height != box.height
        host.params.x = box.left
        host.params.y = box.top
        host.params.width = box.width
        host.params.height = box.height
        host.params.alpha = 1f
        host.view.spec = spec
        host.view.visibility = VISIBLE
        try {
            if (!host.attached) {
                wm.addView(host.view, host.params)
                host.attached = true
            } else if (changed || host.identity == null) {
                wm.updateViewLayout(host.view, host.params)
            }
            host.identity = spec.identity()
        } catch (_: RuntimeException) {
            host.identity = null
            host.view.spec = null
            host.view.visibility = GONE
            return false
        }
        host.view.invalidate()
        return true
    }

    private fun hideAllSliceWindows(clearSpecs: Boolean) {
        for (host in bubbleSlicePool) {
            if (clearSpecs) host.view.spec = null
            host.view.visibility = GONE
        }
    }

    private fun detachAllSliceWindows(wm: WindowManager) {
        for (host in bubbleSlicePool) {
            host.view.spec = null
            host.view.visibility = GONE
            if (host.attached) {
                host.attached = false
                runCatching { wm.removeViewImmediate(host.view) }
            }
        }
        bubbleSlicePool.clear()
    }

    private fun syncMainWindowAlphaForTouchPassThrough() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !mainAttached) return
        val wm = windowManager ?: return
        val params = mainWindowParams ?: return
        val frame = currentFrame
        val keepFullOpaque = frame?.debugEnabled == true && frame.debugPreviewStage == DebugPreviewStage.ERASE_ONLY
        val targetAlpha = if (keepFullOpaque) {
            1f
        } else {
            val maxAllowed = runCatching {
                context.getSystemService(InputManager::class.java)?.maximumObscuringOpacityForTouch
            }.getOrNull()?.takeIf { it in 0.1f..1f } ?: 0.8f
            minOf(1f, maxAllowed)
        }
        if (params.alpha != targetAlpha) {
            params.alpha = targetAlpha
            runCatching { wm.updateViewLayout(this, params) }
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
            if (item.region.status.drawsTextIn(DisplayMode.MANGA_INPLACE)) typesetCount++ else fallbackCount++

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
            toolbarBoxOnScreen()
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
        val hudTop = when {
            toolbarBox.isEmpty -> (safe.top + dp(6)).toFloat()
            toolbarBox.centerY <= safe.centerY -> (toolbarBox.bottom + dp(6)).toFloat()
            else -> (safe.top + dp(52)).toFloat()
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
        RegionStatus.SFX_CAPTION -> "SFX"
        RegionStatus.BODY_CAPTION -> "NOTE"
        RegionStatus.OUTLINED_TRANSLATION -> "INK"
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
            toolbarBoxOnScreen()
        } else {
            PixelBox(0, 0, 0, 0)
        }
        val layoutBounds = when {
            toolbarBox.isEmpty -> safe.copy(top = (safe.top + dp(6)).coerceIn(safe.top, safe.bottom))
            toolbarBox.centerY > safe.centerY -> safe.copy(bottom = (toolbarBox.top - dp(6)).coerceIn(safe.top, safe.bottom))
            else -> safe.copy(top = (toolbarBox.bottom + dp(6)).coerceIn(safe.top, safe.bottom))
        }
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
                return frame.compatBlocks.filter {
                    it.translatedText.isNotBlank() &&
                        frame.items.getOrNull(it.id - 1)?.region?.status != RegionStatus.SFX_CAPTION
                }.map { block ->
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
                if (text.isBlank() || item.region.status == RegionStatus.SFX_CAPTION) return@mapIndexedNotNull null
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
        val safeWidth = safeScreenBounds(fullScreenBounds()).width
        val compact = safeWidth < dp(if (debugEnabled) 408 else if (showDebugToggle) 336 else 292)
        val padding = dp(if (compact) 4 else 8)
        for (button in listOf(peekToggleButton, modeToggleButton, debugToggleButton, fullTextButton, regionSelectBtn, closeButton)) {
            button.setPadding(padding, dp(4), padding, dp(4))
        }
        val reservedForButtons = dp(if (debugEnabled) 372 else if (showDebugToggle) 304 else 260) -
            (if (compact) dp(40) else 0)
        fullEngineLabel = engineLabel.ifBlank { "屏幕译文" }
        engineBadge.visibility = if (safeWidth - reservedForButtons >= dp(32)) VISIBLE else GONE
        engineBadge.maxWidth = (safeWidth - reservedForButtons).coerceIn(dp(32), dp(92))
        engineBadge.text = compactEngineBadge(fullEngineLabel)
        updatePeekToggleUi()

        modeToggleButton.visibility = if (showModeToggle) VISIBLE else GONE
        if (showModeToggle) {
            if (displayMode == DisplayMode.MANGA_INPLACE) {
                modeToggleButton.text = "嵌字"
                modeToggleButton.contentDescription = "当前漫画自动嵌字模式，点击切换为兼容悬浮卡片"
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
        stageCycleButton.text = if (compact) "层" else "层:${debugStage.displayName}"
        stageCycleButton.contentDescription = "切换调试层，当前${debugStage.displayName}"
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

    private fun toolbarTextBoxes(landscape: Boolean): List<PixelBox> {
        val frame = currentFrame ?: return emptyList()
        val inPlace = frame.displayMode == DisplayMode.MANGA_INPLACE
        val stage = if (frame.debugEnabled) frame.debugPreviewStage else DebugPreviewStage.FINAL_TYPESET
        if (toolbarController.peekHidden || stage == DebugPreviewStage.ERASE_ONLY ||
            (inPlace && stage != DebugPreviewStage.FINAL_TYPESET)) return emptyList()
        return buildList {
            for (item in frame.items) {
                if (item.lines.isEmpty()) continue
                val caption = item.region.status.isCaption
                if (!item.region.status.drawsTextIn(frame.displayMode)) continue
                val text = item.screenTypesetBox?.takeUnless { it.isEmpty }
                    ?: item.screenBubbleBounds?.takeUnless { it.isEmpty } ?: item.screenSourceBox
                add(text)
                // Preserve the landscape protection for the original effect beside its caption.
                if (caption && landscape && item.screenSourceBox != text) add(item.screenSourceBox)
            }
        }
    }

    private fun updateToolbarPosition(syncLayout: Boolean) {
        if (toolbarWindow.visibility != VISIBLE || !hasRenderableContent()) return
        val full = fullScreenBounds()
        val safe = safeScreenBounds(full)
        if (safe.isEmpty) return
        toolbarWindow.measure(
            MeasureSpec.makeMeasureSpec(safe.width, MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec(safe.height, MeasureSpec.AT_MOST)
        )
        val topMargin = minOf(dp(6), safe.height - toolbarWindow.measuredHeight)
        val target = OverlayToolbarPlacement.chooseBounds(
            safe.copy(top = safe.top + topMargin),
            toolbarWindow.measuredWidth, toolbarWindow.measuredHeight,
            toolbarTextBoxes(safe.width > safe.height)
        )
        // Gravity.TOP | CENTER_HORIZONTAL uses offsets relative to the full window.
        val nextX = target.left - (full.left + (full.width - target.width) / 2)
        val nextY = target.top - full.top
        val nextWidth = if (target.width == safe.width) safe.width else WindowManager.LayoutParams.WRAP_CONTENT
        val oldX = toolbarParams.x
        val oldY = toolbarParams.y
        val oldWidth = toolbarParams.width
        if (oldY == nextY && oldX == nextX && oldWidth == nextWidth) {
            // A WRAP_CONTENT badge can resize in place between two frames.
            if (pendingToolbarBox != null || toolbarWindow.width != target.width || toolbarWindow.height != target.height) {
                pendingToolbarBox = target
            }
            return
        }
        toolbarParams.x = nextX
        toolbarParams.y = nextY
        toolbarParams.width = nextWidth
        if (syncLayout && toolbarAttached) {
            val wm = windowManager ?: return
            try {
                wm.updateViewLayout(toolbarWindow, toolbarParams)
            } catch (_: RuntimeException) {
                toolbarParams.x = oldX
                toolbarParams.y = oldY
                toolbarParams.width = oldWidth
                return
            }
            pendingToolbarBox = target
            onOccupiedScreenBoxesChanged?.invoke()
        }
    }

    private fun openReader() {
        if (!hasRenderableContent()) return
        val externalOpener = onOpenFullTextReader
        if (externalOpener != null) {
            val snapshot = buildFullTextReaderSnapshot() ?: return
            setVisibleForCapture(false)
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
        readerScroll.scrollTo(0, 0)
        setVisibleForCapture(true)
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
                region.toReaderCard(
                    engineLabel = engineName,
                    badgeBgColor = statusBadgeBgColor(region.status),
                    badgeTextColor = statusBadgeTextColor(region.status)
                ) { formatRegionDiagnostics(item) }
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
            pageStatsHeader = "翻译引擎：$engineName · 共 ${legacy.blocks.size} 处区域",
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
        val captionCount = frame.items.count { it.region.status.isCaption }
        val outlineCount = frame.items.count { it.region.status == RegionStatus.OUTLINED_TRANSLATION }
        val placedCount = typesetCount + captionCount + outlineCount
        val unplacedCount = (totalCandidates - filteredCount - placedCount).coerceAtLeast(0)
        val bgProtectedCount = frame.items.count { it.region.status == RegionStatus.FALLBACK_COMPLEX_BG }
        val unreliableCount = frame.items.count { it.region.status == RegionStatus.FALLBACK_UNRELIABLE_BUBBLE }
        val unreliableTextCount = frame.items.count { it.region.status == RegionStatus.FALLBACK_UNRELIABLE_TEXT }
        val overflowCount = frame.items.count { it.region.status == RegionStatus.FALLBACK_TEXT_OVERFLOW }
        val failedCount = frame.items.count { it.region.status == RegionStatus.FALLBACK_TRANSLATION_FAILED }
        val rawSummary = rawOcrSummaryProvider?.invoke()?.takeIf { it.isNotBlank() }
        return buildString {
            append("翻译引擎：$engineName\n")
            append("全页统计：检测候选 $totalCandidates · OCR 有结果 $recognizedCount · 过滤未送译 $filteredCount · 已翻译 $translatedCount · 嵌字模式可显示 $placedCount · 未嵌字 $unplacedCount\n")
            append("原位替换 $typesetCount · 旁注 $captionCount · 描边 $outlineCount\n未嵌字原因：背景保护 $bgProtectedCount · 边界不可靠 $unreliableCount · 文本质量 $unreliableTextCount · 空间不足 $overflowCount · 翻译失败 $failedCount")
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
        val snapshot = buildFullTextReaderSnapshot() ?: return
        readerMetaHeader.text = listOf(snapshot.pageStatsHeader, snapshot.timingSummary)
            .filter { it.isNotBlank() }.joinToString("\n")
        snapshot.cards.forEach { card ->
            readerCards.addView(buildComparisonCard(card), cardLayoutParams())
        }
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
                val label = if (item.lines.firstOrNull()?.isVertical == true) "逐列可用高" else "逐行可用宽"
                append("\n${label}(px)：${d.perLineAvailableWidthsPx.joinToString(",")}")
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

    private fun buildComparisonCard(card: FullTextReaderCard): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(10), dp(12), dp(12))
        background = rounded(0xFF1E293B.toInt(), 12, strokeColor = 0x26FFFFFF)

        // 区域 ID + 处理状态徽章
        addView(
            TextView(context).apply {
                text = card.badgeText
                textSize = 11.5f
                setTextColor(card.badgeTextColor)
                setPadding(dp(8), dp(3), dp(8), dp(3))
                background = rounded(card.badgeBgColor, 8)
            },
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
        )

        card.sections().forEach { section ->
            addSectionText(this, section.label, section.value, section.sizeSp, section.color, section.labelColor)
        }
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
        RegionStatus.OUTLINED_TRANSLATION, RegionStatus.BODY_CAPTION, RegionStatus.SFX_CAPTION, RegionStatus.TYPESET_READY -> 0xFF064E3B.toInt()
        RegionStatus.FALLBACK_TRANSLATION_FAILED -> 0xFF7F1D1D.toInt()
        RegionStatus.FILTERED_NON_BODY -> 0xFF334155.toInt()
        RegionStatus.FALLBACK_UNRELIABLE_BUBBLE,
        RegionStatus.FALLBACK_UNRELIABLE_TEXT,
        RegionStatus.FALLBACK_COMPLEX_BG,
        RegionStatus.FALLBACK_TEXT_OVERFLOW -> 0xFF78350F.toInt()
    }

    private fun statusBadgeTextColor(status: RegionStatus): Int = when (status) {
        RegionStatus.OUTLINED_TRANSLATION, RegionStatus.BODY_CAPTION, RegionStatus.SFX_CAPTION, RegionStatus.TYPESET_READY -> 0xFFA7F3D0.toInt()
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

    private fun compactEngineBadge(rawLabel: String): String {
        val text = rawLabel.trim()
        if (text.isEmpty()) return "译文"
        val prefix = when {
            text.contains("离线") || text.contains("ML Kit", ignoreCase = true) -> "离线"
            text.contains("在线") || text.contains("API", ignoreCase = true) ||
                text.contains("OpenAI", ignoreCase = true) || text.contains("DeepL", ignoreCase = true) -> "在线"
            else -> text.take(4)
        }
        val tag = when {
            text.contains("视觉") -> "·视觉"
            text.contains("缓存") -> "·缓存"
            else -> ""
        }
        return prefix + tag
    }

    companion object {
        // Keep an 18-bubble page on the same opaque slices when the full result takes over.
        private const val MAX_TIGHT_SLICE_WINDOWS = 32
    }
}
