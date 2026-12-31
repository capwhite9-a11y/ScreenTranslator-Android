package com.screentrans.app.ocr

import com.screentrans.app.model.OcrScript
import com.screentrans.app.ocr.comic.ComicRuntimeFactory
import com.screentrans.app.ocr.model.BundledAssetSource
import com.screentrans.app.ocr.model.BundledModelRepository
import com.screentrans.app.ocr.model.ModelDownloadError
import com.screentrans.app.ocr.model.ModelHealthTracker
import com.screentrans.app.ocr.model.ModelInstallState
import com.screentrans.app.ocr.model.ModelPackEntry
import com.screentrans.app.ocr.model.ModelPackManager
import com.screentrans.app.ocr.model.ModelSource
import com.screentrans.app.ocr.model.ModelVersionPolicy
import com.screentrans.app.ocr.model.classifyDownloadError
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class B2BundledAndVersioningTest {
    @get:Rule val temp = TemporaryFolder()

    private lateinit var modelsRoot: File

    @Before
    fun setUp() {
        ModelHealthTracker.resetAll()
        modelsRoot = temp.newFolder("models")
    }

    @After
    fun tearDown() {
        ModelHealthTracker.resetAll()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

    private fun createZip(contents: Map<String, String>): File = temp.newFile().also { file ->
        ZipOutputStream(file.outputStream()).use { zos ->
            for ((name, text) in contents) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(text.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
    }

    private fun packEntry(
        zipFile: File,
        id: String = "ppocrv5-jp-zh-mobile",
        version: String = "5.0.1",
        scripts: Set<OcrScript> = setOf(OcrScript.JAPANESE, OcrScript.CHINESE),
        modelFormat: String = "ort",
        minEngineVersion: Int = 1,
        source: ModelSource = ModelSource.EXTERNAL
    ): ModelPackEntry = ModelPackEntry(
        id = id,
        version = version,
        fileName = "$id-$version.zip",
        sha256 = sha256(zipFile.readBytes()),
        sizeBytes = zipFile.length(),
        downloadUrl = "https://example.invalid/$id-$version.zip",
        scripts = scripts,
        modelFormat = modelFormat,
        minEngineVersion = minEngineVersion,
        source = source
    )

    private class FakeAssets(
        private val files: MutableMap<String, ByteArray>
    ) : BundledAssetSource {
        val openCounts = ConcurrentHashMap<String, AtomicInteger>()

        override fun open(relativePath: String): java.io.InputStream? {
            val data = files[relativePath] ?: return null
            openCounts.computeIfAbsent(relativePath) { AtomicInteger(0) }.incrementAndGet()
            return ByteArrayInputStream(data)
        }

        fun count(path: String): Int = openCounts[path]?.get() ?: 0
    }

    private fun buildFullFakeAssets(
        jpVersion: String = "5.0.1",
        koVersion: String = "5.0.1",
        corruptDetectorPayload: Boolean = false
    ): FakeAssets {
        val detBytes = "SHARED-DETECTOR-ORT-PAYLOAD-v5".toByteArray()
        val jpRec = "JP-ZH-RECOGNIZER-ORT-$jpVersion".toByteArray()
        val jpVocab = "あ\nい\n中\n".toByteArray()
        val jpConfig = """{"version":"$jpVersion","script":"jp-zh"}""".toByteArray()
        val koRec = "KO-RECOGNIZER-ORT-$koVersion".toByteArray()
        val koVocab = "가\n나\n".toByteArray()
        val koConfig = """{"version":"$koVersion","script":"ko"}""".toByteArray()

        val detSha = sha256(detBytes)
        val manifest = JSONObject()
            .put("schemaVersion", 1)
            .put("flavor", "full")
            .put("sharedDetectorSha256", detSha)
            .put("sharedDetectorSizeBytes", detBytes.size)
            .put(
                "packs",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("id", "ppocrv5-jp-zh-mobile")
                            .put("version", jpVersion)
                            .put("family", "JP_ZH_EN")
                            .put("modelFormat", "ort")
                            .put("minEngineVersion", 1)
                            .put("scripts", JSONArray(listOf("JAPANESE", "CHINESE")))
                            .put("detectorAsset", "common/detector.ort")
                            .put("detectorSha256", detSha)
                            .put("detectorSizeBytes", detBytes.size)
                            .put("recognizerAsset", "jp-zh/recognizer.ort")
                            .put("recognizerSha256", sha256(jpRec))
                            .put("recognizerSizeBytes", jpRec.size)
                            .put("vocabAsset", "jp-zh/vocab.txt")
                            .put("vocabSha256", sha256(jpVocab))
                            .put("vocabSizeBytes", jpVocab.size)
                            .put("configAsset", "jp-zh/config.json")
                            .put("configSha256", sha256(jpConfig))
                            .put("configSizeBytes", jpConfig.size)
                            .put("sizeBytes", detBytes.size + jpRec.size + jpVocab.size + jpConfig.size)
                            .put("uniqueSizeBytes", jpRec.size + jpVocab.size + jpConfig.size)
                    )
                    .put(
                        JSONObject()
                            .put("id", "ppocrv5-ko-mobile")
                            .put("version", koVersion)
                            .put("family", "KO_EN")
                            .put("modelFormat", "ort")
                            .put("minEngineVersion", 1)
                            .put("scripts", JSONArray(listOf("KOREAN")))
                            .put("detectorAsset", "common/detector.ort")
                            .put("detectorSha256", detSha)
                            .put("detectorSizeBytes", detBytes.size)
                            .put("recognizerAsset", "ko/recognizer.ort")
                            .put("recognizerSha256", sha256(koRec))
                            .put("recognizerSizeBytes", koRec.size)
                            .put("vocabAsset", "ko/vocab.txt")
                            .put("vocabSha256", sha256(koVocab))
                            .put("vocabSizeBytes", koVocab.size)
                            .put("configAsset", "ko/config.json")
                            .put("configSha256", sha256(koConfig))
                            .put("configSizeBytes", koConfig.size)
                            .put("sizeBytes", detBytes.size + koRec.size + koVocab.size + koConfig.size)
                            .put("uniqueSizeBytes", koRec.size + koVocab.size + koConfig.size)
                    )
            )
            .toString()

        val actualDetBytes = if (corruptDetectorPayload) {
            detBytes.copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
        } else {
            detBytes
        }

        return FakeAssets(
            mutableMapOf(
                "bundled-manifest.json" to manifest.toByteArray(Charsets.UTF_8),
                "common/detector.ort" to actualDetBytes,
                "jp-zh/recognizer.ort" to jpRec,
                "jp-zh/vocab.txt" to jpVocab,
                "jp-zh/config.json" to jpConfig,
                "ko/recognizer.ort" to koRec,
                "ko/vocab.txt" to koVocab,
                "ko/config.json" to koConfig
            )
        )
    }

    @Test
    fun semVerComparisonHandlesNumericSegmentsPrereleaseAndFormatSuffix() {
        assertTrue(ModelVersionPolicy.compareSemVer("5.0.10", "5.0.2") > 0)
        assertTrue(ModelVersionPolicy.compareSemVer("v5.0.2", "5.0.1") > 0)
        assertTrue(ModelVersionPolicy.compareSemVer("V5.0.1", "5.0.1") == 0)
        assertEquals(0, ModelVersionPolicy.compareSemVer("5.0", "5.0.0"))
        assertTrue(ModelVersionPolicy.compareSemVer("5.0.1", "5.0.1-beta") > 0)
        assertTrue(ModelVersionPolicy.compareSemVer("5.0.1-alpha", "5.0.1-beta") < 0)
        assertTrue(ModelVersionPolicy.compareSemVer("5.0.1-rc.2", "5.0.1-rc.10") < 0)
        assertEquals(0, ModelVersionPolicy.compareSemVer("5.0.1-ort", "5.0.1"))
        assertTrue(ModelVersionPolicy.compareSemVer("5.0.1-ort", "5.0.2") < 0)
        assertTrue(ModelVersionPolicy.compareSemVer("5.0.1-ort", "5.0.1-beta") > 0)
    }

    @Test
    fun compatibilityChecksEngineVersionAndModelFormat() {
        assertEquals(1, ModelVersionPolicy.CURRENT_ENGINE_VERSION)
        assertTrue(ModelVersionPolicy.isCompatible(1, "ort"))
        assertTrue(ModelVersionPolicy.isCompatible(1, " ORT "))
        assertFalse(ModelVersionPolicy.isCompatible(2, "ort"))
        assertTrue(ModelVersionPolicy.isCompatible(2, "ort", engineVersion = 2))
        assertFalse(ModelVersionPolicy.isCompatible(0, "ort"))
        assertFalse(ModelVersionPolicy.isCompatible(1, "tflite"))
        assertFalse(ModelVersionPolicy.isCompatible(1, "onnx"))
        assertFalse(ModelVersionPolicy.isCompatible(1, ""))
    }

    @Test
    fun downloadErrorClassifierDistinguishesAllErrorKinds() {
        val e404 = classifyDownloadError(IllegalStateException("HTTP 404"))
        assertEquals(ModelDownloadError.Kind.HTTP_404, e404.kind)
        assertEquals(404, e404.httpCode)
        assertEquals("模型资源不存在或发布地址配置异常（HTTP 404）", e404.userMessage)

        val e404Explicit = classifyDownloadError(RuntimeException("not found"), httpCode = 404)
        assertEquals(ModelDownloadError.Kind.HTTP_404, e404Explicit.kind)
        assertEquals(404, e404Explicit.httpCode)

        val e403 = classifyDownloadError(IllegalStateException("HTTP 403"))
        assertEquals(ModelDownloadError.Kind.HTTP_403, e403.kind)
        assertEquals(403, e403.httpCode)

        val e502 = classifyDownloadError(IllegalStateException("HTTP 502"))
        assertEquals(ModelDownloadError.Kind.HTTP_OTHER, e502.kind)
        assertEquals(502, e502.httpCode)

        assertEquals(ModelDownloadError.Kind.DNS_ERROR, classifyDownloadError(UnknownHostException("host")).kind)
        assertEquals(ModelDownloadError.Kind.TIMEOUT, classifyDownloadError(SocketTimeoutException("read timed out")).kind)
        assertEquals(ModelDownloadError.Kind.CONNECTION_ERROR, classifyDownloadError(ConnectException("refused")).kind)
        assertEquals(
            ModelDownloadError.Kind.DISK_FULL,
            classifyDownloadError(IOException("write failed: ENOSPC (No space left on device)")).kind
        )
        assertEquals(
            ModelDownloadError.Kind.CHECKSUM_MISMATCH,
            classifyDownloadError(IllegalStateException("Model SHA-256 mismatch")).kind
        )
        assertEquals(
            ModelDownloadError.Kind.INCOMPATIBLE_FORMAT,
            classifyDownloadError(IllegalArgumentException("Incompatible model format=tflite")).kind
        )
        assertEquals(ModelDownloadError.Kind.UNKNOWN, classifyDownloadError(RuntimeException("unexpected")).kind)
        assertEquals("已内置", ModelInstallState.BUNDLED.label)
        assertEquals("内置", ModelSource.BUNDLED.label)
    }

    @Test
    fun healthTrackerQuarantinesAfterTwoConsecutiveFailuresAndResets() {
        assertFalse(ModelHealthTracker.isQuarantined("jp", "5.0.1"))
        assertFalse(ModelHealthTracker.recordRuntimeFailure("jp", "5.0.1"))
        assertFalse(ModelHealthTracker.isQuarantined("jp", "5.0.1"))

        // A success resets consecutive count.
        ModelHealthTracker.recordSuccess("jp", "5.0.1")
        assertFalse(ModelHealthTracker.recordRuntimeFailure("jp", "5.0.1"))
        assertFalse(ModelHealthTracker.isQuarantined("jp", "5.0.1"))

        // Second consecutive failure triggers quarantine.
        assertTrue(ModelHealthTracker.recordRuntimeFailure("jp", "5.0.1"))
        assertTrue(ModelHealthTracker.isQuarantined("jp", "5.0.1"))
        assertFalse(ModelHealthTracker.isQuarantined("jp", "5.0.2"))

        ModelHealthTracker.clearQuarantine("jp")
        assertFalse(ModelHealthTracker.isQuarantined("jp", "5.0.1"))
    }

    @Test
    fun bundledRepositoryHandlesMissingAndLiteManifestCleanly() {
        val missingRepo = BundledModelRepository(modelsRoot, BundledAssetSource { null })
        assertTrue(missingRepo.listBundledPacks().isEmpty())
        assertNull(missingRepo.findBundledPack(OcrScript.JAPANESE))

        val liteAssets = FakeAssets(
            mutableMapOf(
                "bundled-manifest.json" to """{"schemaVersion":1,"flavor":"lite","packs":[]}""".toByteArray()
            )
        )
        val liteRepo = BundledModelRepository(modelsRoot, liteAssets)
        assertTrue(liteRepo.listBundledPacks().isEmpty())
        assertNull(liteRepo.findBundledPack(OcrScript.KOREAN))
    }

    @Test
    fun sharedDetectorExtractedOnceAndReusedAcrossJpZhAndKoPacks() {
        val assets = buildFullFakeAssets()
        val repo = BundledModelRepository(modelsRoot, assets)

        val jpSpec = requireNotNull(repo.findBundledPack(OcrScript.JAPANESE))
        val koSpec = requireNotNull(repo.findBundledPack(OcrScript.KOREAN))
        assertEquals(jpSpec, repo.findBundledPack(OcrScript.CHINESE))
        assertFalse(repo.isBundledExtracted(jpSpec))

        val jpBundle = repo.ensureExtracted(jpSpec)
        assertTrue(repo.isBundledExtracted(jpSpec))
        assertEquals("SHARED-DETECTOR-ORT-PAYLOAD-v5", jpBundle.detectorModel.readText())
        assertEquals("JP-ZH-RECOGNIZER-ORT-5.0.1", jpBundle.recognizerModel.readText())
        assertTrue(jpBundle.detectorModel.name.startsWith("detector-"))
        assertEquals("common", jpBundle.detectorModel.parentFile?.name)

        // Extracting KO reuses the exact same detector file without re-opening the detector asset.
        val koBundle = repo.ensureExtracted(koSpec)
        assertTrue(repo.isBundledExtracted(koSpec))
        assertEquals(jpBundle.detectorModel.canonicalPath, koBundle.detectorModel.canonicalPath)
        assertEquals("KO-RECOGNIZER-ORT-5.0.1", koBundle.recognizerModel.readText())
        assertEquals(1, assets.count("common/detector.ort"))
        assertEquals(1, assets.count("jp-zh/recognizer.ort"))
        assertEquals(1, assets.count("ko/recognizer.ort"))

        // Hot runs skip copying completely.
        repo.ensureExtracted(jpSpec)
        repo.ensureExtracted(koSpec)
        assertEquals(1, assets.count("common/detector.ort"))
        assertEquals(1, assets.count("jp-zh/recognizer.ort"))
        assertEquals(1, assets.count("ko/recognizer.ort"))
    }

    @Test
    fun bundledExtractionAutoRecoversWhenDeletedOrCorrupted() {
        val assets = buildFullFakeAssets()
        val repo = BundledModelRepository(modelsRoot, assets)
        val jpSpec = requireNotNull(repo.findBundledPack(OcrScript.JAPANESE))

        val bundle = repo.ensureExtracted(jpSpec)
        assertTrue(repo.isBundledExtracted(jpSpec))

        // Delete vocab file -> auto-recovers.
        assertTrue(bundle.vocabFile.delete())
        assertFalse(repo.isBundledExtracted(jpSpec))
        val recovered1 = repo.ensureExtracted(jpSpec)
        assertTrue(repo.isBundledExtracted(jpSpec))
        assertEquals("あ\nい\n中\n", recovered1.vocabFile.readText())
        assertEquals(1, assets.count("common/detector.ort"))
        assertEquals(2, assets.count("jp-zh/vocab.txt"))

        // Corrupt detector size -> auto-recovers detector without re-copying pack files.
        recovered1.detectorModel.writeText("corrupt")
        assertFalse(repo.isBundledExtracted(jpSpec))
        val recovered2 = repo.ensureExtracted(jpSpec)
        assertTrue(repo.isBundledExtracted(jpSpec))
        assertEquals("SHARED-DETECTOR-ORT-PAYLOAD-v5", recovered2.detectorModel.readText())
        assertEquals(2, assets.count("common/detector.ort"))
        assertEquals(2, assets.count("jp-zh/vocab.txt"))
    }

    @Test
    fun bundledExtractionRejectsCorruptedAssetChecksumWithoutLeavingPartials() {
        val assets = buildFullFakeAssets(corruptDetectorPayload = true)
        val repo = BundledModelRepository(modelsRoot, assets)
        val jpSpec = requireNotNull(repo.findBundledPack(OcrScript.JAPANESE))

        val ex = assertThrows(IllegalStateException::class.java) {
            repo.ensureExtracted(jpSpec)
        }
        assertEquals(ModelDownloadError.Kind.CHECKSUM_MISMATCH, classifyDownloadError(ex).kind)
        assertFalse(repo.isBundledExtracted(jpSpec))
        val commonFiles = File(modelsRoot, "bundled/common").listFiles().orEmpty()
        assertTrue(commonFiles.isEmpty())
    }

    @Test
    fun concurrentBundledExtractionCoalescesSharedDetectorAndPackLocks() {
        val assets = buildFullFakeAssets()
        val repo = BundledModelRepository(modelsRoot, assets)
        val jpSpec = requireNotNull(repo.findBundledPack(OcrScript.JAPANESE))
        val koSpec = requireNotNull(repo.findBundledPack(OcrScript.KOREAN))

        val threads = 8
        val pool = Executors.newFixedThreadPool(threads)
        val ready = CountDownLatch(threads)
        val start = CountDownLatch(1)
        try {
            val futures = (0 until threads).map { idx ->
                val spec = if (idx % 2 == 0) jpSpec else koSpec
                pool.submit(Callable {
                    ready.countDown()
                    start.await(5, TimeUnit.SECONDS)
                    repo.ensureExtracted(spec)
                })
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            val bundles = futures.map { it.get(10, TimeUnit.SECONDS) }
            assertEquals(threads, bundles.size)
            assertTrue(bundles.all { it.detectorModel.isFile && it.recognizerModel.isFile })
            assertEquals(1, assets.count("common/detector.ort"))
            assertEquals(1, assets.count("jp-zh/recognizer.ort"))
            assertEquals(1, assets.count("ko/recognizer.ort"))
        } finally {
            pool.shutdownNow()
        }
    }

    private fun localZip(text: String) = createZip(
        mapOf("detector.ort" to "det", "recognizer.ort" to text, "vocab.txt" to text, "config.json" to "{}")
    )

    private fun localEntry(zip: File, script: OcrScript = OcrScript.JAPANESE) = packEntry(
        zip, id = "local-${script.name.lowercase()}", version = "local-${sha256(zip.readBytes()).take(8)}",
        scripts = setOf(script), source = ModelSource.IMPORTED
    ).copy(fileName = "comic-${script.name.lowercase()}.zip", downloadUrl = "https://local.invalid/import")

    @Test
    fun safImportOverridesOnlyMatchingScriptsAndSurvivesManagerRestart() {
        val repo = BundledModelRepository(modelsRoot, buildFullFakeAssets())
        val writer = ModelPackManager(modelsRoot, bundledRepo = repo)
        val zip = localZip("漫画")
        val local = localEntry(zip)
        writer.importLocalPack(local, zip).getOrThrow()

        val reader = ModelPackManager(modelsRoot, bundledRepo = repo)
        assertTrue(ModelVersionPolicy.compareSemVer(local.version, "5.0.1") < 0)
        val selected = reader.selectedPackFor(OcrScript.JAPANESE) as ModelPackManager.SelectedPack.External
        assertEquals(local, selected.item.entry)
        assertEquals("5.0.1", selected.releaseVersion)
        assertEquals("ext:${local.sha256}", reader.detectorFingerprintFor(OcrScript.JAPANESE))
        requireNotNull(reader.acquire(OcrScript.JAPANESE)).use {
            assertEquals(ModelSource.IMPORTED, it.source)
            assertEquals("漫画", reader.acquireUnpackedBundle(it).recognizerModel.readText())
            assertFalse(writer.uninstallPack(local.id))
        }
        for (script in listOf(OcrScript.CHINESE, OcrScript.KOREAN)) {
            requireNotNull(reader.acquire(script)).use { assertEquals(ModelSource.BUNDLED, it.source) }
        }
        assertTrue(writer.uninstallPack(local.id))
        requireNotNull(reader.acquire(OcrScript.JAPANESE)).use { assertEquals(ModelSource.BUNDLED, it.source) }
    }

    @Test
    fun latestImportWinsRegardlessOfHashAndReimportReselectsCachedZip() {
        val repo = BundledModelRepository(modelsRoot, buildFullFakeAssets())
        val writer = ModelPackManager(modelsRoot, bundledRepo = repo)
        val reader = ModelPackManager(modelsRoot, bundledRepo = repo)
        val cache = ComicRuntimeFactory.BundleConfigCache(reader)
        val (a, b) = listOf(localZip("甲") to "甲", localZip("乙") to "乙")
            .sortedByDescending { localEntry(it.first).version }
        for ((zip, text) in listOf(a, b, a)) {
            val local = localEntry(zip)
            writer.importLocalPack(local, zip).getOrThrow()
            requireNotNull(reader.acquire(OcrScript.JAPANESE)).use {
                assertEquals(local, it.entry)
                assertEquals(text, cache.resolveBundle(it).recognizerModel.readText())
                assertEquals(listOf(text), cache.resolveConfig(it).alphabet)
            }
        }
        assertEquals(2, reader.listInstalledPacks().size)
        assertTrue(reader.restoreBundledForScript(OcrScript.JAPANESE))
        requireNotNull(writer.acquire(OcrScript.JAPANESE)).use { assertEquals(ModelSource.BUNDLED, it.source) }
    }

    @Test
    fun malformedReplacementKeepsWorkingImportAndQuarantineFallsBackToBundled() {
        val repo = BundledModelRepository(modelsRoot, buildFullFakeAssets())
        val manager = ModelPackManager(modelsRoot, bundledRepo = repo)
        val zip = localZip("韓")
        val local = localEntry(zip, OcrScript.KOREAN)
        manager.importLocalPack(local, zip).getOrThrow()
        val invalid = createZip(mapOf("detector.ort" to "incomplete"))
        assertTrue(manager.importLocalPack(localEntry(invalid, OcrScript.KOREAN), invalid).isFailure)
        assertEquals(local, manager.listInstalledPacks().single().entry)
        requireNotNull(manager.acquire(OcrScript.KOREAN)).use { assertEquals(local, it.entry) }
        repeat(ModelHealthTracker.QUARANTINE_THRESHOLD) {
            ModelHealthTracker.recordRuntimeFailure(local.id, local.version)
        }
        requireNotNull(manager.acquire(OcrScript.KOREAN)).use { assertEquals(ModelSource.BUNDLED, it.source) }
    }

    @Test
    fun releaseUpdatesCompareNumericVersionsAndLeaveOtherScriptsAlone() {
        val repo = BundledModelRepository(modelsRoot, buildFullFakeAssets())
        val manager = ModelPackManager(modelsRoot, bundledRepo = repo)
        val zip = localZip("中")
        val local = localEntry(zip, OcrScript.CHINESE)
        manager.importLocalPack(packEntry(zip, version = "5.0.2"), zip).getOrThrow()
        manager.importLocalPack(local, zip).getOrThrow()
        assertEquals("5.0.2", manager.selectedPackFor(OcrScript.CHINESE)?.releaseVersion)
        requireNotNull(manager.acquire(OcrScript.CHINESE)).use { assertEquals(local, it.entry) }
        requireNotNull(manager.acquire(OcrScript.JAPANESE)).use { assertEquals("5.0.2", it.entry.version) }

        manager.importLocalPack(packEntry(zip, version = "5.0.10"), zip).getOrThrow()
        requireNotNull(manager.acquire(OcrScript.CHINESE)).use { assertEquals("5.0.10", it.entry.version) }
        val upgraded = BundledModelRepository(modelsRoot, buildFullFakeAssets(jpVersion = "5.1.0"))
        requireNotNull(ModelPackManager(modelsRoot, bundledRepo = upgraded).acquire(OcrScript.CHINESE)).use {
            assertEquals(ModelSource.BUNDLED, it.source)
        }
    }

    @Test
    fun unifiedPriorityExternalNewerWinsAndBundledApkUpgradeWinsOverOlderExternal() {
        val repoV501 = BundledModelRepository(modelsRoot, buildFullFakeAssets(jpVersion = "5.0.1"))
        val managerV501 = ModelPackManager(modelsRoot, bundledRepo = repoV501)

        assertTrue(managerV501.hasBundledPack(OcrScript.JAPANESE))
        assertFalse(managerV501.hasBundledPack(OcrScript.LATIN))
        assertTrue(managerV501.isReady(OcrScript.JAPANESE))

        // Only bundled present -> bundled selected.
        requireNotNull(managerV501.acquire(OcrScript.JAPANESE)).use { lease ->
            assertEquals(ModelSource.BUNDLED, lease.source)
            assertEquals("5.0.1", lease.entry.version)
        }

        // External 5.0.2 installed -> external wins over bundled 5.0.1.
        val extZip = createZip(
            mapOf("detector.ort" to "ext-det", "recognizer.ort" to "ext-rec", "vocab.txt" to "a", "config.json" to "{}")
        )
        managerV501.importLocalPack(packEntry(extZip, version = "5.0.2"), extZip).getOrThrow()
        requireNotNull(managerV501.acquire(OcrScript.JAPANESE)).use { lease ->
            assertEquals(ModelSource.EXTERNAL, lease.source)
            assertEquals("5.0.2", lease.entry.version)
        }

        // APK upgraded with bundled 5.1.0 -> bundled 5.1.0 beats external 5.0.2!
        val repoV510 = BundledModelRepository(modelsRoot, buildFullFakeAssets(jpVersion = "5.1.0"))
        val managerV510 = ModelPackManager(modelsRoot, bundledRepo = repoV510)
        requireNotNull(managerV510.acquire(OcrScript.JAPANESE)).use { lease ->
            assertEquals(ModelSource.BUNDLED, lease.source)
            assertEquals("5.1.0", lease.entry.version)
        }
    }

    @Test
    fun equalVersionPrefersHealthyExternalAndFallsBackToBundledWhenQuarantinedOrCorrupted() {
        val repo = BundledModelRepository(modelsRoot, buildFullFakeAssets(jpVersion = "5.0.1"))
        val manager = ModelPackManager(modelsRoot, bundledRepo = repo)

        val extZip = createZip(
            mapOf("detector.ort" to "ext-det", "recognizer.ort" to "ext-rec", "vocab.txt" to "a", "config.json" to "{}")
        )
        val extFile = manager.importLocalPack(packEntry(extZip, version = "5.0.1"), extZip).getOrThrow()

        // Equal semver (5.0.1 == 5.0.1) -> prefer healthy installed external.
        requireNotNull(manager.acquire(OcrScript.JAPANESE)).use { lease ->
            assertEquals(ModelSource.EXTERNAL, lease.source)
            assertEquals("5.0.1", lease.entry.version)
        }

        // Quarantine external after 2 runtime failures -> automatically falls back to bundled.
        assertFalse(ModelHealthTracker.recordRuntimeFailure("ppocrv5-jp-zh-mobile", "5.0.1"))
        assertTrue(ModelHealthTracker.recordRuntimeFailure("ppocrv5-jp-zh-mobile", "5.0.1"))
        // Note: bundled has same packId & version here only if IDs collide; verify separate external id as well!
        ModelHealthTracker.resetAll()

        val ext2Zip = createZip(
            mapOf("detector.ort" to "d2", "recognizer.ort" to "r2", "vocab.txt" to "v2", "config.json" to "{}")
        )
        val ext2Entry = packEntry(ext2Zip, id = "custom-jp-pack", version = "5.0.1")
        assertTrue(manager.uninstallPack("ppocrv5-jp-zh-mobile"))
        val ext2File = manager.importLocalPack(ext2Entry, ext2Zip).getOrThrow()

        requireNotNull(manager.acquire(OcrScript.JAPANESE)).use { lease ->
            assertEquals(ModelSource.EXTERNAL, lease.source)
            assertEquals("custom-jp-pack", lease.entry.id)
        }

        ModelHealthTracker.recordRuntimeFailure("custom-jp-pack", "5.0.1")
        ModelHealthTracker.recordRuntimeFailure("custom-jp-pack", "5.0.1")
        requireNotNull(manager.acquire(OcrScript.JAPANESE)).use { lease ->
            assertEquals(ModelSource.BUNDLED, lease.source)
            assertEquals("ppocrv5-jp-zh-mobile", lease.entry.id)
        }

        // Clear quarantine, then corrupt external file length -> falls back to bundled.
        ModelHealthTracker.clearQuarantine("custom-jp-pack")
        ext2File.writeText("x")
        assertTrue(extFile != ext2File)
        requireNotNull(manager.acquire(OcrScript.JAPANESE)).use { lease ->
            assertEquals(ModelSource.BUNDLED, lease.source)
        }
    }

    @Test
    fun incompatibleExternalPackIsRejectedOnInstallAndSkippedOnDisk() {
        val repo = BundledModelRepository(modelsRoot, buildFullFakeAssets(jpVersion = "5.0.1"))
        val manager = ModelPackManager(modelsRoot, bundledRepo = repo)

        val zip = createZip(
            mapOf("detector.ort" to "d", "recognizer.ort" to "r", "vocab.txt" to "v", "config.json" to "{}")
        )
        val badEngine = packEntry(zip, id = "future-pack", version = "9.0.0", minEngineVersion = 2)
        val badEngineResult = manager.importLocalPack(badEngine, zip)
        assertTrue(badEngineResult.isFailure)
        assertEquals(
            ModelDownloadError.Kind.INCOMPATIBLE_FORMAT,
            classifyDownloadError(requireNotNull(badEngineResult.exceptionOrNull())).kind
        )

        val badFormat = packEntry(zip, id = "tflite-pack", version = "9.0.0", modelFormat = "tflite")
        assertTrue(manager.importLocalPack(badFormat, zip).isFailure)

        // Simulate an incompatible pack already present on disk (e.g., from a newer app build).
        val fakePackDir = File(modelsRoot, "pack-incompatible-existing").apply { mkdirs() }
        val payload = File(fakePackDir, badEngine.fileName).apply { writeBytes(zip.readBytes()) }
        assertEquals(badEngine.sizeBytes, payload.length())
        File(fakePackDir, ".entry").writeText(
            badEngine.json().put("generation", 99L).toString()
        )

        // Must ignore incompatible external 9.0.0 and fall back cleanly to bundled 5.0.1.
        requireNotNull(manager.acquire(OcrScript.JAPANESE)).use { lease ->
            assertEquals(ModelSource.BUNDLED, lease.source)
            assertEquals("5.0.1", lease.entry.version)
        }
    }

    @Test
    fun acquireUnpackedBundleWorksForBothBundledAndExternalLeases() {
        val repo = BundledModelRepository(modelsRoot, buildFullFakeAssets())
        val manager = ModelPackManager(modelsRoot, bundledRepo = repo)

        requireNotNull(manager.acquire(OcrScript.JAPANESE)).use { lease ->
            assertEquals(ModelSource.BUNDLED, lease.source)
            val bundle = manager.acquireUnpackedBundle(lease)
            assertEquals("SHARED-DETECTOR-ORT-PAYLOAD-v5", bundle.detectorModel.readText())
            assertEquals("JP-ZH-RECOGNIZER-ORT-5.0.1", bundle.recognizerModel.readText())
        }

        val extZip = createZip(
            mapOf("detector.ort" to "ext-det-51", "recognizer.ort" to "ext-rec-51", "vocab.txt" to "xy", "config.json" to "{}")
        )
        manager.importLocalPack(packEntry(extZip, version = "5.1.0"), extZip).getOrThrow()
        requireNotNull(manager.acquire(OcrScript.JAPANESE)).use { lease ->
            assertEquals(ModelSource.EXTERNAL, lease.source)
            val bundle = manager.acquireUnpackedBundle(lease)
            assertEquals("ext-det-51", bundle.detectorModel.readText())
            assertEquals("ext-rec-51", bundle.recognizerModel.readText())
        }
    }

    @Test
    fun detectorFingerprintSharesIdentityForBundledPacksAndDiffersForExternal() {
        val repo = BundledModelRepository(modelsRoot, buildFullFakeAssets())
        val manager = ModelPackManager(modelsRoot, bundledRepo = repo)

        val jpFp = manager.detectorFingerprintFor(OcrScript.JAPANESE)
        val zhFp = manager.detectorFingerprintFor(OcrScript.CHINESE)
        val koFp = manager.detectorFingerprintFor(OcrScript.KOREAN)
        assertNotNull(jpFp)
        assertEquals(jpFp, zhFp)
        assertEquals(jpFp, koFp)
        assertNull(manager.detectorFingerprintFor(OcrScript.LATIN))

        val extZip = createZip(
            mapOf("detector.ort" to "d", "recognizer.ort" to "r", "vocab.txt" to "v", "config.json" to "{}")
        )
        manager.importLocalPack(packEntry(extZip, version = "5.2.0"), extZip).getOrThrow()
        val extJpFp = manager.detectorFingerprintFor(OcrScript.JAPANESE)
        assertNotNull(extJpFp)
        assertNotEquals(koFp, extJpFp)
    }

    @Test
    fun restoreBundledForScriptRemovesExternalOverridesAndProtectsActiveLeases() {
        val repo = BundledModelRepository(modelsRoot, buildFullFakeAssets())
        val manager = ModelPackManager(modelsRoot, bundledRepo = repo)

        assertFalse(manager.restoreBundledForScript(OcrScript.LATIN))

        val extZip = createZip(
            mapOf("detector.ort" to "d", "recognizer.ort" to "r", "vocab.txt" to "v", "config.json" to "{}")
        )
        manager.importLocalPack(packEntry(extZip, id = "ext-jp", version = "6.0.0"), extZip).getOrThrow()

        // Quarantine bundled pack to verify restore clears it too.
        ModelHealthTracker.recordRuntimeFailure("ppocrv5-jp-zh-mobile", "5.0.1")
        ModelHealthTracker.recordRuntimeFailure("ppocrv5-jp-zh-mobile", "5.0.1")
        assertTrue(ModelHealthTracker.isQuarantined("ppocrv5-jp-zh-mobile", "5.0.1"))

        val activeLease = requireNotNull(manager.acquire(OcrScript.JAPANESE))
        assertEquals(ModelSource.EXTERNAL, activeLease.source)
        assertFalse(manager.restoreBundledForScript(OcrScript.JAPANESE))
        activeLease.close()

        assertTrue(manager.restoreBundledForScript(OcrScript.JAPANESE))
        assertFalse(ModelHealthTracker.isQuarantined("ppocrv5-jp-zh-mobile", "5.0.1"))
        assertTrue(manager.listInstalledPacks().isEmpty())
        requireNotNull(manager.acquire(OcrScript.JAPANESE)).use { lease ->
            assertEquals(ModelSource.BUNDLED, lease.source)
            assertEquals("5.0.1", lease.entry.version)
        }
    }

    @Test
    fun storageStatsAndCleanupTrackAndClearBundledExternalAndTempBytes() {
        val repo = BundledModelRepository(modelsRoot, buildFullFakeAssets())
        val manager = ModelPackManager(modelsRoot, bundledRepo = repo)

        val lease = requireNotNull(manager.acquire(OcrScript.JAPANESE))
        manager.acquireUnpackedBundle(lease)

        val extZip = createZip(
            mapOf("detector.ort" to "ext-d", "recognizer.ort" to "ext-r", "vocab.txt" to "v", "config.json" to "{}")
        )
        manager.importLocalPack(packEntry(extZip, id = "ext-ko", version = "5.5.0", scripts = setOf(OcrScript.KOREAN)), extZip)
            .getOrThrow()

        // Create leftover temp files in stage and bundled temp.
        val stageDir = File(modelsRoot, "stage-leftover").apply { mkdirs() }
        File(stageDir, ".part").writeBytes(ByteArray(128))
        val bundledTmp = File(modelsRoot, "bundled/.tmp-aborted").apply { mkdirs() }
        File(bundledTmp, "partial.ort").writeBytes(ByteArray(64))

        val stats = manager.storageStats()
        assertTrue(stats.bundledExtractedBytes > 0L)
        assertTrue(stats.externalInstalledBytes >= extZip.length())
        assertEquals(192L, stats.tempCacheBytes)

        val freedTemp = manager.clearTempCache()
        assertEquals(192L, freedTemp)
        assertEquals(0L, manager.storageStats().tempCacheBytes)
        assertTrue(manager.storageStats().bundledExtractedBytes > 0L)

        // While bundled lease is active, clearing bundled extracted copies is safely skipped.
        assertEquals(0L, manager.clearBundledExtractedCopies())
        lease.close()

        val freedBundled = manager.clearBundledExtractedCopies()
        assertTrue(freedBundled > 0L)
        assertEquals(0L, manager.storageStats().bundledExtractedBytes)
        assertTrue(manager.storageStats().externalInstalledBytes >= extZip.length())
    }

    @Test
    fun modelPackEntryJsonRoundTripsNewFieldsAndLegacyDefaults() {
        val zip = createZip(
            mapOf("detector.ort" to "d", "recognizer.ort" to "r", "vocab.txt" to "v", "config.json" to "{}")
        )
        val imported = packEntry(
            zipFile = zip,
            version = "5.0.3",
            modelFormat = "ort",
            minEngineVersion = 1,
            source = ModelSource.IMPORTED
        )
        val parsed = ModelPackEntry.fromJson(imported.json())
        assertEquals(imported, parsed)
        assertEquals(ModelSource.IMPORTED, parsed.source)

        // Legacy JSON missing modelFormat / minEngineVersion / source parses with safe defaults.
        val legacyJson = imported.json().apply {
            remove("modelFormat")
            remove("minEngineVersion")
            remove("source")
        }
        val legacyParsed = ModelPackEntry.fromJson(legacyJson)
        assertEquals("ort", legacyParsed.modelFormat)
        assertEquals(1, legacyParsed.minEngineVersion)
        assertEquals(ModelSource.EXTERNAL, legacyParsed.source)
    }
}
