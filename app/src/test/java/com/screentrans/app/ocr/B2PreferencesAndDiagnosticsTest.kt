package com.screentrans.app.ocr

import android.content.ContextWrapper
import android.content.SharedPreferences
import com.screentrans.app.model.OcrScript
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class B2PreferencesAndDiagnosticsTest {
    private val ready = B2EngineOverview(
        enabled = true,
        runtimeAvailable = true,
        runtimeVersion = "1.20",
        installedPackCount = 2,
        installedScripts = setOf(OcrScript.JAPANESE, OcrScript.KOREAN),
        totalBytes = 40_265_318L,
        currentScript = OcrScript.JAPANESE
    )

    @Test
    fun acceptsOfficialManifestUrlUnchanged() {
        val url = B2OcrPreferences.DEFAULT_MANIFEST_URL
        assertEquals(url, B2OcrPreferences.validateManifestUrl(url))
    }

    @Test
    fun manifestUrlIsEmptyByDefault() {
        assertEquals("", B2OcrSettings().manifestUrl)
    }

    @Test
    fun acceptsAndTrimsHttpAndHttpsUrls() {
        listOf("https://example.org/model.json?v=2", "http://localhost:8080").forEach { url ->
            assertEquals(url, B2OcrPreferences.validateManifestUrl("  $url  "))
        }
    }

    @Test
    fun rejectsBlankUnsupportedAndMalformedUrls() {
        listOf(
            "", "   ", "file:///manifest.json", "ftp://example.org", "javascript:alert(1)",
            "https://", "http:///manifest.json", "https://:8080", "http:example.org",
            "https://bad host/model", "https://example.org:99999", "https://example.org/%zz"
        ).forEach { url ->
            assertNull(url, B2OcrPreferences.validateManifestUrl(url))
        }
    }

    @Test
    fun formatsByteSizesUsingBinaryUnits() {
        assertEquals("0 B", B2DiagnosticsFormatter.formatByteSize(-1L))
        assertEquals("0 B", B2DiagnosticsFormatter.formatByteSize(0L))
        assertEquals("1023 B", B2DiagnosticsFormatter.formatByteSize(1023L))
        assertEquals("1 KB", B2DiagnosticsFormatter.formatByteSize(1024L))
        assertEquals("1.5 KB", B2DiagnosticsFormatter.formatByteSize(1536L))
        assertEquals("512 KB", B2DiagnosticsFormatter.formatByteSize(512L * 1024))
        assertEquals("1.0 MiB", B2DiagnosticsFormatter.formatByteSize(1024L * 1024))
        assertEquals("38.4 MiB", B2DiagnosticsFormatter.formatByteSize(ready.totalBytes))
    }

    @Test
    fun disabledTakesPriorityOverMissingRuntime() {
        val overview = ready.copy(enabled = false, runtimeAvailable = false, runtimeVersion = null)
        assertEquals("已停用", B2DiagnosticsFormatter.formatStatusBadge(overview))
        assertTrue(B2DiagnosticsFormatter.formatStatusSummary(overview).contains("已停用 B2"))
    }

    @Test
    fun missingRuntimeTakesPriorityOverInstalledPacks() {
        val overview = ready.copy(runtimeAvailable = false, runtimeVersion = null)
        assertEquals("待装运行时", B2DiagnosticsFormatter.formatStatusBadge(overview))
        assertTrue(B2DiagnosticsFormatter.formatStatusSummary(overview).contains("未内置 ORT 运行时"))
    }

    @Test
    fun missingCurrentPackListsOtherInstalledScripts() {
        val overview = ready.copy(currentScript = OcrScript.CHINESE)
        assertEquals("待下模型", B2DiagnosticsFormatter.formatStatusBadge(overview))
        val summary = B2DiagnosticsFormatter.formatStatusSummary(overview)
        assertTrue(summary.contains("中文（含英文）未安装模型包"))
        assertTrue(summary.contains("日语"))
        assertTrue(summary.contains("韩语"))
    }

    @Test
    fun emptyInventoryOmitsInstalledScripts() {
        val overview = ready.copy(installedScripts = emptySet(), installedPackCount = 0, totalBytes = 0L)
        assertEquals("待下模型", B2DiagnosticsFormatter.formatStatusBadge(overview))
        assertEquals("日语（含英文）未安装模型包", B2DiagnosticsFormatter.formatStatusSummary(overview))
    }

    @Test
    fun readyShowsPackCountAndTotalSize() {
        assertEquals("已就绪", B2DiagnosticsFormatter.formatStatusBadge(ready))
        val summary = B2DiagnosticsFormatter.formatStatusSummary(ready)
        assertTrue(summary.contains("已就绪"))
        assertTrue(summary.contains("2 个模型包"))
        assertTrue(summary.contains("38.4 MiB"))
    }

    @Test
    fun formatsFullComicTelemetry() {
        val frame = B2FrameTelemetry(
            backendName = "comic",
            detectorMs = 42L,
            recognizerMs = 85L,
            bucketCount = 3,
            paddingSavingsPercent = 52,
            edgeReOcrCount = 1,
            thermalLabel = "NORMAL"
        )
        assertEquals(
            "引擎=B2漫画OCR · 检测 42ms / 识别 85ms · 3桶(省填充52%) · 边字复识1 · 温控NORMAL",
            B2DiagnosticsFormatter.formatFrameTelemetry(frame)
        )
    }

    @Test
    fun omitsEmptyComicMetricsAndSeparators() {
        val frame = B2FrameTelemetry("comic")
        assertEquals("引擎=B2漫画OCR", B2DiagnosticsFormatter.formatFrameTelemetry(frame))
        assertEquals(
            "引擎=B2漫画OCR · 识别 5ms · 2桶",
            B2DiagnosticsFormatter.formatFrameTelemetry(frame.copy(recognizerMs = 5L, bucketCount = 2))
        )
    }

    @Test
    fun formatsMlKitWithAndWithoutFallbackReasons() {
        fun format(reason: B2FallbackReason) =
            B2DiagnosticsFormatter.formatFrameTelemetry(B2FrameTelemetry("mlkit", reason))

        assertEquals("引擎=ML Kit", format(B2FallbackReason.NONE))
        assertEquals("引擎=ML Kit（当前语种未装模型包）", format(B2FallbackReason.MODEL_NOT_READY))
        assertEquals("引擎=ML Kit（设备过热保护降级）", format(B2FallbackReason.THERMAL_CRITICAL))
        assertEquals("引擎=ML Kit（连续异常熔断降级）", format(B2FallbackReason.CIRCUIT_OPEN))
    }

    @Test
    fun effectiveManifestUrlFallsBackToDefaultWhenBlankOrInvalid() {
        val prefs = InMemorySharedPreferences()
        val ctx = FakePrefsContext(prefs)

        assertEquals(B2OcrPreferences.DEFAULT_MANIFEST_URL, B2OcrPreferences.effectiveManifestUrl(ctx))
        assertEquals(B2OcrPreferences.DEFAULT_MANIFEST_URL, B2OcrPreferences.effectiveManifestUrl(""))
        assertEquals(B2OcrPreferences.DEFAULT_MANIFEST_URL, B2OcrPreferences.effectiveManifestUrl("   "))
        assertEquals(B2OcrPreferences.DEFAULT_MANIFEST_URL, B2OcrPreferences.effectiveManifestUrl("ftp://invalid.example/manifest.json"))

        B2OcrPreferences.setManifestUrl(ctx, "not-a-valid-url")
        assertEquals("", B2OcrPreferences.getManifestUrl(ctx))
        assertEquals(B2OcrPreferences.DEFAULT_MANIFEST_URL, B2OcrPreferences.effectiveManifestUrl(ctx))
    }

    @Test
    fun effectiveManifestUrlReturnsStoredCustomUrlWhenValid() {
        val prefs = InMemorySharedPreferences()
        val ctx = FakePrefsContext(prefs)
        val custom = "https://mirror.example.org/mangaocr/v2/manifest.json"

        B2OcrPreferences.setManifestUrl(ctx, "  $custom  ")
        assertEquals(custom, B2OcrPreferences.getManifestUrl(ctx))
        assertEquals(custom, B2OcrPreferences.effectiveManifestUrl(ctx))
        assertEquals(custom, B2OcrPreferences.effectiveManifestUrl(" $custom "))
    }

    @Test
    fun bundledFullOverviewIsReadyAndNeverLabeledMissingModel() {
        val fullScripts = setOf(OcrScript.JAPANESE, OcrScript.CHINESE, OcrScript.KOREAN)
        val fullOverview = B2EngineOverview(
            enabled = true,
            runtimeAvailable = true,
            runtimeVersion = "1.20",
            installedPackCount = 2,
            installedScripts = fullScripts,
            totalBytes = 40_537_646L,
            currentScript = OcrScript.KOREAN,
            bundledScripts = fullScripts
        )

        assertEquals("已就绪", B2DiagnosticsFormatter.formatStatusBadge(fullOverview))
        val summary = B2DiagnosticsFormatter.formatStatusSummary(fullOverview)
        assertTrue(summary.contains("已就绪"))
        assertTrue(summary.contains("已内置"))
        assertFalse(summary.contains("待下模型"))
        assertFalse(summary.contains("未安装"))
    }

    @Test
    fun bundledStandardOverviewReadyForJpZhAndMissingForKoreanInManualMode() {
        val jpZh = setOf(OcrScript.JAPANESE, OcrScript.CHINESE)
        val standardJp = B2EngineOverview(
            enabled = true,
            runtimeAvailable = true,
            runtimeVersion = "1.20",
            installedPackCount = 1,
            installedScripts = jpZh,
            totalBytes = 21_853_377L,
            currentScript = OcrScript.JAPANESE,
            bundledScripts = jpZh,
            isAutoSourceMode = false
        )
        assertEquals("已就绪", B2DiagnosticsFormatter.formatStatusBadge(standardJp))
        val jpSummary = B2DiagnosticsFormatter.formatStatusSummary(standardJp)
        assertTrue(jpSummary.contains("已内置"))
        assertFalse(jpSummary.contains("未安装"))

        val standardKo = standardJp.copy(currentScript = OcrScript.KOREAN)
        assertEquals("待下模型", B2DiagnosticsFormatter.formatStatusBadge(standardKo))
        val koSummary = B2DiagnosticsFormatter.formatStatusSummary(standardKo)
        assertTrue(koSummary.contains("韩语（含英文）未安装模型包"))
        assertTrue(koSummary.contains("已内置"))
        assertTrue(koSummary.contains("日语"))
    }

    @Test
    fun liteEmptyOverviewIsNeverReadyEvenInAutoSourceMode() {
        val liteAuto = B2EngineOverview(
            enabled = true,
            runtimeAvailable = true,
            runtimeVersion = "1.20",
            installedPackCount = 0,
            installedScripts = emptySet(),
            totalBytes = 0L,
            currentScript = OcrScript.JAPANESE,
            bundledScripts = emptySet(),
            isAutoSourceMode = true
        )
        assertEquals("待下模型", B2DiagnosticsFormatter.formatStatusBadge(liteAuto))
        val summary = B2DiagnosticsFormatter.formatStatusSummary(liteAuto)
        assertTrue(summary.contains("未安装"))
        assertFalse(summary.contains("已就绪"))
    }

    @Test
    fun autoSourceModeIsReadyWhenAnyPackIsBundledOrInstalledAndDisplaysRouteStatus() {
        val jpZh = setOf(OcrScript.JAPANESE, OcrScript.CHINESE)
        val standardAuto = B2EngineOverview(
            enabled = true,
            runtimeAvailable = true,
            runtimeVersion = "1.20",
            installedPackCount = 1,
            installedScripts = jpZh,
            totalBytes = 21_853_377L,
            currentScript = OcrScript.KOREAN,
            bundledScripts = jpZh,
            isAutoSourceMode = true,
            activeRouteStatus = "自动识别：日漫"
        )
        assertEquals("已就绪", B2DiagnosticsFormatter.formatStatusBadge(standardAuto))
        val summary = B2DiagnosticsFormatter.formatStatusSummary(standardAuto)
        assertTrue(summary.contains("B2 已就绪"))
        assertTrue(summary.contains("自动识别"))
        assertTrue(summary.contains("自动识别：日漫"))
        assertTrue(summary.contains("已内置"))
    }

    @Test
    fun mixedBundledAndExternalScriptsDistinguishesBundledFromInstalled() {
        val jpZh = setOf(OcrScript.JAPANESE, OcrScript.CHINESE)
        val mixed = B2EngineOverview(
            enabled = true,
            runtimeAvailable = true,
            runtimeVersion = "1.20",
            installedPackCount = 2,
            installedScripts = jpZh + OcrScript.KOREAN,
            totalBytes = 40_537_646L,
            currentScript = OcrScript.KOREAN,
            bundledScripts = jpZh,
            isAutoSourceMode = false
        )
        assertEquals("已就绪", B2DiagnosticsFormatter.formatStatusBadge(mixed))
        val summary = B2DiagnosticsFormatter.formatStatusSummary(mixed)
        assertTrue(summary.contains("已内置"))
        assertTrue(summary.contains("已安装"))
        assertTrue(summary.contains("韩语"))
    }

    @Test
    fun autoSourceModeStillRespectsDisabledAndMissingRuntimePriority() {
        val baseAuto = B2EngineOverview(
            enabled = false,
            runtimeAvailable = true,
            runtimeVersion = "1.20",
            installedPackCount = 2,
            installedScripts = setOf(OcrScript.JAPANESE, OcrScript.KOREAN),
            totalBytes = 40_537_646L,
            currentScript = OcrScript.JAPANESE,
            bundledScripts = setOf(OcrScript.JAPANESE, OcrScript.KOREAN),
            isAutoSourceMode = true
        )
        assertEquals("已停用", B2DiagnosticsFormatter.formatStatusBadge(baseAuto))

        val noRuntimeAuto = baseAuto.copy(enabled = true, runtimeAvailable = false, runtimeVersion = null)
        assertEquals("待装运行时", B2DiagnosticsFormatter.formatStatusBadge(noRuntimeAuto))
    }

    private class FakePrefsContext(
        private val prefs: SharedPreferences
    ) : ContextWrapper(null) {
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        override fun getString(key: String?, defValue: String?): String? =
            if (key != null && data.containsKey(key)) data[key] as? String else defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? MutableSet<String>) ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = key != null && data.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor {
                if (key != null) pending[key] = values
                return this
            }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            override fun remove(key: String?): SharedPreferences.Editor {
                if (key != null) removals.add(key)
                return this
            }

            override fun clear(): SharedPreferences.Editor {
                clearAll = true
                return this
            }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) data.clear()
                for (key in removals) data.remove(key)
                data.putAll(pending)
            }
        }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }
}
