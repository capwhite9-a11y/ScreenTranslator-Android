package com.screentrans.app.translator

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.screentrans.app.model.*
import com.screentrans.app.service.TranslationStatus
import com.screentrans.app.service.cacheLabel
import java.lang.reflect.Proxy
import java.net.InetAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class TranslationPolicyTest {
    private val inputs = listOf(TranslationItem("r1", "Good morning"))
    private val strict = TranslatorConfig(enabled = true, onlineOnlyEnabled = true,
        modelOrAppId = "test", endpointUrl = "http://127.0.0.1:1")
    private val relaxed = strict.copy(onlineOnlyEnabled = false)
    private var offlineCalls = 0
    private val offline = object : TranslationEngine {
        override val id = TranslatorRegistry.PROVIDER_OFFLINE
        override val displayName = "offline"
        override val description = ""
        override suspend fun translateBatch(request: TranslationRequest, config: TranslatorConfig): Result<List<String>> {
            offlineCalls++
            return Result.success(List(request.texts.size) { "离线结果" })
        }
    }
    private val failed = object : TranslationEngine {
        override val id = TranslatorRegistry.PROVIDER_ONLINE
        override val displayName = "online"
        override val description = ""
        override suspend fun translateBatch(request: TranslationRequest, config: TranslatorConfig): Result<List<String>> =
            Result.failure(TranslationException.ApiError(401, "do-not-display"))
    }

    /** A single in-memory edit transaction, with the actual production key names and defaults. */
    private class Preferences : ContextWrapper(null) {
        val stored = mutableMapOf<String, Any?>()
        private val draft = mutableMapOf<String, Any?>()
        private val editor = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)) {
                self, method, arguments ->
            when (method.name) {
                "apply", "commit" -> { stored.putAll(draft); draft.clear(); true }
                else -> { require(method.name.startsWith("put")); draft[arguments[0] as String] = arguments[1]; self }
            }
        } as SharedPreferences.Editor
        private val preferences = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) {
                _, method, arguments ->
            when (method.name) {
                "edit" -> editor
                else -> { require(method.name.startsWith("get")); stored.getOrDefault(arguments[0] as String, arguments[1]) }
            }
        } as SharedPreferences
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            require(name == "translator_configs")
            return preferences
        }
    }

    @Test fun savingOnlineOnlyInvalidatesEarlierLabelsAndRejectsOldPageBeforeNetwork() = runBlocking {
        val context = Preferences()
        TranslatorRegistry.saveConfig(context, relaxed)
        val previous = TranslatorRegistry.pageRoute(context, TranslatorRegistry.PROVIDER_AUTO)
        val status = TranslationStatus(previous.revision, "old-result")
        assertEquals("old-result", status.labelFor(TranslatorRegistry.configurationRevision))
        assertTrue(previous.allowsFallback(previous.revision, relaxed))
        assertFalse(previous.allowsFallback(previous.revision, strict))
        TranslatorRegistry.saveConfig(context, strict)
        assertEquals(true, context.stored["online_api.onlineOnlyEnabled"])
        assertTrue(TranslatorRegistry.loadConfig(context).requiresOnlineTranslation)
        assertNull(status.labelFor(TranslatorRegistry.configurationRevision))
        val current = TranslatorRegistry.pageRoute(context, TranslatorRegistry.PROVIDER_AUTO)
        assertFalse(previous.allowsFallback(current.revision, relaxed))
        assertFalse(current.allowsFallback(current.revision, relaxed))
        try {
            TranslatorRegistry.translateRegionsWithCache(context, inputs, LangCode.EN, LangCode.ZH_CN, previous)
            fail("The superseded page must be cancelled before any engine or cache work")
        } catch (_: CancellationException) { }
    }

    @Test fun strictPageCannotUsePreviousOfflineCacheAndNeverDisplaysRawError() = runBlocking {
        val cache = TranslationMemoryCache()
        suspend fun run(config: TranslatorConfig, allowed: Boolean) =
            TranslatorRegistry.translateRegionsWithCache(inputs, LangCode.EN, LangCode.ZH_CN, config, offline,
                failed, cache = cache, fallbackAllowed = { allowed }, history = SlidingTranslationHistory())
        val first = run(relaxed, true).getOrThrow()
        assertTrue(first.usedOfflineFallback)
        assertTrue(first.engineLabel.contains("认证失败"))
        assertFalse(first.engineLabel.contains("do-not-display"))
        assertEquals(1, offlineCalls)
        for ((config, mayFallback) in listOf(strict to true, relaxed to false)) {
            val error = run(config, mayFallback).exceptionOrNull()
            assertTrue(error is TranslationException.NetworkError)
            val safe = error!!.message.orEmpty()
            assertTrue(TranslationFeedback.isSafe(safe))
            assertTrue(safe.contains("保留原文"))
            assertFalse(safe.contains("do-not-display"))
            assertEquals(1, offlineCalls)
        }
    }

    @Test fun cacheOnlyRequiresEveryItemAndNoNewInput() {
        val result = RegionTranslationOutcome(mapOf("a" to "早", "b" to "安"),
            TranslatorRegistry.PROVIDER_ONLINE, "online", false)
        assertNull(result.cacheLabel())
        assertEquals("缓存1处", result.copy(cachedRegionIds = setOf("a"),
            requestedInputsById = mapOf("b" to "morning")).cacheLabel())
        assertEquals("全部来自缓存", result.copy(cachedRegionIds = setOf("a", "b")).cacheLabel())
    }

    @Test fun actualStoredRouteOnLoopbackReportsFailureWithoutCallingOffline() = runBlocking {
        val context = Preferences()
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            TranslatorRegistry.saveConfig(context, strict.copy(endpointUrl = server.url("/v1/chat/completions").toString()))
            for (provider in listOf(TranslatorRegistry.PROVIDER_AUTO, TranslatorRegistry.PROVIDER_ONLINE)) {
                val route = TranslatorRegistry.pageRoute(context, provider)
                assertTrue(route.config.requiresOnlineTranslation)
                assertEquals(TranslatorRegistry.PROVIDER_ONLINE, route.engine.id)
                server.enqueue(MockResponse().setResponseCode(429))
                val result = TranslatorRegistry.translateRegionsWithCache(context, inputs, LangCode.EN, LangCode.ZH_CN, route)
                val error = result.exceptionOrNull()!!
                assertTrue(TranslationFeedback.isSafe(error.message.orEmpty()))
                assertTrue(error.message.orEmpty().contains("限流"))
            }
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun speedSwitchAffectsTheActiveRouteOnlyAndKeepsOnlinePolicy() {
        val context = Preferences()
        val saved = strict.copy(visionContextEnabled = true, autoGlossaryExtractEnabled = true,
            earlyTranslationEnabled = true, fastTextEnabled = true, historyMaxPages = 3)
        TranslatorRegistry.saveConfig(context, saved)
        assertEquals(saved, TranslatorRegistry.loadConfig(context))
        val route = TranslatorRegistry.pageRoute(context, TranslatorRegistry.PROVIDER_AUTO)
        assertFalse(route.config.visionContextEnabled)
        assertFalse(route.config.autoGlossaryExtractEnabled)
        assertFalse(route.config.earlyTranslationEnabled)
        assertEquals(1, route.config.historyMaxPages)
        assertFalse(route.allowsFallback(route.revision, saved))
        TranslatorRegistry.saveConfig(context, saved.copy(fastTextEnabled = false))
        val restored = TranslatorRegistry.pageRoute(context, TranslatorRegistry.PROVIDER_AUTO)
        assertTrue(restored.config.visionContextEnabled)
        assertTrue(restored.config.autoGlossaryExtractEnabled)
        assertTrue(restored.config.earlyTranslationEnabled)
        assertEquals(3, restored.config.historyMaxPages)
    }
}
