package com.screentrans.app.ocr

import android.graphics.Bitmap
import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.OcrTextBlock
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.TextRegion
import com.screentrans.app.ocr.comic.ComicModelNotReadyException
import com.screentrans.app.ocr.comic.ComicRuntimeFactory
import com.screentrans.app.ocr.model.ModelPackEntry
import com.screentrans.app.ocr.model.ModelPackManager
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class B2SelectorAndFactoryTest {

    private class FakeBackend(
        override val backendId: String,
        private val action: suspend () -> List<TextRegion> = { emptyList() }
    ) : OcrBackend {
        var calls = 0
        override var lastFrameStats: OcrFrameStats? = OcrFrameStats(1, 1, backendName = backendId)
        override suspend fun recognize(bitmap: Bitmap, script: OcrScript): List<OcrTextBlock> = emptyList()
        override suspend fun recognizeStructured(
            bitmap: Bitmap,
            meta: FrameCaptureMetadata,
            script: OcrScript,
            preExtractedArgb: ArgbImage?,
            isStillValid: () -> Boolean
        ): List<TextRegion> {
            calls++
            return action()
        }
        override fun close() {}
    }

    private fun installDummyPack(root: File, script: OcrScript = OcrScript.JAPANESE): ModelPackManager {
        val manager = ModelPackManager(root)
        val payload = File(root, "dummy.zip").apply { writeBytes("dummy-pack-bytes".toByteArray()) }
        val sha = MessageDigest.getInstance("SHA-256").digest(payload.readBytes())
            .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        val entry = ModelPackEntry(
            id = "test-jp",
            version = "1.0",
            fileName = "dummy.zip",
            sha256 = sha,
            sizeBytes = payload.length(),
            downloadUrl = "https://example.invalid/dummy.zip",
            scripts = setOf(script)
        )
        assertTrue(manager.importLocalPack(entry, payload).isSuccess)
        return manager
    }

    @Test
    fun selectorReportsExactFallbackReasons() = runBlocking {
        val dir = Files.createTempDirectory("b2-selector-test").toFile()
        try {
            val packs = installDummyPack(dir, OcrScript.JAPANESE)
            val comic = FakeBackend("comic")
            val mlkit = FakeBackend("mlkit")

            // 1. User disabled
            val disabledSelector = OcrBackendSelector(packs, comic, mlkit, enabledProvider = { false })
            disabledSelector.route(OcrScript.JAPANESE) { it.backendId }
            assertEquals(B2FallbackReason.DISABLED_BY_USER, disabledSelector.lastFrameStats?.telemetry?.fallbackReason)
            assertEquals(0, comic.calls)

            // 2. Latin script always routes to ML Kit
            val latinSelector = OcrBackendSelector(packs, comic, mlkit)
            latinSelector.route(OcrScript.LATIN) { it.backendId }
            assertEquals(B2FallbackReason.LATIN_SCRIPT, latinSelector.lastFrameStats?.telemetry?.fallbackReason)

            // 3. Runtime not bundled
            val noRuntimeSelector = OcrBackendSelector(packs, comic, mlkit, runtimeAvailableProvider = { false })
            noRuntimeSelector.route(OcrScript.JAPANESE) { it.backendId }
            assertEquals(B2FallbackReason.RUNTIME_NOT_BUNDLED, noRuntimeSelector.lastFrameStats?.telemetry?.fallbackReason)

            // 4. Model not ready for Korean
            val modelMissingSelector = OcrBackendSelector(packs, comic, mlkit)
            modelMissingSelector.route(OcrScript.KOREAN) { it.backendId }
            assertEquals(B2FallbackReason.MODEL_NOT_READY, modelMissingSelector.lastFrameStats?.telemetry?.fallbackReason)

            // 5. Thermal critical exception from comic backend
            val thermalComic = FakeBackend("comic") { throw ComicModelNotReadyException("thermal_critical") }
            val thermalSelector = OcrBackendSelector(packs, thermalComic, mlkit)
            thermalSelector.route(OcrScript.JAPANESE) {
                if (it === thermalComic) throw ComicModelNotReadyException("thermal_critical")
                it.backendId
            }
            assertEquals(B2FallbackReason.THERMAL_CRITICAL, thermalSelector.lastFrameStats?.telemetry?.fallbackReason)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun selectorTripsCircuitAfterThreeErrorsAndReportsCircuitOpen() = runBlocking {
        val dir = Files.createTempDirectory("b2-circuit-test").toFile()
        try {
            val packs = installDummyPack(dir, OcrScript.JAPANESE)
            var now = 10_000L
            val comic = FakeBackend("comic")
            val mlkit = FakeBackend("mlkit")
            val selector = OcrBackendSelector(packs, comic, mlkit, clockMs = { now })

            repeat(2) {
                selector.route(OcrScript.JAPANESE) {
                    if (it === comic) throw IllegalStateException("boom")
                    it.backendId
                }
                assertEquals(B2FallbackReason.INFERENCE_ERROR, selector.lastFrameStats?.telemetry?.fallbackReason)
            }
            // 3rd error trips circuit
            selector.route(OcrScript.JAPANESE) {
                if (it === comic) throw IllegalStateException("boom")
                it.backendId
            }
            assertEquals(B2FallbackReason.CIRCUIT_OPEN, selector.lastFrameStats?.telemetry?.fallbackReason)

            // Subsequent call during cooldown skips comic and reports CIRCUIT_OPEN
            var comicAttempted = false
            selector.route(OcrScript.JAPANESE) {
                if (it === comic) comicAttempted = true
                it.backendId
            }
            assertEquals(false, comicAttempted)
            assertEquals(B2FallbackReason.CIRCUIT_OPEN, selector.lastFrameStats?.telemetry?.fallbackReason)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun runtimeFactoryGracefullyProducesFallbackEngineWhenOrtAbsent() = runBlocking {
        val dir = Files.createTempDirectory("b2-factory-test").toFile()
        try {
            val packs = installDummyPack(dir, OcrScript.JAPANESE)
            val engine = ComicRuntimeFactory.createEngine(packs)
            val meta = FrameCaptureMetadata(1L, 0L, 100, 100, PixelBox(0, 0, 100, 100))
            val err = runCatching {
                engine.infer(meta, OcrScript.JAPANESE, { true }) { ArgbImage(100, 100, IntArray(10_000)) }
            }.exceptionOrNull()
            assertNotNull(err)
            assertTrue(err is ComicModelNotReadyException)
            assertTrue(err!!.message.orEmpty().contains("runtime"))
            engine.close()
        } finally {
            dir.deleteRecursively()
        }
    }
}
