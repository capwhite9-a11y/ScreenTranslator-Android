package com.screentrans.app.ocr

import android.content.Context
import android.net.Uri
import android.text.InputType
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.LifecycleCoroutineScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.screentrans.app.model.OcrScript
import com.screentrans.app.ocr.comic.ComicRuntimeFactory
import com.screentrans.app.ocr.model.ModelManifest
import com.screentrans.app.ocr.model.ModelPackBundleExtractor
import com.screentrans.app.ocr.model.ModelPackEntry
import com.screentrans.app.ocr.model.ModelPackManager
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 漫画专用离线 OCR（B2）管理弹窗：
 * - 查看 ORT 运行时内置状态与已安装模型包列表/总占用；
 * - 开关 B2 优先模式（未就绪时自动回落 ML Kit）；
 * - 可选配置自定义 Manifest URL 按语种下载模型包（未填不发任何网络请求）；
 * - 支持通过系统文件选择器导入本地 .zip 模型包（自动 SHA-256 校验与四文件安全解包检查）；
 * - 支持按包卸载或一键清理全部未占用的 B2 模型包。
 */
object B2ModelManagerDialog {

    private val httpClient = OkHttpClient()

    fun show(
        context: Context,
        scope: LifecycleCoroutineScope,
        currentScript: OcrScript,
        onRequestLocalZipImport: () -> Unit,
        onStateChanged: () -> Unit
    ) {
        val packs = ModelPackManager(context.applicationContext, httpClient)
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val scroll = ScrollView(context)
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(8))
        }
        scroll.addView(
            container,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        val statusView = TextView(context).apply {
            textSize = 13.5f
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        container.addView(statusView)

        val enableSwitch = MaterialSwitch(context).apply {
            text = "优先使用 B2 漫画离线 OCR"
            isChecked = B2OcrPreferences.isEnabled(context)
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(12)
            layoutParams = lp
        }
        container.addView(enableSwitch)

        val urlLayout = TextInputLayout(context).apply {
            hint = "Manifest URL（可选，留空不联网）"
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(10)
            layoutParams = lp
        }
        val urlInput = TextInputEditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(B2OcrPreferences.getManifestUrl(context))
            isSingleLine = true
        }
        urlLayout.addView(urlInput)
        container.addView(urlLayout)

        val actionStatus = TextView(context).apply {
            textSize = 12.5f
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(8)
            layoutParams = lp
        }
        fun secondaryButton(label: String) = MaterialButton(
            context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle
        ).apply {
            text = label
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }

        val presetBtn = secondaryButton("填入官方默认源（mangaOCR v1.0.0）")
        presetBtn.setOnClickListener {
            urlInput.setText(B2OcrPreferences.DEFAULT_MANIFEST_URL)
            B2OcrPreferences.setManifestUrl(context, B2OcrPreferences.DEFAULT_MANIFEST_URL)
            actionStatus.text = "已填入官方模型源，点击下方按钮即可拉取下载"
        }
        container.addView(presetBtn)
        container.addView(actionStatus)

        val uninstallBtn = secondaryButton("选择模型包卸载")

        fun renderStatus() {
            val overview = ComicRuntimeFactory.inspectOverview(context, packs, currentScript)
            val installed = packs.listInstalledPacks()
            uninstallBtn.visibility = if (installed.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
            val detail = buildString {
                append("当前状态：").append(B2DiagnosticsFormatter.formatStatusBadge(overview)).append('\n')
                append(B2DiagnosticsFormatter.formatStatusSummary(overview)).append('\n')
                append("当前语系：").append(currentScript.displayName).append('\n')
                if (installed.isEmpty()) {
                    append("已装模型包：暂无（下载或导入 .zip 包后保存在应用私有目录，不增加安装包体积）")
                } else {
                    append("已装模型包（共 ").append(installed.size).append(" 个，")
                        .append(B2DiagnosticsFormatter.formatByteSize(overview.totalBytes)).append("）：\n")
                    for (item in installed) {
                        val scripts = item.entry.scripts.joinToString("/") { it.displayName }
                        append("• ").append(item.entry.id).append(" v").append(item.entry.version)
                            .append(" [").append(scripts).append("] ")
                            .append(B2DiagnosticsFormatter.formatByteSize(item.entry.sizeBytes))
                        if (item.activeLeaseCount > 0) append("（使用中）")
                        append('\n')
                    }
                }
            }.trimEnd()
            statusView.text = detail
        }

        val downloadBtn = MaterialButton(context).apply {
            text = "从 Manifest 下载当前语种模型包"
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(10)
            layoutParams = lp
        }
        container.addView(downloadBtn)

        val importBtn = MaterialButton(context).apply {
            text = "导入本地模型包 (.zip)"
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(6)
            layoutParams = lp
        }
        container.addView(importBtn)
        container.addView(uninstallBtn)

        val clearBtn = MaterialButton(context).apply {
            text = "清理全部 B2 模型缓存"
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = dp(6)
            layoutParams = lp
        }
        container.addView(clearBtn)

        fun setActionsEnabled(enabled: Boolean) {
            presetBtn.isEnabled = enabled
            downloadBtn.isEnabled = enabled
            importBtn.isEnabled = enabled
            uninstallBtn.isEnabled = enabled
            clearBtn.isEnabled = enabled
        }

        renderStatus()

        enableSwitch.setOnCheckedChangeListener { _, checked ->
            B2OcrPreferences.setEnabled(context, checked)
            renderStatus()
            onStateChanged()
        }

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle("漫画专用离线 OCR（B2）")
            .setView(scroll)
            .setPositiveButton("保存并关闭") { _, _ ->
                val raw = urlInput.text?.toString().orEmpty()
                if (raw.isNotBlank() && B2OcrPreferences.validateManifestUrl(raw) == null) {
                    Toast.makeText(context, "Manifest URL 格式无效，未保存地址", Toast.LENGTH_SHORT).show()
                } else {
                    B2OcrPreferences.setManifestUrl(context, raw)
                }
                onStateChanged()
            }
            .create()

        downloadBtn.setOnClickListener {
            val validated = B2OcrPreferences.validateManifestUrl(urlInput.text?.toString().orEmpty())
            if (validated == null) {
                actionStatus.text = "请先填写合法的 http:// 或 https:// Manifest URL。"
                return@setOnClickListener
            }
            B2OcrPreferences.setManifestUrl(context, validated)
            setActionsEnabled(false)
            actionStatus.text = "正在拉取 Manifest 并校验下载…"
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val req = Request.Builder().url(validated).get().build()
                        val body = httpClient.newCall(req).execute().use { resp ->
                            check(resp.isSuccessful) { "HTTP ${resp.code}" }
                            resp.body?.string() ?: error("Manifest 内容为空")
                        }
                        val manifest = ModelManifest.parse(body)
                        val target = manifest.packs.firstOrNull { currentScript in it.scripts }
                            ?: error("Manifest 中未找到适用于 ${currentScript.displayName} 的模型包")
                        val file = packs.installPack(target).getOrThrow()
                        if (target.fileName.endsWith(".zip", ignoreCase = true)) {
                            ModelPackBundleExtractor.extract(file)
                        }
                        packs.trimToSize()
                        target
                    }
                }
                setActionsEnabled(true)
                result.fold(
                    onSuccess = { entry ->
                        actionStatus.text = "已安装 ${entry.id} v${entry.version}（${B2DiagnosticsFormatter.formatByteSize(entry.sizeBytes)}）"
                        renderStatus()
                        onStateChanged()
                    },
                    onFailure = { err ->
                        actionStatus.text = "下载或校验失败：${err.message ?: err.javaClass.simpleName}"
                    }
                )
            }
        }

        importBtn.setOnClickListener {
            dialog.dismiss()
            onRequestLocalZipImport()
        }

        uninstallBtn.setOnClickListener {
            val available = packs.listInstalledPacks().groupBy { it.entry.id }
                .filterValues { versions -> versions.none { it.activeLeaseCount > 0 } }
            if (available.isEmpty()) {
                actionStatus.text = "暂无可卸载的模型包，请在模型停止使用后重试。"
                return@setOnClickListener
            }
            val ids = available.keys.toTypedArray()
            MaterialAlertDialogBuilder(context)
                .setTitle("选择要卸载的模型包（仅列出未占用的包）")
                .setItems(ids) { _, index ->
                    val id = ids[index]
                    MaterialAlertDialogBuilder(context)
                        .setTitle("卸载模型包？")
                        .setMessage("将删除模型包 $id 的所有已安装版本。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("卸载") { _, _ ->
                            setActionsEnabled(false)
                            scope.launch {
                                val removed = withContext(Dispatchers.IO) {
                                    runCatching { packs.uninstallPack(id) }.getOrDefault(false)
                                }
                                setActionsEnabled(true)
                                actionStatus.text = if (removed) "已卸载模型包 $id" else "未能卸载 $id，请检查模型是否仍在使用。"
                                renderStatus()
                                onStateChanged()
                            }
                        }
                        .show()
                }
                .setNegativeButton("取消", null)
                .show()
        }

        clearBtn.setOnClickListener {
            setActionsEnabled(false)
            scope.launch {
                withContext(Dispatchers.IO) { packs.trimToSize(0L) }
                setActionsEnabled(true)
                actionStatus.text = "已清理未占用的 B2 模型缓存。"
                renderStatus()
                onStateChanged()
            }
        }

        dialog.show()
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
                scripts = setOf(script)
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
