package com.screentrans.app.ocr.comic

import android.content.Context
import com.screentrans.app.model.OcrScript
import com.screentrans.app.ocr.B2EngineOverview
import com.screentrans.app.ocr.B2OcrPreferences
import com.screentrans.app.ocr.model.ModelLease
import com.screentrans.app.ocr.model.ModelPackBundleExtractor
import com.screentrans.app.ocr.model.ModelPackManager
import com.screentrans.app.ocr.model.UnpackedModelBundle
import java.io.Closeable
import java.io.File

/**
 * 负责将按需下载/导入的 B2 模型包、安全解包器与反射加载的 ONNX Runtime 组装为可直接推理的 [ComicOcrEngine]。
 * 当本地未内置 `app/libs/ort-comic-arm64.aar` 时，不抛未捕获异常，返回无会话引擎由上层平滑回落 ML Kit。
 */
object ComicRuntimeFactory {
    private const val DETECTOR_MAX_SESSIONS = 1
    private const val RECOGNIZER_MAX_SESSIONS = 2
    private const val TRIM_MEMORY_SHRINK_LEVEL = 10
    private const val TRIM_MEMORY_RELEASE_ALL_LEVEL = 40

    fun inspectOverview(
        context: Context,
        packs: ModelPackManager,
        currentScript: OcrScript
    ): B2EngineOverview {
        val status = OrtRuntimeProbe.inspect()
        val installed = packs.listInstalledPacks()
        val bundled = packs.listBundledPacks()
        val stats = packs.storageStats()
        val externalIds = installed.map { it.entry.id }.toSet()
        val installedPackCount = installed.size + bundled.count { it.id !in externalIds }
        val installedScripts = buildSet {
            installed.forEach { addAll(it.entry.scripts) }
            bundled.forEach { addAll(it.scripts) }
        }
        val externalBytes = if (stats.externalInstalledBytes > 0L) {
            stats.externalInstalledBytes
        } else {
            installed.sumOf { it.entry.sizeBytes }
        }
        val estimatedBundledBytes = if (bundled.isEmpty()) {
            0L
        } else {
            val uniqueBytes = bundled.sumOf { it.uniqueSizeBytes.coerceAtLeast(0L) }
            val sharedDetectorBytes = bundled.maxOfOrNull {
                (it.sizeBytes - it.uniqueSizeBytes).coerceAtLeast(0L)
            } ?: 0L
            uniqueBytes + sharedDetectorBytes
        }
        val bundledBytes = if (stats.bundledExtractedBytes > 0L) {
            stats.bundledExtractedBytes
        } else {
            estimatedBundledBytes
        }
        return B2EngineOverview(
            enabled = B2OcrPreferences.isEnabled(context),
            runtimeAvailable = status.available,
            runtimeVersion = status.version,
            installedPackCount = installedPackCount,
            installedScripts = installedScripts,
            totalBytes = externalBytes + bundledBytes,
            currentScript = currentScript
        )
    }

    fun createEngine(
        packs: ModelPackManager,
        thermalProvider: ThermalTierProvider = ThermalTierProvider { ThermalTier.NORMAL }
    ): ComicOcrEngine {
        val status = OrtRuntimeProbe.inspect()
        if (!status.available) {
            return ComicOcrEngine(packs = packs, detector = null, recognizer = null)
        }
        val resolver = BundleConfigCache(packs)
        val detectorRunner = OrtDetectorTensorRunner(resolver)
        val recognizerRunner = OrtRecognizerTensorRunner(resolver)
        val detector = SlidingWindowComicDetector(
            runner = detectorRunner,
            configProvider = { lease -> resolver.resolveConfig(lease) },
            thermalProvider = thermalProvider
        )
        val recognizer = BatchedCtcComicRecognizer(
            runner = recognizerRunner,
            configProvider = { lease -> resolver.resolveConfig(lease) },
            thermalProvider = thermalProvider
        )
        return ComicOcrEngine(
            packs = packs,
            detector = detector,
            recognizer = recognizer,
            onMemoryTrim = { level ->
                detectorRunner.onTrimMemory(level)
                recognizerRunner.onTrimMemory(level)
                if (level >= TRIM_MEMORY_SHRINK_LEVEL) {
                    detector.releaseBuffers()
                    recognizer.releaseBuffers()
                }
                if (level >= TRIM_MEMORY_RELEASE_ALL_LEVEL) {
                    resolver.clear()
                }
            },
            onReleaseIdle = {
                detectorRunner.releaseIdleSessions()
                recognizerRunner.releaseIdleSessions()
                detector.releaseBuffers()
                recognizer.releaseBuffers()
                resolver.clear()
            }
        )
    }

    internal class BundleConfigCache(private val packs: ModelPackManager? = null) {
        private data class CachedEntry(
            val bundle: UnpackedModelBundle,
            val config: ComicPackConfig
        )

        private val lock = Any()
        private val entries = object : LinkedHashMap<String, CachedEntry>(4, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedEntry>?): Boolean =
                size > MAX_CACHED_BUNDLES
        }

        private fun cacheKey(lease: ModelLease): String =
            "${lease.entry.id}|${lease.entry.version}|${lease.entry.source.code}|${lease.file.absolutePath}"

        private fun resolveEntry(lease: ModelLease): CachedEntry = synchronized(lock) {
            val key = cacheKey(lease)
            entries[key]?.let { return it }
            val bundle = packs?.acquireUnpackedBundle(lease) ?: ModelPackBundleExtractor.extract(lease.file)
            val config = ComicPackConfig.parse(
                configJson = bundle.configFile.readText(),
                vocabText = bundle.vocabFile.readText()
            )
            CachedEntry(bundle, config).also { entries[key] = it }
        }

        fun resolveBundle(lease: ModelLease): UnpackedModelBundle = resolveEntry(lease).bundle

        fun resolveConfig(lease: ModelLease): ComicPackConfig = resolveEntry(lease).config

        fun clear() = synchronized(lock) {
            entries.clear()
        }

        private companion object {
            const val MAX_CACHED_BUNDLES = 4
        }
    }

    internal class LruSessionCache<S : Closeable>(
        private val defaultMaxSessions: Int,
        private val opener: (File, Int) -> S
    ) : Closeable {
        private class Slot<S : Closeable>(val session: S) {
            var activeUsers: Int = 0
            var closeWhenIdle: Boolean = false
        }

        private val lock = Any()
        private var maxSessions: Int = defaultMaxSessions.coerceAtLeast(1)
        private val sessions = LinkedHashMap<String, Slot<S>>(4, 0.75f, true)

        fun <T> withSession(modelFile: File, threads: Int, block: (S) -> T): T {
            val key = sessionCacheKey(modelFile, threads)
            val slot = synchronized(lock) {
                val existing = sessions[key]
                if (existing != null) {
                    existing.activeUsers++
                    existing
                } else {
                    val opened = Slot(opener(modelFile, threads))
                    opened.activeUsers++
                    sessions[key] = opened
                    evictOverflowLocked()
                    opened
                }
            }
            return try {
                block(slot.session)
            } finally {
                synchronized(lock) {
                    slot.activeUsers = (slot.activeUsers - 1).coerceAtLeast(0)
                    if (slot.activeUsers == 0 && slot.closeWhenIdle) {
                        runCatching { slot.session.close() }
                    }
                }
            }
        }

        fun activeCachedCount(): Int = synchronized(lock) { sessions.size }

        fun currentMaxSessions(): Int = synchronized(lock) { maxSessions }

        fun releaseIdleSessions() {
            synchronized(lock) {
                releaseIdleSessionsLocked()
            }
        }

        fun onTrimMemory(level: Int) {
            synchronized(lock) {
                if (level >= TRIM_MEMORY_SHRINK_LEVEL) {
                    maxSessions = 1
                    evictOverflowLocked()
                }
                if (level >= TRIM_MEMORY_RELEASE_ALL_LEVEL) {
                    releaseIdleSessionsLocked()
                }
            }
        }

        private fun evictOverflowLocked() {
            val iterator = sessions.entries.iterator()
            while (sessions.size > maxSessions && iterator.hasNext()) {
                val slot = iterator.next().value
                iterator.remove()
                if (slot.activeUsers == 0) {
                    runCatching { slot.session.close() }
                } else {
                    slot.closeWhenIdle = true
                }
            }
        }

        private fun releaseIdleSessionsLocked() {
            val iterator = sessions.entries.iterator()
            while (iterator.hasNext()) {
                val slot = iterator.next().value
                iterator.remove()
                if (slot.activeUsers == 0) {
                    runCatching { slot.session.close() }
                } else {
                    slot.closeWhenIdle = true
                }
            }
        }

        override fun close() {
            releaseIdleSessions()
        }
    }

    internal fun sessionCacheKey(modelFile: File, threads: Int): String {
        val canonical = runCatching { modelFile.canonicalPath }.getOrElse { modelFile.absolutePath }
        return "$canonical|$threads"
    }

    private abstract class CachedOrtSessionRunner(
        defaultMaxSessions: Int
    ) : Closeable {
        private val cache = LruSessionCache(defaultMaxSessions) { modelFile, threads ->
            // The four-core x86_64 detector runs faster with ORT CPU. Leave recognizers,
            // reduced-thread sessions and other architectures on their existing path.
            val useCpuDetector = this is OrtDetectorTensorRunner && threads == 4 &&
                Runtime.getRuntime().availableProcessors() == 4 &&
                android.os.Build.SUPPORTED_ABIS?.firstOrNull() == "x86_64"
            OrtReflectionSession.open(modelFile, intraOpThreads = threads, useXnnpack = !useCpuDetector)
        }

        protected fun <T> withSession(
            modelFile: File,
            threads: Int,
            block: (OrtReflectionSession) -> T
        ): T = cache.withSession(modelFile, threads, block)

        fun releaseIdleSessions() = cache.releaseIdleSessions()

        fun onTrimMemory(level: Int) = cache.onTrimMemory(level)

        override fun close() = cache.close()
    }

    private class OrtDetectorTensorRunner(
        private val bundles: BundleConfigCache
    ) : CachedOrtSessionRunner(DETECTOR_MAX_SESSIONS), RectangularDetectorRunner {
        override fun run(
            inputNchw: FloatArray,
            inputSize: Int,
            threads: Int,
            lease: ModelLease
        ): DetectorTensorOutput = runRect(inputNchw, inputSize, inputSize, threads, lease)

        override fun runRect(
            inputNchw: FloatArray, width: Int, height: Int, threads: Int, lease: ModelLease
        ): DetectorTensorOutput {
            val bundle = bundles.resolveBundle(lease)
            val config = bundles.resolveConfig(lease)
            val outputs = withSession(bundle.detectorModel, threads) { session ->
                session.runSingleFloatInput(
                    inputData = inputNchw,
                    inputShape = longArrayOf(1L, 3L, height.toLong(), width.toLong())
                )
            }
            return decodeDetectorOutputs(outputs, maxOf(width, height), config)
        }

        override fun close() {
            super<CachedOrtSessionRunner>.close()
        }
    }

    internal fun decodeDetectorOutputs(
        outputs: List<OrtFloatTensorResult>,
        inputSize: Int,
        config: ComicPackConfig
    ): DetectorTensorOutput {
        require(outputs.isNotEmpty()) { "Detector produced no outputs" }
        val det = outputs[0]
        val isCtd = config.detectorOutputMode == "ctd" ||
            (outputs.size >= 3 && outputs.any { it.shape.size == 3 && (it.shape.lastOrNull() ?: 0L) >= 6L })
        if (isCtd) {
            return ComicTextDetectorDecoder.decode(
                outputs = outputs,
                inputSize = inputSize,
                config = config
            )
        }
        val isDbNet = config.detectorOutputMode == "dbnet" ||
            (det.shape.size == 4 && det.shape[0] == 1L && det.shape[1] == 1L)
        if (isDbNet) {
            val mapH = det.shape[det.shape.size - 2].toInt()
            val mapW = det.shape.last().toInt()
            return DbNetBoxDecoder.decode(
                probMap = det.data,
                width = mapW,
                height = mapH,
                binThreshold = config.dbNetThreshold,
                boxThreshold = config.scoreThreshold,
                unclipRatio = config.dbNetUnclipRatio
            )
        }
        val stride = det.shape.lastOrNull()?.toInt() ?: 6
        require(stride >= 6) { "Expected detector box tensor [..., >=6], got stride=$stride" }
        val count = det.data.size / stride
        val lefts = FloatArray(count)
        val tops = FloatArray(count)
        val rights = FloatArray(count)
        val bottoms = FloatArray(count)
        val scores = FloatArray(count)
        val classIds = IntArray(count)
        for (i in 0 until count) {
            val base = i * stride
            lefts[i] = det.data[base]
            tops[i] = det.data[base + 1]
            rights[i] = det.data[base + 2]
            bottoms[i] = det.data[base + 3]
            scores[i] = det.data[base + 4]
            classIds[i] = det.data[base + 5].toInt()
        }
        val maskOut = outputs.getOrNull(1)
        val maskH = maskOut?.shape?.getOrNull(maskOut.shape.size - 2)?.toInt() ?: 0
        val maskW = maskOut?.shape?.lastOrNull()?.toInt() ?: 0
        return DetectorTensorOutput(
            lefts = lefts,
            tops = tops,
            rights = rights,
            bottoms = bottoms,
            scores = scores,
            classIds = classIds,
            count = count,
            textMaskProb = maskOut?.data?.takeIf { maskW > 0 && maskH > 0 && it.size >= maskW * maskH },
            maskWidth = maskW,
            maskHeight = maskH
        )
    }

    private class OrtRecognizerTensorRunner(
        private val bundles: BundleConfigCache
    ) : CachedOrtSessionRunner(RECOGNIZER_MAX_SESSIONS), RecognizerTensorRunner {
        override fun run(
            inputNchw: FloatArray,
            batchSize: Int,
            height: Int,
            width: Int,
            threads: Int,
            lease: ModelLease
        ): RecognizerTensorOutput {
            val bundle = bundles.resolveBundle(lease)
            val outputs = withSession(bundle.recognizerModel, threads) { session ->
                session.runSingleFloatInput(
                    inputData = inputNchw,
                    inputShape = longArrayOf(batchSize.toLong(), 3L, height.toLong(), width.toLong())
                )
            }
            require(outputs.isNotEmpty()) { "Recognizer produced no outputs" }
            val logits = outputs[0]
            require(logits.shape.size == 3) { "Expected recognizer logits [B, T, V], got ${logits.shape.contentToString()}" }
            return RecognizerTensorOutput(
                logits = logits.data,
                batchSize = logits.shape[0].toInt(),
                timeSteps = logits.shape[1].toInt(),
                vocabSize = logits.shape[2].toInt()
            )
        }

        override fun close() {
            super<CachedOrtSessionRunner>.close()
        }
    }
}
