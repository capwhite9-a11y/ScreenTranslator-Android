package com.screentrans.app.ocr.online

import com.screentrans.app.model.AuthMode
import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.TextRegion
import com.screentrans.app.ocr.b3.SourceScriptChoice
import com.screentrans.app.ocr.checkOcrFrame
import com.screentrans.app.translator.ApiTestClient
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

interface OnlineOcrClient {
    suspend fun recognizeRegions(
        jpegBytes: ByteArray,
        cropWidth: Int,
        cropHeight: Int,
        cropBoundsInFrame: PixelBox,
        config: OnlineOcrConfig,
        meta: FrameCaptureMetadata,
        scriptHint: SourceScriptChoice,
        isStillValid: () -> Boolean = { true }
    ): List<TextRegion>
}

class OnlineOcrEngine(
    private val baseHttpClient: OkHttpClient = defaultHttpClient()
) : OnlineOcrClient {
    override suspend fun recognizeRegions(
        jpegBytes: ByteArray,
        cropWidth: Int,
        cropHeight: Int,
        cropBoundsInFrame: PixelBox,
        config: OnlineOcrConfig,
        meta: FrameCaptureMetadata,
        scriptHint: SourceScriptChoice,
        isStillValid: () -> Boolean
    ): List<TextRegion> = withContext(Dispatchers.IO) {
        checkOcrFrame(isStillValid)
        if (!config.isUsable()) throw OnlineOcrContract.invalidConfig()
        if (jpegBytes.isEmpty() || cropWidth < 1 || cropHeight < 1 || cropBoundsInFrame.isEmpty) {
            throw OnlineOcrException(OnlineOcrErrorCategory.IMAGE_INVALID, "在线 OCR 图片或裁剪区域无效")
        }
        try {
            val timeout = config.timeoutMillis.coerceIn(OnlineOcrConfig.MIN_TIMEOUT_MS, OnlineOcrConfig.MAX_TIMEOUT_MS)
            // 注入的基础客户端也不得转发鉴权头或图片到重定向目标。
            val client = baseHttpClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .callTimeout(timeout, TimeUnit.MILLISECONDS)
                .connectTimeout(timeout, TimeUnit.MILLISECONDS)
                .readTimeout(timeout, TimeUnit.MILLISECONDS)
                .writeTimeout(timeout, TimeUnit.MILLISECONDS)
                .build()
            val call = client.newCall(buildRequest(config, jpegBytes, scriptHint))
            checkOcrFrame(isStillValid)
            val body = awaitBody(call)
            checkOcrFrame(isStillValid)
            val parsed = OnlineOcrContract.parseResponse(body, config, cropWidth, cropHeight)
            val crop = cropBoundsInFrame
            // 上传的是缩小后的 JPEG，先还原至原始裁剪区像素，再加帧偏移。
            val original = if (cropWidth == crop.width && cropHeight == crop.height) parsed else {
                val sx = crop.width.toDouble() / cropWidth
                val sy = crop.height.toDouble() / cropHeight
                parsed.map { item ->
                    val b = item.boxInCrop
                    item.copy(boxInCrop = PixelBox(
                        (b.left * sx).roundToInt(), (b.top * sy).roundToInt(),
                        (b.right * sx).roundToInt(), (b.bottom * sy).roundToInt()
                    ))
                }
            }
            val regions = OnlineOcrContract.toTextRegions(original, crop, meta)
            checkOcrFrame(isStillValid)
            regions
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            checkOcrFrame(isStillValid)
            throw OnlineOcrContract.classifyException(e)
        }
    }

    private fun buildRequest(config: OnlineOcrConfig, jpegBytes: ByteArray, hint: SourceScriptChoice): Request {
        val url = if (config.protocol == OnlineOcrProtocol.OPENAI_VISION) {
            ApiTestClient.resolveOpenAiChatEndpoint(config.endpointUrl)
        } else config.endpointUrl.trim()
        val builder = Request.Builder().url(url).post(OnlineOcrContract.buildRequestBody(jpegBytes, config, hint))
        for ((name, value) in config.extraHeaders) {
            // 直接传入的 Map 也须检查，不能靠 trim 隐去换行。
            require('\r' !in name && '\n' !in name && '\r' !in value && '\n' !in value)
            builder.header(name.trim(), value.trim())
        }
        val key = config.apiKey.trim()
        when (config.authMode) {
            AuthMode.BEARER -> builder.header("Authorization", "Bearer $key")
            AuthMode.DEEPL_AUTH_KEY -> builder.header("Authorization", "DeepL-Auth-Key $key")
            AuthMode.CUSTOM_HEADER -> builder.header(config.authHeaderName.trim(), key)
            AuthMode.NONE -> builder.removeHeader("Authorization")
        }
        return builder.build()
    }

    private suspend fun awaitBody(call: Call): String = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                continuation.resumeWith(runCatching {
                    response.use {
                        if (!it.isSuccessful) throw OnlineOcrContract.classifyHttpError(it.code)
                        it.body?.string().orEmpty()
                    }
                })
            }
        })
    }

    companion object {
        private val sharedClient by lazy {
            OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build()
        }

        private fun defaultHttpClient(): OkHttpClient = sharedClient
    }
}

object OnlineOcrTestClient {
    // 固定 8×8 空白 JPEG；测试不读取屏幕、偏好、历史或 Bitmap，空 regions 也是合法响应。
    private const val SAMPLE_JPEG =
        "/9j/4AAQSkZJRgABAQEAYABgAAD/2wBDAAMCAgMCAgMDAwMEAwMEBQgFBQQEBQoHBwYIDAoMDAsKCwsNDhIQDQ4RDgsLEBYQERMUFRUVDA8XGBYUGBIUFRT/" +
        "2wBDAQMEBAUEBQkFBQkUDQsNFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBT/wAARCAAIAAgDASIAAhEBAxEB/" +
        "8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2Jy" +
        "ggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLD" +
        "xMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3" +
        "AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6" +
        "goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwD8qqKKKAP/2Q=="

    suspend fun testConnection(
        config: OnlineOcrConfig,
        baseHttpClient: OkHttpClient? = null
    ): OnlineOcrTestResult {
        val draft = config.copy(enabled = true)
        if (!draft.isUsable()) {
            val error = OnlineOcrContract.invalidConfig()
            return OnlineOcrTestResult(false, error.category, error.safeMessage)
        }
        val start = System.nanoTime()
        fun elapsedMs() = ((System.nanoTime() - start) / 1_000_000L).coerceAtLeast(1L)
        return try {
            val engine = if (baseHttpClient == null) OnlineOcrEngine() else OnlineOcrEngine(baseHttpClient)
            val bounds = PixelBox(0, 0, 8, 8)
            val regions = engine.recognizeRegions(
                Base64.getDecoder().decode(SAMPLE_JPEG), 8, 8, bounds, draft,
                FrameCaptureMetadata(0L, 0L, 8, 8, bounds), SourceScriptChoice.AUTO
            )
            val sample = regions.firstOrNull()?.rawOcrText.orEmpty()
            val secrets = draft.extraHeaders.values + draft.apiKey + draft.endpointUrl
            val echo = secrets.any { it.isNotBlank() && sample.contains(it.trim()) }
            OnlineOcrTestResult(
                success = true,
                message = "在线 OCR 接口响应正常",
                latencyMs = elapsedMs(),
                regionCount = regions.size,
                sampleText = if (echo) "" else sample.take(120)
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val error = OnlineOcrContract.classifyException(e)
            OnlineOcrTestResult(false, error.category, error.safeMessage, elapsedMs())
        }
    }
}
