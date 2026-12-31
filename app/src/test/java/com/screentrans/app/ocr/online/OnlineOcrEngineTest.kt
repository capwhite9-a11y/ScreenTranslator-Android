package com.screentrans.app.ocr.online

import com.screentrans.app.capture.FrameCoordinateMapper
import com.screentrans.app.model.AuthMode
import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.RegionRole
import com.screentrans.app.ocr.TextOrientation
import com.screentrans.app.ocr.b3.SourceScriptChoice
import java.io.IOException
import java.net.URLDecoder
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OnlineOcrEngineTest {
    private val server = MockWebServer()
    private val engine = OnlineOcrEngine()
    private val bytes = byteArrayOf(-1, -40, 0, 1, -1, -39)
    private val encoded = Base64.getEncoder().encodeToString(bytes)
    private val crop = PixelBox(100, 200, 900, 800)
    private val meta = FrameCaptureMetadata(
        frameId = 42L, timestampMs = 0L, captureWidth = 1000, captureHeight = 900,
        contentBoundsInFrame = PixelBox(50, 50, 950, 850), screenWidth = 1800, screenHeight = 1600
    )
    private lateinit var config: OnlineOcrConfig

    @Before
    fun start() {
        server.start()
        config = OnlineOcrConfig(
            enabled = true, endpointUrl = server.url("/v1").toString(), apiKey = KEY,
            modelName = "vision-model", customPrompt = "保留标点", extraHeaders = mapOf("X-Option" to EXTRA)
        )
    }

    @After
    fun stop() = server.shutdown()

    private fun vision(content: String): String =
        """{"choices":[{"message":{"content":${JSONObject.quote(content)}}}]}"""

    private suspend fun recognize(
        draft: OnlineOcrConfig = config,
        client: OnlineOcrClient = engine,
        hint: SourceScriptChoice = SourceScriptChoice.JAPANESE,
        valid: () -> Boolean = { true }
    ) = client.recognizeRegions(bytes, crop.width, crop.height, crop, draft, meta, hint, valid)

    @Test
    fun visionSendsMultimodalRequestAndMapsNormalizedBoxToFrameAndScreen() = runBlocking {
        val content = """<think>hidden
            |reasoning</think>
            |```json
            |{"regions":[{"box":[100,200,600,700],"text":"ドン","vertical":true,"sfx":true}]}
            |```""".trimMargin()
        server.enqueue(MockResponse().setBody(vision(content)))
        val region = recognize().single()
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/v1/chat/completions", request.path)
        assertEquals("Bearer $KEY", request.getHeader("Authorization"))
        assertEquals(EXTRA, request.getHeader("X-Option"))
        val payload = JSONObject(request.body.readUtf8())
        assertEquals(config.modelName, payload.getString("model"))
        assertEquals(0, payload.getInt("temperature"))
        val messages = payload.getJSONArray("messages")
        assertEquals("system", messages.getJSONObject(0).getString("role"))
        val system = messages.getJSONObject(0).getString("content")
        assertTrue("0..1000" in system && "never translate" in system && "regions" in system)
        val user = messages.getJSONObject(1)
        assertEquals("user", user.getString("role"))
        val parts = user.getJSONArray("content")
        val prompt = parts.getJSONObject(0).getString("text")
        assertTrue("ja" in prompt && config.customPrompt in prompt)
        assertEquals("image_url", parts.getJSONObject(1).getString("type"))
        assertEquals("data:image/jpeg;base64,$encoded", parts.getJSONObject(1).getJSONObject("image_url").getString("url"))
        assertEquals("f42_o0", region.regionId)
        assertEquals(42L, region.frameId)
        assertEquals("ドン", region.rawOcrText)
        assertEquals("ドン", region.mergedSourceText)
        assertEquals(listOf("ドン"), region.columnTextsInOrder)
        assertEquals(TextOrientation.VERTICAL, region.orientation)
        assertEquals(RegionRole.SFX_OR_DISPLAY, region.role)
        assertEquals(PixelBox(180, 320, 580, 620), region.sourceBoundsInFrame)
        assertEquals(PixelBox(260, 540, 1060, 1140), FrameCoordinateMapper(meta).rawFrameBoxToScreen(region.sourceBoundsInFrame))
    }

    @Test
    fun visionClampsRatiosAndPixelsRejectsInvalidBoxesAndRestoresUploadScale() = runBlocking {
        server.enqueue(MockResponse().setBody(vision("""{"regions":[
            {"text":"ratio","box":[-0.1,0.2,0.75,1.01]},
            {"text":"pixel","box":[20,10,1200,280]},
            {"text":"thin","box":[0,0,2,1000]},
            {"text":"inverted","box":[800,100,300,600]},
            {"text":"bad","box":[0,null,1000,1000]},
            {"text":"  ","box":[0,0,1000,1000]}]}""")))
        val regions = engine.recognizeRegions(bytes, 400, 300, crop, config, meta, SourceScriptChoice.AUTO)
        assertEquals(listOf("ratio", "pixel"), regions.map { it.rawOcrText })
        assertEquals(PixelBox(100, 320, 700, 800), regions[0].sourceBoundsInFrame)
        assertEquals(PixelBox(140, 220, 900, 760), regions[1].sourceBoundsInFrame)
        assertEquals("f42_o1", regions[1].regionId)
        assertEquals(TextOrientation.HORIZONTAL, regions[1].orientation)
        assertEquals(RegionRole.DIALOGUE, regions[1].role)
    }

    @Test
    fun spaceUsesFormLanguageCodesAndUnionsWordsWithPageFallback() = runBlocking {
        val draft = config.copy(
            protocol = OnlineOcrProtocol.OCR_SPACE, endpointUrl = server.url("/parse/image").toString(),
            modelName = "", authMode = AuthMode.CUSTOM_HEADER, authHeaderName = "apikey"
        )
        val reply = """{"ParsedResults":[
            {"ParsedText":"not duplicated","TextOverlay":{"Lines":[{"LineText":"Hello there","Words":[
                {"Left":10,"Top":20,"Width":35,"Height":14},
                {"Left":52,"Top":18,"Width":25,"Height":12}]}]}},
            {"ParsedText":"Page two\r\n"}]}"""
        for ((hint, code) in mapOf(
            SourceScriptChoice.JAPANESE to "jpn", SourceScriptChoice.AUTO to "jpn",
            SourceScriptChoice.CHINESE to "chs", SourceScriptChoice.KOREAN to "kor", SourceScriptChoice.LATIN to "eng"
        )) {
            server.enqueue(MockResponse().setBody(reply))
            val regions = recognize(draft, hint = hint)
            val request = server.takeRequest()
            assertEquals("/parse/image", request.path)
            assertEquals(KEY, request.getHeader("apikey"))
            assertNull(request.getHeader("Authorization"))
            assertTrue(request.getHeader("Content-Type").orEmpty().startsWith("application/x-www-form-urlencoded"))
            val form = request.body.readUtf8().split('&').associate {
                it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8")
            }
            assertEquals("data:image/jpeg;base64,$encoded", form["base64Image"])
            assertEquals("true", form["isOverlayRequired"])
            assertEquals("2", form["OCREngine"])
            assertEquals(code, form["language"])
            assertEquals(listOf("Hello there", "Page two"), regions.map { it.rawOcrText })
            assertEquals(PixelBox(110, 218, 177, 234), regions[0].sourceBoundsInFrame)
            assertEquals(crop, regions[1].sourceBoundsInFrame)
        }
    }

    @Test
    fun customEscapesOnceAndExtractsNestedArraysObjectsAndStrings() = runBlocking {
        val draft = config.copy(
            protocol = OnlineOcrProtocol.CUSTOM_JSON, authMode = AuthMode.NONE,
            modelName = "m\"\\{{prompt}}", customPrompt = "a\nb\"c\\{{model}}",
            requestBodyTemplate = """{"b":"{{image_base64}}","url":"{{image_data_url}}","lang":"{{language}}","m":"{{model}}","p":"{{prompt}}"}""",
            responseJsonPath = "data[0].pages[*].lines[*]"
        )
        val reply = """{"data":[{"pages":[
            {"lines":[{"content":"하나","bbox":[10,20,40,60]}]},
            {"lines":[{"text":"둘","box":[50,60,100,110]},"셋"]}]}]}"""
        server.enqueue(MockResponse().setBody(reply))
        val regions = recognize(draft, hint = SourceScriptChoice.KOREAN)
        val request = server.takeRequest()
        assertNull(request.getHeader("Authorization"))
        assertEquals("/v1", request.path)
        val payload = JSONObject(request.body.readUtf8())
        assertEquals(encoded, payload.getString("b"))
        assertEquals("data:image/jpeg;base64,$encoded", payload.getString("url"))
        assertEquals("ko", payload.getString("lang"))
        assertEquals(draft.modelName, payload.getString("m"))
        assertEquals(draft.customPrompt, payload.getString("p"))
        assertEquals(listOf("하나", "둘", "셋"), regions.map { it.rawOcrText })
        assertEquals(PixelBox(110, 220, 140, 260), regions[0].sourceBoundsInFrame)
        assertEquals(crop, regions[2].sourceBoundsInFrame)
        server.enqueue(MockResponse().setBody("""{"regions":["abc"]}"""))
        val basic = config.copy(protocol = OnlineOcrProtocol.CUSTOM_JSON, authMode = AuthMode.DEEPL_AUTH_KEY)
        assertEquals("abc", recognize(basic).single().rawOcrText)
        assertEquals("DeepL-Auth-Key $KEY", server.takeRequest().getHeader("Authorization"))
    }

    private suspend fun expectError(category: OnlineOcrErrorCategory, block: suspend () -> Unit): OnlineOcrException {
        try {
            block()
        } catch (error: OnlineOcrException) {
            assertEquals(category, error.category)
            assertEquals(error.safeMessage, error.message)
            assertNull(error.cause)
            for (secret in listOf(KEY, EXTRA, RAW, config.endpointUrl, "Authorization")) {
                assertFalse(error.stackTraceToString().contains(secret))
            }
            return error
        }
        throw AssertionError("Expected $category")
    }

    @Test
    fun httpFailuresAreSanitizedAndRedirectIsNotFollowedEvenByInjectedClient() = runBlocking {
        val injected = OnlineOcrEngine(OkHttpClient.Builder().followRedirects(true).followSslRedirects(true).build())
        for (code in listOf(401, 403, 500, 302)) {
            server.enqueue(MockResponse().setResponseCode(code).setHeader("Location", server.url("/redirect"))
                .setBody("Authorization: Bearer $KEY $EXTRA $RAW"))
            if (code == 302) server.enqueue(MockResponse().setBody(vision("""{"regions":[]}""")))
            val expected = if (code == 401 || code == 403) OnlineOcrErrorCategory.AUTH_FAILED else OnlineOcrErrorCategory.HTTP_ERROR
            val error = expectError(expected) { recognize(client = injected) }
            assertEquals(code, error.httpCode)
        }
        assertEquals(4, server.requestCount)
    }

    @Test
    fun invalidPayloadsAndNetworkExceptionsDoNotExposeDiagnostics() = runBlocking {
        for (body in listOf("", "{\"$RAW\":\"$KEY\"", "{}", vision("$RAW $KEY"), vision("""{"regions":{}}"""))) {
            server.enqueue(MockResponse().setBody(body))
            expectError(OnlineOcrErrorCategory.PARSE_ERROR) { recognize() }
        }
        server.enqueue(MockResponse().setBody("""{"other":"$RAW"}"""))
        expectError(OnlineOcrErrorCategory.PARSE_ERROR) { recognize(config.copy(protocol = OnlineOcrProtocol.CUSTOM_JSON)) }
        val broken = OkHttpClient.Builder().addInterceptor {
            throw IOException("${config.endpointUrl} Authorization: $KEY $EXTRA $RAW")
        }.build()
        expectError(OnlineOcrErrorCategory.NETWORK_ERROR) { recognize(client = OnlineOcrEngine(broken)) }
        Unit
    }

    @Test
    fun noResponseTimesOutAndTimeoutIsClamped() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            assertEquals(OnlineOcrConfig.MIN_TIMEOUT_MS, chain.connectTimeoutMillis().toLong())
            assertEquals(OnlineOcrConfig.MIN_TIMEOUT_MS, chain.readTimeoutMillis().toLong())
            chain.proceed(chain.request())
        }.build()
        expectError(OnlineOcrErrorCategory.TIMEOUT) { recognize(config.copy(timeoutMillis = 1L), OnlineOcrEngine(client)) }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun staleFramesAreCancelledBeforeUploadAndBeforeReturning() = runBlocking {
        for (initiallyValid in listOf(false, true)) {
            if (initiallyValid) server.enqueue(MockResponse().setBody(vision("""{"regions":[]}""")))
            try {
                recognize { initiallyValid && server.requestCount == 0 }
                throw AssertionError("Stale frame returned")
            } catch (_: CancellationException) {
                assertEquals(if (initiallyValid) 1 else 0, server.requestCount)
            }
        }
    }

    @Test
    fun cancellingTestConnectionCancelsOkHttpCall() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val cancelled = AtomicBoolean()
        val client = OkHttpClient.Builder().eventListener(object : EventListener() {
            override fun canceled(call: Call) { cancelled.set(true) }
        }).build()
        val task = async(Dispatchers.IO) { OnlineOcrTestClient.testConnection(config, client) }
        assertTrue(server.takeRequest(5, TimeUnit.SECONDS) != null)
        task.cancelAndJoin()
        assertTrue(cancelled.get())
    }

    @Test
    fun connectionTestsDisabledDraftWithDecodableSyntheticJpegAndAcceptsEmptyResult() = runBlocking {
        val draft = config.copy(enabled = false)
        server.enqueue(MockResponse().setBody(vision("""{"regions":[{"text":"test","box":[0,0,1000,1000]}]}""")))
        val result = OnlineOcrTestClient.testConnection(draft)
        assertTrue(result.success)
        assertNull(result.category)
        assertEquals(1, result.regionCount)
        assertEquals("test", result.sampleText)
        assertTrue(result.latencyMs > 0L)
        assertFalse(draft.enabled)
        val image = JSONObject(server.takeRequest().body.readUtf8()).getJSONArray("messages").getJSONObject(1)
            .getJSONArray("content").getJSONObject(1).getJSONObject("image_url").getString("url")
        val jpeg = Base64.getDecoder().decode(image.substringAfter(','))
        val (width, height) = readJpegDimensions(jpeg)
        assertEquals(8, width)
        assertEquals(8, height)
        server.enqueue(MockResponse().setBody(vision("""{"regions":[]}""")))
        val empty = OnlineOcrTestClient.testConnection(draft)
        assertTrue(empty.success)
        assertEquals(0, empty.regionCount)
        server.enqueue(MockResponse().setResponseCode(403).setBody("$KEY $RAW"))
        val denied = OnlineOcrTestClient.testConnection(draft)
        assertFalse(denied.success)
        assertEquals(OnlineOcrErrorCategory.AUTH_FAILED, denied.category)
        assertFalse(KEY in denied.message || RAW in denied.message)
        assertEquals("", denied.sampleText)
    }

    @Test
    fun invalidConfigImageAndHeaderInjectionNeverMakeRequests() = runBlocking {
        for (draft in listOf(
            config.copy(modelName = " "), config.copy(apiKey = ""), config.copy(endpointUrl = "http:///foo"),
            config.copy(extraHeaders = mapOf("X-Test" to "$KEY\r\nInjected: $RAW")),
            config.copy(authMode = AuthMode.CUSTOM_HEADER, authHeaderName = "X-Key\n"),
            config.copy(protocol = OnlineOcrProtocol.CUSTOM_JSON, requestBodyTemplate = "{\"x\":\"{{image_base64}}\"")
        )) {
            val result = OnlineOcrTestClient.testConnection(draft)
            assertFalse(result.success)
            assertEquals(OnlineOcrErrorCategory.CONFIG_INVALID, result.category)
            assertFalse(KEY in result.message || RAW in result.message)
        }
        expectError(OnlineOcrErrorCategory.CONFIG_INVALID) { recognize(config.copy(enabled = false)) }
        expectError(OnlineOcrErrorCategory.IMAGE_INVALID) {
            engine.recognizeRegions(byteArrayOf(), 0, 0, crop, config, meta, SourceScriptChoice.AUTO)
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun configValidationStatusAndHeaderRoundTrip() {
        val disabled = OnlineOcrConfig()
        assertFalse(disabled.isUsable())
        assertEquals("未启用（使用本地离线 OCR）", disabled.displaySummary())
        assertEquals("在线 OCR（配置不完整，将回退离线）", disabled.copy(enabled = true).displaySummary())
        assertTrue(config.isUsable())
        assertEquals("在线 OCR · vision-model", config.displaySummary())
        assertFalse(KEY in config.toString())
        assertEquals(OnlineOcrProtocol.OCR_SPACE, OnlineOcrProtocol.fromId(" OCR_SPACE "))
        assertEquals(OnlineOcrProtocol.OPENAI_VISION, OnlineOcrProtocol.fromId(null))
        assertEquals(OnlineOcrProtocol.OPENAI_VISION, OnlineOcrProtocol.fromId("unknown"))
        for (url in listOf("", "ftp://example.org", "http://", "http:/host", "https://bad host", "http://host:99999")) {
            assertFalse(config.copy(endpointUrl = url).isUsable())
        }
        assertTrue(config.copy(authMode = AuthMode.NONE, apiKey = "", endpointUrl = " https://example.org/path ").isUsable())
        assertFalse(config.copy(authMode = AuthMode.CUSTOM_HEADER, authHeaderName = "").isUsable())
        assertEquals("在线 OCR · ocr_space", config.copy(protocol = OnlineOcrProtocol.OCR_SPACE, modelName = "").displaySummary())
        val headers = OnlineOcrPreferences.parseExtraHeaders("\r\n A : one\ninvalid\n:bad\nBad Name: v\nB: a:b:c\r\nA: two\n")
        assertEquals(mapOf("A" to "two", "B" to "a:b:c"), headers)
        val formatted = OnlineOcrPreferences.formatExtraHeaders(headers)
        assertEquals("A: two\nB: a:b:c", formatted)
        assertEquals(headers, OnlineOcrPreferences.parseExtraHeaders(formatted))
        assertEquals("", OnlineOcrPreferences.formatExtraHeaders(mapOf("X" to "v\nY: evil")))
        assertTrue(OnlineOcrPreferences.parseExtraHeaders(" \n\t").isEmpty())
    }

    private fun readJpegDimensions(bytes: ByteArray): Pair<Int, Int> {
        assertTrue(bytes.size >= 4)
        assertEquals(0xFF, bytes[0].toInt() and 0xFF)
        assertEquals(0xD8, bytes[1].toInt() and 0xFF)
        assertEquals(0xFF, bytes[bytes.size - 2].toInt() and 0xFF)
        assertEquals(0xD9, bytes[bytes.size - 1].toInt() and 0xFF)
        var i = 2
        while (i + 8 < bytes.size) {
            if ((bytes[i].toInt() and 0xFF) != 0xFF) {
                i++
                continue
            }
            val marker = bytes[i + 1].toInt() and 0xFF
            i += 2
            if (marker == 0xD8 || marker == 0xD9 || marker == 0x01 || marker in 0xD0..0xD7) continue
            if (i + 2 > bytes.size) break
            val segLen = ((bytes[i].toInt() and 0xFF) shl 8) or (bytes[i + 1].toInt() and 0xFF)
            if (marker == 0xC0 || marker == 0xC2) {
                val height = ((bytes[i + 3].toInt() and 0xFF) shl 8) or (bytes[i + 4].toInt() and 0xFF)
                val width = ((bytes[i + 5].toInt() and 0xFF) shl 8) or (bytes[i + 6].toInt() and 0xFF)
                return width to height
            }
            i += segLen
        }
        error("JPEG SOF marker not found")
    }

    companion object {
        private const val KEY = "mock-key-do-not-leak"
        private const val EXTRA = "mock-option-do-not-leak"
        private const val RAW = "raw-response-do-not-leak"
    }
}
