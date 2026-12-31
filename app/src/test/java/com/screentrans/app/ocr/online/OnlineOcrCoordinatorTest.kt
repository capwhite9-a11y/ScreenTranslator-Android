package com.screentrans.app.ocr.online

import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.LangCode
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.TextRegion
import com.screentrans.app.ocr.OcrFrameStats
import com.screentrans.app.ocr.b3.B3PageRouteSummary
import com.screentrans.app.ocr.b3.B3RouteResult
import com.screentrans.app.ocr.b3.DetectedRegionLanguage
import com.screentrans.app.ocr.b3.OcrModelFamily
import com.screentrans.app.ocr.b3.RegionTranslationDecision
import com.screentrans.app.ocr.b3.SourceScriptChoice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OnlineOcrCoordinatorTest {
    private val validConfig = OnlineOcrConfig(
        enabled = true,
        protocol = OnlineOcrProtocol.OPENAI_VISION,
        endpointUrl = "https://ocr.example.test/v1/chat/completions",
        apiKey = "fake-secret",
        modelName = "test-vision",
        fallbackToOfflineOnError = true
    )
    private val frame = FrameCaptureMetadata(42L, 100L, 480, 800, PixelBox(20, 80, 460, 720))
    private val crop = EncodedOcrCrop(byteArrayOf(1, 2, 3), 220, 320, frame.contentBoundsInFrame)
    private val offline = B3RouteResult(
        regions = listOf(region("local", "こんにちは")),
        assessmentsByRegionId = emptyMap(),
        summary = B3PageRouteSummary(
            mode = SourceScriptChoice.AUTO,
            primaryFamily = OcrModelFamily.MLKIT_BASE,
            dominantLanguage = DetectedRegionLanguage.JA,
            isMixedPage = false,
            sampledLineCount = 0,
            secondaryReOcrCount = 0,
            sharedDetectorUsed = false,
            switchedThisPage = false,
            statusText = "自动识别 · 本页日语为主"
        ),
        frameStats = OcrFrameStats(backendName = "mlkit")
    )
    private var frameValid = true
    private var encodes = 0
    private var requests = 0
    private var fallbacks = 0

    private fun region(id: String, text: String) = TextRegion(
        regionId = id,
        frameId = frame.frameId,
        rawOcrText = text,
        mergedSourceText = text,
        sourceBoundsInFrame = PixelBox(30, 100, 250, 160)
    )

    private fun route(
        settings: OnlineOcrConfig = validConfig,
        choice: SourceScriptChoice = SourceScriptChoice.AUTO,
        smartSkip: Boolean = true,
        encode: () -> EncodedOcrCrop? = { crop },
        fallback: () -> B3RouteResult = { offline },
        response: () -> List<TextRegion> = { emptyList() }
    ): B3RouteResult = runBlocking {
        var now = 100L
        val validity = { frameValid }
        val client = object : OnlineOcrClient {
            override suspend fun recognizeRegions(
                jpegBytes: ByteArray,
                cropWidth: Int,
                cropHeight: Int,
                cropBoundsInFrame: PixelBox,
                config: OnlineOcrConfig,
                meta: FrameCaptureMetadata,
                scriptHint: SourceScriptChoice,
                isStillValid: () -> Boolean
            ): List<TextRegion> {
                requests++
                assertSame(crop.jpegBytes, jpegBytes)
                assertEquals(crop.cropWidth, cropWidth)
                assertEquals(crop.cropHeight, cropHeight)
                assertEquals(crop.cropBoundsInFrame, cropBoundsInFrame)
                assertSame(settings, config)
                assertSame(frame, meta)
                assertEquals(choice, scriptHint)
                assertSame(validity, isStillValid)
                now += 37L
                return response()
            }
        }
        OnlineOcrCoordinator(client) { now }.recognizeWithFallback(
            config = settings,
            encodeReadingCrop = { encodes++; now += 9L; encode() },
            meta = frame,
            choice = choice,
            targetLang = LangCode.ZH_CN,
            smartSkipTargetEnabled = smartSkip,
            isStillValid = validity,
            offlineFallback = { fallbacks++; fallback() }
        )
    }

    @Test fun disabledReturnsOfflineResultUnchangedWithoutEncodingOrNetwork() {
        assertSame(offline, route(validConfig.copy(enabled = false, fallbackToOfflineOnError = false)))
        assertEquals(0, encodes)
        assertEquals(0, requests)
        assertEquals(1, fallbacks)
    }

    @Test fun incompleteConfigurationNeverEncodesOrRequests() {
        val invalid = validConfig.copy(endpointUrl = "")
        val result = route(invalid)
        assertEquals("${offline.summary.statusText}（在线 OCR 配置不完整，已回退离线）", result.summary.statusText)
        val error = assertThrows(OnlineOcrException::class.java) {
            route(invalid.copy(fallbackToOfflineOnError = false))
        }
        assertEquals(OnlineOcrErrorCategory.CONFIG_INVALID, error.category)
        assertEquals("在线 OCR 配置不完整", error.safeMessage)
        assertEquals(0, encodes)
        assertEquals(0, requests)
        assertEquals(1, fallbacks)
    }

    @Test fun onlineSuccessClassifiesThePageAndTimesOnlyTheRequest() {
        val regions = listOf(region("zh", "这是简体中文"), region("ja", "ありがとう"))
        val result = route { regions }
        assertEquals(1, encodes)
        assertEquals(1, requests)
        assertEquals(0, fallbacks)
        assertEquals(regions, result.regions)
        val zh = result.assessmentsByRegionId.getValue("zh")
        assertEquals(LangCode.ZH_CN, zh.effectiveSourceLang)
        assertEquals(RegionTranslationDecision.SKIP_ALREADY_TARGET, zh.decision)
        val ja = result.assessmentsByRegionId.getValue("ja")
        assertEquals(LangCode.JA, ja.effectiveSourceLang)
        assertEquals(RegionTranslationDecision.TRANSLATE, ja.decision)
        assertEquals(SourceScriptChoice.AUTO, result.summary.mode)
        assertNull(result.summary.primaryFamily)
        assertEquals(DetectedRegionLanguage.MIXED, result.summary.dominantLanguage)
        assertTrue(result.summary.isMixedPage)
        assertEquals(2, result.summary.sampledLineCount)
        assertEquals(0, result.summary.secondaryReOcrCount)
        assertFalse(result.summary.sharedDetectorUsed)
        assertFalse(result.summary.switchedThisPage)
        assertEquals("在线 OCR · test-vision", result.summary.statusText)
        assertEquals("online_ocr", result.frameStats.backendName)
        assertEquals(2, result.frameStats.rawBlockCount)
        assertEquals(2, result.frameStats.rawLineCount)
        val telemetry = requireNotNull(result.frameStats.telemetry)
        assertEquals("online_ocr", telemetry.backendName)
        assertEquals(0L, telemetry.detectorMs)
        assertEquals(37L, telemetry.recognizerMs)
    }

    @Test fun smartSkipCanBeDisabledAndUnknownDoesNotMakePageMixed() {
        val result = route(smartSkip = false) { listOf(region("zh", "谢谢你"), region("page", "123")) }
        assertEquals(RegionTranslationDecision.TRANSLATE, result.assessmentsByRegionId.getValue("zh").decision)
        assertEquals(DetectedRegionLanguage.ZH, result.summary.dominantLanguage)
        assertFalse(result.summary.isMixedPage)
    }

    @Test fun manualJapaneseHintDisambiguatesSharedHanAndBlankModelUsesProtocolId() {
        val config = validConfig.copy(protocol = OnlineOcrProtocol.OCR_SPACE, modelName = "")
        val result = route(config, choice = SourceScriptChoice.JAPANESE) { listOf(region("han", "世界")) }
        assertEquals(LangCode.JA, result.assessmentsByRegionId.getValue("han").effectiveSourceLang)
        assertEquals("在线 OCR · ${config.protocol.id}", result.summary.statusText)
    }

    @Test fun timeoutOnlyAppendsSafeStatusToOfflineResult() {
        val result = route {
            throw OnlineOcrException(OnlineOcrErrorCategory.TIMEOUT, "${validConfig.endpointUrl} ${validConfig.apiKey}")
        }
        val status = "${offline.summary.statusText} · 在线 OCR 失败已回退离线"
        assertEquals(offline.copy(summary = offline.summary.copy(statusText = status)), result)
        assertEquals(1, requests)
        assertEquals(1, fallbacks)
    }

    @Test fun strictModePreservesTypedErrorsButSanitizesUnexpectedExceptions() {
        val strict = validConfig.copy(fallbackToOfflineOnError = false)
        val auth = OnlineOcrException(OnlineOcrErrorCategory.AUTH_FAILED, "认证失败", 401)
        assertSame(auth, assertThrows(OnlineOcrException::class.java) { route(strict) { throw auth } })
        val wrapped = assertThrows(OnlineOcrException::class.java) { route(strict) { error(validConfig.apiKey) } }
        assertEquals("在线 OCR 请求失败", wrapped.safeMessage)
        assertNull(wrapped.cause)
        assertEquals(0, fallbacks)
    }

    @Test fun cancellationFromEncoderOrClientIsNeverRecovered() {
        val cancelled = CancellationException("cancelled")
        assertSame(cancelled, assertThrows(CancellationException::class.java) { route(encode = { throw cancelled }) })
        assertSame(cancelled, assertThrows(CancellationException::class.java) { route { throw cancelled } })
        assertEquals(1, requests)
        assertEquals(0, fallbacks)
    }

    @Test fun staleFramesStopBeforeEncodingBeforeUploadOrAfterResponse() {
        frameValid = false
        val stale = assertThrows(CancellationException::class.java) { route() }
        assertEquals("Stale OCR frame", stale.message)
        assertEquals(0, encodes)
        frameValid = true
        assertThrows(CancellationException::class.java) { route(encode = { frameValid = false; crop }) }
        assertEquals(0, requests)
        frameValid = true
        assertThrows(CancellationException::class.java) { route { frameValid = false; emptyList() } }
        assertEquals(1, requests)
        assertEquals(0, fallbacks)
    }

    @Test fun invalidCropsNeverReachClientAndRespectFallbackPolicy() {
        val invalid = listOf(null, crop.copy(jpegBytes = byteArrayOf()), crop.copy(cropWidth = 7), crop.copy(cropHeight = 7))
        for (value in invalid) {
            val result = route(encode = { value })
            assertEquals("${offline.summary.statusText}（阅读区裁剪无效，已回退离线）", result.summary.statusText)
            val error = assertThrows(OnlineOcrException::class.java) {
                route(validConfig.copy(fallbackToOfflineOnError = false), encode = { value })
            }
            assertEquals(OnlineOcrErrorCategory.IMAGE_INVALID, error.category)
        }
        assertEquals(0, requests)
        assertEquals(invalid.size, fallbacks)
    }

    @Test fun offlineFailureIsNotRetriedOrWrappedAsAnOnlineFailure() {
        val failure = IllegalStateException("offline")
        val thrown = assertThrows(IllegalStateException::class.java) {
            route(fallback = { throw failure }) { error("online") }
        }
        assertSame(failure, thrown)
        assertEquals(1, fallbacks)
    }

    @Test fun readingBoundsIntersectActualFrameAndRejectSmallOrMissingIntersections() {
        fun bounds(box: PixelBox) = computeSafeReadingCropBounds(100, 200, frame.copy(contentBoundsInFrame = box))
        assertEquals(PixelBox(0, 8, 100, 200), bounds(PixelBox(-10, 8, 150, 220)))
        assertEquals(PixelBox(84, 0, 100, 16), bounds(PixelBox(84, -2, 105, 16)))
        assertNull(bounds(PixelBox(85, 0, 105, 200)))
        assertNull(bounds(PixelBox(0, 185, 100, 220)))
        assertNull(bounds(PixelBox(110, 10, 140, 50)))
        assertNull(computeSafeReadingCropBounds(0, 0, frame))
    }
}
