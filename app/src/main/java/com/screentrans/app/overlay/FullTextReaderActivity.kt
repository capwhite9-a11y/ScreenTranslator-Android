package com.screentrans.app.overlay

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup.LayoutParams
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.screentrans.app.R
import com.screentrans.app.translator.GlossaryDraftEntry
import com.screentrans.app.translator.TranslatorRegistry
import kotlin.math.roundToInt

/**
 * 独立 Activity 承载「横排全文」双语对照面板：
 * - 替代原 WindowManager TYPE_APPLICATION_OVERLAY 全屏浮层，可靠接收 Back / Enter / Menu / Home / 最近任务 / 切 App 生命周期；
 * - 仅使用标准 Activity 生命周期（不拦系统导航、不申请全局按键权限）；
 * - 离开阅读器后自动 finish 并触发 [FullTextReaderBridge.notifyLeftApp]，返回阅读器时不自行恢复全文面板。
 */
class FullTextReaderActivity : AppCompatActivity() {

    private var sessionId: Long = 0L
    private var explicitCloseHandled = false
    private var diagnosticsExpanded = false
    private lateinit var activeSnapshot: FullTextReaderSnapshot
    private var activeFilterMode = ReaderFilterMode.ALL
    private lateinit var filterCounts: ReaderFilterCounts
    private val filterChips = mutableMapOf<ReaderFilterMode, Button>()
    private lateinit var diagToggleButton: Button
    private lateinit var draftButton: Button
    private var draftListDialog: AlertDialog? = null
    private var draftEditorDialog: AlertDialog? = null
    private lateinit var metaHeaderView: TextView
    private lateinit var cardsContainerView: LinearLayout
    private val density: Float get() = resources.displayMetrics.density

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sessionId = intent?.getLongExtra(EXTRA_SESSION_ID, 0L) ?: 0L
        val snapshot = FullTextReaderBridge.currentSnapshot(sessionId)
        if (snapshot == null || !FullTextReaderBridge.isSessionActive(sessionId)) {
            explicitCloseHandled = true
            finishWithoutTransition()
            return
        }

        configureWindow()
        activeSnapshot = snapshot
        setContentView(buildRootLayout(snapshot))

        FullTextReaderBridge.attachActivityFinish(sessionId) {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    explicitCloseHandled = true
                    finishWithoutTransition()
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleBackClose()
            }
        })
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 弹窗有独立的焦点窗口，编辑或浏览期间不触发阅读页的回车 / 菜单关闭快捷键。
        if (draftListDialog?.isShowing == true || draftEditorDialog?.isShowing == true) {
            return super.dispatchKeyEvent(event)
        }
        val action = FullTextReaderKeyPolicy.resolveKeyEvent(
            keyCode = event.keyCode,
            action = event.action,
            isEditingTextInput = isEditingTextInput(),
            repeatCount = event.repeatCount
        )
        return when (action) {
            FullTextReaderKeyAction.CLOSE_READER -> {
                handleKeyClose()
                true
            }
            FullTextReaderKeyAction.CONSUME -> true
            FullTextReaderKeyAction.IGNORE -> super.dispatchKeyEvent(event)
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!isChangingConfigurations && !isFinishing && !explicitCloseHandled) {
            handleLeftApp("user_leave_hint")
        }
    }

    override fun onStop() {
        super.onStop()
        if (FullTextReaderBridge.shouldTreatStopAsLeavingApp(
                isChangingConfigurations = isChangingConfigurations,
                isFinishing = isFinishing,
                explicitCloseHandled = explicitCloseHandled
            )
        ) {
            handleLeftApp("activity_stopped")
        }
    }

    override fun onDestroy() {
        draftEditorDialog?.dismiss()
        draftEditorDialog = null
        draftListDialog?.dismiss()
        draftListDialog = null
        FullTextReaderBridge.detachActivityFinish(sessionId)
        if (!isChangingConfigurations && !explicitCloseHandled && FullTextReaderBridge.isSessionActive(sessionId)) {
            explicitCloseHandled = true
            FullTextReaderBridge.notifyLeftApp(sessionId, "activity_destroyed")
        }
        super.onDestroy()
    }

    private fun isEditingTextInput(): Boolean {
        val focused = currentFocus ?: return false
        return focused is EditText && focused.isEnabled
    }

    private fun handleReturnToOverlay() {
        if (explicitCloseHandled) return
        explicitCloseHandled = true
        FullTextReaderBridge.requestReturnToOverlay(sessionId)
        finishWithoutTransition()
    }

    private fun handleDismissOverlay() {
        if (explicitCloseHandled) return
        explicitCloseHandled = true
        FullTextReaderBridge.requestDismissOverlay(sessionId)
        finishWithoutTransition()
    }

    private fun handleBackClose() {
        if (explicitCloseHandled) return
        explicitCloseHandled = true
        FullTextReaderBridge.requestCloseByBackOrKey(sessionId, FullTextReaderCloseAction.SYSTEM_BACK)
        finishWithoutTransition()
    }

    private fun handleKeyClose() {
        if (explicitCloseHandled) return
        explicitCloseHandled = true
        FullTextReaderBridge.requestCloseByBackOrKey(sessionId, FullTextReaderCloseAction.KEY_CLOSE)
        finishWithoutTransition()
    }

    private fun handleLeftApp(reason: String) {
        if (explicitCloseHandled) return
        explicitCloseHandled = true
        FullTextReaderBridge.notifyLeftApp(sessionId, reason)
        finishWithoutTransition()
    }

    @Suppress("DEPRECATION")
    private fun finishWithoutTransition() {
        finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            overridePendingTransition(0, 0)
        }
    }

    @Suppress("DEPRECATION")
    private fun configureWindow() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.setBackgroundDrawable(ColorDrawable(0xFF0F172A.toInt()))
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
        } else {
            overridePendingTransition(0, 0)
        }
    }

    private fun buildRootLayout(snapshot: FullTextReaderSnapshot): LinearLayout {
        filterCounts = countReaderCards(snapshot.cards)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            setBackgroundColor(0xFF0F172A.toInt())
        }

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(4))
            addView(
                modalActionButton("返回原位覆盖") { handleReturnToOverlay() },
                LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(6)
                }
            )
            diagToggleButton = modalActionButton("诊断: 关") {
                diagnosticsExpanded = !diagnosticsExpanded
                renderReaderContent()
            }
            addView(
                diagToggleButton,
                LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(6)
                }
            )
            addView(
                modalActionButton("关闭译文") { handleDismissOverlay() },
                LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            )
        }

        metaHeaderView = TextView(this).apply {
            textSize = 12f
            setTextColor(0xFF94A3B8.toInt())
            setPadding(dp(14), dp(4), dp(14), dp(8))
        }

        cardsContainerView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(20))
        }

        // Keep long diagnostic summaries scrollable with the cards on short landscape screens.
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(metaHeaderView, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            addView(cardsContainerView, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(content, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }

        root.addView(actions, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        root.addView(buildUtilityBar(scroll), LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        root.addView(scroll, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        renderReaderContent()

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            windowInsets
        }
        return root
    }

    private fun buildUtilityBar(scroll: ScrollView): HorizontalScrollView {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(4), dp(4), dp(4))
            showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
            dividerDrawable = GradientDrawable().apply { setSize(dp(6), 1) }
        }
        draftButton = compactButton("") { showGlossaryDraftsDialog() }
        row.addView(draftButton)
        refreshDraftButton()
        for (mode in ReaderFilterMode.entries) {
            val count = when (mode) {
                ReaderFilterMode.ALL -> filterCounts.all
                ReaderFilterMode.BODY_ONLY -> filterCounts.body
                ReaderFilterMode.SFX_ONLY -> filterCounts.sfx
                ReaderFilterMode.PROTECTED_ONLY -> filterCounts.protectedCount
            }
            val chip = compactButton("${mode.label}($count)") {
                if (activeFilterMode != mode) {
                    activeFilterMode = mode
                    renderReaderContent()
                    scroll.scrollTo(0, 0)
                }
            }
            filterChips[mode] = chip
            row.addView(chip)
        }
        row.addView(compactButton("复制译文") { copyVisibleCards(ReaderCopyFormat.TRANSLATIONS_ONLY) })
        row.addView(compactButton("复制双语") { copyVisibleCards(ReaderCopyFormat.BILINGUAL) })
        return HorizontalScrollView(this).apply { addView(row) }
    }

    private fun refreshDraftButton(): List<GlossaryDraftEntry> {
        val drafts = TranslatorRegistry.pendingGlossaryDrafts(this)
        draftButton.isVisible = drafts.isNotEmpty()
        draftButton.text = getString(R.string.reader_glossary_drafts, drafts.size)
        return drafts
    }

    private fun showGlossaryDraftsDialog() {
        var drafts = refreshDraftButton()
        if (drafts.isEmpty() || draftListDialog?.isShowing == true) return

        val builder = MaterialAlertDialogBuilder(this)
        val labels = mutableListOf<String>()
        val adapter = ArrayAdapter(builder.context, android.R.layout.simple_list_item_1, labels)
        val dialog = builder
            .setAdapter(adapter, null)
            .setNeutralButton(R.string.reader_glossary_clear) { _, _ ->
                TranslatorRegistry.clearPendingGlossaryDrafts(this)
                refreshDraftButton()
                Toast.makeText(this, R.string.glossary_draft_cleared_toast, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        fun bindDrafts() {
            dialog.setTitle(getString(R.string.glossary_draft_dialog_title, drafts.size))
            labels.clear()
            drafts.mapTo(labels) { getString(R.string.reader_glossary_row, it.seenCount, it.src, it.dst) }
            adapter.notifyDataSetChanged()
        }
        bindDrafts()
        draftListDialog = dialog
        dialog.setOnDismissListener { if (draftListDialog === it) draftListDialog = null }
        dialog.show()
        // 手动处理点击，保留列表及其滚动位置，便于连续审核。
        dialog.listView.setOnItemClickListener { _, _, position, _ ->
            val entry = drafts.getOrNull(position) ?: return@setOnItemClickListener
            showGlossaryDraftEditor(entry) {
                drafts = refreshDraftButton()
                if (drafts.isEmpty()) dialog.dismiss() else bindDrafts()
            }
        }
    }

    private fun showGlossaryDraftEditor(entry: GlossaryDraftEntry, onChanged: () -> Unit) {
        if (draftEditorDialog?.isShowing == true) return
        val builder = MaterialAlertDialogBuilder(this)
        val fields = LinearLayout(builder.context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        fun addField(label: String, value: String): TextInputEditText {
            val layout = TextInputLayout(builder.context).apply { hint = label }
            val input = TextInputEditText(layout.context).apply {
                setSingleLine()
                setText(value)
            }
            layout.addView(input, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            fields.addView(layout, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            })
            return input
        }
        val dst = addField(getString(R.string.reader_glossary_target), entry.dst)
        val note = addField(getString(R.string.reader_glossary_note), entry.note)
        val dialog = builder
            .setTitle(getString(R.string.reader_glossary_edit_title, entry.src))
            .setView(ScrollView(builder.context).apply { addView(fields) })
            .setPositiveButton(R.string.reader_glossary_accept, null)
            .setNeutralButton(R.string.reader_glossary_ignore) { _, _ ->
                if (TranslatorRegistry.ignoreGlossaryDraft(this, entry.src)) {
                    val message = getString(R.string.glossary_draft_ignored_toast, entry.src)
                    Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                }
                onChanged()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        draftEditorDialog = dialog
        dialog.setOnDismissListener { if (draftEditorDialog === it) draftEditorDialog = null }
        // 校验不通过时保留输入，允许就地修正。
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val line = TranslatorRegistry.acceptAndPersistGlossaryDraft(
                this, entry.src, editedDst = dst.text?.toString(), editedNote = note.text?.toString()
            )
            if (line == null) {
                Toast.makeText(this, R.string.glossary_draft_invalid_toast, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            dialog.dismiss()
            onChanged()
            Toast.makeText(this, R.string.reader_glossary_accepted_toast, Toast.LENGTH_SHORT).show()
        }
    }

    private fun compactButton(label: String, action: () -> Unit) = modalActionButton(label, action).apply {
        textSize = 12.5f
        setSingleLine()
        minWidth = dp(48)
        minimumWidth = dp(48)
        minHeight = dp(38)
        minimumHeight = dp(38)
        setPadding(dp(12), dp(6), dp(12), dp(6))
        background = ripplePill(0xFF164E63.toInt(), radiusDp = 18)
    }

    private fun currentCards() = filterReaderCards(activeSnapshot.cards, activeFilterMode)

    private fun copyVisibleCards(format: ReaderCopyFormat) {
        copyText(formatCardsForCopy(currentCards(), format, activeSnapshot.engineLabel))
    }

    private fun copyText(text: String) {
        val message = if (text.isBlank()) {
            "当前无可复制译文"
        } else {
            try {
                val clipboard = checkNotNull(getSystemService(ClipboardManager::class.java))
                clipboard.setPrimaryClip(ClipData.newPlainText("ScreenTranslator", text))
                "已复制到剪贴板"
            } catch (_: RuntimeException) {
                "复制失败，请重试"
            }
        }
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun renderReaderContent() {
        val snapshot = activeSnapshot
        diagToggleButton.text = if (diagnosticsExpanded) "诊断: 开" else "诊断: 关"
        diagToggleButton.background = ripplePill(
            if (diagnosticsExpanded) 0xFF0E7490.toInt() else 0xFF1E293B.toInt(),
            radiusDp = 10
        )

        filterChips.forEach { (mode, chip) ->
            chip.isSelected = mode == activeFilterMode
            chip.background = ripplePill(
                if (chip.isSelected) 0xFF0E7490.toInt() else 0xFF1E293B.toInt(),
                radiusDp = 18
            )
        }
        metaHeaderView.text = if (diagnosticsExpanded) {
            if (snapshot.timingSummary.isBlank()) {
                snapshot.pageStatsHeader
            } else {
                "${snapshot.pageStatsHeader}\n${snapshot.timingSummary}"
            }
        } else {
            val firstLine = snapshot.pageStatsHeader.lineSequence().firstOrNull().orEmpty()
            buildString {
                if (firstLine.isNotBlank()) append(firstLine)
                if (isNotEmpty()) append(" · ")
                append("正文 ${filterCounts.body} 条")
                if (filterCounts.sfx > 0) append(" · 效果字 ${filterCounts.sfx} 条")
                if (filterCounts.filtered > 0) append(" · 已过滤非正文 ${filterCounts.filtered} 条")
            }
        }

        cardsContainerView.removeAllViews()
        val cards = currentCards()
        if (cards.isEmpty()) {
            cardsContainerView.addView(TextView(this).apply {
                text = if (activeFilterMode == ReaderFilterMode.ALL) "本页暂无内容" else "本页暂无「${activeFilterMode.label}」内容"
                gravity = Gravity.CENTER
                textSize = 14f
                setTextColor(0xFF94A3B8.toInt())
                setPadding(0, dp(24), 0, dp(24))
            }, cardLayoutParams())
            return
        }
        for (card in cards) {
            if (!diagnosticsExpanded && card.source == ReaderTranslationSource.FILTERED) continue
            cardsContainerView.addView(buildComparisonCard(card, verbose = diagnosticsExpanded), cardLayoutParams())
        }
        if (!diagnosticsExpanded && activeFilterMode == ReaderFilterMode.ALL && filterCounts.filtered > 0) {
            cardsContainerView.addView(
                TextView(this).apply {
                    text = "已自动过滤 ${filterCounts.filtered} 条非正文（地址栏/水印等），点击顶部「诊断: 关」可查看详情"
                    textSize = 12f
                    setTextColor(0xFF94A3B8.toInt())
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = rounded(0xFF162033.toInt(), 10, strokeColor = 0x1FFFFFFF)
                    setOnClickListener {
                        diagnosticsExpanded = true
                        renderReaderContent()
                    }
                },
                cardLayoutParams()
            )
        }
    }

    private fun buildCardHeader(card: FullTextReaderCard, verbose: Boolean): LinearLayout {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val filtered = card.source == ReaderTranslationSource.FILTERED
        val title = TextView(this).apply {
            if (verbose || filtered) {
                text = card.badgeText
                textSize = 11.5f
                setTextColor(card.badgeTextColor)
                setPadding(dp(8), dp(3), dp(8), dp(3))
                background = rounded(card.badgeBgColor, 8)
            } else {
                text = card.translatedText.ifBlank { "（未返回译文）" }
                textSize = 17f
                paint.isFakeBoldText = true
                setTextColor(Color.WHITE)
                setTextIsSelectable(true)
            }
        }
        if (filtered) {
            header.addView(title, LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
        } else {
            header.addView(title, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            })
            val copy = compactButton("复制") { copyText(formatSingleCardForCopy(card)) }.apply {
                contentDescription = "复制本条，长按复制双语"
                setOnLongClickListener {
                    copyText(formatSingleCardForCopy(card, includeSource = true))
                    true
                }
            }
            header.addView(copy, LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
        }
        return header
    }

    private fun buildComparisonCard(card: FullTextReaderCard, verbose: Boolean): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(10), dp(12), dp(12))
        background = rounded(0xFF1E293B.toInt(), 12, strokeColor = 0x26FFFFFF)
        addView(buildCardHeader(card, verbose), LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)

        if (!verbose && card.source != ReaderTranslationSource.FILTERED) {
            if (!card.fallbackReason.isNullOrBlank()) {
                addView(
                    TextView(this@FullTextReaderActivity).apply {
                        text = "未嵌字原因：${card.fallbackReason}"
                        textSize = 12f
                        setTextColor(0xFFFDE68A.toInt())
                        setPadding(0, dp(4), 0, 0)
                    },
                    LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                )
            }
            val sourceText = card.mergedSourceText.ifBlank { card.rawOcrText }
            if (sourceText.isNotBlank()) {
                addView(
                    TextView(this@FullTextReaderActivity).apply {
                        text = sourceText
                        textSize = 13f
                        setTextColor(0xFF94A3B8.toInt())
                        setPadding(0, dp(6), 0, 0)
                        setTextIsSelectable(true)
                    },
                    LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                )
            }
            return@apply
        }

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
            TextView(this).apply {
                text = label
                textSize = 11f
                setTextColor(labelColor)
                setPadding(0, dp(8), 0, dp(2))
            },
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        )
        parent.addView(
            TextView(this).apply {
                text = value
                textSize = valueSizeSp
                setTextColor(valueColor)
                setLineSpacing(dp(2).toFloat(), 1f)
            },
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        )
    }

    private fun modalActionButton(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        textSize = 13.5f
        isAllCaps = false
        isFocusableInTouchMode = false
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

    companion object {
        const val EXTRA_SESSION_ID = "extra_full_text_session_id"

        /**
         * 构造启动独立全文面板 Activity 的 Intent。
         * 严禁在 Intent extras 中放入 OCR 原文、译文、API 密钥或阅读网址。
         */
        fun createIntent(context: Context, sessionId: Long): Intent =
            Intent(context, FullTextReaderActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
                putExtra(EXTRA_SESSION_ID, sessionId)
            }
    }
}
