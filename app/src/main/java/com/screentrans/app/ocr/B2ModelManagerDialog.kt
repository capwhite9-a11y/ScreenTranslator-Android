package com.screentrans.app.ocr

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.LifecycleCoroutineScope
import com.google.android.material.R as MaterialR
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.screentrans.app.model.OcrScript
import com.screentrans.app.ocr.b3.LanguagePreferenceMigration
import com.screentrans.app.ocr.b3.SourceScriptChoice
import com.screentrans.app.ocr.comic.ComicRuntimeFactory
import com.screentrans.app.ocr.model.BundledPackSpec
import com.screentrans.app.ocr.model.InstalledPackInfo
import com.screentrans.app.ocr.model.ModelHealthTracker
import com.screentrans.app.ocr.model.ModelManifest
import com.screentrans.app.ocr.model.ModelPackBundleExtractor
import com.screentrans.app.ocr.model.ModelPackEntry
import com.screentrans.app.ocr.model.ModelPackManager
import com.screentrans.app.ocr.model.ModelSource
import com.screentrans.app.ocr.model.ModelVersionPolicy
import com.screentrans.app.ocr.model.classifyDownloadError
import com.screentrans.app.service.TranslatorForegroundService
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 面向普通用户的漫画离线 OCR（B2）管理弹窗：
 * - 展示当前引擎就绪状态与实时 B3 路由状态（仅服务运行时显示路由语种）；
 * - 直观管理「日语 / 中文 / 英文」与「韩语 / 英文」离线模型（内置 / 外置 / 未安装），支持按需检查更新与下载校验；
 * - 清晰区分内置释放副本、外置模型与临时缓存占用，支持一键清理临时缓存；
 * - 默认折叠高级设置（自定义模型源、本地 ZIP 导入、恢复内置版本、清理副本、删除外置模型与 OCR 运行诊断）。
 */
object B2ModelManagerDialog {

    private val httpClient = OkHttpClient()

    private class HttpStatusException(val code: Int, message: String) : IOException(message)

    private sealed class UpdateOutcome {
        data class UpToDate(val version: String) : UpdateOutcome()
        data class Installed(val entry: ModelPackEntry) : UpdateOutcome()
    }

    private data class ResolvedCardModel(
        val activeExternal: InstalledPackInfo?,
        val activeBundled: BundledPackSpec?
    ) {
        val isExternalActive: Boolean get() = activeExternal != null
        val isBundledActive: Boolean get() = activeExternal == null && activeBundled != null
        val isInstalledOrBundled: Boolean get() = activeExternal != null || activeBundled != null
        val activeVersion: String? get() = activeExternal?.entry?.version ?: activeBundled?.version
    }

    private class ModelCardHolder(
        val cardView: MaterialCardView,
        val badgeView: TextView,
        val metaView: TextView,
        val progressView: TextView,
        val actionButton: MaterialButton
    )

    fun show(
        context: Context,
        scope: LifecycleCoroutineScope,
        currentScript: OcrScript,
        onRequestLocalZipImport: () -> Unit,
        onStateChanged: () -> Unit
    ) {
        val packs = ModelPackManager(context.applicationContext, httpClient)
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val colorOnSurface = MaterialColors.getColor(context, MaterialR.attr.colorOnSurface, Color.BLACK)
        val colorOnSurfaceVariant = MaterialColors.getColor(context, MaterialR.attr.colorOnSurfaceVariant, Color.DKGRAY)
        val colorSurfaceContainerLow = MaterialColors.getColor(context, MaterialR.attr.colorSurfaceContainerLow, Color.TRANSPARENT)
        val colorOutlineVariant = MaterialColors.getColor(context, MaterialR.attr.colorOutlineVariant, Color.LTGRAY)
        val colorPrimary = MaterialColors.getColor(context, MaterialR.attr.colorPrimary, 0xFF4F46E5.toInt())
        val colorOnPrimary = MaterialColors.getColor(context, MaterialR.attr.colorOnPrimary, Color.WHITE)
        val colorPrimaryContainer = MaterialColors.getColor(context, MaterialR.attr.colorPrimaryContainer, 0xFFE0E7FF.toInt())
        val colorOnPrimaryContainer = MaterialColors.getColor(context, MaterialR.attr.colorOnPrimaryContainer, colorOnSurface)
        val colorSecondaryContainer = MaterialColors.getColor(context, MaterialR.attr.colorSecondaryContainer, 0xFFE5E7EB.toInt())
        val colorOnSecondaryContainer = MaterialColors.getColor(context, MaterialR.attr.colorOnSecondaryContainer, colorOnSurfaceVariant)
        val colorError = MaterialColors.getColor(context, MaterialR.attr.colorError, 0xFFB3261E.toInt())
        val colorReadyAccent = MaterialColors.harmonizeWithPrimary(context, 0xFF15803D.toInt())

        fun applyBadgeStyle(badge: TextView, bgColor: Int, textColor: Int) {
            badge.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(999).toFloat()
                setColor(bgColor)
            }
            badge.setTextColor(textColor)
        }

        fun applyButtonStyle(button: MaterialButton, filled: Boolean) {
            if (filled) {
                button.backgroundTintList = ColorStateList.valueOf(colorPrimary)
                button.setTextColor(colorOnPrimary)
                button.strokeWidth = 0
            } else {
                button.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
                button.setTextColor(colorPrimary)
                button.strokeWidth = dp(1)
                button.strokeColor = ColorStateList.valueOf(colorOutlineVariant)
            }
        }

        fun createCard(topMarginDp: Int): Pair<MaterialCardView, LinearLayout> {
            val card = MaterialCardView(context).apply {
                radius = dp(14).toFloat()
                cardElevation = 0f
                strokeWidth = dp(1)
                strokeColor = colorOutlineVariant
                setCardBackgroundColor(colorSurfaceContainerLow)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(topMarginDp) }
            }
            val body = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
            }
            card.addView(
                body,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
            return card to body
        }

        fun createSectionHeader(title: String, topMarginDp: Int = 16): TextView = TextView(context).apply {
            text = title
            textSize = 13.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(colorOnSurface)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(topMarginDp) }
        }

        fun createOutlinedButton(label: String, topMarginDp: Int = 8): MaterialButton = MaterialButton(
            context,
            null,
            MaterialR.attr.materialButtonOutlinedStyle
        ).apply {
            text = label
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(topMarginDp) }
        }

        val scroll = ScrollView(context).apply {
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(12))
        }
        scroll.addView(
            container,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        // (a) Header subtitle
        val subtitleView = TextView(context).apply {
            text = "针对日漫竖排文字、漫画气泡、复杂排版及韩漫进行专门优化。"
            textSize = 13f
            setTextColor(colorOnSurfaceVariant)
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        container.addView(subtitleView)

        // (b) Primary toggle: 优先使用漫画 OCR
        val (toggleCard, toggleBody) = createCard(topMarginDp = 12)
        val enableSwitch = MaterialSwitch(context).apply {
            text = "优先使用漫画 OCR"
            textSize = 15f
            setTextColor(colorOnSurface)
            isChecked = B2OcrPreferences.isEnabled(context)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        toggleBody.addView(enableSwitch)
        container.addView(toggleCard)

        // (c) 当前识别引擎
        container.addView(createSectionHeader("当前识别引擎"))
        val (engineCard, engineBody) = createCard(topMarginDp = 8)
        val engineTitleView = TextView(context).apply {
            text = "漫画 OCR B2"
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(colorOnSurface)
        }
        val engineLiveStatusView = TextView(context).apply {
            textSize = 13.5f
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        val engineRouteView = TextView(context).apply {
            textSize = 12.5f
            setTextColor(colorPrimary)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        val engineSummaryView = TextView(context).apply {
            textSize = 12.5f
            setTextColor(colorOnSurfaceVariant)
            setLineSpacing(dp(2).toFloat(), 1f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        engineBody.addView(engineTitleView)
        engineBody.addView(engineLiveStatusView)
        engineBody.addView(engineRouteView)
        engineBody.addView(engineSummaryView)
        container.addView(engineCard)

        // (d) 离线模型
        container.addView(createSectionHeader("离线模型"))

        fun buildModelCard(title: String, topMarginDp: Int): ModelCardHolder {
            val (card, body) = createCard(topMarginDp = topMarginDp)
            val headerRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val titleView = TextView(context).apply {
                text = title
                textSize = 14.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(colorOnSurface)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                }
            }
            val badgeView = TextView(context).apply {
                textSize = 11.5f
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(10), dp(3), dp(10), dp(3))
            }
            headerRow.addView(titleView)
            headerRow.addView(badgeView)

            val metaView = TextView(context).apply {
                textSize = 12.5f
                setTextColor(colorOnSurfaceVariant)
                setLineSpacing(dp(2).toFloat(), 1f)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            }
            val progressView = TextView(context).apply {
                textSize = 12.5f
                setTextColor(colorOnSurfaceVariant)
                setLineSpacing(dp(2).toFloat(), 1f)
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
            }
            val actionButton = MaterialButton(context).apply {
                isAllCaps = false
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
            }
            body.addView(headerRow)
            body.addView(metaView)
            body.addView(progressView)
            body.addView(actionButton)
            return ModelCardHolder(card, badgeView, metaView, progressView, actionButton)
        }

        val jpCard = buildModelCard("日语 / 中文 / 英文", topMarginDp = 8)
        val koCard = buildModelCard("韩语 / 英文", topMarginDp = 10)
        container.addView(jpCard.cardView)
        container.addView(koCard.cardView)

        // (e) 存储管理
        container.addView(createSectionHeader("存储管理"))
        val (storageCard, storageBody) = createCard(topMarginDp = 8)
        val storageBundledRow = TextView(context).apply {
            textSize = 12.5f
            setTextColor(colorOnSurfaceVariant)
        }
        val storageExternalRow = TextView(context).apply {
            textSize = 12.5f
            setTextColor(colorOnSurfaceVariant)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        val storageTempRow = TextView(context).apply {
            textSize = 12.5f
            setTextColor(colorOnSurfaceVariant)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        val storageFeedbackView = TextView(context).apply {
            textSize = 12.5f
            setTextColor(colorOnSurfaceVariant)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        val clearTempBtn = createOutlinedButton("清理临时缓存", topMarginDp = 10)
        storageBody.addView(storageBundledRow)
        storageBody.addView(storageExternalRow)
        storageBody.addView(storageTempRow)
        storageBody.addView(storageFeedbackView)
        storageBody.addView(clearTempBtn)
        container.addView(storageCard)

        // (f) 高级设置 (COLLAPSED by default)
        var advancedExpanded = false
        val advancedHeader = TextView(context).apply {
            text = "高级设置 ▾"
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(colorPrimary)
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(44)
            setPadding(dp(4), dp(8), dp(4), dp(8))
            val outValue = TypedValue()
            if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)) {
                setBackgroundResource(outValue.resourceId)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        container.addView(advancedHeader)

        val advancedContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        container.addView(advancedContainer)

        val urlLayout = TextInputLayout(context).apply {
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            hint = "自定义模型源（Manifest URL，留空使用官方默认源）"
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val urlInput = TextInputEditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(B2OcrPreferences.getManifestUrl(context))
            isSingleLine = true
        }
        urlLayout.addView(urlInput)
        advancedContainer.addView(urlLayout)

        val presetBtn = createOutlinedButton("填入官方默认源", topMarginDp = 8)
        val importBtn = createOutlinedButton("从本地导入 ZIP 模型包", topMarginDp = 8)
        val restoreBundledBtn = createOutlinedButton("恢复内置版本", topMarginDp = 8)
        val clearBundledCopiesBtn = createOutlinedButton("清理已释放内置副本", topMarginDp = 8)
        val deleteExternalBtn = createOutlinedButton("删除已下载外置模型", topMarginDp = 8)
        val advancedFeedbackView = TextView(context).apply {
            textSize = 12.5f
            setTextColor(colorOnSurfaceVariant)
            setLineSpacing(dp(2).toFloat(), 1f)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        val (diagCard, diagBody) = createCard(topMarginDp = 10)
        val diagTitle = TextView(context).apply {
            text = "OCR 运行诊断"
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(colorOnSurface)
        }
        val diagSummaryView = TextView(context).apply {
            textSize = 12f
            setTextColor(colorOnSurfaceVariant)
            setLineSpacing(dp(2).toFloat(), 1f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        diagBody.addView(diagTitle)
        diagBody.addView(diagSummaryView)

        advancedContainer.addView(presetBtn)
        advancedContainer.addView(importBtn)
        advancedContainer.addView(restoreBundledBtn)
        advancedContainer.addView(clearBundledCopiesBtn)
        advancedContainer.addView(deleteExternalBtn)
        advancedContainer.addView(advancedFeedbackView)
        advancedContainer.addView(diagCard)

        advancedHeader.setOnClickListener {
            advancedExpanded = !advancedExpanded
            advancedContainer.visibility = if (advancedExpanded) View.VISIBLE else View.GONE
            advancedHeader.text = if (advancedExpanded) "高级设置 ▴" else "高级设置 ▾"
        }

        var busy = false
        var dialogShowing = true

        fun setActionsEnabled(enabled: Boolean) {
            busy = !enabled
            enableSwitch.isEnabled = enabled
            jpCard.actionButton.isEnabled = enabled
            koCard.actionButton.isEnabled = enabled
            clearTempBtn.isEnabled = enabled
            presetBtn.isEnabled = enabled
            importBtn.isEnabled = enabled
            restoreBundledBtn.isEnabled = enabled
            clearBundledCopiesBtn.isEnabled = enabled
            deleteExternalBtn.isEnabled = enabled
        }

        fun resolveCardModel(
            script: OcrScript,
            installed: List<InstalledPackInfo>,
            bundled: List<BundledPackSpec>
        ): ResolvedCardModel {
            val bestExternal = installed
                .asSequence()
                .filter { script in it.entry.scripts }
                .filter { ModelVersionPolicy.isCompatible(it.entry.minEngineVersion, it.entry.modelFormat) }
                .filter { !ModelHealthTracker.isQuarantined(it.entry.id, it.entry.version) }
                .maxWithOrNull(
                    Comparator { a, b ->
                        val cmp = ModelVersionPolicy.compareSemVer(a.entry.version, b.entry.version)
                        if (cmp != 0) cmp else a.generation.compareTo(b.generation)
                    }
                )
            val bestBundled = bundled
                .asSequence()
                .filter { script in it.scripts }
                .filter { ModelVersionPolicy.isCompatible(it.minEngineVersion, it.modelFormat) }
                .filter { !ModelHealthTracker.isQuarantined(it.id, it.version) }
                .maxWithOrNull(Comparator { a, b -> ModelVersionPolicy.compareSemVer(a.version, b.version) })

            return when {
                bestExternal != null && bestBundled != null -> {
                    if (ModelVersionPolicy.compareSemVer(bestExternal.entry.version, bestBundled.version) >= 0) {
                        ResolvedCardModel(activeExternal = bestExternal, activeBundled = bestBundled)
                    } else {
                        ResolvedCardModel(activeExternal = null, activeBundled = bestBundled)
                    }
                }
                bestExternal != null -> ResolvedCardModel(activeExternal = bestExternal, activeBundled = null)
                bestBundled != null -> ResolvedCardModel(activeExternal = null, activeBundled = bestBundled)
                else -> ResolvedCardModel(activeExternal = null, activeBundled = null)
            }
        }

        fun bindModelCard(holder: ModelCardHolder, resolved: ResolvedCardModel) {
            when {
                resolved.isExternalActive -> {
                    val info = resolved.activeExternal!!
                    holder.badgeView.text = "已安装 · 外置"
                    applyBadgeStyle(holder.badgeView, colorPrimaryContainer, colorOnPrimaryContainer)
                    val sourceNote = if (info.entry.source == ModelSource.IMPORTED) " · 本地导入" else ""
                    val leaseNote = if (info.activeLeaseCount > 0) " · 使用中" else ""
                    holder.metaView.text = "版本 v${info.entry.version} · " +
                        "${B2DiagnosticsFormatter.formatByteSize(info.entry.sizeBytes)}$sourceNote$leaseNote"
                    holder.actionButton.text = "检查更新"
                    applyButtonStyle(holder.actionButton, filled = false)
                }
                resolved.isBundledActive -> {
                    val spec = resolved.activeBundled!!
                    holder.badgeView.text = "已内置"
                    applyBadgeStyle(holder.badgeView, colorPrimaryContainer, colorOnPrimaryContainer)
                    holder.metaView.text = "版本 v${spec.version} · " +
                        B2DiagnosticsFormatter.formatByteSize(spec.sizeBytes)
                    holder.actionButton.text = "检查更新"
                    applyButtonStyle(holder.actionButton, filled = false)
                }
                else -> {
                    holder.badgeView.text = "未安装"
                    applyBadgeStyle(holder.badgeView, colorSecondaryContainer, colorOnSecondaryContainer)
                    holder.metaView.text = "尚未安装离线模型包（未安装时自动回落基础 OCR）"
                    holder.actionButton.text = "下载模型"
                    applyButtonStyle(holder.actionButton, filled = true)
                }
            }
        }

        fun renderAll() {
            if (!dialogShowing) return
            val installed = packs.listInstalledPacks()
            val bundled = packs.listBundledPacks()
            val stats = packs.storageStats()
            val bundledScripts = bundled.flatMap { it.scripts }.toSet()
            val isAutoMode = detectAutoSourceMode(context)
            val serviceRunning = TranslatorForegroundService.isRunning.value
            val liveRoute = if (serviceRunning) TranslatorForegroundService.lastB3StatusText.value.trim() else ""

            val baseOverview = ComicRuntimeFactory.inspectOverview(context, packs, currentScript)
            val overview = baseOverview.copy(
                bundledScripts = bundledScripts,
                isAutoSourceMode = isAutoMode,
                activeRouteStatus = liveRoute
            )
            val availableScripts = overview.installedScripts + overview.bundledScripts
            val isReady = overview.enabled && overview.runtimeAvailable && (
                if (overview.isAutoSourceMode) availableScripts.isNotEmpty()
                else currentScript in availableScripts
            )

            // Engine card
            when {
                !overview.enabled -> {
                    engineLiveStatusView.text = "○ 已停用 · 使用基础 OCR"
                    engineLiveStatusView.setTextColor(colorOnSurfaceVariant)
                }
                !overview.runtimeAvailable -> {
                    engineLiveStatusView.text = "○ 运行时未内置 · 使用基础 OCR"
                    engineLiveStatusView.setTextColor(colorError)
                }
                isReady -> {
                    engineLiveStatusView.text = "● 已就绪 · 本地离线识别"
                    engineLiveStatusView.setTextColor(colorReadyAccent)
                }
                else -> {
                    engineLiveStatusView.text = "○ 待安装离线模型"
                    engineLiveStatusView.setTextColor(colorOnSurfaceVariant)
                }
            }

            if (serviceRunning && liveRoute.isNotEmpty()) {
                engineRouteView.text = "当前识别路由：$liveRoute"
                engineRouteView.visibility = View.VISIBLE
            } else {
                engineRouteView.visibility = View.GONE
            }
            engineSummaryView.text = B2DiagnosticsFormatter.formatStatusSummary(overview)

            // Model cards
            bindModelCard(jpCard, resolveCardModel(OcrScript.JAPANESE, installed, bundled))
            bindModelCard(koCard, resolveCardModel(OcrScript.KOREAN, installed, bundled))

            // Storage stats
            val bundledCopyDesc = when {
                bundled.isEmpty() && stats.bundledExtractedBytes == 0L -> "0 B（当前版本无内置模型）"
                stats.bundledExtractedBytes > 0L ->
                    "${B2DiagnosticsFormatter.formatByteSize(stats.bundledExtractedBytes)}（内置 ${bundled.size} 个模型包）"
                else -> "0 B（APK 内置 ${bundled.size} 个模型包，首次使用时按需释放）"
            }
            storageBundledRow.text = "内置模型（已释放副本）：$bundledCopyDesc"
            storageExternalRow.text = "外置下载模型：${B2DiagnosticsFormatter.formatByteSize(stats.externalInstalledBytes)}"
            storageTempRow.text = "临时缓存：${B2DiagnosticsFormatter.formatByteSize(stats.tempCacheBytes)}"

            // Advanced diagnostics
            val activeLeaseTotal = installed.sumOf { it.activeLeaseCount }
            val customUrl = B2OcrPreferences.getManifestUrl(context)
            diagSummaryView.text = buildString {
                append("ORT 运行时：")
                if (overview.runtimeAvailable) {
                    append("可用（${overview.runtimeVersion ?: "未知版本"}）")
                } else {
                    append("未内置")
                }
                append('\n')
                append("语种模式：").append(if (isAutoMode) "自动识别" else currentScript.displayName)
                if (serviceRunning && liveRoute.isNotEmpty()) {
                    append("（").append(liveRoute).append("）")
                }
                append('\n')
                append("内置模型包（").append(bundled.size).append("）：")
                if (bundled.isEmpty()) {
                    append("无\n")
                } else {
                    append('\n')
                    for (spec in bundled) {
                        val scripts = spec.scripts.sortedBy { it.ordinal }.joinToString("/") { it.displayName }
                        append("  • ").append(spec.id).append(" v").append(spec.version)
                            .append(" [").append(scripts).append("] ")
                            .append(B2DiagnosticsFormatter.formatByteSize(spec.sizeBytes)).append('\n')
                    }
                }
                append("外置模型包（").append(installed.size).append("）：")
                if (installed.isEmpty()) {
                    append("无\n")
                } else {
                    append('\n')
                    for (item in installed) {
                        val scripts = item.entry.scripts.sortedBy { it.ordinal }.joinToString("/") { it.displayName }
                        append("  • ").append(item.entry.id).append(" v").append(item.entry.version)
                            .append(" [").append(item.entry.source.label).append(" · ").append(scripts).append("] ")
                            .append(B2DiagnosticsFormatter.formatByteSize(item.entry.sizeBytes))
                        if (item.activeLeaseCount > 0) {
                            append("（租约=").append(item.activeLeaseCount).append("）")
                        }
                        append('\n')
                    }
                }
                append("活跃模型租约：").append(activeLeaseTotal).append('\n')
                append("模型源：").append(if (customUrl.isBlank()) "官方默认源（仅手动点击更新/下载时访问）" else customUrl)
            }.trimEnd()
        }

        fun resolveActionManifestUrl(): String? {
            val raw = urlInput.text?.toString().orEmpty().trim()
            if (raw.isEmpty()) {
                B2OcrPreferences.setManifestUrl(context, "")
                return B2OcrPreferences.effectiveManifestUrl(context)
            }
            val validated = B2OcrPreferences.validateManifestUrl(raw) ?: return null
            B2OcrPreferences.setManifestUrl(context, validated)
            return validated
        }

        fun startCheckOrDownload(
            targetScript: OcrScript,
            cardTitle: String,
            holder: ModelCardHolder
        ) {
            if (busy) return
            val manifestUrl = resolveActionManifestUrl()
            if (manifestUrl == null) {
                holder.progressView.visibility = View.VISIBLE
                holder.progressView.setTextColor(colorError)
                holder.progressView.text = "自定义模型源 URL 格式无效，请填写合法的 http:// 或 https:// 地址，或留空使用官方默认源。"
                return
            }

            val beforeInstalled = packs.listInstalledPacks()
            val beforeBundled = packs.listBundledPacks()
            val beforeResolved = resolveCardModel(targetScript, beforeInstalled, beforeBundled)

            setActionsEnabled(false)
            holder.progressView.visibility = View.VISIBLE
            holder.progressView.setTextColor(colorOnSurfaceVariant)
            holder.progressView.text = if (beforeResolved.isInstalledOrBundled) "正在检查更新…" else "正在检查模型源…"

            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val req = Request.Builder().url(manifestUrl).get().build()
                        val body = httpClient.newCall(req).execute().use { resp ->
                            if (!resp.isSuccessful) {
                                throw HttpStatusException(resp.code, "HTTP ${resp.code}")
                            }
                            resp.body?.string()?.takeIf { it.isNotBlank() }
                                ?: throw IllegalStateException("Manifest 内容为空")
                        }
                        val manifest = ModelManifest.parse(body)
                        val scriptMatches = manifest.packs.filter { targetScript in it.scripts }
                        if (scriptMatches.isEmpty()) {
                            throw IllegalStateException("模型源中未找到适用于 $cardTitle 的模型包")
                        }
                        val compatibleMatches = scriptMatches.filter {
                            ModelVersionPolicy.isCompatible(it.minEngineVersion, it.modelFormat)
                        }
                        val target = compatibleMatches.maxWithOrNull(
                            Comparator { a, b -> ModelVersionPolicy.compareSemVer(a.version, b.version) }
                        ) ?: run {
                            val first = scriptMatches.first()
                            throw IllegalStateException(
                                "模型版本或格式与当前引擎不兼容（minEngineVersion=${first.minEngineVersion}, modelFormat=${first.modelFormat}）"
                            )
                        }

                        val currentVer = beforeResolved.activeVersion
                        if (beforeResolved.isInstalledOrBundled &&
                            currentVer != null &&
                            ModelVersionPolicy.compareSemVer(target.version, currentVer) <= 0
                        ) {
                            return@runCatching UpdateOutcome.UpToDate(currentVer)
                        }

                        withContext(Dispatchers.Main) {
                            if (dialogShowing) {
                                holder.progressView.text = "正在下载并校验…"
                            }
                        }

                        val hadPriorExternalSameId = beforeInstalled.any { it.entry.id == target.id }
                        val installedFile = packs.installPack(target).getOrThrow()
                        if (target.fileName.endsWith(".zip", ignoreCase = true)) {
                            try {
                                ModelPackBundleExtractor.extract(installedFile)
                            } catch (extractErr: Exception) {
                                // Never delete an already working model pack on failure.
                                if (!hadPriorExternalSameId) {
                                    packs.uninstallPack(target.id)
                                } else {
                                    repeat(ModelHealthTracker.QUARANTINE_THRESHOLD) {
                                        ModelHealthTracker.recordRuntimeFailure(target.id, target.version)
                                    }
                                }
                                throw IllegalArgumentException(
                                    "模型包结构校验失败：${extractErr.message ?: extractErr.javaClass.simpleName}",
                                    extractErr
                                )
                            }
                        }
                        ModelHealthTracker.clearQuarantine(target.id)
                        packs.trimToSize()
                        UpdateOutcome.Installed(target)
                    }
                }

                if (dialogShowing) {
                    setActionsEnabled(true)
                }
                result.fold(
                    onSuccess = { outcome ->
                        if (dialogShowing) {
                            holder.progressView.visibility = View.VISIBLE
                            when (outcome) {
                                is UpdateOutcome.UpToDate -> {
                                    holder.progressView.setTextColor(colorReadyAccent)
                                    holder.progressView.text = "当前已是最新版本（v${outcome.version}）"
                                }
                                is UpdateOutcome.Installed -> {
                                    holder.progressView.setTextColor(colorReadyAccent)
                                    holder.progressView.text = "已更新至 v${outcome.entry.version}（" +
                                        "${B2DiagnosticsFormatter.formatByteSize(outcome.entry.sizeBytes)}）"
                                }
                            }
                            renderAll()
                        }
                        if (outcome is UpdateOutcome.Installed) {
                            onStateChanged()
                        }
                    },
                    onFailure = { err ->
                        val httpCode = (err as? HttpStatusException)?.code
                        val classified = classifyDownloadError(err, httpCode)
                        if (dialogShowing) {
                            holder.progressView.visibility = View.VISIBLE
                            holder.progressView.setTextColor(colorError)
                            holder.progressView.text = classified.userMessage
                            renderAll()
                        }
                    }
                )
            }
        }

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle("漫画离线 OCR")
            .setView(scroll)
            .setPositiveButton("完成") { _, _ ->
                val raw = urlInput.text?.toString().orEmpty()
                if (raw.isNotBlank() && B2OcrPreferences.validateManifestUrl(raw) == null) {
                    Toast.makeText(context, "自定义模型源 URL 格式无效，未保存地址", Toast.LENGTH_SHORT).show()
                } else {
                    B2OcrPreferences.setManifestUrl(context, raw)
                }
                onStateChanged()
            }
            .create()

        dialog.setOnDismissListener { dialogShowing = false }

        enableSwitch.setOnCheckedChangeListener { _, checked ->
            B2OcrPreferences.setEnabled(context, checked)
            renderAll()
            onStateChanged()
        }

        jpCard.actionButton.setOnClickListener {
            startCheckOrDownload(OcrScript.JAPANESE, "日语 / 中文 / 英文", jpCard)
        }
        koCard.actionButton.setOnClickListener {
            startCheckOrDownload(OcrScript.KOREAN, "韩语 / 英文", koCard)
        }

        clearTempBtn.setOnClickListener {
            if (busy) return@setOnClickListener
            setActionsEnabled(false)
            scope.launch {
                val freed = withContext(Dispatchers.IO) { packs.clearTempCache() }
                if (dialogShowing) {
                    setActionsEnabled(true)
                    storageFeedbackView.visibility = View.VISIBLE
                    storageFeedbackView.text = if (freed > 0L) {
                        "已清理临时缓存 ${B2DiagnosticsFormatter.formatByteSize(freed)}"
                    } else {
                        "当前没有可清理的临时缓存"
                    }
                    renderAll()
                }
                onStateChanged()
            }
        }

        presetBtn.setOnClickListener {
            urlInput.setText(B2OcrPreferences.DEFAULT_MANIFEST_URL)
            B2OcrPreferences.setManifestUrl(context, B2OcrPreferences.DEFAULT_MANIFEST_URL)
            advancedFeedbackView.visibility = View.VISIBLE
            advancedFeedbackView.text = "已填入官方默认源，点击上方“检查更新”或“下载模型”即可使用。"
            renderAll()
        }

        importBtn.setOnClickListener {
            dialog.dismiss()
            onRequestLocalZipImport()
        }

        restoreBundledBtn.setOnClickListener {
            if (busy) return@setOnClickListener
            if (packs.listBundledPacks().isEmpty()) {
                advancedFeedbackView.visibility = View.VISIBLE
                advancedFeedbackView.text = "当前安装包未内置离线模型，无法恢复内置版本。"
                return@setOnClickListener
            }
            setActionsEnabled(false)
            scope.launch {
                val (restoredAny, blockedAny) = withContext(Dispatchers.IO) {
                    var restored = false
                    var blocked = false
                    val scripts = listOf(OcrScript.JAPANESE, OcrScript.CHINESE, OcrScript.KOREAN)
                    for (script in scripts) {
                        if (!packs.hasBundledPack(script)) continue
                        if (packs.restoreBundledForScript(script)) {
                            restored = true
                        } else {
                            blocked = true
                        }
                    }
                    if (restored && !blocked) {
                        ModelHealthTracker.resetAll()
                    }
                    restored to blocked
                }
                if (dialogShowing) {
                    setActionsEnabled(true)
                    advancedFeedbackView.visibility = View.VISIBLE
                    advancedFeedbackView.text = when {
                        restoredAny && !blockedAny -> "已恢复内置离线模型版本，外置模型与异常隔离状态已清除。"
                        restoredAny && blockedAny -> "已恢复部分内置模型；仍有模型正在使用中，请停止翻译后重试。"
                        else -> "模型当前正在识别使用中，请停止翻译服务后再恢复内置版本。"
                    }
                    renderAll()
                }
                onStateChanged()
            }
        }

        clearBundledCopiesBtn.setOnClickListener {
            if (busy) return@setOnClickListener
            val beforeBytes = packs.storageStats().bundledExtractedBytes
            setActionsEnabled(false)
            scope.launch {
                val freed = withContext(Dispatchers.IO) { packs.clearBundledExtractedCopies() }
                if (dialogShowing) {
                    setActionsEnabled(true)
                    advancedFeedbackView.visibility = View.VISIBLE
                    advancedFeedbackView.text = when {
                        freed > 0L -> "已清理已释放内置副本 ${B2DiagnosticsFormatter.formatByteSize(freed)}，下次识别时将自动从安装包恢复。"
                        beforeBytes > 0L -> "内置模型当前正在使用中，请停止翻译服务后再清理已释放副本。"
                        else -> "当前没有已释放的内置模型副本（下次使用时将自动从安装包按需释放）。"
                    }
                    renderAll()
                }
                onStateChanged()
            }
        }

        deleteExternalBtn.setOnClickListener {
            if (busy) return@setOnClickListener
            val installedNow = packs.listInstalledPacks()
            if (installedNow.isEmpty()) {
                advancedFeedbackView.visibility = View.VISIBLE
                advancedFeedbackView.text = "当前没有已下载的外置模型包。"
                return@setOnClickListener
            }
            val hasBundled = packs.listBundledPacks().isNotEmpty()
            val message = if (hasBundled) {
                "将删除所有未占用的外置下载/导入模型包，删除后会自动回退使用安装包内置版本。"
            } else {
                "将删除所有未占用的外置下载/导入模型包，删除后未安装语种将回落至基础 OCR。"
            }
            MaterialAlertDialogBuilder(context)
                .setTitle("删除已下载外置模型？")
                .setMessage(message)
                .setNegativeButton("取消", null)
                .setPositiveButton("删除") { _, _ ->
                    setActionsEnabled(false)
                    scope.launch {
                        val (removedCount, skippedCount) = withContext(Dispatchers.IO) {
                            val ids = packs.listInstalledPacks().map { it.entry.id }.distinct()
                            var removed = 0
                            var skipped = 0
                            for (id in ids) {
                                if (packs.uninstallPack(id)) removed++ else skipped++
                            }
                            removed to skipped
                        }
                        if (dialogShowing) {
                            setActionsEnabled(true)
                            advancedFeedbackView.visibility = View.VISIBLE
                            advancedFeedbackView.text = when {
                                removedCount > 0 && skippedCount == 0 ->
                                    if (hasBundled) "已删除 $removedCount 个外置模型包，已自动回退使用内置版本。"
                                    else "已删除 $removedCount 个外置模型包。"
                                removedCount > 0 ->
                                    "已删除 $removedCount 个外置模型包，另有 $skippedCount 个正在使用中未能删除。"
                                else ->
                                    "外置模型当前正在使用中，请停止翻译服务后再删除。"
                            }
                            renderAll()
                        }
                        onStateChanged()
                    }
                }
                .show()
        }

        renderAll()
        dialog.show()
    }

    private fun detectAutoSourceMode(context: Context): Boolean {
        val activity = context as? Activity ?: return false
        val prefs = activity.getPreferences(Context.MODE_PRIVATE)
        val storedChoice = prefs.getString(LanguagePreferenceMigration.KEY_SOURCE_CHOICE, null)
        val legacyScript = prefs.getString(LanguagePreferenceMigration.KEY_LEGACY_OCR_SCRIPT, null)
        return LanguagePreferenceMigration.resolveSourceChoice(storedChoice, legacyScript) == SourceScriptChoice.AUTO
    }

    /**
     * 将用户通过 SAF 选中的本地 `.zip` 模型包拷贝到临时文件、校验四文件结构并计算 SHA-256 后安全导入 [ModelPackManager]。
     */
    suspend fun importLocalZipUri(
        context: Context,
        uri: Uri,
        script: OcrScript
    ): Result<ModelPackEntry> = withContext(Dispatchers.IO) {
        val tempFile = File.createTempFile("b2_import_", ".zip", context.cacheDir)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var totalBytes = 0L
            val input = context.contentResolver.openInputStream(uri)
                ?: return@withContext Result.failure(IllegalArgumentException("无法读取所选文件"))
            input.use { stream ->
                tempFile.outputStream().use { out ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        val n = stream.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        totalBytes += n
                    }
                }
            }
            require(totalBytes > 0L) { "所选模型包为空文件" }
            val sha256 = digest.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
            val entry = ModelPackEntry(
                id = "local-${script.name.lowercase()}",
                version = "local-${sha256.take(8)}",
                fileName = "comic-${script.name.lowercase()}.zip",
                sha256 = sha256,
                sizeBytes = totalBytes,
                downloadUrl = "https://local.invalid/import",
                scripts = setOf(script),
                source = ModelSource.IMPORTED
            )
            val packs = ModelPackManager(context.applicationContext)
            val installedFile = packs.importLocalPack(entry, tempFile).getOrThrow()
            try {
                ModelPackBundleExtractor.extract(installedFile)
            } catch (e: Exception) {
                packs.uninstallPack(entry.id)
                throw IllegalArgumentException("模型包结构校验失败（需包含 detector.ort / recognizer.ort / vocab.txt / config.json）：${e.message}", e)
            }
            Result.success(entry)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            tempFile.delete()
        }
    }
}
