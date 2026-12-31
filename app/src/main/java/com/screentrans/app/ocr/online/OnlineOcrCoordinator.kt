package com.screentrans.app.ocr.online

import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.LangCode
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.TextRegion
import com.screentrans.app.ocr.B2FrameTelemetry
import com.screentrans.app.ocr.OcrFrameStats
import com.screentrans.app.ocr.b3.B3LanguageClassifier
import com.screentrans.app.ocr.b3.B3PageRouteSummary
import com.screentrans.app.ocr.b3.B3RouteResult
import com.screentrans.app.ocr.b3.DetectedRegionLanguage
import com.screentrans.app.ocr.b3.SourceScriptChoice
import com.screentrans.app.ocr.checkOcrFrame
import kotlinx.coroutines.CancellationException

data class EncodedOcrCrop(
    val jpegBytes: ByteArray,
    val cropWidth: Int,
    val cropHeight: Int,
    val cropBoundsInFrame: PixelBox
)

fun computeSafeReadingCropBounds(
    frameWidth: Int,
    frameHeight: Int,
    meta: FrameCaptureMetadata
): PixelBox? = meta.contentBoundsInFrame.intersect(PixelBox(0, 0, frameWidth, frameHeight))
    ?.takeIf { it.width >= 16 && it.height >= 16 }

class OnlineOcrCoordinator(
    private val client: OnlineOcrClient = OnlineOcrEngine(),
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    suspend fun recognizeWithFallback(
        config: OnlineOcrConfig,
        encodeReadingCrop: () -> EncodedOcrCrop?,
        meta: FrameCaptureMetadata,
        choice: SourceScriptChoice,
        targetLang: LangCode,
        smartSkipTargetEnabled: Boolean,
        isStillValid: () -> Boolean,
        offlineFallback: suspend () -> B3RouteResult
    ): B3RouteResult {
        if (!config.enabled) return offlineFallback()

        // Keep the offline call outside the online try blocks: never retry a failed fallback.
        suspend fun recover(error: Exception, suffix: String = " · 在线 OCR 失败已回退离线"): B3RouteResult {
            if (error is CancellationException) throw error
            if (!config.fallbackToOfflineOnError) {
                throw (error as? OnlineOcrException
                    ?: OnlineOcrException(OnlineOcrErrorCategory.NETWORK_ERROR, "在线 OCR 请求失败"))
            }
            checkOcrFrame(isStillValid)
            val fallback = offlineFallback()
            return fallback.copy(summary = fallback.summary.copy(statusText = fallback.summary.statusText + suffix))
        }

        if (!config.isUsable()) {
            return recover(
                OnlineOcrException(OnlineOcrErrorCategory.CONFIG_INVALID, "在线 OCR 配置不完整"),
                "（在线 OCR 配置不完整，已回退离线）"
            )
        }
        checkOcrFrame(isStillValid)
        val crop = try {
            encodeReadingCrop()
        } catch (error: Exception) {
            return recover(error)
        }
        checkOcrFrame(isStillValid)
        if (crop == null || crop.jpegBytes.isEmpty() || crop.cropWidth < 8 || crop.cropHeight < 8) {
            return recover(
                OnlineOcrException(OnlineOcrErrorCategory.IMAGE_INVALID, "阅读区裁剪无效"),
                "（阅读区裁剪无效，已回退离线）"
            )
        }

        return try {
            val startMs = clockMs()
            val regions = client.recognizeRegions(
                crop.jpegBytes, crop.cropWidth, crop.cropHeight, crop.cropBoundsInFrame,
                config, meta, choice, isStillValid
            )
            val elapsedMs = (clockMs() - startMs).coerceAtLeast(0L)
            checkOcrFrame(isStillValid)
            onlineResult(regions, config, choice, targetLang, smartSkipTargetEnabled, elapsedMs)
        } catch (error: Exception) {
            recover(error)
        }
    }

    private fun onlineResult(
        regions: List<TextRegion>,
        config: OnlineOcrConfig,
        choice: SourceScriptChoice,
        targetLang: LangCode,
        smartSkipTargetEnabled: Boolean,
        elapsedMs: Long
    ): B3RouteResult {
        val (dominant, assessments) = B3LanguageClassifier.classifyPage(
            texts = regions.map { it.mergedSourceText },
            targetLang = targetLang,
            smartSkipTarget = smartSkipTargetEnabled,
            sessionDominant = when (choice) {
                SourceScriptChoice.AUTO -> DetectedRegionLanguage.UNKNOWN
                SourceScriptChoice.JAPANESE -> DetectedRegionLanguage.JA
                SourceScriptChoice.KOREAN -> DetectedRegionLanguage.KO
                SourceScriptChoice.CHINESE -> DetectedRegionLanguage.ZH
                SourceScriptChoice.LATIN -> DetectedRegionLanguage.EN
            }
        )
        val languages = assessments.mapTo(mutableSetOf()) { it.language } - DetectedRegionLanguage.UNKNOWN
        return B3RouteResult(
            regions = regions,
            assessmentsByRegionId = regions.indices.associate { regions[it].regionId to assessments[it] },
            summary = B3PageRouteSummary(
                mode = choice,
                primaryFamily = null,
                dominantLanguage = dominant,
                isMixedPage = languages.size > 1 || DetectedRegionLanguage.MIXED in languages,
                sampledLineCount = regions.size,
                secondaryReOcrCount = 0,
                sharedDetectorUsed = false,
                switchedThisPage = false,
                statusText = "在线 OCR · ${config.modelName.ifBlank { config.protocol.id }}"
            ),
            frameStats = OcrFrameStats(
                rawBlockCount = regions.size,
                rawLineCount = regions.size,
                backendName = "online_ocr",
                telemetry = B2FrameTelemetry(
                    backendName = "online_ocr",
                    detectorMs = 0L,
                    recognizerMs = elapsedMs
                )
            )
        )
    }
}
