package com.screentrans.app.ocr

import android.graphics.Bitmap
import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.ComicDetectorHints
import com.screentrans.app.model.DetectorLineHint
import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.OcrTextBlock
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.TextRegion
import com.screentrans.app.ocr.comic.ComicDetectorSession
import com.screentrans.app.ocr.comic.ComicOcrEngine
import com.screentrans.app.ocr.comic.ComicRecognizerSession
import com.screentrans.app.ocr.comic.ComicRuntimeFactory
import com.screentrans.app.ocr.model.BundledAssetSource
import com.screentrans.app.ocr.model.BundledModelRepository
import com.screentrans.app.ocr.model.ModelHealthTracker
import com.screentrans.app.ocr.model.ModelLease
import com.screentrans.app.ocr.model.ModelPackEntry
import com.screentrans.app.ocr.model.ModelPackManager
import com.screentrans.app.ocr.model.ModelSource
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class B2SharedDetectorAndLifecycleTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var modelsDir: File
    private lateinit var packs: ModelPackManager

    private class StubBackend(
        override val backendId: String
    ) : OcrBackend {
        var calls = 0
        override var lastFrameStats: OcrFrameStats? = OcrFrameStats(backendName = backendId)
        override suspend fun recognize(bitmap: Bitmap, script: OcrScript): List<OcrTextBlock> = emptyList()
        override suspend fun recognizeStructured(
            bitmap: Bitmap,
            meta: FrameCaptureMetadata,
            script: OcrScript,
            preExtractedArgb: ArgbImage?,
            isStillValid: () -> Boolean
        ): List<TextRegion> {
            calls++
            return emptyList()
        }
        override fun close() {}
    }

    private class FakeCloseableSession(val key: String) : Closeable {
        var closed = false
        override fun close() {
            closed = true
        }
    }

    @Before
    fun setUp() {
        ModelHealthTracker.resetAll()
        modelsDir = temp.newFolder("models")
        packs = ModelPackManager(modelsDir)
    }

    @After
    fun tearDown() {
        ModelHealthTracker.resetAll()
    }

    private fun createZipPack(
        name: String,
        detectorBytes: String = "shared-detector-v1",
        recognizerBytes: String = "recognizer-v1",
        vocab: String = "a\nb\n",
        config: String = "{}"
    ): File {
        val file = File(temp.root, name)
        ZipOutputStream(file.outputStream()).use { zip ->
            val files = mapOf(
                "detector.ort" to detectorBytes,
                "recognizer.ort" to recognizerBytes,
                "vocab.txt" to vocab,
                "config.json" to config
            )
            for ((entryName, payload) in files) {
                zip.putNextEntry(ZipEntry(entryName))
                zip.write(payload.toByteArray())
                zip.closeEntry()
            }
        }
        return file
    }

    private fun sha256Hex(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            .joinToString("") { "%02x".format(it) }

    private fun installPack(
        id: String,
        version: String,
        scripts: Set<OcrScript>,
        detectorBytes: String = "shared-detector-v1",
        recognizerBytes: String = "rec-$id-$version",
        config: String = "{}"
    ): ModelPackEntry {
        val zipFile = createZipPack(
            name = "$id-$version.zip",
            detectorBytes = detectorBytes,
            recognizerBytes = recognizerBytes,
            config = config
        )
        val entry = ModelPackEntry(
            id = id,
            version = version,
            fileName = "$id.zip",
            sha256 = sha256Hex(zipFile),
            sizeBytes = zipFile.length(),
            downloadUrl = "https://example.invalid/$id-$version.zip",
            scripts = scripts
        )
        assertTrue(packs.importLocalPack(entry, zipFile).isSuccess)
        return entry
    }

    private fun blankImage(w: Int = 64, h: Int = 64): ArgbImage =
        ArgbImage(w, h, IntArray(w * h) { 0xffffffff.toInt() })

    @Test
    fun sharedDetectorRunsDetectionOnceAndRecognizesDualScripts() = runBlocking {
        installPack("comic-jp-zh", "1.0", setOf(OcrScript.JAPANESE, OcrScript.CHINESE))
        installPack("comic-ko", "1.0", setOf(OcrScript.KOREAN))

        var detectCalls = 0
        var recognizeCalls = 0
        val lineBox = PixelBox(4, 4, 40, 20)
        val detector = object : ComicDetectorSession {
            override suspend fun detect(
                image: ArgbImage,
                contentBounds: PixelBox,
                script: OcrScript,
                lease: ModelLease,
                isStillValid: () -> Boolean
            ): ComicDetectorHints {
                detectCalls++
                return ComicDetectorHints(lines = listOf(DetectorLineHint(lineBox, confidence = 0.92f)))
            }
        }
        val recognizer = object : ComicRecognizerSession {
            override suspend fun recognizeLine(
                image: ArgbImage,
                line: DetectorLineHint,
                script: OcrScript,
                lease: ModelLease,
                isStillValid: () -> Boolean
            ): String {
                recognizeCalls++
                return when (script) {
                    OcrScript.JAPANESE -> "こんにちは"
                    OcrScript.KOREAN -> "안녕하세요"
                    else -> ""
                }
            }
        }
        val engine = ComicOcrEngine(packs, detector, recognizer)
        val image = blankImage()
        val bounds = PixelBox(0, 0, 64, 64)

        val detected = engine.detectOnly(image, bounds, OcrScript.JAPANESE) { true }
        assertEquals(1, detectCalls)
        assertEquals(1, detected.lines.size)
        assertEquals(lineBox, detected.lines.single().bounds)

        val jpStage = engine.recognizeLinesOnly(image, detected.lines, OcrScript.JAPANESE) { true }
        val koStage = engine.recognizeLinesOnly(image, detected.lines, OcrScript.KOREAN) { true }

        assertEquals(1, detectCalls)
        assertEquals(2, recognizeCalls)
        assertEquals(listOf("こんにちは"), jpStage.texts)
        assertEquals(listOf("안녕하세요"), koStage.texts)
        assertEquals("comic-jp-zh", jpStage.packId)
        assertEquals("comic-ko", koStage.packId)
        assertNotNull(jpStage.packSource)
        assertNotNull(koStage.packSource)
        engine.close()
    }

    @Test
    fun sharesDetectorAndIsScriptReadyReflectInstalledPacksAndCloseState() {
        installPack("comic-jp-zh", "1.0", setOf(OcrScript.JAPANESE, OcrScript.CHINESE), detectorBytes = "det-a")
        val detector = object : ComicDetectorSession {
            override suspend fun detect(
                image: ArgbImage,
                contentBounds: PixelBox,
                script: OcrScript,
                lease: ModelLease,
                isStillValid: () -> Boolean
            ): ComicDetectorHints = ComicDetectorHints()
        }
        val recognizer = object : ComicRecognizerSession {
            override suspend fun recognizeLine(
                image: ArgbImage,
                line: DetectorLineHint,
                script: OcrScript,
                lease: ModelLease,
                isStillValid: () -> Boolean
            ): String = ""
        }
        val engine = ComicOcrEngine(packs, detector, recognizer)

        assertTrue(engine.isScriptReady(OcrScript.JAPANESE))
        assertTrue(engine.isScriptReady(OcrScript.CHINESE))
        assertFalse(engine.isScriptReady(OcrScript.KOREAN))
        assertTrue(engine.sharesDetector(OcrScript.JAPANESE, OcrScript.CHINESE))
        assertFalse(engine.sharesDetector(OcrScript.JAPANESE, OcrScript.KOREAN))

        // Install a Korean pack with a different detector
        installPack("comic-ko", "1.0", setOf(OcrScript.KOREAN), detectorBytes = "det-b")
        assertTrue(engine.isScriptReady(OcrScript.KOREAN))
        assertFalse(engine.sharesDetector(OcrScript.JAPANESE, OcrScript.KOREAN))

        engine.close()
        assertFalse(engine.isScriptReady(OcrScript.JAPANESE))
        assertFalse(engine.sharesDetector(OcrScript.JAPANESE, OcrScript.CHINESE))
    }

    @Test
    fun perFamilyCircuitBreakerIsolatesKoreanFailuresFromJapaneseAndChinese() = runBlocking {
        installPack("comic-jp-zh", "1.0", setOf(OcrScript.JAPANESE, OcrScript.CHINESE))
        installPack("comic-ko", "1.0", setOf(OcrScript.KOREAN))

        var now = 10_000L
        val comic = StubBackend("comic")
        val mlkit = StubBackend("mlkit")
        val selector = OcrBackendSelector(packs, comic, mlkit, clockMs = { now })

        // Fail Korean 3 times to trip the KO family circuit
        repeat(3) {
            val used = selector.route(OcrScript.KOREAN) { backend ->
                if (backend === comic) throw IllegalStateException("ko inference crash")
                backend.backendId
            }
            assertEquals("mlkit", used)
        }
        assertEquals(B2FallbackReason.CIRCUIT_OPEN, selector.lastFrameStats?.telemetry?.fallbackReason)

        // 4th Korean call skips comic immediately while KO circuit is open
        var koAttemptedComic = false
        val koBlocked = selector.route(OcrScript.KOREAN) { backend ->
            if (backend === comic) koAttemptedComic = true
            backend.backendId
        }
        assertFalse(koAttemptedComic)
        assertEquals("mlkit", koBlocked)
        assertEquals(B2FallbackReason.CIRCUIT_OPEN, selector.lastFrameStats?.telemetry?.fallbackReason)

        // Meanwhile JAPANESE and CHINESE (JP_ZH family) remain healthy on comic!
        val jpResult = selector.route(OcrScript.JAPANESE) { it.backendId }
        val zhResult = selector.route(OcrScript.CHINESE) { it.backendId }
        assertEquals("comic", jpResult)
        assertEquals("comic", zhResult)

        // After cooldown expires, KO recovers cleanly
        now += 60_000L
        val koRecovered = selector.route(OcrScript.KOREAN) { it.backendId }
        assertEquals("comic", koRecovered)
    }

    @Test
    fun externalPackQuarantineAutomaticallyRetriesFallbackPackOnce() = runBlocking {
        // Generation 1 = healthy fallback pack; Generation 2 = broken external update pack
        installPack("comic-jp-zh", "1.0-fallback", setOf(OcrScript.JAPANESE))
        installPack("comic-jp-zh", "2.0-broken", setOf(OcrScript.JAPANESE))

        val lineBox = PixelBox(20, 20, 120, 60)
        val detector = object : ComicDetectorSession {
            override suspend fun detect(
                image: ArgbImage,
                contentBounds: PixelBox,
                script: OcrScript,
                lease: ModelLease,
                isStillValid: () -> Boolean
            ): ComicDetectorHints = ComicDetectorHints(lines = listOf(DetectorLineHint(lineBox, confidence = 0.95f)))
        }
        val recognizer = object : ComicRecognizerSession {
            override suspend fun recognizeLine(
                image: ArgbImage,
                line: DetectorLineHint,
                script: OcrScript,
                lease: ModelLease,
                isStillValid: () -> Boolean
            ): String {
                if (lease.entry.version == "2.0-broken") {
                    throw IllegalStateException("corrupt external recognizer")
                }
                return "自動復旧"
            }
        }
        val engine = ComicOcrEngine(packs, detector, recognizer)
        val mlkit = StubBackend("mlkit")
        var now = 20_000L
        val selector = OcrBackendSelector(packs, engine, mlkit, clockMs = { now })

        val image = blankImage(160, 160)
        val meta = FrameCaptureMetadata(1L, 0L, image.width, image.height, PixelBox(0, 0, image.width, image.height))

        var rolledBackImmediately = false
        var attempts = 0
        while (attempts < 6 && !rolledBackImmediately) {
            attempts++
            val wasQuarantinedBefore = ModelHealthTracker.isQuarantined("comic-jp-zh", "2.0-broken")
            val regions = selector.route(OcrScript.JAPANESE) { backend ->
                if (backend === engine) {
                    engine.infer(meta, OcrScript.JAPANESE, { true }) { image }
                } else {
                    emptyList()
                }
            }
            if (!wasQuarantinedBefore && ModelHealthTracker.isQuarantined("comic-jp-zh", "2.0-broken")) {
                // On the exact call that quarantined 2.0-broken, selector MUST have immediately
                // retried comic ONCE on 1.0-fallback and returned B2 regions without falling back to ML Kit.
                assertEquals("comic", selector.lastFrameStats?.backendName)
                assertEquals(B2FallbackReason.NONE, selector.lastFrameStats?.telemetry?.fallbackReason)
                assertTrue(regions.isNotEmpty())
                assertTrue(regions.any { it.mergedSourceText.contains("自動復旧") })
                rolledBackImmediately = true
            } else {
                now += 60_000L
            }
        }
        assertTrue("Expected quarantine rollback retry to succeed on comic fallback pack", rolledBackImmediately)
        engine.close()
    }

    @Test
    fun emptyOcrResultNeverCountsAsFailureOrTripsCircuit() = runBlocking {
        installPack("comic-jp-zh", "1.0", setOf(OcrScript.JAPANESE))
        val detector = object : ComicDetectorSession {
            override suspend fun detect(
                image: ArgbImage,
                contentBounds: PixelBox,
                script: OcrScript,
                lease: ModelLease,
                isStillValid: () -> Boolean
            ): ComicDetectorHints = ComicDetectorHints()
        }
        val recognizer = object : ComicRecognizerSession {
            override suspend fun recognizeLine(
                image: ArgbImage,
                line: DetectorLineHint,
                script: OcrScript,
                lease: ModelLease,
                isStillValid: () -> Boolean
            ): String = error("Should not be called when 0 lines detected")
        }
        val engine = ComicOcrEngine(packs, detector, recognizer)
        val mlkit = StubBackend("mlkit")
        val selector = OcrBackendSelector(packs, engine, mlkit)
        val image = blankImage()
        val meta = FrameCaptureMetadata(1L, 0L, image.width, image.height, PixelBox(0, 0, image.width, image.height))

        var mlkitCalls = 0
        repeat(5) {
            val regions = selector.route(OcrScript.JAPANESE) { backend ->
                if (backend === engine) {
                    engine.infer(meta, OcrScript.JAPANESE, { true }) { image }
                } else {
                    mlkitCalls++
                    emptyList()
                }
            }
            assertTrue(regions.isEmpty())
            assertEquals("comic", selector.lastFrameStats?.backendName)
            assertEquals(B2FallbackReason.NONE, selector.lastFrameStats?.telemetry?.fallbackReason)
        }
        assertEquals(0, mlkitCalls)
        assertFalse(ModelHealthTracker.isQuarantined("comic-jp-zh", "1.0"))
        engine.close()
    }

    @Test
    fun cancellationNeverRecordsHealthFailureOrTripsCircuitOrRunsFallback() = runBlocking {
        installPack("comic-jp-zh", "1.0", setOf(OcrScript.JAPANESE))
        val lineBox = PixelBox(4, 4, 32, 20)
        var valid = true
        val detector = object : ComicDetectorSession {
            override suspend fun detect(
                image: ArgbImage,
                contentBounds: PixelBox,
                script: OcrScript,
                lease: ModelLease,
                isStillValid: () -> Boolean
            ): ComicDetectorHints {
                valid = false
                return ComicDetectorHints(lines = listOf(DetectorLineHint(lineBox, confidence = 0.9f)))
            }
        }
        val recognizer = object : ComicRecognizerSession {
            override suspend fun recognizeLine(
                image: ArgbImage,
                line: DetectorLineHint,
                script: OcrScript,
                lease: ModelLease,
                isStillValid: () -> Boolean
            ): String = "正常"
        }
        val engine = ComicOcrEngine(packs, detector, recognizer)
        val mlkit = StubBackend("mlkit")
        val selector = OcrBackendSelector(packs, engine, mlkit)
        val image = blankImage()
        val meta = FrameCaptureMetadata(1L, 0L, image.width, image.height, PixelBox(0, 0, image.width, image.height))

        var fallbackCalls = 0
        repeat(4) {
            valid = true
            try {
                selector.route(OcrScript.JAPANESE, isStillValid = { valid }) { backend ->
                    if (backend === engine) {
                        engine.infer(meta, OcrScript.JAPANESE, { valid }) { image }
                    } else {
                        fallbackCalls++
                        emptyList()
                    }
                }
                fail("Expected CancellationException")
            } catch (_: CancellationException) {
                // Expected
            }
        }
        assertEquals(0, fallbackCalls)
        assertFalse(ModelHealthTracker.isQuarantined("comic-jp-zh", "1.0"))

        // Also verify detectOnly / recognizeLinesOnly cancellation never quarantines
        try {
            engine.detectOnly(image, PixelBox(0, 0, 64, 64), OcrScript.JAPANESE) { false }
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // Expected
        }
        try {
            engine.recognizeLinesOnly(image, listOf(DetectorLineHint(lineBox)), OcrScript.JAPANESE) { false }
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // Expected
        }
        assertFalse(ModelHealthTracker.isQuarantined("comic-jp-zh", "1.0"))
        engine.close()
    }

    @Test
    fun disabledB2AlwaysRoutesToMlKitWithoutTouchingComicEngine() = runBlocking {
        installPack("comic-jp-zh", "1.0", setOf(OcrScript.JAPANESE, OcrScript.CHINESE))
        installPack("comic-ko", "1.0", setOf(OcrScript.KOREAN))

        var comicCalls = 0
        val comic = StubBackend("comic")
        val mlkit = StubBackend("mlkit")
        val selector = OcrBackendSelector(packs, comic, mlkit, enabledProvider = { false })

        for (script in listOf(OcrScript.JAPANESE, OcrScript.CHINESE, OcrScript.KOREAN)) {
            val used = selector.route(script) { backend ->
                if (backend === comic) comicCalls++
                backend.backendId
            }
            assertEquals("mlkit", used)
            assertEquals(B2FallbackReason.DISABLED_BY_USER, selector.lastFrameStats?.telemetry?.fallbackReason)
        }
        assertEquals(0, comicCalls)
    }

    @Test
    fun trimMemoryAndReleaseIdleSessionsPropagateThroughSelectorAndEngine() {
        val trimLevels = mutableListOf<Int>()
        var releaseIdleCount = 0
        val engine = ComicOcrEngine(
            packs = packs,
            detector = null,
            recognizer = null,
            onMemoryTrim = { trimLevels += it },
            onReleaseIdle = { releaseIdleCount++ }
        )
        val selector = OcrBackendSelector(packs, engine, StubBackend("mlkit"))

        selector.trimMemory(10)
        selector.trimMemory(40)
        selector.releaseIdleSessions()

        assertEquals(listOf(10, 40), trimLevels)
        assertEquals(1, releaseIdleCount)

        // After closing the engine, trimMemory and releaseIdleSessions become safe no-ops
        selector.close()
        selector.trimMemory(80)
        selector.releaseIdleSessions()
        assertEquals(listOf(10, 40), trimLevels)
        assertEquals(1, releaseIdleCount)
    }

    @Test
    fun lruSessionCacheDeduplicatesCanonicalDetectorPathAndRespondsToTrimMemory() {
        val sub = temp.newFolder("shared-det", "nested")
        val detectorFile = File(sub.parentFile, "detector.ort").apply { writeText("det") }
        val aliasPath = File(sub, "../detector.ort")

        // 1. Detector cache (max = 1) deduplicates canonical paths to ONE shared session
        var detectorOpens = 0
        val detectorCache = ComicRuntimeFactory.LruSessionCache(defaultMaxSessions = 1) { file, threads ->
            detectorOpens++
            FakeCloseableSession("${file.canonicalPath}|$threads")
        }
        val firstDet = detectorCache.withSession(detectorFile, 4) { it }
        val secondDet = detectorCache.withSession(aliasPath, 4) { it }
        assertSame(firstDet, secondDet)
        assertEquals(1, detectorOpens)
        assertFalse(firstDet.closed)
        detectorCache.releaseIdleSessions()
        assertTrue(firstDet.closed)
        assertEquals(0, detectorCache.activeCachedCount())

        // 2. Recognizer cache (max = 2) holds jp + ko, shrinks to 1 on level >= 10, clears all on level >= 40
        val jpRec = File(temp.root, "rec-jp.ort").apply { writeText("jp") }
        val koRec = File(temp.root, "rec-ko.ort").apply { writeText("ko") }
        val opened = mutableListOf<FakeCloseableSession>()
        val recCache = ComicRuntimeFactory.LruSessionCache(defaultMaxSessions = 2) { file, threads ->
            FakeCloseableSession("${file.name}|$threads").also { opened += it }
        }
        val sJp = recCache.withSession(jpRec, 4) { it }
        val sKo = recCache.withSession(koRec, 4) { it }
        assertEquals(2, recCache.activeCachedCount())
        assertFalse(sJp.closed)
        assertFalse(sKo.closed)

        // Touch jp so ko becomes LRU, then trimMemory(10) shrinks cache to 1 and evicts ko
        assertSame(sJp, recCache.withSession(jpRec, 4) { it })
        recCache.onTrimMemory(10)
        assertEquals(1, recCache.currentMaxSessions())
        assertEquals(1, recCache.activeCachedCount())
        assertTrue(sKo.closed)
        assertFalse(sJp.closed)

        // trimMemory(40) releases all remaining idle sessions cleanly
        recCache.onTrimMemory(40)
        assertEquals(0, recCache.activeCachedCount())
        assertTrue(sJp.closed)
    }

    @Test
    fun bundleConfigCacheUsesPackManagerAndCachesByPackIdentity() {
        installPack("comic-jp-zh", "1.0", setOf(OcrScript.JAPANESE), config = """{"detectorInputSize":768}""")
        val cache = ComicRuntimeFactory.BundleConfigCache(packs)
        val lease = packs.acquire(OcrScript.JAPANESE)
        assertNotNull(lease)
        lease!!.use {
            val bundle1 = cache.resolveBundle(it)
            val bundle2 = cache.resolveBundle(it)
            assertSame(bundle1, bundle2)
            assertEquals(768, cache.resolveConfig(it).detectorInputSize)
            cache.clear()
            val bundle3 = cache.resolveBundle(it)
            assertEquals(bundle1.detectorModel.canonicalPath, bundle3.detectorModel.canonicalPath)
        }
    }

    @Test
    fun bundledSharedDetectorAndExternalQuarantineRollbackToBundled() = runBlocking {
        val detBytes = "shared-bundled-detector-bytes".toByteArray()
        val jpRecBytes = "bundled-jp-recognizer".toByteArray()
        val koRecBytes = "bundled-ko-recognizer".toByteArray()
        val vocabBytes = "a\nb\n".toByteArray()
        val configBytes = """{"detectorInputSize":640}""".toByteArray()

        fun sha(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        val detSha = sha(detBytes)
        val manifestJson = """
            {
              "packs": [
                {
                  "id": "comic-jp-zh",
                  "version": "1.0.0",
                  "family": "jp_zh_en",
                  "modelFormat": "ort",
                  "minEngineVersion": 1,
                  "scripts": ["JAPANESE", "CHINESE"],
                  "detectorAsset": "common/detector.ort",
                  "detectorSha256": "$detSha",
                  "detectorSizeBytes": ${detBytes.size},
                  "recognizerAsset": "jp/recognizer.ort",
                  "recognizerSha256": "${sha(jpRecBytes)}",
                  "recognizerSizeBytes": ${jpRecBytes.size},
                  "vocabAsset": "jp/vocab.txt",
                  "vocabSha256": "${sha(vocabBytes)}",
                  "vocabSizeBytes": ${vocabBytes.size},
                  "configAsset": "jp/config.json",
                  "configSha256": "${sha(configBytes)}",
                  "configSizeBytes": ${configBytes.size},
                  "sizeBytes": ${detBytes.size + jpRecBytes.size + vocabBytes.size + configBytes.size},
                  "uniqueSizeBytes": ${jpRecBytes.size + vocabBytes.size + configBytes.size}
                },
                {
                  "id": "comic-ko",
                  "version": "1.0.0",
                  "family": "ko_en",
                  "modelFormat": "ort",
                  "minEngineVersion": 1,
                  "scripts": ["KOREAN"],
                  "detectorAsset": "common/detector.ort",
                  "detectorSha256": "$detSha",
                  "detectorSizeBytes": ${detBytes.size},
                  "recognizerAsset": "ko/recognizer.ort",
                  "recognizerSha256": "${sha(koRecBytes)}",
                  "recognizerSizeBytes": ${koRecBytes.size},
                  "vocabAsset": "ko/vocab.txt",
                  "vocabSha256": "${sha(vocabBytes)}",
                  "vocabSizeBytes": ${vocabBytes.size},
                  "configAsset": "ko/config.json",
                  "configSha256": "${sha(configBytes)}",
                  "configSizeBytes": ${configBytes.size},
                  "sizeBytes": ${detBytes.size + koRecBytes.size + vocabBytes.size + configBytes.size},
                  "uniqueSizeBytes": ${koRecBytes.size + vocabBytes.size + configBytes.size}
                }
              ]
            }
        """.trimIndent()

        val assetMap = mapOf(
            BundledModelRepository.MANIFEST_ASSET to manifestJson.toByteArray(),
            "common/detector.ort" to detBytes,
            "jp/recognizer.ort" to jpRecBytes,
            "jp/vocab.txt" to vocabBytes,
            "jp/config.json" to configBytes,
            "ko/recognizer.ort" to koRecBytes,
            "ko/vocab.txt" to vocabBytes,
            "ko/config.json" to configBytes
        )
        val bundledRoot = temp.newFolder("bundled-models")
        val bundledRepo = BundledModelRepository(
            bundledRoot,
            BundledAssetSource { path -> assetMap[path]?.let { ByteArrayInputStream(it) } }
        )
        val bundledPacks = ModelPackManager(bundledRoot, bundledRepo = bundledRepo)

        // Verify shared detector across bundled JP/ZH and KO packs
        val lineBox = PixelBox(20, 20, 120, 60)
        val detector = object : ComicDetectorSession {
            override suspend fun detect(
                image: ArgbImage,
                contentBounds: PixelBox,
                script: OcrScript,
                lease: ModelLease,
                isStillValid: () -> Boolean
            ): ComicDetectorHints = ComicDetectorHints(lines = listOf(DetectorLineHint(lineBox, confidence = 0.96f)))
        }
        val recognizer = object : ComicRecognizerSession {
            override suspend fun recognizeLine(
                image: ArgbImage,
                line: DetectorLineHint,
                script: OcrScript,
                lease: ModelLease,
                isStillValid: () -> Boolean
            ): String {
                if (lease.source != ModelSource.BUNDLED) {
                    throw IllegalStateException("broken external pack")
                }
                return "内蔵モデル復旧"
            }
        }
        val engine = ComicOcrEngine(bundledPacks, detector, recognizer)
        assertTrue(engine.sharesDetector(OcrScript.JAPANESE, OcrScript.KOREAN))
        assertTrue(engine.sharesDetector(OcrScript.CHINESE, OcrScript.KOREAN))

        // Install broken external v2.0.0 over bundled v1.0.0
        val extZip = createZipPack("ext-jp-2.0.0.zip")
        val extEntry = ModelPackEntry(
            id = "comic-jp-zh",
            version = "2.0.0",
            fileName = "ext-jp.zip",
            sha256 = sha256Hex(extZip),
            sizeBytes = extZip.length(),
            downloadUrl = "https://example.invalid/ext-jp-2.0.0.zip",
            scripts = setOf(OcrScript.JAPANESE, OcrScript.CHINESE),
            source = ModelSource.EXTERNAL
        )
        assertTrue(bundledPacks.importLocalPack(extEntry, extZip).isSuccess)

        val mlkit = StubBackend("mlkit")
        val selector = OcrBackendSelector(bundledPacks, engine, mlkit)
        val image = blankImage(160, 160)
        val meta = FrameCaptureMetadata(1L, 0L, image.width, image.height, PixelBox(0, 0, image.width, image.height))

        // 1st failure: external pack not yet quarantined (threshold = 2) -> INFERENCE_ERROR fallback
        val first = selector.route(OcrScript.JAPANESE) { backend ->
            if (backend === engine) engine.infer(meta, OcrScript.JAPANESE, { true }) { image } else emptyList()
        }
        assertTrue(first.isEmpty())
        assertEquals(B2FallbackReason.INFERENCE_ERROR, selector.lastFrameStats?.telemetry?.fallbackReason)
        assertFalse(ModelHealthTracker.isQuarantined("comic-jp-zh", "2.0.0"))

        // 2nd failure quarantines external 2.0.0 -> selector IMMEDIATELY retries ONCE on bundled 1.0.0!
        val second = selector.route(OcrScript.JAPANESE) { backend ->
            if (backend === engine) engine.infer(meta, OcrScript.JAPANESE, { true }) { image } else emptyList()
        }
        assertTrue(ModelHealthTracker.isQuarantined("comic-jp-zh", "2.0.0"))
        assertEquals("comic", selector.lastFrameStats?.backendName)
        assertEquals(B2FallbackReason.NONE, selector.lastFrameStats?.telemetry?.fallbackReason)
        assertTrue(second.any { it.mergedSourceText.contains("内蔵モデル復旧") })

        // Verify recognizeLinesOnly now serves from ModelSource.BUNDLED
        val recStage = engine.recognizeLinesOnly(image, listOf(DetectorLineHint(lineBox)), OcrScript.JAPANESE) { true }
        assertEquals(ModelSource.BUNDLED, recStage.packSource)
        assertEquals("1.0.0", recStage.packVersion)
        engine.close()
    }
}
