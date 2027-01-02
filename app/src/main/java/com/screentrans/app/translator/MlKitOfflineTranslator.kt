package com.screentrans.app.translator

import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentifier
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.screentrans.app.model.LangCode
import com.screentrans.app.model.TranslationRequest
import com.screentrans.app.model.TranslatorConfig
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val MODEL_CHECK_TIMEOUT_MS = 2_000L
private const val MODEL_DOWNLOAD_TIMEOUT_MS = 8_000L
private const val OFFLINE_BATCH_TIMEOUT_MS = 20_000L
private const val FALLBACK_BATCH_TIMEOUT_MS = 2_000L
private const val PRELOAD_TIMEOUT_MS = 120_000L

internal suspend fun withOfflineFallbackBudget(
    translate: suspend () -> Result<List<String>>
): Result<List<String>> = withTimeoutOrNull(FALLBACK_BATCH_TIMEOUT_MS) { translate() }
    ?: Result.failure(TranslationException.NetworkError(TranslationFeedback.OFFLINE_TIMEOUT))

/** 仅把本层的超时转成可展示的错误。翻页、停止服务或上层超时仍按协程取消传播。 */
internal suspend fun prepareOfflineModels(
    isDownloaded: suspend () -> Boolean,
    installedModelsOnly: Boolean = false,
    download: suspend () -> Unit
) {
    val ready = try {
        withTimeoutOrNull(MODEL_CHECK_TIMEOUT_MS) { isDownloaded() }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false // 本地查询不可用时仍可尝试有时限的按需下载。
    } ?: throw TranslationException.NetworkError(TranslationFeedback.MODEL_CHECK_TIMEOUT)
    if (ready) return
    if (installedModelsOnly) throw TranslationException.NetworkError(TranslationFeedback.MODEL_UNAVAILABLE)

    val completed = try {
        withTimeoutOrNull(MODEL_DOWNLOAD_TIMEOUT_MS) { download() }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        throw TranslationException.NetworkError(TranslationFeedback.MODEL_UNAVAILABLE)
    }
    if (completed == null) throw TranslationException.NetworkError(TranslationFeedback.MODEL_DOWNLOAD_TIMEOUT)
}

/**
 * 基于 Google ML Kit On-Device Translation 的本机离线神经机器翻译引擎。
 *
 * - 当用户未在 App 内配置或未启用在线翻译 API 时，作为默认翻译引擎自动接管；
 * - 首次使用某个语言对时自动按需下载约 30MB 离线模型包，下载完成后即可完全断网离线翻译；
 * - 当源语言选择「自动检测」时，结合 ML Kit Language Identification 与字符脚本启发式识别语种。
 */
class MlKitOfflineTranslator : TranslationEngine {
    override val id = PROVIDER_ID
    override val displayName = "离线机翻（Google ML Kit）"
    override val description = "未填写在线 API 时自动启用，使用本机端侧翻译模型（首次按语言对下载约 30MB 后永久离线可用）"

    private val directExecutor = Executor { it.run() }
    private val clients = mutableMapOf<Pair<String, String>, Translator>()
    private var languageIdentifier: LanguageIdentifier? = null

    override suspend fun translateBatch(
        request: TranslationRequest,
        config: TranslatorConfig
    ): Result<List<String>> {
        if (request.texts.isEmpty()) return Result.success(emptyList())
        // 整批共用上限，避免多语种、多气泡的识别或翻译回调逐条累积等待。
        return withTimeoutOrNull(OFFLINE_BATCH_TIMEOUT_MS) { translateOffline(request) }
            ?: Result.failure(TranslationException.NetworkError(TranslationFeedback.OFFLINE_TIMEOUT))
    }

    // An online retry has already used its latency budget. Never start a model download
    // here. Normal offline mode and explicit model installation retain their own budgets.
    internal suspend fun translateWithInstalledModels(request: TranslationRequest): Result<List<String>> =
        withOfflineFallbackBudget { translateOffline(request, installedModelsOnly = true) }

    private suspend fun translateOffline(
        request: TranslationRequest,
        installedModelsOnly: Boolean = false
    ): Result<List<String>> {
        return withContext(Dispatchers.Default) {
            try {
                val targetCode = toMlKitLanguage(request.targetLang)
                    ?: return@withContext Result.failure(
                        TranslationException.NotConfigured("离线翻译暂不支持目标语言：${request.targetLang.displayName}")
                    )

                val fixedSource = if (request.sourceLang == LangCode.AUTO) {
                    null
                } else {
                    toMlKitLanguage(request.sourceLang)
                }

                val outputs = ArrayList<String>(request.texts.size)
                val preparedSources = mutableSetOf<String>()
                for (rawText in request.texts) {
                    ensureActive()
                    val text = applyGlossary(rawText, request.glossary)
                    if (text.isBlank()) {
                        outputs.add(text)
                        continue
                    }

                    val sourceCode = fixedSource ?: detectSourceLanguage(text, targetCode)
                    if (sourceCode == targetCode) {
                        outputs.add(text)
                        continue
                    }

                    val translator = getOrCreateTranslator(sourceCode, targetCode)
                    if (preparedSources.add(sourceCode)) {
                        prepareOfflineModels(
                            isDownloaded = {
                                val manager = RemoteModelManager.getInstance()
                                // English is built into ML Kit and has no downloadable language pack.
                                listOf(sourceCode, targetCode).all { code ->
                                    if (code == TranslateLanguage.ENGLISH) return@all true
                                    val model = TranslateRemoteModel.Builder(code).build()
                                    manager.isModelDownloaded(model).awaitResult()
                                }
                            },
                            installedModelsOnly = installedModelsOnly,
                            download = {
                                translator.downloadModelIfNeeded(DownloadConditions.Builder().build()).awaitResult()
                                Unit // ML Kit 的 Task<Void> 成功时 result 为 null。
                            }
                        )
                    }

                    val normalizedInput = normalizeOfflineSourceText(text, sourceCode)
                    val translated = translator.translate(normalizedInput).awaitResult()
                    outputs.add(translated)
                }
                Result.success(outputs)
            } catch (e: CancellationException) {
                throw e
            } catch (e: TranslationException) {
                Result.failure(e)
            } catch (_: Exception) {
                Result.failure(TranslationException.NetworkError(TranslationFeedback.OFFLINE_FAILED))
            }
        }
    }

    /**
     * 供主界面「下载离线语言包」按钮调用，预先下载指定语言对所需模型。
     */
    suspend fun ensureModelsDownloaded(source: LangCode, target: LangCode): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                val targetCode = toMlKitLanguage(target)
                    ?: return@withContext Result.failure(
                        TranslationException.NotConfigured("暂不支持下载 ${target.displayName} 离线包")
                    )
                val sourceCodes = if (source == LangCode.AUTO) {
                    // 自动检测模式下，预下载常用源语种（英/日/韩）与目标语种
                    listOf(TranslateLanguage.ENGLISH, TranslateLanguage.JAPANESE, TranslateLanguage.KOREAN)
                        .filter { it != targetCode }
                } else {
                    val code = toMlKitLanguage(source)
                        ?: return@withContext Result.failure(
                            TranslationException.NotConfigured("暂不支持下载 ${source.displayName} 离线包")
                        )
                    if (code == targetCode) emptyList() else listOf(code)
                }

                val conditions = DownloadConditions.Builder().build()
                // 主界面主动预下载不占用截屏流水线，允许在慢速网络上等待更久。
                withTimeoutOrNull(PRELOAD_TIMEOUT_MS) {
                    if (sourceCodes.isEmpty()) {
                        val model = TranslateRemoteModel.Builder(targetCode).build()
                        RemoteModelManager.getInstance().download(model, conditions).awaitResult()
                    } else {
                        for (src in sourceCodes) {
                            ensureActive()
                            val translator = getOrCreateTranslator(src, targetCode)
                            translator.downloadModelIfNeeded(conditions).awaitResult()
                        }
                    }
                    Result.success(Unit)
                } ?: Result.failure(TranslationException.NetworkError("离线语言包下载超时，请检查网络后重试"))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Result.failure(
                    TranslationException.NetworkError("离线语言包下载失败，请检查网络连接（需能访问 Google ML Kit 模型服务）")
                )
            }
        }

    /**
     * 查询本机已下载的 ML Kit 离线翻译语言代码集合（如 "en", "ja", "zh"）。
     */
    suspend fun getDownloadedLanguageCodes(): Set<String> = withContext(Dispatchers.IO) {
        try {
            withTimeoutOrNull(MODEL_CHECK_TIMEOUT_MS) {
                RemoteModelManager.getInstance()
                    .getDownloadedModels(TranslateRemoteModel::class.java)
                    .awaitResult()
                    .map { it.language }.toSet()
            }.orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptySet()
        }
    }

    @Synchronized
    fun close() {
        clients.values.forEach { runCatching { it.close() } }
        clients.clear()
        runCatching { languageIdentifier?.close() }
        languageIdentifier = null
    }

    @Synchronized
    private fun getOrCreateTranslator(sourceCode: String, targetCode: String): Translator {
        return clients.getOrPut(sourceCode to targetCode) {
            val options = TranslatorOptions.Builder()
                .setSourceLanguage(sourceCode)
                .setTargetLanguage(targetCode)
                .build()
            Translation.getClient(options)
        }
    }

    @Synchronized
    private fun getOrCreateIdentifier(): LanguageIdentifier {
        return languageIdentifier ?: LanguageIdentification.getClient().also {
            languageIdentifier = it
        }
    }

    private suspend fun detectSourceLanguage(text: String, fallbackTarget: String): String {
        val detected = try {
            withTimeoutOrNull(MODEL_CHECK_TIMEOUT_MS) {
                getOrCreateIdentifier().identifyLanguage(text).awaitResult()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }

        if (!detected.isNullOrBlank() && detected != "und") {
            val normalized = when {
                detected.startsWith("zh", ignoreCase = true) -> TranslateLanguage.CHINESE
                else -> TranslateLanguage.fromLanguageTag(detected)
            }
            if (normalized != null) return normalized
        }
        return heuristicLanguage(text, fallbackTarget)
    }

    private fun heuristicLanguage(text: String, targetCode: String): String {
        var kana = 0
        var hangul = 0
        var han = 0
        for (ch in text) {
            when (ch.code) {
                in 0x3040..0x30FF -> kana++
                in 0xAC00..0xD7AF, in 0x1100..0x11FF -> hangul++
                in 0x4E00..0x9FFF -> han++
            }
        }
        return when {
            kana > 0 -> TranslateLanguage.JAPANESE
            hangul > 0 -> TranslateLanguage.KOREAN
            han > 0 -> TranslateLanguage.CHINESE
            targetCode == TranslateLanguage.ENGLISH -> TranslateLanguage.CHINESE
            else -> TranslateLanguage.ENGLISH
        }
    }

    private fun applyGlossary(text: String, glossary: Map<String, String>): String {
        if (glossary.isEmpty()) return text
        val terms = glossary.keys.filter { it.isNotBlank() }.sortedByDescending { it.length }
        if (terms.isEmpty()) return text
        val regex = Regex(terms.joinToString("|") { Regex.escape(it) })
        return regex.replace(text) { glossary.getValue(it.value) }
    }

    private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { cont ->
        addOnCompleteListener(directExecutor) { task ->
            if (!cont.isActive) return@addOnCompleteListener
            when {
                // SDK 自行取消与用户取消不同，前者要报告失败。后者由 cont.isActive 排除。
                task.isCanceled -> cont.resumeWithException(IllegalStateException("ML Kit 任务已取消"))
                task.isSuccessful -> cont.resume(task.result)
                else -> cont.resumeWithException(
                    task.exception ?: IllegalStateException("ML Kit 任务执行失败")
                )
            }
        }
    }

    companion object {
        const val PROVIDER_ID = "offline_mlkit"

        private val punctuationRun = Regex("[!?！？]+")

        private fun isHanOrKana(code: Int): Boolean = when (code) {
            in 0x3040..0x30FF, in 0x31F0..0x31FF, in 0xFF66..0xFF9F,
            in 0x3400..0x9FFF, in 0xF900..0xFAFF, in 0x20000..0x323AF ->
                Character.isLetter(code)
            else -> false
        }

        // ML Kit 可能在半角标点处截断后文。整组处理，避免在「！？」中间插入空格。
        internal fun normalizeOfflineSourceText(text: String, sourceCode: String): String {
            if ("://" in text) return text
            if (sourceCode != TranslateLanguage.JAPANESE && sourceCode != TranslateLanguage.CHINESE &&
                text.indices.none { isHanOrKana(text.codePointAt(it)) }
            ) return text

            return punctuationRun.replace(text) { match ->
                val start = match.range.first
                val end = match.range.last + 1
                val next = if (end < text.length) text.codePointAt(end) else -1
                val touchesCjk = (start > 0 && isHanOrKana(text.codePointBefore(start))) ||
                    isHanOrKana(next)
                val run = if (touchesCjk) {
                    match.value.replace('!', '！').replace('?', '？')
                } else {
                    match.value
                }
                if (run.last() in "！？" && Character.isLetterOrDigit(next)) "$run " else run
            }
        }

        fun toMlKitLanguage(lang: LangCode): String? = when (lang) {
            LangCode.AUTO -> null
            LangCode.ZH_CN, LangCode.ZH_TW -> TranslateLanguage.CHINESE
            LangCode.EN -> TranslateLanguage.ENGLISH
            LangCode.JA -> TranslateLanguage.JAPANESE
            LangCode.KO -> TranslateLanguage.KOREAN
        }

        fun labelForCode(code: String): String = when (code) {
            TranslateLanguage.CHINESE -> "中文"
            TranslateLanguage.ENGLISH -> "英语"
            TranslateLanguage.JAPANESE -> "日语"
            TranslateLanguage.KOREAN -> "韩语"
            else -> code
        }
    }
}
