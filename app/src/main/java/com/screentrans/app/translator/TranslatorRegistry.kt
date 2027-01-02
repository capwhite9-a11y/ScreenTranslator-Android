package com.screentrans.app.translator

import android.content.Context
import com.screentrans.app.model.ApiProtocol
import com.screentrans.app.model.AuthMode
import com.screentrans.app.model.GlossaryInjectMode
import com.screentrans.app.model.GlossaryTerm
import com.screentrans.app.model.LangCode
import com.screentrans.app.model.TranslationItem
import com.screentrans.app.model.TranslationRequest
import com.screentrans.app.model.TranslatorConfig
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

data class TranslationOutcome(
    val translations: List<String>,
    val engineId: String,
    val engineLabel: String,
    val usedOfflineFallback: Boolean
)

/** 匿名远端批次计时，跨重试统计，不携带任何请求或响应内容。 */
data class OnlineRequestStageTiming(
    val phase: String,
    val itemCount: Int,
    val durationMs: Long? = null,
    val cachedCount: Int = 0,
    val attemptCount: Int = 1,
    val success: Boolean = true,
    val failureKind: String? = null,
    val head: Boolean = false,
    val acceptedCount: Int? = null,
    val attemptedItems: Int? = null
)

data class RegionTranslationOutcome(
    val translationsById: Map<String, String>,
    val engineId: String,
    val engineLabel: String,
    val usedOfflineFallback: Boolean,
    val cachedRegionIds: Set<String> = emptySet(),
    val rawTranslationsById: Map<String, String> = translationsById,
    val usedVisionContext: Boolean = false,
    val historyPagesUsed: Int = 0,
    val matchedGlossaryCount: Int = 0,
    val attemptedVisionContext: Boolean = false,
    val attemptedHistoryPages: Int = 0,
    val requestedInputsById: Map<String, String> = emptyMap(),
    val blockedRegionIds: Set<String> = emptySet(),
    val newGlossaryDraftCount: Int = 0,
    /** A changed kana-only result may be inspected in the full text reader, never painted as Chinese. */
    val unresolvedKanaRegionIds: Set<String> = emptySet()
)

/**
 * 翻译引擎注册中心与自动路由层：
 * - 当 App 内已开启并填写在线翻译 API 时，优先使用 [ConfigurableApiTranslator]；
 * - 当未填写或关闭在线 API 时，自动回退到本机 [MlKitOfflineTranslator] 离线机翻；
 * - 统一管理配置持久化、500 条 LRU 译文内存缓存与批量去重。
 */
object TranslatorRegistry {
    const val PROVIDER_AUTO = "auto"
    const val PROVIDER_OFFLINE = MlKitOfflineTranslator.PROVIDER_ID
    const val PROVIDER_ONLINE = ConfigurableApiTranslator.PROVIDER_ID

    private const val PREFS = "translator_configs"
    private const val KEY_GLOSSARY_DRAFTS_JSON = "$PROVIDER_ONLINE.glossaryDraftsJson"
    private val offlineEngine = MlKitOfflineTranslator()
    private val onlineEngine = ConfigurableApiTranslator(defaultParseRetries = 1)
    private val engines = linkedMapOf<String, TranslationEngine>()
    private var memory = TranslationMemoryCache()
    private val slidingHistory = SlidingTranslationHistory()

    // Capture before reading config. A settings change invalidates pending work
    // including a head that has not yet handed its request to the HTTP client.
    @Volatile
    internal var configurationRevision: Long = 0L
        private set
    private val glossaryDraftStore = GlossaryDraftStore()
    private var glossaryDraftsLoaded = false
    private var activeGlossary = emptyMap<String, String>()

    init {
        register(offlineEngine)
        register(onlineEngine)
    }

    fun offlineTranslator(): MlKitOfflineTranslator = offlineEngine

    fun onlineTranslator(): ConfigurableApiTranslator = onlineEngine

    @Synchronized
    fun allEngines(): List<TranslationEngine> = engines.values.toList()

    @Synchronized
    fun getEngine(providerId: String): TranslationEngine = engines[providerId] ?: offlineEngine

    @Synchronized
    fun register(engine: TranslationEngine) {
        if (engines.put(engine.id, engine) != null) clearCache()
    }

    /**
     * 判断当前是否已在 App 内启用并完整配置了在线翻译 API。
     */
    fun isOnlineApiActive(context: Context): Boolean =
        isOnlineApiActive(loadConfig(context, PROVIDER_ONLINE), onlineEngine)

    private fun isOnlineApiActive(config: TranslatorConfig, online: TranslationEngine): Boolean =
        config.enabled && online.isConfigured(config)

    /**
     * 根据会话模式与实际配置解析本次生效引擎与配置。
     * 未填写/未启用在线 API 时自动使用 [MlKitOfflineTranslator] 离线机翻。
     */
    fun resolveActiveEngine(context: Context, providerId: String = PROVIDER_AUTO): Pair<TranslationEngine, TranslatorConfig> {
        if (providerId == PROVIDER_OFFLINE) {
            return offlineEngine to TranslatorConfig(providerId = PROVIDER_OFFLINE)
        }
        if (providerId == PROVIDER_AUTO || providerId == PROVIDER_ONLINE) {
            val onlineConfig = loadConfig(context, PROVIDER_ONLINE)
            return resolveBuiltInEngine(providerId, onlineConfig, offlineEngine, onlineEngine)
        }
        val custom = getEngine(providerId)
        val config = loadConfig(context, custom.id)
        return if (custom.isConfigured(config)) {
            custom to config
        } else {
            offlineEngine to TranslatorConfig(providerId = PROVIDER_OFFLINE)
        }
    }

    private fun resolveBuiltInEngine(
        providerId: String,
        onlineConfig: TranslatorConfig,
        offline: TranslationEngine,
        online: TranslationEngine
    ): Pair<TranslationEngine, TranslatorConfig> =
        if (providerId != PROVIDER_OFFLINE && (isOnlineApiActive(onlineConfig, online) ||
                onlineConfig.requiresOnlineTranslation)) {
            // 服务层在编码前读取这份配置。只调整本次运行时开关，保留用户保存的偏好。
            val effectiveConfig = if (online is ConfigurableApiTranslator && FastTextPage.enabled(onlineConfig)) {
                FastTextPage.effective(onlineConfig)
            } else if (online is ConfigurableApiTranslator &&
                onlineConfig.protocol == ApiProtocol.OPENAI_COMPAT && onlineConfig.visionContextEnabled &&
                !ConfigurableApiTranslator.supportsVision(onlineConfig)
            ) {
                onlineConfig.copy(visionContextEnabled = false)
            } else {
                onlineConfig
            }
            online to effectiveConfig
        } else {
            offline to TranslatorConfig(providerId = PROVIDER_OFFLINE)
        }

    // Never log the route. Its config contains credentials. Keep one immutable
    // decision from OCR through the last language batch, including early requests.
    internal class PageRoute(
        val revision: Long,
        val providerId: String,
        val engine: TranslationEngine,
        val config: TranslatorConfig
    ) {
        fun allowsFallback(currentRevision: Long, saved: TranslatorConfig): Boolean =
            revision == currentRevision && engine.id == PROVIDER_ONLINE &&
                !config.requiresOnlineTranslation && saved.enabled &&
                saved.protocol == config.protocol && !saved.requiresOnlineTranslation
    }

    @Synchronized
    internal fun pageRoute(context: Context, providerId: String): PageRoute {
        val (engine, config) = resolveActiveEngine(context, providerId)
        return PageRoute(configurationRevision, providerId, engine, config)
    }

    @Synchronized
    private fun fallbackAllowed(context: Context, route: PageRoute): Boolean =
        route.allowsFallback(configurationRevision, loadConfig(context, PROVIDER_ONLINE))

    @Synchronized
    fun loadConfig(context: Context, providerId: String = PROVIDER_ONLINE): TranslatorConfig {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val defaults = TranslatorConfig(providerId = providerId)
        return defaults.copy(
            enabled = prefs.getBoolean("$providerId.enabled", defaults.enabled),
            protocol = ApiProtocol.fromId(prefs.getString("$providerId.protocol", defaults.protocol.id)),
            endpointUrl = prefs.getString("$providerId.endpointUrl", "").orEmpty(),
            apiKey = prefs.getString("$providerId.apiKey", "").orEmpty(),
            authMode = AuthMode.fromId(prefs.getString("$providerId.authMode", defaults.authMode.id)),
            authHeaderName = prefs.getString("$providerId.authHeaderName", defaults.authHeaderName).orEmpty(),
            modelOrAppId = prefs.getString("$providerId.modelOrAppId", "").orEmpty(),
            systemPrompt = prefs.getString("$providerId.systemPrompt", "").orEmpty(),
            requestBodyTemplate = prefs.getString(
                "$providerId.requestBodyTemplate", defaults.requestBodyTemplate
            ).orEmpty(),
            responseJsonPath = prefs.getString(
                "$providerId.responseJsonPath", defaults.responseJsonPath
            ).orEmpty(),
            timeoutMillis = prefs.getLong("$providerId.timeoutMillis", defaults.timeoutMillis),
            extraHeaders = readHeaders(prefs.getString("$providerId.extraHeaders", null)),
            structuredJsonOutput = prefs.getBoolean("$providerId.structuredJsonOutput", defaults.structuredJsonOutput),
            historyContextEnabled = prefs.getBoolean("$providerId.historyContextEnabled", defaults.historyContextEnabled),
            historyMaxPages = prefs.getInt("$providerId.historyMaxPages", defaults.historyMaxPages)
                .coerceIn(0, TranslatorConfig.MAX_HISTORY_PAGES),
            historyTokenBudget = prefs.getInt("$providerId.historyTokenBudget", defaults.historyTokenBudget)
                .coerceAtLeast(0),
            historyChunkedResetEnabled = prefs.getBoolean(
                "$providerId.historyChunkedResetEnabled",
                defaults.historyChunkedResetEnabled
            ),
            glossaryMode = GlossaryInjectMode.fromId(
                prefs.getString("$providerId.glossaryMode", defaults.glossaryMode.id)
            ),
            glossaryRawText = prefs.getString("$providerId.glossaryRawText", defaults.glossaryRawText).orEmpty(),
            autoGlossaryExtractEnabled = prefs.getBoolean(
                "$providerId.autoGlossaryExtractEnabled",
                defaults.autoGlossaryExtractEnabled
            ),
            visionContextEnabled = prefs.getBoolean("$providerId.visionContextEnabled", defaults.visionContextEnabled),
            earlyTranslationEnabled = prefs.getBoolean("$providerId.earlyTranslationEnabled", defaults.earlyTranslationEnabled),
            repairTranslationEnabled = prefs.getBoolean("$providerId.repairTranslationEnabled", defaults.repairTranslationEnabled),
            fastTextEnabled = prefs.getBoolean("$providerId.fastTextEnabled", defaults.fastTextEnabled),
            onlineOnlyEnabled = prefs.getBoolean("$providerId.onlineOnlyEnabled", defaults.onlineOnlyEnabled)
        )
    }

    private fun readHeaders(value: String?): Map<String, String> {
        if (value.isNullOrBlank()) return emptyMap()
        return try {
            val headers = JSONObject(value)
            headers.keys().asSequence().associateWith { headers.getString(it) }
        } catch (_: JSONException) {
            emptyMap()
        }
    }

    // MODE_PRIVATE 限制应用间访问，allowBackup=false 禁止云备份。
    @Synchronized
    fun saveConfig(context: Context, config: TranslatorConfig) {
        configurationRevision++
        val id = config.providerId
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("$id.enabled", config.enabled)
            .putString("$id.protocol", config.protocol.id)
            .putString("$id.endpointUrl", config.endpointUrl)
            .putString("$id.apiKey", config.apiKey)
            .putString("$id.authMode", config.authMode.id)
            .putString("$id.authHeaderName", config.authHeaderName)
            .putString("$id.modelOrAppId", config.modelOrAppId)
            .putString("$id.systemPrompt", config.systemPrompt)
            .putString("$id.requestBodyTemplate", config.requestBodyTemplate)
            .putString("$id.responseJsonPath", config.responseJsonPath)
            .putLong("$id.timeoutMillis", config.timeoutMillis)
            .putString("$id.extraHeaders", JSONObject(config.extraHeaders).toString())
            .putBoolean("$id.structuredJsonOutput", config.structuredJsonOutput)
            .putBoolean("$id.historyContextEnabled", config.historyContextEnabled)
            .putInt("$id.historyMaxPages", config.historyMaxPages.coerceIn(0, TranslatorConfig.MAX_HISTORY_PAGES))
            .putInt("$id.historyTokenBudget", config.historyTokenBudget.coerceAtLeast(0))
            .putBoolean("$id.historyChunkedResetEnabled", config.historyChunkedResetEnabled)
            .putString("$id.glossaryMode", config.glossaryMode.id)
            .putString("$id.glossaryRawText", config.glossaryRawText)
            .putBoolean("$id.autoGlossaryExtractEnabled", config.autoGlossaryExtractEnabled)
            .putBoolean("$id.visionContextEnabled", config.visionContextEnabled)
            .putBoolean("$id.earlyTranslationEnabled", config.earlyTranslationEnabled)
            .putBoolean("$id.repairTranslationEnabled", config.repairTranslationEnabled)
            .putBoolean("$id.fastTextEnabled", config.fastTextEnabled)
            .putBoolean("$id.onlineOnlyEnabled", config.onlineOnlyEnabled)
            .apply()
        clearCache()
        clearTranslationHistory()
        slidingHistory.setEvictionMode(evictionModeFor(config))
    }

    /**
     * 清空在线 API 配置并自动切回离线机翻。
     */
    @Synchronized
    fun clearOnlineConfig(context: Context) {
        saveConfig(context, TranslatorConfig(providerId = PROVIDER_ONLINE, enabled = false))
        glossaryDraftStore.clearAll()
        glossaryDraftsLoaded = true
        persistGlossaryDrafts(context)
    }

    @Synchronized
    fun clearCache() {
        memory = TranslationMemoryCache()
        activeGlossary = emptyMap()
    }

    @Synchronized
    fun clearTranslationHistory() {
        slidingHistory.clear()
    }

    @Synchronized
    fun translationHistorySize(): Int = slidingHistory.size()

    @Synchronized
    fun translationHistoryStats(): HistoryCacheStats = slidingHistory.cacheStats()

    @Synchronized
    fun pendingGlossaryDrafts(context: Context): List<GlossaryDraftEntry> =
        ensureGlossaryDraftsLoaded(context).pendingDrafts()

    @Synchronized
    fun acceptGlossaryDraft(
        context: Context,
        src: String,
        editedDst: String? = null,
        editedNote: String? = null
    ): String? {
        val store = ensureGlossaryDraftsLoaded(context)
        val line = store.acceptDraft(src, editedDst, editedNote) ?: return null
        persistGlossaryDrafts(context)
        return line
    }

    internal fun appendSakuraGlossaryLine(existingRaw: String, sakuraLine: String): String {
        val current = existingRaw.trimEnd()
        if (sakuraLine.isBlank() || current.lineSequence().any { it == sakuraLine }) return current
        return if (current.isEmpty()) sakuraLine else "$current\n$sakuraLine"
    }

    private fun appendAcceptedTerm(raw: String, sakuraLine: String): String {
        val text = raw.removePrefix("\uFEFF").trim()
        if (!text.startsWith('[') || !text.endsWith(']')) return appendSakuraGlossaryLine(raw, sakuraLine)

        // JSON 解析器不会读取数组外的 Sakura 行。保留原数组中的字段和排版，只插入新词条。
        val term = TranslationGlossary.parse(sakuraLine).terms.single()
        if (term in TranslationGlossary.parse(raw).terms) return raw
        val item = JSONObject().put("src", term.source).put("dst", term.target).put("note", term.note)
        val prefix = raw.trimEnd().dropLast(1).trimEnd()
        val separator = if (prefix.endsWith('[')) "" else ","
        return "$prefix$separator$item]"
    }

    internal fun withAcceptedGlossaryLine(config: TranslatorConfig, sakuraLine: String): TranslatorConfig =
        config.copy(
            glossaryRawText = appendAcceptedTerm(config.glossaryRawText, sakuraLine),
            glossaryMode = when (config.glossaryMode) {
                GlossaryInjectMode.OFF -> GlossaryInjectMode.MATCHING_ONLY
                else -> config.glossaryMode
            }
        )

    @Synchronized
    fun acceptAndPersistGlossaryDraft(
        context: Context,
        src: String,
        editedDst: String? = null,
        editedNote: String? = null
    ): String? {
        val line = acceptGlossaryDraft(context, src, editedDst, editedNote) ?: return null
        configurationRevision++
        val updated = withAcceptedGlossaryLine(loadConfig(context, PROVIDER_ONLINE), line)
        // 只让译文缓存失效。完整的 saveConfig 还会清掉阅读中的跨页对话。
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("$PROVIDER_ONLINE.glossaryRawText", updated.glossaryRawText)
            .putString("$PROVIDER_ONLINE.glossaryMode", updated.glossaryMode.id)
            .apply()
        clearCache()
        return line
    }

    @Synchronized
    fun ignoreGlossaryDraft(context: Context, src: String): Boolean {
        val store = ensureGlossaryDraftsLoaded(context)
        val changed = store.ignoreDraft(src)
        if (changed) persistGlossaryDrafts(context)
        return changed
    }

    @Synchronized
    fun clearPendingGlossaryDrafts(context: Context) {
        val store = ensureGlossaryDraftsLoaded(context)
        store.clearPending()
        persistGlossaryDrafts(context)
    }

    @Synchronized
    private fun ensureGlossaryDraftsLoaded(context: Context): GlossaryDraftStore {
        if (!glossaryDraftsLoaded) {
            val raw = context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_GLOSSARY_DRAFTS_JSON, null)
            if (!raw.isNullOrBlank()) {
                glossaryDraftStore.restoreFromJson(raw)
            }
            glossaryDraftsLoaded = true
        }
        return glossaryDraftStore
    }

    @Synchronized
    private fun persistGlossaryDrafts(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_GLOSSARY_DRAFTS_JSON, glossaryDraftStore.toJson())
            .apply()
    }

    private fun evictionModeFor(config: TranslatorConfig): HistoryEvictionMode =
        if (config.historyChunkedResetEnabled) HistoryEvictionMode.CHUNKED_RESET else HistoryEvictionMode.SLIDING

    fun closeOfflineTranslators() {
        offlineEngine.close()
    }

    suspend fun translateWithCache(
        context: Context,
        request: TranslationRequest,
        providerId: String = PROVIDER_AUTO
    ): Result<List<String>> = translateWithCacheAndMeta(context, request, providerId).map { it.translations }

    suspend fun translateWithCacheAndMeta(
        context: Context,
        request: TranslationRequest,
        providerId: String = PROVIDER_AUTO
    ): Result<TranslationOutcome> {
        val (engine, config) = withContext(Dispatchers.IO) {
            resolveActiveEngine(context, providerId)
        }
        val cache = synchronized(this) {
            if (activeGlossary != request.glossary) {
                clearCache()
                activeGlossary = request.glossary.toMap()
            }
            memory
        }
        return translateResolved(request, providerId, engine, config, cache)
    }

    /** 允许在无 Android 配置存储的 JVM 测试中使用相同的路由及批处理逻辑。 */
    internal suspend fun translateWithCacheAndMeta(
        request: TranslationRequest,
        onlineConfig: TranslatorConfig,
        offline: TranslationEngine,
        online: TranslationEngine,
        providerId: String = PROVIDER_AUTO
    ): Result<TranslationOutcome> {
        val (engine, config) = resolveBuiltInEngine(providerId, onlineConfig, offline, online)
        return translateResolved(request, providerId, engine, config, TranslationMemoryCache())
    }

    /**
     * 按稳定区域 ID 批量翻译（带缓存与批内同文去重），切换引擎绝不修改原文坐标。
     */
    internal suspend fun translateRegionsWithCache(
        context: Context,
        items: List<TranslationItem>,
        sourceLang: LangCode,
        targetLang: LangCode,
        route: PageRoute,
        glossary: Map<String, String> = emptyMap(),
        isStillValid: () -> Boolean = { true },
        pageSignature: String? = null,
        visionImageDataUrl: String? = null,
        history: SlidingTranslationHistory = slidingHistory,
        streamObserver: TranslationStreamObserver? = null,
        onStageTiming: ((OnlineRequestStageTiming) -> Unit)? = null
    ): Result<RegionTranslationOutcome> {
        val revision = route.revision
        if (revision != configurationRevision || !isStillValid()) throw CancellationException("stale_translation_version")
        val historyGeneration = history.currentGeneration()
        val engine = route.engine
        val config = route.config
        val providerId = route.providerId
        val cache = synchronized(this) {
            if (activeGlossary != glossary) {
                clearCache()
                activeGlossary = glossary.toMap()
            }
            memory
        }
        val draftStore = withContext(Dispatchers.IO) {
            if (config.autoGlossaryExtractEnabled) ensureGlossaryDraftsLoaded(context) else null
        }
        return translateRegionsResolved(
            candidates = items,
            sourceLang = sourceLang,
            targetLang = targetLang,
            glossary = glossary,
            providerId = providerId,
            engine = engine,
            config = config,
            cache = cache,
            offline = offlineEngine,
            fallbackAllowed = { fallbackAllowed(context, route) },
            isStillValid = { revision == configurationRevision && isStillValid() },
            pageSignature = pageSignature,
            visionImageDataUrl = visionImageDataUrl,
            history = history,
            historyGeneration = historyGeneration,
            draftStore = draftStore,
            onDraftsUpdated = { persistGlossaryDrafts(context) },
            streamObserver = streamObserver,
            onStageTiming = onStageTiming
        )
    }

    /** 供纯 JVM 单测复用的按区域 ID 路由、缓存隔离与离线回退入口。 */
    internal suspend fun translateRegionsWithCache(
        items: List<TranslationItem>,
        sourceLang: LangCode,
        targetLang: LangCode,
        onlineConfig: TranslatorConfig,
        offline: TranslationEngine,
        online: TranslationEngine,
        providerId: String = PROVIDER_AUTO,
        glossary: Map<String, String> = emptyMap(),
        cache: TranslationMemoryCache = TranslationMemoryCache(),
        isStillValid: () -> Boolean = { true },
        pageSignature: String? = null,
        visionImageDataUrl: String? = null,
        history: SlidingTranslationHistory = slidingHistory,
        draftStore: GlossaryDraftStore? = null,
        fallbackAllowed: () -> Boolean = { !onlineConfig.requiresOnlineTranslation },
        streamObserver: TranslationStreamObserver? = null,
        onStageTiming: ((OnlineRequestStageTiming) -> Unit)? = null
    ): Result<RegionTranslationOutcome> {
        val historyGeneration = history.currentGeneration()
        val (engine, config) = resolveBuiltInEngine(providerId, onlineConfig, offline, online)
        return translateRegionsResolved(
            candidates = items,
            sourceLang = sourceLang,
            targetLang = targetLang,
            glossary = glossary,
            providerId = providerId,
            engine = engine,
            config = config,
            cache = cache,
            offline = offline,
            fallbackAllowed = fallbackAllowed,
            isStillValid = isStillValid,
            pageSignature = pageSignature,
            visionImageDataUrl = visionImageDataUrl,
            history = history,
            historyGeneration = historyGeneration,
            draftStore = draftStore,
            streamObserver = streamObserver,
            onStageTiming = onStageTiming
        )
    }

    private fun formatEngineLabel(engine: TranslationEngine, config: TranslatorConfig): String =
        when (engine.id) {
            PROVIDER_OFFLINE -> "离线机翻 · Google ML Kit"
            PROVIDER_ONLINE -> "在线 API · ${config.protocol.displayName.substringBefore('（')}"
            else -> engine.displayName
        }

    private fun buildCacheScope(
        providerId: String,
        engine: TranslationEngine,
        config: TranslatorConfig,
        glossary: Map<String, String>,
        glossaryMode: GlossaryInjectMode = config.glossaryMode,
        glossaryFingerprint: String = ""
    ): String {
        // 语言对由 cache.get/put 单独传入。长度前缀避免术语或 URL 中的分隔符产生歧义。
        return buildString {
            fun field(value: String) {
                append(value.length).append(':').append(value)
            }
            field(providerId)
            field(engine.id)
            field(config.protocol.id)
            field(config.endpointUrl)
            field(config.modelOrAppId)
            field(config.systemPrompt.hashCode().toString())
            field(config.systemPrompt)
            field(config.structuredJsonOutput.toString())
            field(config.autoGlossaryExtractEnabled.toString())
            if (config.repairTranslationEnabled) field("repair-v2")
            if (FastTextPage.enabled(config)) field("fast-text-v1")
            field(glossaryMode.id)
            field(glossaryFingerprint)
            glossary.toSortedMap().forEach { (key, value) ->
                field(key)
                field(value)
            }
        }
    }

    private fun mergeGlossaryTerms(
        parsedTerms: List<GlossaryTerm>,
        legacyGlossary: Map<String, String>
    ): List<GlossaryTerm> {
        if (parsedTerms.isEmpty() && legacyGlossary.isEmpty()) return emptyList()
        val merged = LinkedHashMap<String, GlossaryTerm>(parsedTerms.size + legacyGlossary.size)
        for (term in parsedTerms) {
            val src = term.source.trim()
            val dst = term.target.trim()
            if (src.isNotEmpty() && dst.isNotEmpty()) {
                merged[src] = term.copy(source = src, target = dst)
            }
        }
        for ((rawSrc, rawDst) in legacyGlossary) {
            val src = rawSrc.trim()
            val dst = rawDst.trim()
            if (src.isNotEmpty() && dst.isNotEmpty()) {
                merged[src] = GlossaryTerm(source = src, target = dst)
            }
        }
        return merged.values.toList()
    }

    private fun computeDefaultPageSignature(items: List<TranslationItem>): String = buildString {
        for (item in items) {
            val norm = TranslationMemoryCache.normalize(item.text)
            append(item.regionId.length).append(':').append(item.regionId)
            append('|')
            append(norm.length).append(':').append(norm)
            append(';')
        }
    }.hashCode().toUInt().toString(16)

    /** A read-only, frame-scoped head start. No drafts, history, fallback or cache
     * writes until the final resolver has validated and assembled the entire page. */
    internal fun beginEarly(
        scope: CoroutineScope,
        regions: List<com.screentrans.app.model.TextRegion>,
        items: List<TranslationItem>,
        sourceLang: LangCode,
        targetLang: LangCode,
        providerId: String,
        config: TranslatorConfig,
        isStillValid: () -> Boolean,
        onStageTiming: (OnlineRequestStageTiming) -> Unit,
        history: SlidingTranslationHistory = slidingHistory,
        cache: TranslationMemoryCache = synchronized(this) { memory }
    ): EarlyTranslation? {
        if (!config.earlyTranslationEnabled || !config.enabled || config.protocol != ApiProtocol.OPENAI_COMPAT ||
            config.visionContextEnabled || config.autoGlossaryExtractEnabled ||
            sourceLang !in setOf(LangCode.JA, LangCode.KO) || sourceLang == targetLang ||
            !onlineEngine.isConfigured(config) || !isStillValid()) return null
        val safe = TranslationContentFilter.filterOutboundItems(items).allowedItems
            .distinctBy { TranslationMemoryCache.normalize(it.text) }
        if (safe.isEmpty()) return null
        val parsed = if (config.glossaryRawText.isNotBlank()) TranslationGlossary.parse(config.glossaryRawText).terms
            else emptyList()
        val mode = if (parsed.isEmpty()) GlossaryInjectMode.OFF else config.glossaryMode
        val terms = if (mode == GlossaryInjectMode.OFF) emptyList() else
            TranslationGlossary.selectForPage(parsed, mode, safe.map { it.text })
        val key = buildCacheScope(providerId, onlineEngine, config, emptyMap(), mode, TranslationGlossary.fingerprint(terms))
        val fresh = safe.filter {
            cache.get(key, sourceLang.code, targetLang.code, it.text) == null &&
                cache.get(key, LangCode.AUTO.code, targetLang.code, it.text) == null
        }.take(4)
        if (fresh.isEmpty()) return null
        val generation = history.currentGeneration()
        val prior = if (config.historyContextEnabled && config.historyMaxPages > 0) history.snapshotForRequest(
            sourceLang.code + "->" + targetLang.code, null, config.historyMaxPages, config.historyTokenBudget,
            recordStats = false
        ) else emptyList()
        val request = TranslationRequest(
            fresh.map { it.text }, sourceLang, targetLang, terms.associate { it.source to it.target },
            fresh, prior, terms, mode
        )
        var usage = EarlyTranslation.Usage()
        val work = scope.async(Dispatchers.IO) {
            val timer = OnlineBatchTiming(0, onStageTiming, head = true)
            var success = false
            var failure: String? = null
            try {
                var sent = false
                // Never speculate twice. A partial/malformed head is retried only on final approval.
                val result = ConfigurableApiTranslator().translateBatchWithContext(
                    request, config, onHttpAttempt = { count ->
                        if (!isStillValid() || generation != history.currentGeneration()) {
                            throw CancellationException("stale_translation_version")
                        }
                        if (sent || count != fresh.size) throw TranslationException.ParseError("提前批次无效")
                        sent = true
                        timer.onAttempt(count)
                    }
                ) { payload ->
                    usage = EarlyTranslation.Usage(payload.includedHistoryPages, payload.matchedGlossaryCount)
                }
                success = result.getOrNull()?.size == fresh.size
                if (!success) failure = TranslationFeedback.failureCode(result.exceptionOrNull())
                result
            } finally {
                timer.finish(success, failure)
            }
        }
        return EarlyTranslation(request, config, generation, regions, work) { usage }
    }

    private class OnlineBatchTiming(
        private val cachedCount: Int,
        private val emit: (OnlineRequestStageTiming) -> Unit,
        private val head: Boolean = false,
        private val logicalBatchSize: Int? = null
    ) {
        private var itemCount = 0
        private var startedNanos = 0L
        private var attempts = 0
        private var attemptedItems = 0

        @Synchronized
        fun onAttempt(uncachedCount: Int) {
            attemptedItems += uncachedCount
            if (++attempts != 1) return
            // A custom single-text template may represent one logical batch with N calls.
            itemCount = logicalBatchSize ?: uncachedCount
            startedNanos = System.nanoTime()
            notify(OnlineRequestStageTiming("API_REQUEST_START", itemCount, cachedCount = cachedCount))
        }

        @Synchronized
        fun finish(success: Boolean, failureKind: String?) {
            if (attempts == 0) return
            notify(OnlineRequestStageTiming(
                phase = "API_RESPONSE_RECEIVED",
                itemCount = itemCount,
                durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos),
                cachedCount = cachedCount,
                attemptCount = attempts, attemptedItems = attemptedItems,
                success = success, failureKind = failureKind
            ))
        }

        fun onRecovery(count: Int, batches: Int) {
            notify(OnlineRequestStageTiming("API_ONLINE_RECOVERY", count, attemptCount = batches))
        }

        fun onReused(count: Int) {
            notify(OnlineRequestStageTiming("EARLY_TRANSLATION_REUSED", count))
        }

        private fun notify(event: OnlineRequestStageTiming) {
            try {
                emit(if (head) event.copy(head = true) else event)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // 诊断回调失败不影响正常翻译或离线回退。
            }
        }
    }

    private suspend fun translateRegionsResolved(
        candidates: List<TranslationItem>,
        sourceLang: LangCode,
        targetLang: LangCode,
        glossary: Map<String, String>,
        providerId: String,
        engine: TranslationEngine,
        config: TranslatorConfig,
        cache: TranslationMemoryCache,
        offline: TranslationEngine,
        fallbackAllowed: () -> Boolean,
        isStillValid: () -> Boolean,
        pageSignature: String? = null,
        visionImageDataUrl: String? = null,
        history: SlidingTranslationHistory,
        historyGeneration: Long,
        draftStore: GlossaryDraftStore? = null,
        onDraftsUpdated: () -> Unit = {},
        streamObserver: TranslationStreamObserver? = null,
        onStageTiming: ((OnlineRequestStageTiming) -> Unit)? = null,
        installedModelsOnly: Boolean = false
    ): Result<RegionTranslationOutcome> {
        fun checkVersion() {
            if (!isStillValid()) throw CancellationException("stale_translation_version")
        }
        checkVersion()
        val engineLabel = formatEngineLabel(engine, config)
        val usedOfflineFallback = engine.id == PROVIDER_OFFLINE && providerId != PROVIDER_OFFLINE
        // 在查缓存和记录历史前过滤。原页包含额外非正文时，不能复用原页签名或其图像。
        val filtered = if (engine.id == PROVIDER_ONLINE) {
            TranslationContentFilter.filterOutboundItems(candidates)
        } else null
        val items = filtered?.allowedItems ?: candidates
        val blockedIds = filtered?.blockedItems.orEmpty().mapTo(linkedSetOf()) { it.item.regionId }
        if (items.isEmpty()) {
            return Result.success(
                RegionTranslationOutcome(
                    translationsById = emptyMap(),
                    engineId = engine.id,
                    engineLabel = engineLabel,
                    blockedRegionIds = blockedIds,
                    usedOfflineFallback = usedOfflineFallback
                )
            )
        }

        val isOnlineOpenAi = engine.id == PROVIDER_ONLINE && config.protocol == ApiProtocol.OPENAI_COMPAT
        val onlineOnly = engine.id == PROVIDER_ONLINE && config.requiresOnlineTranslation
        val parsedGlossary = if (config.glossaryRawText.isNotBlank()) {
            TranslationGlossary.parse(config.glossaryRawText).terms
        } else {
            emptyList()
        }
        val mergedGlossaryTerms = mergeGlossaryTerms(parsedGlossary, glossary)
        val effectiveGlossaryMode = when {
            mergedGlossaryTerms.isEmpty() -> GlossaryInjectMode.OFF
            config.glossaryMode == GlossaryInjectMode.OFF && glossary.isNotEmpty() -> GlossaryInjectMode.MATCHING_ONLY
            else -> config.glossaryMode
        }
        val selectedGlossaryTerms = if (effectiveGlossaryMode == GlossaryInjectMode.OFF) {
            emptyList()
        } else {
            TranslationGlossary.selectForPage(
                terms = mergedGlossaryTerms,
                mode = effectiveGlossaryMode,
                sourceTexts = items.map { it.text }
            )
        }
        val glossaryFingerprint = TranslationGlossary.fingerprint(selectedGlossaryTerms)
        val effectiveGlossaryMap = LinkedHashMap<String, String>(selectedGlossaryTerms.size).apply {
            for (term in selectedGlossaryTerms) {
                put(term.source, term.target)
            }
        }

        val cacheScope = buildCacheScope(
            providerId = providerId,
            engine = engine,
            config = config,
            glossary = glossary,
            glossaryMode = effectiveGlossaryMode,
            glossaryFingerprint = glossaryFingerprint
        )
        val source = sourceLang.code
        val target = targetLang.code
        val langPairKey = "$source->$target"
        val effectivePageSignature = pageSignature?.trim()?.takeIf { it.isNotEmpty() && blockedIds.isEmpty() }
            ?: computeDefaultPageSignature(items)
        // 纵深防御：仅在在线 OpenAI 兼容协议且用户显式开启视觉开关时才允许传递图像 Data URL。
        val allowedVisionDataUrl = if (
            isOnlineOpenAi &&
            blockedIds.isEmpty() &&
            config.visionContextEnabled &&
            !visionImageDataUrl.isNullOrBlank()
        ) {
            visionImageDataUrl
        } else {
            null
        }
        val historyTurns = if (
            isOnlineOpenAi &&
            config.historyContextEnabled &&
            config.historyMaxPages > 0
        ) {
            history.snapshotForRequest(
                langPairKey = langPairKey,
                currentPageSignature = effectivePageSignature,
                maxPages = config.historyMaxPages,
                tokenBudget = config.historyTokenBudget
            )
        } else {
            emptyList()
        }

        val normalizedKeys = items.map { TranslationMemoryCache.normalize(it.text) }
        val translationsByNorm = mutableMapOf<String, String>()
        val missingByNorm = linkedMapOf<String, TranslationItem>()
        val hitRegionIds = LinkedHashSet<String>()
        val bypassTextCache = allowedVisionDataUrl != null
        var attemptedVision = false
        var attemptedPages = 0
        var usedVision = false
        var usedPages = 0
        var usedTerms = 0
        var extractedDraftCandidates: List<GlossaryDraftCandidate> = emptyList()

        items.forEachIndexed { index, item ->
            val key = normalizedKeys[index]
            if (key in missingByNorm) return@forEachIndexed
            val hit = if (bypassTextCache) {
                translationsByNorm[key]
            } else {
                translationsByNorm[key] ?: cache.get(cacheScope, source, target, key)
            }
            if (hit == null) {
                missingByNorm[key] = item
            } else {
                hitRegionIds.add(item.regionId)
                translationsByNorm[key] = hit
            }
        }

        if (missingByNorm.isNotEmpty()) {
            val pendingItems = missingByNorm.values.toList()
            val pendingRequest = TranslationRequest(
                texts = pendingItems.map { it.text },
                sourceLang = sourceLang,
                targetLang = targetLang,
                glossary = effectiveGlossaryMap,
                items = pendingItems,
                historyTurns = historyTurns,
                glossaryTerms = selectedGlossaryTerms,
                glossaryMode = effectiveGlossaryMode,
                visionImageDataUrl = allowedVisionDataUrl
            )
            val parallel = engine is ConfigurableApiTranslator && FastTextPage.enabled(config) &&
                FastTextPage.shouldSplit(pendingItems)
            val timing = onStageTiming?.takeIf { engine.id == PROVIDER_ONLINE }
                ?.let { OnlineBatchTiming(hitRegionIds.size, it, logicalBatchSize =
                    pendingItems.size.takeIf { parallel || config.protocol == ApiProtocol.CUSTOM_JSON }) }
            // One network ID can stand for several identical OCR regions. Never fan out
            // to a blocked region, and never store previews in the cache or history.
            val previews = if (streamObserver != null && isOnlineOpenAi && engine is ConfigurableApiTranslator) {
                val targets = items.indices.groupBy({ normalizedKeys[it] }, { items[it].regionId })
                val keysById = missingByNorm.entries.associate { it.value.regionId to it.key }
                object : TranslationStreamObserver {
                    var active = false

                    override suspend fun onAttemptStart(): Boolean {
                        for ((key, text) in translationsByNorm) emit(key, text)
                        return active
                    }

                    private suspend fun emit(key: String, text: String) {
                        if (translationDisplayIssue(key, text) != null ||
                            (config.repairTranslationEnabled && OnlinePageRepair.needsRepair(key, text, targetLang, effectiveGlossaryMap))) return
                        for (id in targets.getValue(key)) {
                            currentCoroutineContext().ensureActive()
                            checkVersion()
                            active = true
                            streamObserver.onBubble(id, text)
                        }
                    }

                    override suspend fun onBubble(id: String, text: String) {
                        emit(keysById.getValue(id), text)
                    }

                    override suspend fun onRollback() {
                        if (!active) return
                        active = false
                        withContext(NonCancellable) { streamObserver.onRollback() }
                    }
                }
            } else null
            var succeeded = false
            var failureKind: String? = null
            val repairBudget = PageRepairBudget(onStageTiming)
            val result = try {
                // 只保留每次请求的用量。成功时最后一次即采用的版本。
                val translated = if (engine is ConfigurableApiTranslator) {
                    val usageLock = Any()
                    val usedByPart = mutableMapOf<String, Pair<Int, Int>>()
                    suspend fun send(part: TranslationRequest, sink: TranslationStreamObserver?): Result<List<String>> {
                        // The confirmed head and tail are disjoint. A failure in one must
                        // never consume the recovery allowance of the other.
                        val recovery = if (onlineOnly) OnlineRecovery(alreadySplit = parallel) else null
                        val partKey = part.items.first().regionId
                        fun recordUsage(payload: AssembledOpenAiPayload) = synchronized(usageLock) {
                            attemptedVision = attemptedVision || payload.usedVision
                            attemptedPages = maxOf(attemptedPages, payload.includedHistoryPages)
                            usedVision = payload.usedVision
                            usedByPart[partKey] = payload.includedHistoryPages to payload.matchedGlossaryCount
                            usedPages = usedByPart.values.maxOf { it.first }
                            usedTerms = usedByPart.values.maxOf { it.second }
                        }
                        val first = engine.translateBatchWithContext(
                            request = part,
                            config = config,
                            onExtractedTerms = { terms -> extractedDraftCandidates = terms },
                            onHttpAttempt = { count ->
                                checkVersion()
                                timing?.onAttempt(count)
                            },
                            streamObserver = sink
                        ) { payload -> recordUsage(payload) }
                        if (first.isSuccess || recovery == null) return first
                        return recovery.recover(first, part, isStillValid, { count, batches ->
                            timing?.onRecovery(count, batches)
                        }) { subset ->
                            // No partial UI or side effects during the recovery. Enforce one HTTP
                            // attempt per subset, including protocol/parameter fallbacks.
                            var retried = false
                            ConfigurableApiTranslator().translateBatchWithContext(
                                request = subset,
                                config = config.copy(autoGlossaryExtractEnabled = false, visionContextEnabled = false,
                                    historyContextEnabled = false),
                                onHttpAttempt = { count ->
                                    checkVersion()
                                    if (retried) throw TranslationException.ParseError("在线重试次数已达上限")
                                    retried = true
                                    timing?.onAttempt(count)
                                }
                            ) { payload -> recordUsage(payload) }
                        }
                    }
                    val early = currentCoroutineContext()[EarlyTranslation.Confirmed]
                    withContext(repairBudget) {
                        if (parallel) {
                            FastTextPage.translate(pendingRequest, previews, ::send)
                        } else if (isOnlineOpenAi && early != null && config.earlyTranslationEnabled) {
                            early.join(pendingRequest, config, historyGeneration, previews,
                                verifySourceHistory = { head ->
                                    history.currentGeneration() == historyGeneration &&
                                        history.snapshotForRequest(
                                            head.sourceLang.code + "->" + targetLang.code,
                                            early.sourcePageSignature ?: effectivePageSignature,
                                            config.historyMaxPages, config.historyTokenBudget, recordStats = false
                                        ) == head.historyTurns
                                }, send = ::send).also { joined ->
                                if (joined.isSuccess) early.acceptedUsage?.let { usage ->
                                    // Both subsets can reference the same pages and glossary. Never double-count.
                                    attemptedPages = maxOf(attemptedPages, usage.pages)
                                    usedPages = maxOf(usedPages, usage.pages)
                                    usedTerms = maxOf(usedTerms, usage.terms)
                                    timing?.onReused(usage.reused)
                                }
                            }
                        } else send(pendingRequest, previews)
                    }
                } else if (installedModelsOnly && engine is MlKitOfflineTranslator) {
                    engine.translateWithInstalledModels(pendingRequest)
                } else {
                    timing?.onAttempt(pendingItems.size)
                    engine.translateBatch(pendingRequest, config)
                }
                currentCoroutineContext().ensureActive()
                checkVersion()
                val fixed = if (engine is ConfigurableApiTranslator && isOnlineOpenAi &&
                    config.repairTranslationEnabled && translated.isSuccess) {
                    withContext(repairBudget) {
                        Result.success(OnlinePageRepair.improve(
                            pendingRequest, config, translated.getOrThrow(), isStillValid, timing?.let { it::onAttempt }
                        ) { id, text -> previews?.onBubble(id, text) })
                    }
                } else translated
                succeeded = fixed.getOrNull()?.size == pendingItems.size
                if (!succeeded) failureKind = TranslationFeedback.failureCode(fixed.exceptionOrNull())
                fixed
            } finally {
                if (!succeeded) previews?.onRollback()
                timing?.finish(succeeded, failureKind)
            }
            checkVersion()
            val error = result.exceptionOrNull()
            if (error is CancellationException) throw error
            if (engine.id == PROVIDER_ONLINE && result.getOrNull()?.size != pendingItems.size) {
                // Recheck permission just before entering the offline cache/engine.
                // A setting saved in the meantime must never relax the page policy.
                if (onlineOnly || !fallbackAllowed()) {
                    checkVersion()
                    return Result.failure(TranslationFeedback.onlineOnlyFailure(error))
                }
                // 整页重译，避免混用在线缓存与离线结果。
                val fallback = translateRegionsResolved(
                    candidates = items,
                    sourceLang = sourceLang,
                    targetLang = targetLang,
                    glossary = glossary,
                    providerId = providerId,
                    engine = offline,
                    config = TranslatorConfig(providerId = PROVIDER_OFFLINE),
                    cache = cache,
                    offline = offline,
                    fallbackAllowed = { false },
                    isStillValid = isStillValid,
                    pageSignature = effectivePageSignature,
                    visionImageDataUrl = null,
                    history = history,
                    historyGeneration = historyGeneration,
                    installedModelsOnly = true
                )
                checkVersion()
                fallback.exceptionOrNull()?.let { offlineError ->
                    if (offlineError is CancellationException) throw offlineError
                    return Result.failure(TranslationFeedback.fallbackFailure(error, offlineError))
                }
                return fallback.map {
                    it.copy(
                        engineLabel = "$engineLabel 失败（${TranslationFeedback.failureLabel(error)}），已回退至 ${it.engineLabel}",
                        usedOfflineFallback = true,
                        blockedRegionIds = blockedIds,
                        attemptedVisionContext = attemptedVision,
                        attemptedHistoryPages = attemptedPages
                    )
                }
            }
            val batch = result.getOrElse { return Result.failure(it) }
            if (batch.size != pendingItems.size) {
                return Result.failure(
                    TranslationException.ParseError(
                        "需要 ${pendingItems.size} 条译文，${engine.displayName} 返回了 ${batch.size} 条"
                    )
                )
            }
            missingByNorm.keys.forEachIndexed { index, key ->
                val translated = batch[index]
                translationsByNorm[key] = translated
            }
        }

        val translationsById = LinkedHashMap<String, String>(items.size)
        items.forEachIndexed { index, item ->
            translationsById[item.regionId] = translationsByNorm.getValue(normalizedKeys[index])
        }
        currentCoroutineContext().ensureActive()
        checkVersion()
        val nonReusable = if (engine.id == PROVIDER_ONLINE) {
            missingByNorm.keys.filterNotTo(hashSetOf()) { key ->
                val text = translationsByNorm.getValue(key)
                reusableOnlineTranslation(key, text, targetLang) &&
                    !(config.repairTranslationEnabled && OnlinePageRepair.needsRepair(key, text, targetLang, effectiveGlossaryMap))
            }
        } else emptySet()
        if (!bypassTextCache) {
            missingByNorm.keys.forEach { key ->
                if (key !in nonReusable) cache.put(cacheScope, source, target, key, translationsByNorm.getValue(key))
            }
        }
        if (isOnlineOpenAi &&
            config.historyContextEnabled &&
            config.historyMaxPages > 0 &&
            missingByNorm.isNotEmpty() &&
            translationsById.isNotEmpty() &&
            translationsById.values.all { it.isNotBlank() }
        ) {
            history.recordPage(
                langPairKey = langPairKey,
                pageSignature = effectivePageSignature,
                items = items.filterIndexed { index, _ -> normalizedKeys[index] !in nonReusable },
                translationsById = translationsById,
                maxPages = config.historyMaxPages,
                tokenBudget = config.historyTokenBudget,
                expectedGeneration = historyGeneration,
                evictionMode = evictionModeFor(config),
                chunkedLowWaterPages = 1
            )
        }
        val newGlossaryDraftCount = if (
            isOnlineOpenAi &&
            config.autoGlossaryExtractEnabled &&
            draftStore != null &&
            extractedDraftCandidates.isNotEmpty()
        ) {
            val added = draftStore.ingestCandidates(extractedDraftCandidates, mergedGlossaryTerms)
            if (added > 0) onDraftsUpdated()
            added
        } else {
            0
        }
        checkVersion()
        return Result.success(
            RegionTranslationOutcome(
                translationsById = translationsById,
                engineId = engine.id,
                engineLabel = engineLabel,
                usedOfflineFallback = usedOfflineFallback,
                cachedRegionIds = hitRegionIds,
                rawTranslationsById = translationsById,
                usedVisionContext = usedVision,
                historyPagesUsed = usedPages,
                matchedGlossaryCount = usedTerms,
                attemptedVisionContext = attemptedVision,
                attemptedHistoryPages = attemptedPages,
                blockedRegionIds = blockedIds,
                requestedInputsById = missingByNorm.values.associate { it.regionId to it.text },
                newGlossaryDraftCount = newGlossaryDraftCount,
                unresolvedKanaRegionIds = if (isOnlineOpenAi && config.repairTranslationEnabled) {
                    items.mapNotNullTo(linkedSetOf()) { item ->
                        val dst = translationsById.getValue(item.regionId)
                        item.regionId.takeIf {
                            OnlinePageRepair.changedKanaOnly(item.text, dst, targetLang, effectiveGlossaryMap)
                        }
                    }
                } else emptySet()
            )
        )
    }

    private suspend fun translateResolved(
        request: TranslationRequest,
        providerId: String,
        engine: TranslationEngine,
        config: TranslatorConfig,
        cache: TranslationMemoryCache
    ): Result<TranslationOutcome> {
        val engineLabel = formatEngineLabel(engine, config)
        // AUTO 仅在在线配置未启用或不完整时由路由选中离线引擎。
        val usedOfflineFallback = engine.id == PROVIDER_OFFLINE && providerId != PROVIDER_OFFLINE

        val cacheScope = buildCacheScope(providerId, engine, config, request.glossary)
        val source = request.sourceLang.code
        val target = request.targetLang.code
        val alignedItems = request.items.takeIf { it.size == request.texts.size }

        val keys = request.texts.map { TranslationMemoryCache.normalize(it) }
        val translations = mutableMapOf<String, String>()
        val missing = linkedMapOf<String, String>()
        val missingItems = if (alignedItems != null) mutableListOf<TranslationItem>() else null
        keys.forEachIndexed { index, key ->
            if (key in translations || key in missing) return@forEachIndexed
            val hit = cache.get(cacheScope, source, target, key)
            if (hit == null) {
                missing[key] = request.texts[index]
                alignedItems?.get(index)?.let { missingItems?.add(it) }
            } else {
                translations[key] = hit
            }
        }

        if (missing.isNotEmpty()) {
            val pending = request.copy(
                texts = missing.values.toList(),
                items = missingItems.orEmpty()
            )
            val batch = engine.translateBatch(pending, config).getOrElse {
                if (it is CancellationException) throw it
                return Result.failure(it)
            }
            if (batch.size != missing.size) {
                return Result.failure(
                    TranslationException.ParseError(
                        "需要 ${missing.size} 条译文，${engine.displayName} 返回了 ${batch.size} 条"
                    )
                )
            }
            missing.keys.forEachIndexed { index, key ->
                translations[key] = batch[index]
                cache.put(cacheScope, source, target, key, batch[index])
            }
        }
        return Result.success(
            TranslationOutcome(keys.map { translations.getValue(it) }, engine.id, engineLabel, usedOfflineFallback)
        )
    }
}
