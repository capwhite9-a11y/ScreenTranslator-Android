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

    fun inspectOverview(
        context: Context,
        packs: ModelPackManager,
        currentScript: OcrScript
    ): B2EngineOverview {
        val status = OrtRuntimeProbe.inspect()
        val installed = packs.listInstalledPacks()
        return B2EngineOverview(
            enabled = B2OcrPreferences.isEnabled(context),
            runtimeAvailable = status.available,
            runtimeVersion = status.version,
            installedPackCount = installed.size,
            installedScripts = installed.flatMap { it.entry.scripts }.toSet(),
            totalBytes = installed.sumOf { it.entry.sizeBytes },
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
        val resolver = BundleConfigCache()
        val detector = SlidingWindowComicDetector(
            runner = OrtDetectorTensorRunner(resolver),
            configProvider = { lease -> resolver.resolveConfig(lease) },
            thermalProvider = thermalProvider
        )
        val recognizer = BatchedCtcComicRecognizer(
            runner = OrtRecognizerTensorRunner(resolver),
            configProvider = { lease -> resolver.resolveConfig(lease) },
            thermalProvider = thermalProvider
        )
        return ComicOcrEngine(packs = packs, detector = detector, recognizer = recognizer)
    }

    internal class BundleConfigCache {
        private val lock = Any()
        private var cachedKey: String? = null
        private var cachedBundle: UnpackedModelBundle? = null
        private var cachedConfig: ComicPackConfig? = null

        fun resolveBundle(lease: ModelLease): UnpackedModelBundle = synchronized(lock) {
            val key = lease.file.absolutePath
            if (cachedKey == key && cachedBundle != null) {
                return checkNotNull(cachedBundle)
            }
            val bundle = ModelPackBundleExtractor.extract(lease.file)
            val config = ComicPackConfig.parse(
                configJson = bundle.configFile.readText(),
                vocabText = bundle.vocabFile.readText()
            )
            cachedKey = key
            cachedBundle = bundle
            cachedConfig = config
            bundle
        }

        fun resolveConfig(lease: ModelLease): ComicPackConfig = synchronized(lock) {
            resolveBundle(lease)
            checkNotNull(cachedConfig)
        }
    }

    private abstract class CachedOrtSessionRunner : Closeable {
        private var activeKey: String? = null
        private var activeSession: OrtReflectionSession? = null

        @Synchronized
        protected fun sessionFor(modelFile: File, threads: Int): OrtReflectionSession {
            val key = "${modelFile.absolutePath}|$threads"
            if (activeKey == key && activeSession != null) {
                return checkNotNull(activeSession)
            }
            runCatching { activeSession?.close() }
            activeSession = null
            activeKey = null
            val opened = OrtReflectionSession.open(modelFile, intraOpThreads = threads, useXnnpack = true)
            activeSession = opened
            activeKey = key
            return opened
        }

        @Synchronized
        override fun close() {
            runCatching { activeSession?.close() }
            activeSession = null
            activeKey = null
        }
    }

    private class OrtDetectorTensorRunner(
        private val bundles: BundleConfigCache
    ) : CachedOrtSessionRunner(), DetectorTensorRunner {
        override fun run(
            inputNchw: FloatArray,
            inputSize: Int,
            threads: Int,
            lease: ModelLease
        ): DetectorTensorOutput {
            val bundle = bundles.resolveBundle(lease)
            val config = bundles.resolveConfig(lease)
            val session = sessionFor(bundle.detectorModel, threads)
            val outputs = session.runSingleFloatInput(
                inputData = inputNchw,
                inputShape = longArrayOf(1L, 3L, inputSize.toLong(), inputSize.toLong())
            )
            require(outputs.isNotEmpty()) { "Detector produced no outputs" }
            val det = outputs[0]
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

        override fun close() {
            super<CachedOrtSessionRunner>.close()
        }
    }

    private class OrtRecognizerTensorRunner(
        private val bundles: BundleConfigCache
    ) : CachedOrtSessionRunner(), RecognizerTensorRunner {
        override fun run(
            inputNchw: FloatArray,
            batchSize: Int,
            height: Int,
            width: Int,
            threads: Int,
            lease: ModelLease
        ): RecognizerTensorOutput {
            val bundle = bundles.resolveBundle(lease)
            val session = sessionFor(bundle.recognizerModel, threads)
            val outputs = session.runSingleFloatInput(
                inputData = inputNchw,
                inputShape = longArrayOf(batchSize.toLong(), 3L, height.toLong(), width.toLong())
            )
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
