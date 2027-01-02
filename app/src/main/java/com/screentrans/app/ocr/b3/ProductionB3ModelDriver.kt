package com.screentrans.app.ocr.b3

import android.graphics.Bitmap
import android.util.Log
import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.DetectorLineHint
import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.LangCode
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.TextRegion
import com.screentrans.app.ocr.B2FallbackReason
import com.screentrans.app.ocr.B2FrameTelemetry
import com.screentrans.app.ocr.OcrBackend
import com.screentrans.app.ocr.OcrFrameStats
import com.screentrans.app.ocr.checkOcrFrame
import com.screentrans.app.ocr.comic.ComicModelNotReadyException
import com.screentrans.app.ocr.comic.ComicOcrEngine
import com.screentrans.app.ocr.model.ModelHealthTracker
import com.screentrans.app.ocr.model.ModelPackManager
import com.screentrans.app.ocr.model.ModelSource
import java.util.EnumMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 生产环境 B3 模型驱动器：
 * - 将 [B3AutoOcrRouter] 桥接到 [ComicOcrEngine]、[ModelPackManager]、[OcrBackend]（ML Kit 回退）
 *   以及用户开关 / ORT 运行时探测；
 * - 复用当前帧已持有的 [Bitmap] 避免额外拷贝；
 * - 当外部模型包异常并触发 [ModelHealthTracker] 隔离且存在健康内置/回退包时，无缝重试一次；
 * - 针对单个模型家族维护轻量级熔断器，隔离单家族异常，避免拖垮整机识别。
 */
class ProductionB3ModelDriver(
    private val packs: ModelPackManager,
    private val comic: ComicOcrEngine,
    private val fallback: OcrBackend,
    private val enabledProvider: () -> Boolean = { true },
    private val runtimeAvailableProvider: () -> Boolean = { true },
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val fallbackInvoker: (
        suspend (Bitmap?, FrameCaptureMetadata, OcrScript, ArgbImage, () -> Boolean) -> List<TextRegion>
    )? = null
) : B3ModelDriver {

    private class CircuitState {
        var failures: Int = 0
        var retryAt: Long = Long.MIN_VALUE
    }

    private data class PackIdentity(
        val id: String,
        val version: String,
        val source: ModelSource,
        val filePath: String
    )

    private val circuitLock = Any()
    private val circuits = EnumMap<OcrModelFamily, CircuitState>(OcrModelFamily::class.java)
    private val activeBitmapRef = AtomicReference<Bitmap?>(null)

    @Volatile
    private var lastFailureTrippedCircuit: Boolean = false

    fun setActiveBitmap(bitmap: Bitmap?) {
        activeBitmapRef.set(bitmap)
    }

    suspend fun <T> withActiveBitmap(bitmap: Bitmap?, block: suspend () -> T): T {
        val previous = activeBitmapRef.getAndSet(bitmap)
        return try {
            block()
        } finally {
            activeBitmapRef.set(previous)
        }
    }

    override fun isB2Enabled(): Boolean = enabledProvider() && runtimeAvailableProvider()

    override fun availableFamilies(): Set<OcrModelFamily> {
        val result = LinkedHashSet<OcrModelFamily>(2)
        if (comic.isScriptReady(OcrScript.JAPANESE) && !isCircuitOpen(OcrModelFamily.JP_ZH_EN)) {
            result.add(OcrModelFamily.JP_ZH_EN)
        }
        if (comic.isScriptReady(OcrScript.KOREAN) && !isCircuitOpen(OcrModelFamily.KO_EN)) {
            result.add(OcrModelFamily.KO_EN)
        }
        return result
    }

    override fun sharesDetector(a: OcrModelFamily, b: OcrModelFamily): Boolean {
        if (a == OcrModelFamily.MLKIT_BASE || b == OcrModelFamily.MLKIT_BASE) return false
        return comic.sharesDetector(a.primaryOcrScript(), b.primaryOcrScript())
    }

    override suspend fun detect(
        image: ArgbImage,
        bounds: PixelBox,
        family: OcrModelFamily,
        isStillValid: () -> Boolean
    ): B3DetectionOutput = withContext(Dispatchers.Default) {
        if (family == OcrModelFamily.MLKIT_BASE) {
            throw ComicModelNotReadyException("unsupported_family")
        }
        val script = family.primaryOcrScript()
        val stage = runWithQuarantineRetry(family, script, isStillValid) {
            comic.detectOnly(image, bounds, script, isStillValid)
        }
        B3DetectionOutput(
            hints = stage.hints,
            lines = stage.lines,
            detectorMs = stage.detectorMs,
            thermalLabel = stage.thermalLabel,
            sharedDetector = sharesDetector(OcrModelFamily.JP_ZH_EN, OcrModelFamily.KO_EN)
        )
    }

    override suspend fun recognizeLines(
        image: ArgbImage,
        lines: List<DetectorLineHint>,
        family: OcrModelFamily,
        isStillValid: () -> Boolean
    ): B3RecognitionOutput = withContext(Dispatchers.Default) {
        if (family == OcrModelFamily.MLKIT_BASE) {
            throw ComicModelNotReadyException("unsupported_family")
        }
        val script = family.primaryOcrScript()
        val stage = runWithQuarantineRetry(family, script, isStillValid) {
            comic.recognizeLinesOnly(image, lines, script, isStillValid)
        }
        B3RecognitionOutput(
            texts = stage.texts,
            recognizerMs = stage.recognizerMs,
            bucketCount = stage.bucketCount,
            paddingSavingsPercent = stage.paddingSavingsPercent,
            edgeReOcrCount = stage.edgeReOcrCount,
            recognition = stage.recognition,
            packId = stage.packId,
            packVersion = stage.packVersion
        )
    }

    override suspend fun recognizeWithBaseFallback(
        image: ArgbImage,
        meta: FrameCaptureMetadata,
        script: OcrScript,
        isStillValid: () -> Boolean
    ): List<TextRegion> {
        checkOcrFrame(isStillValid)
        val active = activeBitmapRef.get()?.takeIf {
            !it.isRecycled && it.width == image.width && it.height == image.height
        }
        fallbackInvoker?.let { invoker ->
            return invoker(active, meta, script, image, isStillValid)
        }
        if (active != null) {
            return fallback.recognizeStructured(
                bitmap = active,
                meta = meta,
                script = script,
                preExtractedArgb = image,
                isStillValid = isStillValid
            )
        }
        val tempBitmap = image.toAndroidBitmap()
        return try {
            fallback.recognizeStructured(
                bitmap = tempBitmap,
                meta = meta,
                script = script,
                preExtractedArgb = image,
                isStillValid = isStillValid
            )
        } finally {
            if (!tempBitmap.isRecycled) {
                tempBitmap.recycle()
            }
        }
    }

    internal fun classifyFallbackReason(error: Throwable): B2FallbackReason = when {
        error is ComicModelNotReadyException &&
            error.message?.contains("disabled", ignoreCase = true) == true -> B2FallbackReason.DISABLED_BY_USER
        error is ComicModelNotReadyException &&
            error.message?.contains("thermal", ignoreCase = true) == true -> B2FallbackReason.THERMAL_CRITICAL
        error is ComicModelNotReadyException &&
            error.message?.contains("runtime", ignoreCase = true) == true -> B2FallbackReason.RUNTIME_NOT_BUNDLED
        error is ComicModelNotReadyException &&
            error.message?.contains("circuit", ignoreCase = true) == true -> B2FallbackReason.CIRCUIT_OPEN
        error is ComicModelNotReadyException -> B2FallbackReason.MODEL_NOT_READY
        lastFailureTrippedCircuit -> B2FallbackReason.CIRCUIT_OPEN
        else -> B2FallbackReason.INFERENCE_ERROR
    }

    private fun circuitFor(family: OcrModelFamily): CircuitState =
        circuits.getOrPut(family) { CircuitState() }

    private fun isCircuitOpen(family: OcrModelFamily): Boolean = synchronized(circuitLock) {
        clockMs() < circuitFor(family).retryAt
    }

    private fun currentPackIdentity(script: OcrScript): PackIdentity? =
        packs.acquire(script)?.use { lease ->
            PackIdentity(
                id = lease.entry.id,
                version = lease.entry.version,
                source = lease.source,
                filePath = lease.file.absolutePath
            )
        }

    private suspend fun <T> runWithQuarantineRetry(
        family: OcrModelFamily,
        script: OcrScript,
        isStillValid: () -> Boolean,
        block: suspend () -> T
    ): T {
        checkOcrFrame(isStillValid)
        if (!enabledProvider()) throw ComicModelNotReadyException("disabled_by_user")
        if (!runtimeAvailableProvider()) throw ComicModelNotReadyException("runtime_missing")
        if (isCircuitOpen(family)) throw ComicModelNotReadyException("circuit_open")

        var retriedAfterQuarantine = false
        while (true) {
            checkOcrFrame(isStillValid)
            val beforePack = currentPackIdentity(script)
            try {
                val result = block()
                checkOcrFrame(isStillValid)
                synchronized(circuitLock) {
                    circuitFor(family).failures = 0
                }
                lastFailureTrippedCircuit = false
                return result
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                checkOcrFrame(isStillValid)
                if (error !is ComicModelNotReadyException && !retriedAfterQuarantine && beforePack != null) {
                    val quarantined = ModelHealthTracker.isQuarantined(beforePack.id, beforePack.version)
                    val afterPack = if (quarantined && packs.isReady(script)) currentPackIdentity(script) else null
                    if (quarantined && afterPack != null && afterPack != beforePack) {
                        retriedAfterQuarantine = true
                        runCatching {
                            Log.w(
                                DIAG_TAG,
                                "event=B3_QUARANTINE_ROLLBACK script=${script.name} " +
                                    "from=${beforePack.id}@${beforePack.version}(${beforePack.source.code}) " +
                                    "to=${afterPack.id}@${afterPack.version}(${afterPack.source.code})"
                            )
                        }
                        continue
                    }
                }
                if (error is ComicModelNotReadyException) {
                    synchronized(circuitLock) {
                        circuitFor(family).failures = 0
                    }
                    lastFailureTrippedCircuit = false
                } else {
                    val tripped = synchronized(circuitLock) {
                        val state = circuitFor(family)
                        if (++state.failures >= CIRCUIT_FAILURE_THRESHOLD) {
                            state.retryAt = clockMs() + CIRCUIT_COOLDOWN_MS
                            state.failures = 0
                            true
                        } else {
                            false
                        }
                    }
                    lastFailureTrippedCircuit = tripped
                }
                throw error
            }
        }
    }

    companion object {
        private const val DIAG_TAG = "ScreenTransDiag"
        private const val CIRCUIT_FAILURE_THRESHOLD = 3
        private const val CIRCUIT_COOLDOWN_MS = 60_000L
    }
}

/**
 * 安全执行一帧 B3 路由：
 * - 将当前帧 [Bitmap] 绑定到驱动器以供 ML Kit 回退零拷贝复用；
 * - 若 B2 推理彻底失败（无可用回退模型包或单帧推理异常），平滑降级到基础 ML Kit 识别与语种分类，绝不导致服务崩溃；
 * - 严禁记录任何 OCR 原文或译文，仅输出路由模式与失败原因码。
 */
internal suspend fun routeFrameSafely(
    router: B3AutoOcrRouter,
    driver: ProductionB3ModelDriver,
    bitmap: Bitmap?,
    image: ArgbImage,
    meta: FrameCaptureMetadata,
    choice: SourceScriptChoice,
    targetLang: LangCode,
    config: B3RouterConfig = B3RouterConfig(),
    isStillValid: () -> Boolean = { true }
): B3RouteResult = driver.withActiveBitmap(bitmap) {
    try {
        router.routeFrame(
            image = image,
            meta = meta,
            choice = choice,
            targetLang = targetLang,
            config = config,
            isStillValid = isStillValid
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        checkOcrFrame(isStillValid)
        val fallbackReason = driver.classifyFallbackReason(error)
        runCatching {
            Log.w(
                "ScreenTransDiag",
                "event=B3_B2_FALLBACK choice=${choice.id} reason=${fallbackReason.code} err=${error.javaClass.simpleName}"
            )
        }
        val prior = router.sessionMemory.snapshot()
        val fallbackScript = choice.toManualOcrScript() ?: when (prior.dominantLanguage) {
            DetectedRegionLanguage.KO -> OcrScript.KOREAN
            DetectedRegionLanguage.ZH -> OcrScript.CHINESE
            DetectedRegionLanguage.EN -> OcrScript.LATIN
            else -> OcrScript.JAPANESE
        }
        val regions = driver.recognizeWithBaseFallback(image, meta, fallbackScript, isStillValid)
        checkOcrFrame(isStillValid)
        val sessionHint = when (choice) {
            SourceScriptChoice.AUTO -> prior.dominantLanguage
            SourceScriptChoice.JAPANESE -> DetectedRegionLanguage.JA
            SourceScriptChoice.KOREAN -> DetectedRegionLanguage.KO
            SourceScriptChoice.CHINESE -> DetectedRegionLanguage.ZH
            SourceScriptChoice.LATIN -> DetectedRegionLanguage.EN
        }
        val (dominant, assessments) = B3LanguageClassifier.classifyPage(
            texts = regions.map { it.mergedSourceText },
            targetLang = targetLang,
            smartSkipTarget = config.smartSkipTargetEnabled,
            sessionDominant = sessionHint
        )
        checkOcrFrame(isStillValid)
        val assessmentsById = LinkedHashMap<String, RegionLanguageAssessment>(regions.size)
        regions.forEachIndexed { index, region ->
            assessments.getOrNull(index)?.let { assessmentsById[region.regionId] = it }
        }
        val distinctNonUnknown = assessments
            .map { it.language }
            .filterTo(LinkedHashSet()) { it != DetectedRegionLanguage.UNKNOWN }
        val cjkKoDistinct = distinctNonUnknown.count {
            it == DetectedRegionLanguage.JA || it == DetectedRegionLanguage.KO || it == DetectedRegionLanguage.ZH
        }
        val isMixed = dominant == DetectedRegionLanguage.MIXED ||
            DetectedRegionLanguage.MIXED in distinctNonUnknown ||
            cjkKoDistinct >= 2
        val statusText = when {
            choice == SourceScriptChoice.JAPANESE -> "手动模式 · 日语"
            choice == SourceScriptChoice.KOREAN -> "手动模式 · 韩语"
            choice == SourceScriptChoice.CHINESE -> "手动模式 · 中文"
            choice == SourceScriptChoice.LATIN -> "手动模式 · 英语/拉丁"
            isMixed -> "自动识别 · 混合语种"
            dominant == DetectedRegionLanguage.JA -> "自动识别 · 本页日语为主"
            dominant == DetectedRegionLanguage.KO -> "自动识别 · 本页韩语为主"
            dominant == DetectedRegionLanguage.ZH -> "自动识别 · 本页中文为主"
            dominant == DetectedRegionLanguage.EN -> "自动识别 · 本页英文为主"
            else -> "自动识别 · 暂未判定"
        }
        val summary = B3PageRouteSummary(
            mode = choice,
            primaryFamily = OcrModelFamily.MLKIT_BASE,
            dominantLanguage = dominant,
            isMixedPage = isMixed,
            sampledLineCount = 0,
            secondaryReOcrCount = 0,
            sharedDetectorUsed = false,
            switchedThisPage = false,
            statusText = statusText
        )
        val stats = OcrFrameStats(
            rawBlockCount = regions.size,
            rawLineCount = regions.sumOf { it.sourceLineBoxesInFrame.size.coerceAtLeast(1) },
            backendName = "mlkit",
            telemetry = B2FrameTelemetry(
                backendName = "mlkit",
                fallbackReason = fallbackReason
            )
        )
        B3RouteResult(
            regions = regions,
            assessmentsByRegionId = assessmentsById,
            summary = summary,
            frameStats = stats
        )
    }
}
