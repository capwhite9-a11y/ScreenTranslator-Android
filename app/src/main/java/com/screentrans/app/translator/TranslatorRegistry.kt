package com.screentrans.app.translator

import android.content.Context
import com.screentrans.app.model.ApiProtocol
import com.screentrans.app.model.AuthMode
import com.screentrans.app.model.TranslationRequest
import com.screentrans.app.model.TranslatorConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

data class TranslationOutcome(
    val translations: List<String>,
    val engineId: String,
    val engineLabel: String,
    val usedOfflineFallback: Boolean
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
    private val offlineEngine = MlKitOfflineTranslator()
    private val onlineEngine = ConfigurableApiTranslator()
    private val engines = linkedMapOf<String, TranslationEngine>()
    private var memory = TranslationMemoryCache()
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
        if (providerId != PROVIDER_OFFLINE && isOnlineApiActive(onlineConfig, online)) {
            online to onlineConfig
        } else {
            offline to TranslatorConfig(providerId = PROVIDER_OFFLINE)
        }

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
            extraHeaders = readHeaders(prefs.getString("$providerId.extraHeaders", null))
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
            .apply()
        clearCache()
    }

    /**
     * 清空在线 API 配置并自动切回离线机翻。
     */
    @Synchronized
    fun clearOnlineConfig(context: Context) {
        saveConfig(context, TranslatorConfig(providerId = PROVIDER_ONLINE, enabled = false))
    }

    @Synchronized
    fun clearCache() {
        memory = TranslationMemoryCache()
        activeGlossary = emptyMap()
    }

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

    private suspend fun translateResolved(
        request: TranslationRequest,
        providerId: String,
        engine: TranslationEngine,
        config: TranslatorConfig,
        cache: TranslationMemoryCache
    ): Result<TranslationOutcome> {
        val engineLabel = when (engine.id) {
            PROVIDER_OFFLINE -> "离线机翻 · Google ML Kit"
            PROVIDER_ONLINE -> "在线 API · ${config.protocol.displayName.substringBefore('（')}"
            else -> engine.displayName
        }
        // AUTO 仅在在线配置未启用或不完整时由路由选中离线引擎。
        val usedOfflineFallback = engine.id == PROVIDER_OFFLINE && providerId != PROVIDER_OFFLINE

        val cacheScope = if (engine.id == PROVIDER_ONLINE) {
            "${engine.id}:${config.protocol.id}:${config.endpointUrl}:${config.modelOrAppId}"
        } else {
            engine.id
        }
        val source = request.sourceLang.code
        val target = request.targetLang.code

        val keys = request.texts.map { TranslationMemoryCache.normalize(it) }
        val translations = mutableMapOf<String, String>()
        val missing = linkedMapOf<String, String>()
        keys.forEachIndexed { index, key ->
            if (key in translations || key in missing) return@forEachIndexed
            val hit = cache.get(cacheScope, source, target, key)
            if (hit == null) missing[key] = request.texts[index] else translations[key] = hit
        }

        if (missing.isNotEmpty()) {
            val pending = request.copy(texts = missing.values.toList())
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
