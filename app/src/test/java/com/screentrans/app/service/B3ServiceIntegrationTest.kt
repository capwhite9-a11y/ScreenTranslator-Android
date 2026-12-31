package com.screentrans.app.service

import android.graphics.Bitmap
import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.ComicDetectorHints
import com.screentrans.app.model.DetectorLineHint
import com.screentrans.app.model.DisplayMode
import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.LangCode
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.OcrTextBlock
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.RegionStatus
import com.screentrans.app.model.SmartIdleDelay
import com.screentrans.app.model.TextRegion
import com.screentrans.app.model.TranslationItem
import com.screentrans.app.model.TranslationTriggerMode
import com.screentrans.app.model.TranslatorSessionConfig
import com.screentrans.app.ocr.B2FallbackReason
import com.screentrans.app.ocr.OcrBackend
import com.screentrans.app.ocr.OcrFrameStats
import com.screentrans.app.ocr.b3.B3AutoOcrRouter
import com.screentrans.app.ocr.b3.B3LanguageClassifier
import com.screentrans.app.ocr.b3.B3SessionMemory
import com.screentrans.app.ocr.b3.DetectedRegionLanguage
import com.screentrans.app.ocr.b3.OcrModelFamily
import com.screentrans.app.ocr.b3.ProductionB3ModelDriver
import com.screentrans.app.ocr.b3.RegionTranslationDecision
import com.screentrans.app.ocr.b3.SourceScriptChoice
import com.screentrans.app.ocr.b3.routeFrameSafely
import com.screentrans.app.ocr.comic.ComicDetectorSession
import com.screentrans.app.ocr.comic.ComicOcrEngine
import com.screentrans.app.ocr.comic.ComicRecognizerSession
import com.screentrans.app.ocr.model.BundledAssetSource
import com.screentrans.app.ocr.model.BundledModelRepository
import com.screentrans.app.ocr.model.ModelHealthTracker
import com.screentrans.app.ocr.model.ModelLease
import com.screentrans.app.ocr.model.ModelPackEntry
import com.screentrans.app.ocr.model.ModelPackManager
import com.screentrans.app.ocr.model.ModelSource
import com.screentrans.app.translator.TranslationContentFilter
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class B3ServiceIntegrationTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var modelsDir: File
    private lateinit var packs: ModelPackManager

    private class StubFallbackBackend : OcrBackend {
        override val backendId = "mlkit"
        override var lastFrameStats: OcrFrameStats? = OcrFrameStats(backendName = backendId)
        override suspend fun recognize(bitmap: Bitmap, script: OcrScript): List<OcrTextBlock> = emptyList()
        override suspend fun recognizeStructured(
            bitmap: Bitmap,
            meta: FrameCaptureMetadata,
            script: OcrScript,
            preExtractedArgb: ArgbImage?,
            isStillValid: () -> Boolean
        ): List<TextRegion> = emptyList()
        override fun close() {}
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

    private fun blankImage(w: Int = 160, h: Int = 160): ArgbImage =
        ArgbImage(w, h, IntArray(w * h) { 0xFFFFFFFF.toInt() })

    private fun sampleRegion(id: String, text: String, top: Int): TextRegion {
        val box = PixelBox(220, top, 760, top + 80)
        return TextRegion(
            regionId = id,
            frameId = 1L,
            rawOcrText = text,
            mergedSourceText = text,
            sourceBoundsInFrame = box,
            bubbleBoundsInFrame = PixelBox(200, top - 10, 780, top + 90),
            status = RegionStatus.TYPESET_READY
        )
    }

    private fun createZipPack(
        name: String,
        detectorBytes: String = "det-v1",
        recognizerBytes: String = "rec-v1"
    ): File {
        val file = File(temp.root, name)
        ZipOutputStream(file.outputStream()).use { zip ->
            val entries = mapOf(
                "detector.ort" to detectorBytes,
                "recognizer.ort" to recognizerBytes,
                "vocab.txt" to "a\nb\n",
                "config.json" to "{}"
            )
            for ((entryName, payload) in entries) {
                zip.putNextEntry(ZipEntry(entryName))
                zip.write(payload.toByteArray())
                zip.closeEntry()
            }
        }
        return file
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun installExternalPack(
        targetPacks: ModelPackManager,
        id: String,
        version: String,
        scripts: Set<OcrScript>,
        detectorBytes: String = "det-$id",
        recognizerBytes: String = "rec-$id-$version"
    ): ModelPackEntry {
        val zipFile = createZipPack("$id-$version.zip", detectorBytes, recognizerBytes)
        val entry = ModelPackEntry(
            id = id,
            version = version,
            fileName = "$id.zip",
            sha256 = sha256Hex(zipFile.readBytes()),
            sizeBytes = zipFile.length(),
            downloadUrl = "https://example.invalid/$id-$version.zip",
            scripts = scripts,
            source = ModelSource.EXTERNAL
        )
        assertTrue(targetPacks.importLocalPack(entry, zipFile).isSuccess)
        return entry
    }

    @Test
    fun mixedPageSkipsConfirmedTargetPreservesProtectedKanjiAndGroupsOfflineByLanguage() {
        val regions = listOf(
            sampleRegion("r_ja", "おはよう！", top = 300),
            sampleRegion("r_ko", "안녕하세요!", top = 420),
            sampleRegion("r_en", "HELLO!", top = 540),
            sampleRegion("r_zh", "你好，欢迎回家", top = 660),
            sampleRegion("r_kanji", "先生", top = 780),
            sampleRegion("r_punct", "...", top = 900)
        )
        val meta = FrameCaptureMetadata(
            frameId = 1L,
            timestampMs = 100L,
            captureWidth = 1000,
            captureHeight = 1600,
            contentBoundsInFrame = PixelBox(0, 0, 1000, 1600),
            screenWidth = 1000,
            screenHeight = 1600,
            safeScreenBounds = PixelBox(0, 100, 1000, 1500)
        )
        val (_, assessments) = B3LanguageClassifier.classifyPage(
            texts = regions.map { it.mergedSourceText },
            targetLang = LangCode.ZH_CN,
            smartSkipTarget = true
        )
        val assessmentsById = regions.mapIndexed { idx, r -> r.regionId to assessments[idx] }.toMap()

        assertEquals(RegionTranslationDecision.SKIP_ALREADY_TARGET, assessmentsById.getValue("r_zh").decision)
        assertEquals(RegionTranslationDecision.SKIP_NON_TRANSLATABLE, assessmentsById.getValue("r_punct").decision)
        assertEquals(RegionTranslationDecision.TRANSLATE, assessmentsById.getValue("r_kanji").decision)
        assertEquals(LangCode.JA, assessmentsById.getValue("r_kanji").effectiveSourceLang)

        val filterResult = TranslationContentFilter.filterRegionsForTranslation(
            regions = regions,
            meta = meta,
            isOnlineTarget = false
        )

        // Offline ML Kit plan: groups concrete languages cleanly without relying on short-text language ID
        val offlinePlan = B3TranslationBatchPlanner.plan(
            filterResult = filterResult,
            assessmentsByRegionId = assessmentsById,
            sourceChoice = SourceScriptChoice.AUTO,
            isOnlineTarget = false
        )

        assertEquals(4, offlinePlan.translatableItems.size)
        assertEquals(listOf("r_ja", "r_ko", "r_en", "r_kanji"), offlinePlan.translatableItems.map { it.regionId })
        assertEquals(1, offlinePlan.skippedTargetCount)
        assertEquals(1, offlinePlan.skippedNonTranslatableCount)
        assertEquals(LangCode.AUTO, offlinePlan.effectiveRequestSourceLang)

        // Verify skipped Chinese region keeps original pixels (FILTERED_NON_BODY, masks/bounds cleared)
        val zhRegion = offlinePlan.allRegionsForDisplay.first { it.regionId == "r_zh" }
        assertEquals(RegionStatus.FILTERED_NON_BODY, zhRegion.status)
        assertEquals(B3TranslationBatchPlanner.NOTE_SKIP_ALREADY_TARGET, zhRegion.fallbackReason)
        assertNull(zhRegion.bubbleBoundsInFrame)
        assertNull(zhRegion.glyphMask)
        assertFalse(TranslationContentFilter.shouldEraseRegion(zhRegion))

        val punctRegion = offlinePlan.allRegionsForDisplay.first { it.regionId == "r_punct" }
        assertEquals(RegionStatus.FILTERED_NON_BODY, punctRegion.status)
        assertEquals(B3TranslationBatchPlanner.NOTE_SKIP_NON_TRANSLATABLE, punctRegion.fallbackReason)
        assertFalse(TranslationContentFilter.shouldEraseRegion(punctRegion))

        // Offline batches: JA gets both "おはよう！" and protected "先生", KO gets Korean, EN gets English
        assertEquals(3, offlinePlan.batches.size)
        val byLang = offlinePlan.batches.associate { it.sourceLang to it.items.map { item -> item.regionId } }
        assertEquals(listOf("r_ja", "r_kanji"), byLang[LangCode.JA])
        assertEquals(listOf("r_ko"), byLang[LangCode.KO])
        assertEquals(listOf("r_en"), byLang[LangCode.EN])

        // Online API plan: single batch of exact 4 items with AUTO sourceLang
        val onlinePlan = B3TranslationBatchPlanner.plan(
            filterResult = filterResult,
            assessmentsByRegionId = assessmentsById,
            sourceChoice = SourceScriptChoice.AUTO,
            isOnlineTarget = true
        )
        assertEquals(1, onlinePlan.batches.size)
        assertEquals(LangCode.AUTO, onlinePlan.batches.single().sourceLang)
        assertEquals(4, onlinePlan.batches.single().items.size)
    }

    @Test
    fun singleLanguagePageResolvesConcreteSourceLangAndIncludesChoiceInPageSignature() {
        val regions = listOf(
            sampleRegion("r1", "おはよう！", top = 320),
            sampleRegion("r2", "先生", top = 460),
            sampleRegion("r3", "你好，欢迎回家", top = 600)
        )
        val meta = FrameCaptureMetadata(
            frameId = 2L,
            timestampMs = 200L,
            captureWidth = 1000,
            captureHeight = 1600,
            contentBoundsInFrame = PixelBox(0, 0, 1000, 1600),
            screenWidth = 1000,
            screenHeight = 1600,
            safeScreenBounds = PixelBox(0, 100, 1000, 1500)
        )
        val (_, assessments) = B3LanguageClassifier.classifyPage(
            texts = regions.map { it.mergedSourceText },
            targetLang = LangCode.ZH_CN,
            smartSkipTarget = true
        )
        val assessmentsById = regions.mapIndexed { idx, r -> r.regionId to assessments[idx] }.toMap()
        val filterResult = TranslationContentFilter.filterRegionsForTranslation(regions, meta, isOnlineTarget = true)

        val plan = B3TranslationBatchPlanner.plan(
            filterResult = filterResult,
            assessmentsByRegionId = assessmentsById,
            sourceChoice = SourceScriptChoice.AUTO,
            isOnlineTarget = true
        )
        assertEquals(2, plan.translatableItems.size)
        assertEquals(LangCode.JA, plan.effectiveRequestSourceLang)
        assertEquals(1, plan.batches.size)
        assertEquals(LangCode.JA, plan.batches.single().sourceLang)

        val sigAuto = B3TranslationBatchPlanner.buildPageSignature(
            sourceChoice = SourceScriptChoice.AUTO,
            batchSourceLang = LangCode.JA,
            targetLang = LangCode.ZH_CN,
            items = plan.translatableItems
        )
        val sigManual = B3TranslationBatchPlanner.buildPageSignature(
            sourceChoice = SourceScriptChoice.JAPANESE,
            batchSourceLang = LangCode.JA,
            targetLang = LangCode.ZH_CN,
            items = plan.translatableItems
        )
        assertNotEquals(sigAuto, sigManual)
    }

    @Test
    fun translatorSessionConfigDefaultsAndLegacyConstructorRemainBackwardsCompatible() {
        val defaultConfig = TranslatorSessionConfig()
        assertEquals(SourceScriptChoice.AUTO, defaultConfig.sourceChoice)
        assertTrue(defaultConfig.smartSkipTargetLang)
        assertTrue(defaultConfig.mixedScriptEnabled)

        // Legacy 10-argument positional constructor without the 3 new B3 fields
        val legacyConfig = TranslatorSessionConfig(
            OcrScript.KOREAN,
            LangCode.KO,
            LangCode.EN,
            "online_api",
            true,
            TranslationTriggerMode.SMART_IDLE,
            SmartIdleDelay.MS_2000.millis,
            2_000L,
            DisplayMode.COMPAT_CARD,
            true
        )
        assertEquals(OcrScript.KOREAN, legacyConfig.ocrScript)
        assertEquals(LangCode.KO, legacyConfig.sourceLang)
        assertEquals(LangCode.EN, legacyConfig.targetLang)
        assertEquals("online_api", legacyConfig.providerId)
        assertEquals(SourceScriptChoice.AUTO, legacyConfig.sourceChoice)
        assertTrue(legacyConfig.smartSkipTargetLang)
        assertTrue(legacyConfig.mixedScriptEnabled)

        // Intent extra fallback resolution for legacy vs B3 intents
        assertEquals(
            SourceScriptChoice.AUTO,
            B3TranslationBatchPlanner.resolveSessionSourceChoice(
                hasSourceChoiceExtra = true,
                sourceChoiceExtra = "auto",
                hasLegacyOcrScriptExtra = true,
                legacyOcrScriptExtra = "JAPANESE",
                currentChoice = SourceScriptChoice.KOREAN
            )
        )
        assertEquals(
            SourceScriptChoice.KOREAN,
            B3TranslationBatchPlanner.resolveSessionSourceChoice(
                hasSourceChoiceExtra = false,
                sourceChoiceExtra = null,
                hasLegacyOcrScriptExtra = true,
                legacyOcrScriptExtra = "KOREAN",
                currentChoice = SourceScriptChoice.AUTO
            )
        )
        assertEquals(
            SourceScriptChoice.CHINESE,
            B3TranslationBatchPlanner.resolveSessionSourceChoice(
                hasSourceChoiceExtra = false,
                sourceChoiceExtra = null,
                hasLegacyOcrScriptExtra = false,
                legacyOcrScriptExtra = null,
                currentChoice = SourceScriptChoice.CHINESE
            )
        )
    }

    @Test
    fun productionB3ModelDriverReportsAvailableFamiliesAndSharesDetectorCleanly() {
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
        val driver = ProductionB3ModelDriver(packs, engine, StubFallbackBackend())

        assertTrue(driver.availableFamilies().isEmpty())
        assertFalse(driver.sharesDetector(OcrModelFamily.JP_ZH_EN, OcrModelFamily.KO_EN))
        assertFalse(driver.sharesDetector(OcrModelFamily.JP_ZH_EN, OcrModelFamily.MLKIT_BASE))

        installExternalPack(packs, "comic-jp-zh", "1.0.0", setOf(OcrScript.JAPANESE, OcrScript.CHINESE), detectorBytes = "det-a")
        assertEquals(setOf(OcrModelFamily.JP_ZH_EN), driver.availableFamilies())
        assertFalse(driver.sharesDetector(OcrModelFamily.JP_ZH_EN, OcrModelFamily.KO_EN))

        installExternalPack(packs, "comic-ko", "1.0.0", setOf(OcrScript.KOREAN), detectorBytes = "det-b")
        assertEquals(setOf(OcrModelFamily.JP_ZH_EN, OcrModelFamily.KO_EN), driver.availableFamilies())
        assertFalse(driver.sharesDetector(OcrModelFamily.JP_ZH_EN, OcrModelFamily.KO_EN))
        engine.close()

        // Now verify bundled dual packs with identical detector SHA-256 report sharesDetector == true
        val detBytes = "shared-detector-payload".toByteArray()
        val jpRec = "jp-rec".toByteArray()
        val koRec = "ko-rec".toByteArray()
        val vocab = "a\nb\n".toByteArray()
        val cfg = "{}".toByteArray()
        val detSha = sha256Hex(detBytes)
        val manifest = """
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
                  "recognizerAsset": "jp/rec.ort",
                  "recognizerSha256": "${sha256Hex(jpRec)}",
                  "recognizerSizeBytes": ${jpRec.size},
                  "vocabAsset": "jp/vocab.txt",
                  "vocabSha256": "${sha256Hex(vocab)}",
                  "vocabSizeBytes": ${vocab.size},
                  "configAsset": "jp/config.json",
                  "configSha256": "${sha256Hex(cfg)}",
                  "configSizeBytes": ${cfg.size},
                  "sizeBytes": ${detBytes.size + jpRec.size + vocab.size + cfg.size},
                  "uniqueSizeBytes": ${jpRec.size + vocab.size + cfg.size}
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
                  "recognizerAsset": "ko/rec.ort",
                  "recognizerSha256": "${sha256Hex(koRec)}",
                  "recognizerSizeBytes": ${koRec.size},
                  "vocabAsset": "ko/vocab.txt",
                  "vocabSha256": "${sha256Hex(vocab)}",
                  "vocabSizeBytes": ${vocab.size},
                  "configAsset": "ko/config.json",
                  "configSha256": "${sha256Hex(cfg)}",
                  "configSizeBytes": ${cfg.size},
                  "sizeBytes": ${detBytes.size + koRec.size + vocab.size + cfg.size},
                  "uniqueSizeBytes": ${koRec.size + vocab.size + cfg.size}
                }
              ]
            }
        """.trimIndent()
        val assets = mapOf(
            BundledModelRepository.MANIFEST_ASSET to manifest.toByteArray(),
            "common/detector.ort" to detBytes,
            "jp/rec.ort" to jpRec,
            "jp/vocab.txt" to vocab,
            "jp/config.json" to cfg,
            "ko/rec.ort" to koRec,
            "ko/vocab.txt" to vocab,
            "ko/config.json" to cfg
        )
        val bundledRoot = temp.newFolder("bundled-shared")
        val bundledPacks = ModelPackManager(
            bundledRoot,
            bundledRepo = BundledModelRepository(
                bundledRoot,
                BundledAssetSource { path -> assets[path]?.let { ByteArrayInputStream(it) } }
            )
        )
        val bundledEngine = ComicOcrEngine(bundledPacks, detector, recognizer)
        val bundledDriver = ProductionB3ModelDriver(bundledPacks, bundledEngine, StubFallbackBackend())

        assertEquals(setOf(OcrModelFamily.JP_ZH_EN, OcrModelFamily.KO_EN), bundledDriver.availableFamilies())
        assertTrue(bundledDriver.sharesDetector(OcrModelFamily.JP_ZH_EN, OcrModelFamily.KO_EN))
        bundledEngine.close()
    }

    @Test
    fun productionB3ModelDriverNeverCallsB2WhenDisabledByUser() = runBlocking {
        installExternalPack(packs, "comic-jp-zh", "1.0.0", setOf(OcrScript.JAPANESE, OcrScript.CHINESE))
        installExternalPack(packs, "comic-ko", "1.0.0", setOf(OcrScript.KOREAN))

        var b2DetectCalls = 0
        var b2RecognizeCalls = 0
        var fallbackCalls = 0

        val detector = object : ComicDetectorSession {
            override suspend fun detect(
                image: ArgbImage,
                contentBounds: PixelBox,
                script: OcrScript,
                lease: ModelLease,
                isStillValid: () -> Boolean
            ): ComicDetectorHints {
                b2DetectCalls++
                return ComicDetectorHints()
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
                b2RecognizeCalls++
                return "should-not-run"
            }
        }
        val engine = ComicOcrEngine(packs, detector, recognizer)
        val driver = ProductionB3ModelDriver(
            packs = packs,
            comic = engine,
            fallback = StubFallbackBackend(),
            enabledProvider = { false },
            runtimeAvailableProvider = { true },
            fallbackInvoker = { _, _, _, _, _ ->
                fallbackCalls++
                listOf(sampleRegion("fb1", "おはよう！", top = 20))
            }
        )
        val router = B3AutoOcrRouter(driver)
        val image = blankImage()
        val meta = FrameCaptureMetadata(1L, 0L, image.width, image.height, PixelBox(0, 0, image.width, image.height))

        assertFalse(driver.isB2Enabled())

        val autoResult = routeFrameSafely(
            router = router,
            driver = driver,
            bitmap = null,
            image = image,
            meta = meta,
            choice = SourceScriptChoice.AUTO,
            targetLang = LangCode.ZH_CN
        )
        val manualResult = routeFrameSafely(
            router = router,
            driver = driver,
            bitmap = null,
            image = image,
            meta = meta,
            choice = SourceScriptChoice.JAPANESE,
            targetLang = LangCode.ZH_CN
        )

        assertEquals(0, b2DetectCalls)
        assertEquals(0, b2RecognizeCalls)
        assertEquals(2, fallbackCalls)
        assertEquals("mlkit", autoResult.frameStats.backendName)
        assertEquals(B2FallbackReason.DISABLED_BY_USER, autoResult.frameStats.telemetry?.fallbackReason)
        assertEquals("mlkit", manualResult.frameStats.backendName)
        assertEquals(B2FallbackReason.DISABLED_BY_USER, manualResult.frameStats.telemetry?.fallbackReason)
        engine.close()
    }

    @Test
    fun productionB3ModelDriverQuarantineRollbackRetriesOnceAndRecoversCleanly() = runBlocking {
        // Install healthy v1.0.0 fallback and broken v2.0.0 external update
        installExternalPack(packs, "comic-jp-zh", "1.0.0", setOf(OcrScript.JAPANESE, OcrScript.CHINESE))
        installExternalPack(packs, "comic-jp-zh", "2.0.0", setOf(OcrScript.JAPANESE, OcrScript.CHINESE))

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
                if (lease.entry.version == "2.0.0") {
                    throw IllegalStateException("corrupted external recognizer")
                }
                return "おはよう！"
            }
        }
        val engine = ComicOcrEngine(packs, detector, recognizer)
        var fallbackCalls = 0
        val driver = ProductionB3ModelDriver(
            packs = packs,
            comic = engine,
            fallback = StubFallbackBackend(),
            fallbackInvoker = { _, _, _, _, _ ->
                fallbackCalls++
                listOf(sampleRegion("fb_recover", "こんにちは", top = 20))
            }
        )
        val router = B3AutoOcrRouter(driver)
        val image = blankImage()
        val meta = FrameCaptureMetadata(1L, 0L, image.width, image.height, PixelBox(0, 0, image.width, image.height))

        // 1st call: broken v2.0.0 fails once (not yet quarantined) -> routeFrameSafely recovers via ML Kit without crashing
        val first = routeFrameSafely(
            router = router,
            driver = driver,
            bitmap = null,
            image = image,
            meta = meta,
            choice = SourceScriptChoice.AUTO,
            targetLang = LangCode.ZH_CN
        )
        assertEquals(1, fallbackCalls)
        assertEquals("mlkit", first.frameStats.backendName)
        assertEquals(B2FallbackReason.INFERENCE_ERROR, first.frameStats.telemetry?.fallbackReason)
        assertFalse(ModelHealthTracker.isQuarantined("comic-jp-zh", "2.0.0"))

        // 2nd call: v2.0.0 hits quarantine threshold -> driver retries ONCE seamlessly on v1.0.0 and succeeds on B2!
        val second = routeFrameSafely(
            router = router,
            driver = driver,
            bitmap = null,
            image = image,
            meta = meta,
            choice = SourceScriptChoice.AUTO,
            targetLang = LangCode.ZH_CN
        )
        assertTrue(ModelHealthTracker.isQuarantined("comic-jp-zh", "2.0.0"))
        assertEquals(1, fallbackCalls)
        assertEquals("comic", second.frameStats.backendName)
        assertEquals(B2FallbackReason.NONE, second.frameStats.telemetry?.fallbackReason)
        assertTrue(second.regions.any { it.mergedSourceText.contains("おはよう") })
        engine.close()
    }

    @Test
    fun sessionMemoryClearsOnModeTargetScriptOrMixedChangeAndServiceStop() {
        val base = TranslatorSessionConfig(
            ocrScript = OcrScript.JAPANESE,
            sourceLang = LangCode.AUTO,
            targetLang = LangCode.ZH_CN,
            sourceChoice = SourceScriptChoice.AUTO,
            smartSkipTargetLang = true,
            mixedScriptEnabled = true
        )

        assertTrue(shouldClearB3SessionMemory(base, base.copy(sourceChoice = SourceScriptChoice.KOREAN)))
        assertTrue(shouldClearB3SessionMemory(base, base.copy(targetLang = LangCode.EN)))
        assertTrue(shouldClearB3SessionMemory(base, base.copy(ocrScript = OcrScript.KOREAN)))
        assertTrue(shouldClearB3SessionMemory(base, base.copy(mixedScriptEnabled = false)))

        // Pure presentation / timing changes should NOT wipe session language memory
        assertFalse(shouldClearB3SessionMemory(base, base.copy(displayMode = DisplayMode.COMPAT_CARD)))
        assertFalse(shouldClearB3SessionMemory(base, base.copy(debugOverlayEnabled = true)))
        assertFalse(shouldClearB3SessionMemory(base, base.copy(smartIdleDelayMs = SmartIdleDelay.MS_3000.millis)))

        val memory = B3SessionMemory()
        memory.recordValidPage(OcrModelFamily.JP_ZH_EN, DetectedRegionLanguage.JA, 0.92f)
        assertTrue(memory.snapshot().hasActivePrior)

        memory.clear("config_changed")
        assertFalse(memory.snapshot().hasActivePrior)
        assertNull(memory.snapshot().primaryFamily)

        memory.recordValidPage(OcrModelFamily.KO_EN, DetectedRegionLanguage.KO, 0.90f)
        assertEquals(OcrModelFamily.KO_EN, memory.snapshot().primaryFamily)

        memory.clear("service_stopped")
        assertFalse(memory.snapshot().hasActivePrior)
        assertNull(memory.snapshot().primaryFamily)
    }

    @Test
    fun resolveBatchSourceLanguageHandlesUnanimousMixedAndManualFallback() {
        val (_, jaAssessments) = B3LanguageClassifier.classifyPage(
            texts = listOf("おはよう！", "先生"),
            targetLang = LangCode.ZH_CN
        )
        val jaItems = listOf(
            TranslationItem("a", "おはよう！"),
            TranslationItem("b", "先生")
        )
        val jaMap = mapOf("a" to jaAssessments[0], "b" to jaAssessments[1])
        assertEquals(LangCode.JA, B3TranslationBatchPlanner.resolveBatchSourceLanguage(jaItems, jaMap))

        val (_, mixedAssessments) = B3LanguageClassifier.classifyPage(
            texts = listOf("おはよう！", "안녕하세요!"),
            targetLang = LangCode.ZH_CN
        )
        val mixedItems = listOf(
            TranslationItem("a", "おはよう！"),
            TranslationItem("b", "안녕하세요!")
        )
        val mixedMap = mapOf("a" to mixedAssessments[0], "b" to mixedAssessments[1])
        assertEquals(LangCode.AUTO, B3TranslationBatchPlanner.resolveBatchSourceLanguage(mixedItems, mixedMap))

        // Numeric/unit item (effectiveSourceLang = AUTO) inherits manual fallbackSourceLang when all items agree
        val (_, unitAssessments) = B3LanguageClassifier.classifyPage(
            texts = listOf("おはよう！", "50%"),
            targetLang = LangCode.ZH_CN
        )
        val unitItems = listOf(
            TranslationItem("a", "おはよう！"),
            TranslationItem("b", "50%")
        )
        val unitMap = mapOf("a" to unitAssessments[0], "b" to unitAssessments[1])
        assertEquals(
            LangCode.JA,
            B3TranslationBatchPlanner.resolveBatchSourceLanguage(unitItems, unitMap, fallbackSourceLang = LangCode.JA)
        )
        assertEquals(
            LangCode.AUTO,
            B3TranslationBatchPlanner.resolveBatchSourceLanguage(unitItems, unitMap, fallbackSourceLang = LangCode.AUTO)
        )
    }
}
