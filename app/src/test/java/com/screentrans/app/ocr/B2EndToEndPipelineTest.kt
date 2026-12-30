package com.screentrans.app.ocr

import android.os.PowerManager
import com.screentrans.app.inpaint.BubbleAnalysis
import com.screentrans.app.inpaint.GlyphMaskExtractor
import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.BackgroundKind
import com.screentrans.app.model.DetectorLineHint
import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.Mask2D
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.PixelBox
import com.screentrans.app.ocr.comic.AndroidThermalMonitor
import com.screentrans.app.ocr.comic.BatchedCtcComicRecognizer
import com.screentrans.app.ocr.comic.ComicModelNotReadyException
import com.screentrans.app.ocr.comic.ComicOcrEngine
import com.screentrans.app.ocr.comic.ComicPackConfig
import com.screentrans.app.ocr.comic.DetectorTensorOutput
import com.screentrans.app.ocr.comic.DetectorTensorRunner
import com.screentrans.app.ocr.comic.FloatArrayPool
import com.screentrans.app.ocr.comic.RecognizerTensorOutput
import com.screentrans.app.ocr.comic.RecognizerTensorRunner
import com.screentrans.app.ocr.comic.SlidingWindowComicDetector
import com.screentrans.app.ocr.comic.ThermalTier
import com.screentrans.app.ocr.comic.ThermalTierProvider
import com.screentrans.app.ocr.comic.cropAndNormalizeLine
import com.screentrans.app.ocr.model.ModelLease
import com.screentrans.app.ocr.model.ModelPackEntry
import com.screentrans.app.ocr.model.ModelPackManager
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class B2EndToEndPipelineTest {
    @get:Rule val temp = TemporaryFolder()
    private val jp = OcrScript.JAPANESE
    private val config = ComicPackConfig(recognizerHeight = 8, alphabet = listOf("A", "B", "C", "D"))
    private val entry = ModelPackEntry("test", "1", "ocr.bin", "0".repeat(64), 1L, "", setOf(jp))
    private val lease = ModelLease(entry, File(entry.fileName)) {}
    private val critical = ThermalTierProvider { ThermalTier.CRITICAL }

    @After fun releaseLease() = lease.close()

    private fun canvas(w: Int, h: Int) = ArgbImage(w, h, IntArray(w * h) { -1 })
    private fun line(width: Int) = DetectorLineHint(PixelBox(0, 0, width, 8))

    private fun detector(
        tier: ThermalTierProvider = ThermalTierProvider { ThermalTier.NORMAL },
        infer: (Int, Int) -> DetectorTensorOutput
    ) = SlidingWindowComicDetector(object : DetectorTensorRunner {
        override fun run(
            inputNchw: FloatArray, inputSize: Int, threads: Int, lease: ModelLease
        ) = infer(inputSize, threads)
    }, { config }, tier)

    private fun reader(
        pack: ComicPackConfig = config,
        pool: FloatArrayPool = FloatArrayPool(),
        tier: ThermalTierProvider = ThermalTierProvider { ThermalTier.NORMAL },
        infer: (FloatArray, Int, Int) -> RecognizerTensorOutput
    ) = BatchedCtcComicRecognizer(object : RecognizerTensorRunner {
        override fun run(
            inputNchw: FloatArray, batchSize: Int, height: Int, width: Int, threads: Int, lease: ModelLease
        ): RecognizerTensorOutput {
            assertEquals(batchSize * 3 * height * width, inputNchw.size)
            assertEquals(tier.currentTier().threadCount, threads)
            return infer(inputNchw, batchSize, width)
        }
    }, { pack }, tier, pool)

    private fun logits(vararg labels: Int, batch: Int = 1, strength: Float = 12f): RecognizerTensorOutput {
        val values = FloatArray(labels.size * 5)
        labels.forEachIndexed { step, id -> values[step * 5 + id] = strength }
        return RecognizerTensorOutput(values, batch, labels.size / batch, 5)
    }

    @Test fun configPreservesSpaceAndCrLfTokens() {
        val json = """{"detectorInputSize":768,"recognizerHeight":32,"recognizerChannels":1,
            "blankIndex":2,"scoreThreshold":0.6,"nmsIouThreshold":0.3,
            "rotateVerticalLines":false,"maxEdgeReOcrPerFrame":0}"""
        assertEquals(
            ComicPackConfig(768, 32, 1, 2, 0.6f, 0.3f, false, 0, listOf("日", " ", "가")),
            ComicPackConfig.parse(json, "日\r\n \r\n\n가\n")
        )
    }

    @Test fun invalidConfigFallsBackToDefaults() {
        assertEquals(ComicPackConfig(), ComicPackConfig.parse("{", ""))
        assertEquals(ComicPackConfig(), ComicPackConfig.parse(
            """{"recognizerHeight":-1,"scoreThreshold":3,"blankIndex":-2,"maxEdgeReOcrPerFrame":-1}""", ""
        ))
    }

    @Test fun mapsEveryThermalStatus() {
        val statuses = listOf(
            PowerManager.THERMAL_STATUS_NONE, PowerManager.THERMAL_STATUS_LIGHT,
            PowerManager.THERMAL_STATUS_MODERATE, PowerManager.THERMAL_STATUS_SEVERE,
            PowerManager.THERMAL_STATUS_CRITICAL, PowerManager.THERMAL_STATUS_EMERGENCY,
            PowerManager.THERMAL_STATUS_SHUTDOWN, -1
        )
        assertEquals(
            listOf(ThermalTier.NORMAL, ThermalTier.NORMAL, ThermalTier.MODERATE) +
                List(4) { ThermalTier.CRITICAL } + ThermalTier.NORMAL,
            statuses.map { AndroidThermalMonitor.mapAndroidThermalStatus(it) }
        )
    }

    @Test fun tallPageSuppressesDuplicatesPerClass() = runBlocking<Unit> {
        var calls = 0
        val session = detector(ThermalTierProvider { ThermalTier.MODERATE }) { size, threads ->
            assertEquals(768, size)
            assertEquals(2, threads)
            val y = if (calls++ == 0) 420f else 20f
            val scale = size / 500f
            DetectorTensorOutput(
                FloatArray(3) { 100 * scale }, FloatArray(3) { y * scale },
                FloatArray(3) { 200 * scale }, FloatArray(3) { (y + 50) * scale },
                floatArrayOf(if (calls == 1) 0.8f else 0.95f, 0.9f, 0.2f), intArrayOf(0, 1, 0), 3
            )
        }
        val hints = session.detect(canvas(500, 900), PixelBox(0, 0, 500, 900), jp, lease) { true }
        assertEquals(2, calls)
        assertEquals(PixelBox(100, 420, 200, 470), hints.lines.single().bounds)
        assertEquals(0.95f, hints.lines.single().confidence, 0f)
        assertEquals(hints.lines.single().bounds, hints.bubbles.single().bounds)
        assertEquals(2, session.lastTelemetry?.windowCount)
    }

    @Test fun inverseLetterboxRespectsFrameOriginPaddingAndMaskResolution() = runBlocking<Unit> {
        val session = detector { _, _ ->
            val mask = FloatArray(64)
            floatArrayOf(-1f, 0.5f, 0.25f, 2f).copyInto(mask, 2 * 8 + 2)
            DetectorTensorOutput(
                floatArrayOf(160f), floatArrayOf(160f), floatArrayOf(480f), floatArrayOf(240f),
                floatArrayOf(0.35f), intArrayOf(0), 1, mask, 8, 8
            )
        }
        val bounds = PixelBox(3, 5, 9, 13)
        val hints = session.detect(canvas(12, 16), bounds, jp, lease) { true }
        val mask = requireNotNull(hints.lines.single().glyphMask)
        assertEquals(PixelBox(4, 7, 8, 8), mask.bounds)
        assertArrayEquals(byteArrayOf(0, -128, 64, -1), mask.alpha)
    }

    @Test fun criticalDetectorSkipsInference() = runBlocking<Unit> {
        val session = detector(critical) { _, _ -> error("unexpected inference") }
        try {
            session.detect(canvas(8, 8), line(8).bounds, jp, lease) { true }
            fail("Expected thermal fallback")
        } catch (e: ComicModelNotReadyException) {
            assertEquals("thermal_critical", e.message)
        }
    }

    @Test fun criticalRecognizerSkipsInference() = runBlocking<Unit> {
        val session = reader(tier = critical) { _, _, _ -> error("unexpected inference") }
        try {
            session.recognizeLine(canvas(8, 8), line(8), jp, lease) { true }
            fail("Expected thermal fallback")
        } catch (e: ComicModelNotReadyException) {
            assertEquals("thermal_critical", e.message)
        }
    }

    @Test fun verticalColumnRotatesCounterClockwiseInRgbPlanes() {
        val image = canvas(2, 8)
        image.setPixel(1, 0, 0xffff0000.toInt())
        image.setPixel(0, 7, 0xff0000ff.toInt())
        val pool = FloatArrayPool()
        val (width, data) = cropAndNormalizeLine(image, PixelBox(0, 0, 2, 8), 2, true, pool)
        try {
            assertEquals(8, width)
            assertEquals(listOf(1f, -1f, -1f), listOf(data[0], data[16], data[32]))
            assertEquals(listOf(-1f, -1f, 1f), listOf(data[15], data[31], data[47]))
        } finally {
            pool.release(data)
        }
    }

    @Test fun bucketsPackAndRestoreOrderIncludingBlanks() = runBlocking<Unit> {
        val calls = mutableListOf<Pair<Int, Int>>()
        val session = reader(tier = ThermalTierProvider { ThermalTier.MODERATE }) { data, count, width ->
            calls += count to width
            if (width == 96) {
                for (row in 0 until 24) {
                    assertEquals(1f, data[row * width + 31], 0f)
                    assertEquals(0f, data[row * width + 32], 0f)
                    assertEquals(1f, data[(24 + row) * width + 63], 0f)
                    assertEquals(0f, data[(24 + row) * width + 64], 0f)
                }
                logits(2, 0, batch = 2)
            } else logits(1)
        }
        val result = session.recognizeBatch(
            canvas(256, 8), listOf(line(256), line(32), line(64)), jp, lease
        ) { true }
        assertEquals(listOf("A", "B", ""), result)
        assertEquals(listOf(2 to 96, 1 to 256), calls)
        assertEquals(42, session.lastTelemetry?.paddingSavingsPercent)
    }

    @Test fun wideWindowsOverlapBy64AndKeepBoundaryTextOnce() = runBlocking<Unit> {
        val image = canvas(900, 8)
        image.setPixel(704, 0, 0xff000000.toInt())
        var calls = 0
        val session = reader { data, count, width ->
            assertEquals(768, width)
            assertEquals(1, count)
            if (calls++ == 0) {
                assertEquals(-1f, data[704], 0f)
                logits(1, 2, 3)
            } else {
                assertEquals(-1f, data[0], 0f)
                assertEquals(0f, data[196], 0f)
                logits(3, 4)
            }
        }
        assertEquals("ABCD", session.recognizeLine(image, line(900), jp, lease) { true })
        assertEquals(2, calls)
    }

    @Test fun retriesWeakestEdgeOnceWithNeighborBoundedCrop() = runBlocking<Unit> {
        val image = canvas(120, 100)
        val first = DetectorLineHint(PixelBox(30, 40, 40, 60))
        val second = DetectorLineHint(PixelBox(50, 40, 60, 60))
        // Second crop starts at x=45 after splitting the ten-pixel column gap.
        for (y in 0 until 100) for (x in 0 until 45) image.setPixel(x, y, 0xff000000.toInt())
        var calls = 0
        val session = reader(config.copy(maxEdgeReOcrPerFrame = 1)) { data, count, _ ->
            if (calls++ == 0) {
                assertEquals(2, count)
                logits(1, 2, batch = 2, strength = 1f).also { it.logits[1] = 1.5f }
            } else {
                assertEquals(1, count)
                assertTrue(data.all { it >= 0f })
                assertEquals(1f, data[17], 0.0001f)
                assertEquals(0f, data[18], 0f)
                logits(2, 3)
            }
        }
        val result = session.recognizeBatch(image, listOf(first, second), jp, lease) { true }
        assertEquals(listOf("A", "BC"), result)
        assertEquals(2, calls)
        assertEquals(1, session.lastTelemetry?.edgeReOcrCount)
    }

    @Test fun restoresKoreanSpacesOnlyForKoreanScript() = runBlocking<Unit> {
        val session = reader(config.copy(alphabet = listOf("가", "나", "다", "라"))) { _, _, _ ->
            logits(1, 2, 0, 0, 0, 0, 3, 4)
        }
        val image = canvas(96, 8)
        assertEquals("가나 다라", session.recognizeLine(image, line(96), OcrScript.KOREAN, lease) { true })
        assertEquals("가나다라", session.recognizeLine(image, line(96), jp, lease) { true })
    }

    @Test fun staleBatchReleasesEveryBufferBeforeNextBucket() = runBlocking<Unit> {
        val pool = FloatArrayPool()
        val buffers = listOf(32, 64, 160, 192).map { FloatArray(it * 24) }
        buffers.forEach(pool::release)
        var valid = true
        var calls = 0
        val session = reader(pool = pool) { data, _, _ ->
            calls++
            assertSame(buffers.last(), data)
            valid = false
            logits(1, 2, batch = 2)
        }
        try {
            session.recognizeBatch(canvas(160, 8), listOf(line(32), line(64), line(160)), jp, lease) { valid }
            fail("Expected cancellation")
        } catch (_: CancellationException) {
            assertEquals(1, calls)
        }
        buffers.forEach { assertSame(it, pool.acquire(it.size)) }
    }

    @Test fun engineMergesColumnMasksAndExtractsOnlyForeground() = runBlocking<Unit> {
        val packs = ModelPackManager(temp.root)
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody("x"))
            val digest = MessageDigest.getInstance("SHA-256").digest("x".toByteArray())
                .joinToString("") { "%02x".format(it) }
            packs.installPack(entry.copy(sha256 = digest, downloadUrl = server.url("/ocr").toString()))
                .getOrThrow()
        }
        val image = canvas(160, 160)
        val mask = FloatArray(160 * 160)
        for (y in 55..104) for (x in listOf(65, 95)) {
            image.setPixel(x, y, 0xff000000.toInt())
            mask[y * 160 + x] = 0.9f
        }
        val detector = detector { _, _ ->
            DetectorTensorOutput(
                floatArrayOf(160f, 220f, 340f), floatArrayOf(120f, 180f, 180f),
                floatArrayOf(480f, 300f, 420f), floatArrayOf(520f, 460f, 460f),
                floatArrayOf(1f, 0.95f, 0.95f), intArrayOf(1, 0, 0), 3, mask, 160, 160
            )
        }
        val reader = reader(config.copy(alphabet = listOf("左", "右", "列", "文"))) { _, _, _ ->
            logits(1, 3, 2, 3, batch = 2)
        }
        val engine = ComicOcrEngine(packs, detector, reader)
        try {
            val meta = FrameCaptureMetadata(1, 0, 160, 160, PixelBox(0, 0, 160, 160))
            val region = engine.infer(meta, jp, { true }) { image }.single()
            assertEquals("右列左列", region.mergedSourceText)
            val fused = requireNotNull(region.detectorGlyphMask)
            assertEquals(100, fused.activePixelCount())
            val safe = Mask2D(40, 30, 80, 100, ByteArray(8000) { -1 })
            val bubble = BubbleAnalysis(BackgroundKind.SOLID_BUBBLE, safe.bounds, safe, safe, -1, false, "test")
            val foreground = requireNotNull(GlyphMaskExtractor.extract(image, region, bubble))
            for (x in listOf(65, 95)) {
                assertEquals(230, fused.alphaAt(x, 80))
                assertTrue(foreground.isInside(x, 80))
            }
            assertEquals(0, foreground.alphaAt(80, 80))
            assertEquals(0, foreground.alphaAt(65, 35))
        } finally {
            engine.close()
        }
    }
}
