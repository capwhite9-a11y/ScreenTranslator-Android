package com.screentrans.app.ocr

import android.graphics.Bitmap
import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.ComicDetectorHints
import com.screentrans.app.model.DetectorLineHint
import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.PixelBox
import com.screentrans.app.ocr.comic.ComicDetectorSession
import com.screentrans.app.ocr.comic.ComicModelNotReadyException
import com.screentrans.app.ocr.comic.ComicOcrEngine
import com.screentrans.app.ocr.comic.ComicRecognizerSession
import com.screentrans.app.ocr.comic.DetectionWindow
import com.screentrans.app.ocr.comic.DetectorWorkspace
import com.screentrans.app.ocr.comic.fillLetterboxNchw
import com.screentrans.app.ocr.comic.mapInputBoxToFrame
import com.screentrans.app.ocr.comic.nmsFlat
import com.screentrans.app.ocr.comic.planDetectionWindows
import com.screentrans.app.ocr.model.ModelLease
import com.screentrans.app.ocr.model.ModelManifest
import com.screentrans.app.ocr.model.ModelPackEntry
import com.screentrans.app.ocr.model.ModelPackManager
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ComicOcrArchitectureTest {
    @get:Rule val temp = TemporaryFolder()
    private val server = MockWebServer()
    private val jp = OcrScript.JAPANESE
    private lateinit var packs: ModelPackManager
    private var now = 100L

    @Before fun start() {
        server.start()
        packs = ModelPackManager(temp.root)
    }

    @After fun stop() {
        server.shutdown()
    }

    private fun entry(body: String = "abcdefgh", script: OcrScript = jp): ModelPackEntry {
        val bytes = body.toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return ModelPackEntry(script.name, "1", "model.bin", hash, bytes.size.toLong(),
            server.url("/model").toString(), setOf(script))
    }

    private fun install(script: OcrScript = jp, body: String = "abcdefgh"): java.io.File {
        server.enqueue(MockResponse().setBody(body))
        return packs.installPack(entry(body, script)).getOrThrow()
    }

    @Test fun manifestParsesMultipleScripts() {
        val json = entry().copy(scripts = setOf(jp, OcrScript.KOREAN)).json()
        val manifest = ModelManifest.parse("""{"packs":[$json]}""")
        assertEquals(setOf(jp, OcrScript.KOREAN), manifest.packs.single().scripts)
    }

    @Test fun resumesPartialDownloadAcrossRestart() {
        val model = entry()
        server.enqueue(MockResponse().setHeader("ETag", "\"v1\"").setBody("abc"))
        assertTrue(packs.installPack(model).isFailure)
        assertFalse(packs.isReady(jp))
        server.takeRequest()
        server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 3-7/8")
            .setHeader("ETag", "\"v1\"").setBody("defgh"))
        val file = ModelPackManager(temp.root).installPack(model).getOrThrow()
        val request = server.takeRequest()
        assertEquals("bytes=3-", request.getHeader("Range"))
        assertEquals("\"v1\"", request.getHeader("If-Range"))
        assertEquals("abcdefgh", file.readText())
        assertTrue(packs.isReady(jp))
    }

    @Test fun changedEtagFullResponseTruncatesOldPartial() {
        server.enqueue(MockResponse().setHeader("ETag", "\"old\"").setBody("bad"))
        assertTrue(packs.installPack(entry()).isFailure)
        server.enqueue(MockResponse().setHeader("ETag", "\"new\"").setBody("abcdefgh"))
        assertEquals("abcdefgh", packs.installPack(entry()).getOrThrow().readText())
    }

    @Test fun corruptUpdateNeverReplacesInstalledPack() {
        val old = install()
        server.enqueue(MockResponse().setBody("damaged!"))
        assertTrue(packs.installPack(entry("newmodel").copy(version = "2")).isFailure)
        assertFalse(packs.verifyFileSha256(old, "0".repeat(64)))
        requireNotNull(packs.acquire(jp)).use { assertEquals(old, it.file) }
    }

    @Test fun trimProtectsAllReferencesAcrossManagersAndUpgrades() {
        val old = install()
        val a = requireNotNull(packs.acquire(jp))
        val b = requireNotNull(packs.acquire(jp))
        val newer = install(body = "newmodel")
        requireNotNull(packs.acquire(jp)).use { assertEquals(newer, it.file) }
        a.close()
        a.close()
        ModelPackManager(temp.root).trimToSize(0)
        assertTrue(old.exists())
        assertFalse(newer.exists())
        b.close()
        packs.trimToSize(0)
        assertFalse(old.exists())
    }

    @Test fun leastRecentlyUsedPackGoesFirst() {
        val first = install()
        val second = install(OcrScript.KOREAN)
        requireNotNull(packs.acquire(jp)).close()
        packs.trimToSize(8)
        assertTrue(first.exists())
        assertFalse(second.exists())
    }

    private class Stub(override val backendId: String) : OcrBackend {
        override val lastFrameStats = OcrFrameStats(backendName = backendId)
        override suspend fun recognize(bitmap: Bitmap, script: OcrScript): Nothing = error("No Bitmap on JVM")
        override suspend fun recognizeStructured(
            bitmap: Bitmap, meta: FrameCaptureMetadata, script: OcrScript,
            preExtractedArgb: ArgbImage?, isStillValid: () -> Boolean
        ): Nothing = error("No Bitmap on JVM")
        override fun close() {}
    }

    private val comic = Stub("comic")
    private val fallback = Stub("fallback")
    private fun selector() = OcrBackendSelector(packs, comic, fallback) { now }

    @Test fun routesByScriptAndAvailability() = runBlocking<Unit> {
        val router = selector()
        assertSame(fallback, router.route(jp) { it })
        install(OcrScript.LATIN)
        assertSame(fallback, router.route(OcrScript.LATIN) { it })
        for (script in listOf(jp, OcrScript.CHINESE, OcrScript.KOREAN)) {
            install(script)
            assertSame(comic, router.route(script) { it })
            assertSame(comic.lastFrameStats, router.lastFrameStats)
        }
    }

    @Test fun emptySuccessDoesNotRetry() = runBlocking<Unit> {
        install()
        var calls = 0
        val result = selector().route(jp) {
            calls++
            assertSame(comic, it)
            emptyList<String>()
        }
        assertTrue(result.isEmpty())
        assertEquals(1, calls)
    }

    @Test fun threeFailuresOpenCircuitUntilExactDeadline() = runBlocking<Unit> {
        install()
        val router = selector()
        var attempts = 0
        repeat(3) {
            val used = router.route(jp) { backend ->
                if (backend === comic) {
                    attempts++
                    error("runtime")
                }
                backend
            }
            assertSame(fallback, used)
        }
        assertEquals(3, attempts)
        now += 59_999L
        assertSame(fallback, router.route(jp) { it })
        now++
        assertSame(comic, router.route(jp) { it })
    }

    @Test fun missingSessionDoesNotTripCircuit() = runBlocking<Unit> {
        install()
        val router = selector()
        repeat(4) {
            assertSame(fallback, router.route(jp) { backend ->
                if (backend === comic) throw ComicModelNotReadyException()
                backend
            })
        }
        assertSame(comic, router.route(jp) { it })
    }

    @Test fun cancellationRetainsIdentityAndSkipsFallback() = runBlocking<Unit> {
        install()
        val cancelled = CancellationException("obsolete")
        var calls = 0
        try {
            selector().route<Unit>(jp) {
                calls++
                throw cancelled
            }
            fail("Expected cancellation")
        } catch (caught: CancellationException) {
            assertSame(cancelled, caught)
        }
        assertEquals(1, calls)
    }

    @Test fun staleAfterDetectionReleasesLeaseBeforeRecognition() = runBlocking<Unit> {
        val file = install()
        var valid = true
        val callback = { valid }
        val bounds = PixelBox(0, 0, 2, 2)
        val frame = ArgbImage(2, 2, IntArray(4))
        val detector = object : ComicDetectorSession {
            override suspend fun detect(
                image: ArgbImage, contentBounds: PixelBox, script: OcrScript,
                lease: ModelLease, isStillValid: () -> Boolean
            ): ComicDetectorHints {
                assertSame(frame, image)
                assertSame(callback, isStillValid)
                packs.trimToSize(0)
                assertTrue(file.exists())
                valid = false
                return ComicDetectorHints(lines = listOf(DetectorLineHint(bounds)))
            }
        }
        val reader = object : ComicRecognizerSession {
            override suspend fun recognizeLine(
                image: ArgbImage, line: DetectorLineHint, script: OcrScript,
                lease: ModelLease, isStillValid: () -> Boolean
            ): String = error("Stale frame reached recognizer")
        }
        val engine = ComicOcrEngine(packs, detector, reader)
        try {
            engine.infer(FrameCaptureMetadata(1, 0, 2, 2, bounds), jp, callback) { frame }
            fail("Expected cancellation")
        } catch (_: CancellationException) {
            assertFalse(valid)
        }
        packs.trimToSize(0)
        assertFalse(file.exists())
    }

    @Test fun plansOverlappingWindowsAndPreservesOffsets() {
        val tall = planDetectionWindows(PixelBox(5, 7, 1085, 2407))
        assertEquals(listOf(768, 768), tall.map { it.inputSize })
        val a = tall.first().cropBox
        val b = tall.last().cropBox
        assertEquals(7, a.top)
        assertEquals(2407, b.bottom)
        assertTrue((a.bottom - b.top).toFloat() / a.height in 0.15f..0.25f)
        val wide = planDetectionWindows(PixelBox(0, 0, 1600, 900))
        assertEquals(listOf(640, 640), wide.map { it.inputSize })
        assertTrue(wide.first().cropBox.right > wide.last().cropBox.left)
        assertEquals(640, planDetectionWindows(PixelBox(0, 0, 800, 1000)).single().inputSize)
    }

    @Test fun bilinearRgbPlanesPaddingAndReuse() {
        val image = ArgbImage(2, 1, intArrayOf(0xffff0000.toInt(), 0xff0000ff.toInt()))
        val window = DetectionWindow(PixelBox(0, 0, 2, 1), 4, 2f, 0f, 1f)
        val workspace = DetectorWorkspace(4)
        val output = fillLetterboxNchw(image, window, workspace)
        assertEquals(48, output.size)
        assertEquals(0f, output[0], 0f)
        assertEquals(1f, output[4], 0f)
        assertEquals(0.5f, output[5], 0.0001f)
        assertEquals(-1f, output[21], 0f)
        assertEquals(-0.5f, output[37], 0.0001f)
        assertSame(output, fillLetterboxNchw(image, window, workspace))
    }

    @Test fun inverseMappingClampsAndDropsPadding() {
        val box = PixelBox(20, 40, 820, 1040)
        val w = planDetectionWindows(box).single()
        assertEquals(PixelBox(120, 140, 320, 440), mapInputBoxToFrame(128f, 64f, 256f, 256f, w, box))
        assertNull(mapInputBoxToFrame(0f, 0f, 32f, 100f, w, box))
        assertEquals(box, mapInputBoxToFrame(0f, 0f, 640f, 640f, w, box))
    }

    @Test fun nmsKeepsBestStableTiesAndIgnoresDegenerateBoxes() {
        val starts = floatArrayOf(0f, 1f, 20f, 30f)
        val ends = floatArrayOf(10f, 11f, 30f, 30f)
        assertArrayEquals(intArrayOf(1, 2), nmsFlat(starts, starts, ends, ends,
            floatArrayOf(0.6f, 0.9f, 0.9f, 1f), 4, 0.5f))
    }
}
