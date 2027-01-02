package com.screentrans.app.translator

import com.screentrans.app.model.ApiProtocol
import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.BackgroundKind
import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.LangCode
import com.screentrans.app.model.Mask2D
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.RegionRole
import com.screentrans.app.model.RegionStatus
import com.screentrans.app.model.TextRegion
import com.screentrans.app.model.TranslationHistoryTurn
import com.screentrans.app.model.TranslationItem
import com.screentrans.app.model.TranslationRequest
import com.screentrans.app.model.TranslatorConfig
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TranslationContentFilterTest {

    private lateinit var server: MockWebServer
    private val capturedBodies = ConcurrentLinkedQueue<String>()
    private val online = ConfigurableApiTranslator()

    @Volatile
    private var dispatcherHandler: (RecordedRequest, String) -> MockResponse = { _, _ ->
        MockResponse().setResponseCode(500).setBody("{}")
    }

    private val defaultMeta = FrameCaptureMetadata(
        frameId = 9001L,
        timestampMs = 1_700_000_000_000L,
        captureWidth = 1080,
        captureHeight = 2400,
        contentBoundsInFrame = PixelBox(0, 0, 1080, 2400),
        screenWidth = 1080,
        screenHeight = 2400,
        safeScreenBounds = PixelBox(0, 96, 1080, 2320)
    )

    @Before
    fun setUp() {
        capturedBodies.clear()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val raw = request.body.readUtf8()
                capturedBodies.add(raw)
                return dispatcherHandler(request, raw)
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        if (::server.isInitialized) server.shutdown()
    }

    @Test
    fun classifyRegion_blocksChromeUrlsSystemBarsOverlaysPageCountersAndDoorplates() {
        val overlayBox = PixelBox(860, 1000, 1040, 1140)
        val cases = listOf(
            // 系统安全区外（状态栏 & 导航栏）
            region("r_sys_clock", "10:55", PixelBox(48, 24, 160, 72)) to ContentFilterCategory.SYSTEM_BAR_OR_NAV_CONTROL,
            region("r_sys_battery", "98%", PixelBox(930, 24, 1020, 72)) to ContentFilterCategory.SYSTEM_BAR_OR_NAV_CONTROL,
            region("r_sys_nav", "返回", PixelBox(180, 2335, 290, 2388)) to ContentFilterCategory.SYSTEM_BAR_OR_NAV_CONTROL,
            // 浏览器地址栏带（含带锁图标、OCR 点号空格、未知 TLD 截断）
            region("r_addr_https", "https://reader-demo.example/chapter/42", PixelBox(140, 130, 880, 195)) to ContentFilterCategory.ADDRESS_BAR_OR_BROWSER_CHROME,
            region("r_addr_omnibox", "🔒 m.comic-sample.net/read/889 12", PixelBox(120, 132, 920, 198)) to ContentFilterCategory.ADDRESS_BAR_OR_BROWSER_CHROME,
            region("r_addr_ocr_space", "m . site-demo . org / view / 15", PixelBox(130, 135, 900, 198)) to ContentFilterCategory.ADDRESS_BAR_OR_BROWSER_CHROME,
            region("r_addr_unknown_tld", "portal.internalhost", PixelBox(160, 135, 580, 192)) to ContentFilterCategory.ADDRESS_BAR_OR_BROWSER_CHROME,
            region("r_addr_hint", "搜索或输入网址", PixelBox(180, 135, 620, 192)) to ContentFilterCategory.ADDRESS_BAR_OR_BROWSER_CHROME,
            // 正文区内明确 URL 与保守拦截的不确定地址
            region("r_body_url", "https://promo.example.org/app", PixelBox(180, 900, 760, 960)) to ContentFilterCategory.UI_URL_OR_DOMAIN,
            region("r_uncertain_host", "mirror-site.internal", PixelBox(180, 980, 560, 1030)) to ContentFilterCategory.UNCERTAIN_UI_ADDRESS,
            // 本应用自有浮层控件
            region("r_own_overlay", "译", PixelBox(900, 1030, 990, 1110)) to ContentFilterCategory.APP_OWN_UI,
            region("r_own_banner", "已提交原位嵌字", PixelBox(180, 500, 520, 560)) to ContentFilterCategory.APP_OWN_UI,
            // 阅读器页码
            region("r_page_ratio", "12/36", PixelBox(880, 2210, 1010, 2265)) to ContentFilterCategory.READER_PAGE_NUMBER,
            region("r_page_p", "P.12", PixelBox(880, 2210, 990, 2265)) to ContentFilterCategory.READER_PAGE_NUMBER,
            region("r_page_zh", "第12页", PixelBox(460, 2215, 620, 2265)) to ContentFilterCategory.READER_PAGE_NUMBER,
            region("r_page_dash", "- 12 -", PixelBox(470, 2215, 610, 2265)) to ContentFilterCategory.READER_PAGE_NUMBER,
            // 独立背景门牌号（无气泡上下文）
            region("r_door_01", "01", PixelBox(260, 740, 320, 790)) to ContentFilterCategory.STANDALONE_DOORPLATE_OR_SIGN_NUMBER,
            region("r_door_02", "02", PixelBox(510, 740, 570, 790)) to ContentFilterCategory.STANDALONE_DOORPLATE_OR_SIGN_NUMBER,
            region("r_door_04", "04", PixelBox(760, 740, 820, 790)) to ContentFilterCategory.STANDALONE_DOORPLATE_OR_SIGN_NUMBER,
            // 边缘水印
            region("r_watermark", "© 2026 Sample Studio", PixelBox(680, 2180, 1020, 2230)) to ContentFilterCategory.WATERMARK_OR_CHROME_NOISE
        )

        for ((candidate, expectedCategory) in cases) {
            val decision = TranslationContentFilter.classifyRegion(
                region = candidate,
                meta = defaultMeta,
                excludedOverlayBoxes = listOf(overlayBox),
                isOnlineTarget = true
            )
            assertEquals(
                "区域 ${candidate.regionId}（${candidate.mergedSourceText}）分类不符：${decision.reason}",
                expectedCategory,
                decision.category
            )
        }
    }

    @Test
    fun classifyRegion_edgeToEdgeFullscreen_stillFiltersDrawnStatusBarClockAndBattery() {
        val fullMeta = defaultMeta.copy(safeScreenBounds = PixelBox(0, 0, 1080, 2400))
        val clock = region("r_edge_clock", "10:55", PixelBox(48, 22, 160, 68))
        val battery = region("r_edge_battery", "98%", PixelBox(930, 22, 1020, 68))
        val signal = region("r_edge_signal", "5G", PixelBox(840, 22, 910, 68))
        val composite = region("r_edge_combo", "10:55 5G 98%", PixelBox(48, 22, 420, 68))

        for (item in listOf(clock, battery, signal, composite)) {
            val decision = TranslationContentFilter.classifyRegion(item, fullMeta, isOnlineTarget = true)
            assertEquals(ContentFilterCategory.SYSTEM_BAR_OR_NAV_CONTROL, decision.category)
        }
    }

    @Test
    fun classifyRegion_neverOverfiltersDialogueBodyNumbersOrShortForeignSpeech() {
        val bubbleBox = PixelBox(260, 640, 620, 860)
        val dummyMask = Mask2D(bubbleBox.left, bubbleBox.top, 2, 2, byteArrayOf(-1, -1, -1, -1))
        val bodyNumberWithMask = region("r_bubble_num_mask", "42", PixelBox(400, 720, 470, 775)).copy(
            bubbleBoundsInFrame = bubbleBox,
            bubbleMask = dummyMask,
            backgroundKind = BackgroundKind.SOLID_BUBBLE
        )
        val paddedNumberWithMask = region("r_bubble_02_mask", "02", PixelBox(400, 720, 470, 775)).copy(
            bubbleBoundsInFrame = bubbleBox,
            bubbleMask = dummyMask,
            backgroundKind = BackgroundKind.SOLID_BUBBLE
        )
        val narrationNum = region("r_narration_num", "12", PixelBox(260, 880, 320, 930)).copy(
            role = RegionRole.NARRATION
        )

        val keepList = listOf(
            region("r_d1", "去 02 号房", PixelBox(220, 600, 560, 670)),
            region("r_d2", "Room 02", PixelBox(220, 700, 460, 760)),
            region("r_d3", "02号室へ", PixelBox(220, 780, 460, 840)),
            region("r_d4", "3日後", PixelBox(220, 860, 420, 920)),
            region("r_d5", "Meet at 02:30", PixelBox(220, 940, 580, 1000)),
            region("r_d6", "No!", PixelBox(220, 1020, 330, 1080)),
            region("r_d7", "はい", PixelBox(220, 1100, 330, 1160)),
            region("r_d8", "坐！", PixelBox(220, 1180, 330, 1240)),
            region("r_d9", "Wait...what?", PixelBox(220, 1260, 540, 1320)),
            region("r_d10", "Mr. Tanaka", PixelBox(220, 1340, 500, 1400)),
            region("r_d11", "Mr.kim", PixelBox(220, 1420, 420, 1480)),
            region("r_d12", "Vol.2", PixelBox(220, 1500, 360, 1560)),
            region("r_d13", "第3章", PixelBox(220, 1580, 380, 1640)),
            region("r_d14", "5/12", PixelBox(220, 1660, 340, 1715)),
            region("r_d15", "I think you.re right", PixelBox(220, 1740, 620, 1800)),
            region("r_d16", "But I'm sweating...", PixelBox(220, 1820, 620, 1880)),
            region("r_d17", "10:55", PixelBox(220, 1900, 360, 1960)),
            bodyNumberWithMask,
            paddedNumberWithMask,
            narrationNum
        )

        for (candidate in keepList) {
            val decision = TranslationContentFilter.classifyRegion(candidate, defaultMeta, isOnlineTarget = true)
            assertEquals(
                "正文候选 ${candidate.regionId}（${candidate.mergedSourceText}）被误过滤：${decision.category} / ${decision.reason}",
                ContentFilterCategory.KEEP,
                decision.category
            )
        }
    }

    @Test
    fun comicWatermarksAreBlockedInRegionsAndTextOnlyPreflight() {
        val marks = listOf("jmcomic", "ＪＭＣＯＭＩＣ", "JM Comic", "18comic", "CopyManga", "manhuagui", "irnc 参 mic")
        val edge = PixelBox(852, 2110, 1050, 2152)
        val regions = marks.mapIndexed { index, mark -> region("mark$index", mark, edge) }
        val result = TranslationContentFilter.filterRegionsForTranslation(regions, defaultMeta)
        assertTrue(result.translationItems().isEmpty())
        assertEquals(marks.size, result.filteredCount)
        assertTrue(result.filteredEntries.all {
            it.category == ContentFilterCategory.WATERMARK_OR_CHROME_NOISE &&
                it.region.status == RegionStatus.FILTERED_NON_BODY
        })
        val request = TranslationRequest(texts = marks + "Wait!", visionImageDataUrl = "data:image/jpeg;base64,QUJD")
        val filtered = TranslationContentFilter.sanitizeRequestForOnline(request)
        assertEquals(listOf("Wait!"), filtered.request.texts)
        assertEquals(null, filtered.request.visionImageDataUrl)
        assertTrue(filtered.blockedByIndex.values.all { it.category == ContentFilterCategory.WATERMARK_OR_CHROME_NOISE })
    }

    @Test
    fun smallFlatSiteFragmentsAreBlockedOnEitherSideBeforeOnlineAndOfflineBatches() {
        val marks = listOf("nc", "MC", "ic", "jm", "co", "omic", "comic", "ＮＣ")
        val candidates = marks.mapIndexed { i, mark ->
            val box = if (i % 2 == 0) PixelBox(929, 382, 981, 402) else PixelBox(100, 850, 200, 870)
            region("wm$i", mark, box)
        }
        for (online in listOf(true, false)) {
            val result = TranslationContentFilter.filterRegionsForTranslation(candidates, defaultMeta, isOnlineTarget = online)
            assertTrue(result.translationItems().isEmpty())
            assertEquals(marks.size, result.filteredCount)
            result.filteredEntries.forEach {
                assertEquals(ContentFilterCategory.SITE_WATERMARK_OR_PROMO, it.category)
                assertFalse(TranslationContentFilter.shouldEraseRegion(it.region))
                assertFalse(TranslationContentFilter.isCountableTranslatedSuccess(it.region))
            }
        }
    }

    @Test
    fun isolatedLatinNoiseNeverEntersEitherEngineAndKnownPairsDoNotSurviveRetry() {
        val pairs = listOf("nc", "mc", "IC", "jm", "co", "cm", "CC", "jp", "cn")
        val candidates = (pairs + listOf("T", "X", "M", "Y", "ｔ")).mapIndexed { i, token ->
            region("noise$i", token, PixelBox(510, 900, 555, 947))
        }
        for (online in listOf(true, false)) {
            val result = TranslationContentFilter.filterRegionsForTranslation(candidates, defaultMeta, isOnlineTarget = online)
            assertTrue(result.translationItems().isEmpty())
            assertTrue(result.filteredEntries.all { it.category == ContentFilterCategory.WATERMARK_OR_CHROME_NOISE })
        }
        val retry = TranslationContentFilter.sanitizeRequestForOnline(TranslationRequest(pairs + "OK"))
        assertEquals(listOf("OK"), retry.request.texts)
        assertEquals(listOf(pairs.size), retry.keptIndices)
    }

    @Test
    fun shortSpeechAndGameLabelsSurviveEvenAtWatermarkCoordinates() {
        val dialogue = listOf(
            "NO", "OK", "HI", "go", "OH", "ah", "ha", "yo", "um", "eh", "hm", "so", "up", "in",
            "on", "to", "me", "my", "we", "he", "be", "do", "it", "is", "if", "or", "by", "at",
            "us", "ya", "ow", "ew", "MP", "HP", "LV", "ね", "えっ", "はい", "두근", "갸웃?", "好",
            "M君", "ncね", "MC가", "No!", "ＯＫ", "I read a comic."
        )
        val regions = dialogue.mapIndexed { i, word -> region("word$i", word, PixelBox(929, 382, 981, 402)) }
        for (online in listOf(true, false)) {
            val result = TranslationContentFilter.filterRegionsForTranslation(regions, defaultMeta, isOnlineTarget = online)
            assertEquals(dialogue, result.translationItems().map { it.text })
        }
        assertEquals(dialogue, TranslationContentFilter.sanitizeRequestForOnline(TranslationRequest(dialogue)).request.texts)
    }

    @Test
    fun englishContextProtectsSinglesAndComicRequiresSmallEdgeGeometry() {
        val edge = PixelBox(929, 382, 981, 402)
        for (word in listOf("I", "A", "comic")) {
            val speech = region("bubble", word, edge).copy(
                bubbleBoundsInFrame = edge.expand(16, 16),
                bubbleMask = Mask2D(edge.left, edge.top, 2, 2, byteArrayOf(-1, -1, -1, -1)),
                backgroundKind = BackgroundKind.SOLID_BUBBLE
            )
            assertEquals(listOf(speech), TranslationContentFilter.filterRegionsForTranslation(listOf(speech), defaultMeta).translatableRegions)
        }
        val single = region("single", "I", PixelBox(400, 800, 420, 840))
        fun keptWithNeighbor(word: String, bounds: PixelBox = PixelBox(435, 800, 525, 840)): Boolean {
            val nearby = listOf(single, region("next", word, bounds))
            return TranslationContentFilter.classifyRegion(single, defaultMeta, allRegions = nearby).keepForTranslation
        }
        assertTrue(keptWithNeighbor("know"))
        assertTrue(keptWithNeighbor("am"))
        assertFalse(keptWithNeighbor("know", PixelBox(435, 1200, 525, 1240)))
        assertFalse(keptWithNeighbor("jmcomic"))
        assertFalse(keptWithNeighbor("nc"))
        for (box in listOf(PixelBox(400, 800, 500, 820), PixelBox(915, 800, 1050, 860), PixelBox(940, 800, 960, 820))) {
            assertTrue(TranslationContentFilter.classifyRegion(region("word", "comic", box), defaultMeta).keepForTranslation)
        }
    }

    @Test
    fun ambiguousComicFragmentsRequireAnEdgeAndNoBubbleEvidence() {
        val text = "jrnc 叁 m1c"
        val edge = PixelBox(826, 1120, 1040, 1166)
        val candidate = region("fragment", text, edge)
        val watermark = ContentFilterCategory.WATERMARK_OR_CHROME_NOISE
        assertEquals(watermark, TranslationContentFilter.classifyRegion(candidate, defaultMeta).category)
        assertTrue(TranslationContentFilter.classifyTextOnly(text).keepForTranslation)
        val inBubble = candidate.copy(
            bubbleBoundsInFrame = edge.expand(16, 16),
            bubbleMask = Mask2D(edge.left, edge.top, 2, 2, byteArrayOf(-1, -1, -1, -1)),
            backgroundKind = BackgroundKind.SOLID_BUBBLE
        )
        assertTrue(TranslationContentFilter.classifyRegion(inBubble, defaultMeta).keepForTranslation)

        val meta = FrameCaptureMetadata(1L, 1L, 400, 600, PixelBox(0, 0, 400, 600))
        val middle = region("middle", text, PixelBox(140, 260, 250, 284))
        assertTrue(TranslationContentFilter.classifyRegion(middle, meta).keepForTranslation)
        val pixels = IntArray(400 * 600) { -1 }
        for (x in 80..340) pixels[291 * 400 + x] = 0xff000000.toInt()
        val image = ArgbImage(400, 600, pixels)
        assertEquals(watermark, TranslationContentFilter.classifyRegion(middle, meta, image = image).category)
    }

    @Test
    fun comicWatermarkRulesKeepNamesMixedSpeechAndSoundEffectsEvenAtEdges() {
        val speech = listOf(
            "Jim", "Mickey", "Alice", "Jim 君 Mic", "Hey 参 Jim", "OK だ GO", "アリス、OK？",
            "ドン！", "BAM!", "ガンッ", "comic", "I read jmcomic yesterday.", "Copy manga"
        )
        val candidates = speech.mapIndexed { i, text -> region("d$i", text, PixelBox(822, 2110, 1044, 2152)) }
        val filtered = TranslationContentFilter.filterRegionsForTranslation(candidates, defaultMeta)
        assertEquals(speech, filtered.translationItems().map { it.text })
        assertEquals(speech, TranslationContentFilter.sanitizeRequestForOnline(TranslationRequest(speech)).request.texts)
    }

    @Test
    fun classifyRegion_withPixels_distinguishesSpeechBubbleNumberFromDoorplateBadge() {
        val width = 420
        val height = 420
        val grayBg = 0xFF707070.toInt()
        val white = 0xFFFFFFFF.toInt()
        val black = 0xFF181818.toInt()
        val woodDoor = 0xFF6B4C35.toInt()
        val badgeTan = 0xFFD9C7A3.toInt()
        val pixels = IntArray(width * height) { grayBg }

        // 1. 左侧绘制带黑边的白色对白气泡（180x140），内含数字 "42"
        val bLeft = 20
        val bTop = 30
        val bRight = 200
        val bBottom = 170
        for (y in bTop..bBottom) {
            for (x in bLeft..bRight) {
                val isBorder = x <= bLeft + 3 || x >= bRight - 3 || y <= bTop + 3 || y >= bBottom - 3
                pixels[y * width + x] = if (isBorder) black else white
            }
        }
        val numInBubbleBox = PixelBox(92, 86, 128, 114)
        for (y in numInBubbleBox.top until numInBubbleBox.bottom step 6) {
            for (x in numInBubbleBox.left until numInBubbleBox.right step 6) {
                pixels[y * width + x] = black
            }
        }

        // 2. 右侧绘制木门上的小门牌底框（54x42），内含数字 "02"
        val dLeft = 260
        val dTop = 210
        val dRight = 380
        val dBottom = 380
        for (y in dTop..dBottom) {
            for (x in dLeft..dRight) {
                pixels[y * width + x] = woodDoor
            }
        }
        val pLeft = 294
        val pTop = 250
        val pRight = 346
        val pBottom = 290
        for (y in pTop..pBottom) {
            for (x in pLeft..pRight) {
                pixels[y * width + x] = badgeTan
            }
        }
        val doorplateBox = PixelBox(304, 258, 336, 282)
        for (y in doorplateBox.top until doorplateBox.bottom step 5) {
            for (x in doorplateBox.left until doorplateBox.right step 5) {
                pixels[y * width + x] = black
            }
        }

        val image = ArgbImage(width, height, pixels)
        val meta = FrameCaptureMetadata(
            frameId = 9002L,
            timestampMs = 1L,
            captureWidth = width,
            captureHeight = height,
            contentBoundsInFrame = PixelBox(0, 0, width, height)
        )

        val bubbleNum = region("r_px_bubble", "42", numInBubbleBox)
        val doorNum = region("r_px_door", "02", doorplateBox)

        assertEquals(
            ContentFilterCategory.KEEP,
            TranslationContentFilter.classifyRegion(bubbleNum, meta, image = image).category
        )
        assertEquals(
            ContentFilterCategory.STANDALONE_DOORPLATE_OR_SIGN_NUMBER,
            TranslationContentFilter.classifyRegion(doorNum, meta, image = image).category
        )
    }

    @Test
    fun mockWebServer_batchPath_excludesAllNonBodyItemsAndKeepsBodyDialogueAndNumbers() = runBlocking {
        val bubbleBox = PixelBox(180, 1280, 560, 1520)
        val mask = Mask2D(bubbleBox.left, bubbleBox.top, 2, 2, byteArrayOf(-1, -1, -1, -1))
        val regions = listOf(
            region("r_url", "https://sample-reader.example/ch/9", PixelBox(120, 130, 880, 195)),
            region("r_uncertain", "private-mirror.localdomain", PixelBox(140, 205, 620, 260)),
            region("r_clock", "10:55", PixelBox(48, 24, 150, 72)),
            region("r_battery", "98%", PixelBox(930, 24, 1020, 72)),
            region("r_page", "12/36", PixelBox(880, 2210, 1010, 2265)),
            region("r_door_01", "01", PixelBox(200, 620, 260, 670)),
            region("r_door_02", "02", PixelBox(440, 620, 500, 670)),
            region("r_door_04", "04", PixelBox(680, 620, 740, 670)),
            region("r_body_room", "去 02 号房", PixelBox(200, 900, 560, 970)),
            region("r_body_time", "Meet at 02:30", PixelBox(200, 1020, 580, 1090)),
            region("r_body_num", "42", PixelBox(330, 1370, 410, 1430)).copy(
                bubbleBoundsInFrame = bubbleBox,
                bubbleMask = mask,
                backgroundKind = BackgroundKind.SOLID_BUBBLE
            ),
            region("r_body_short", "No!", PixelBox(620, 1370, 740, 1430))
        )

        val filterResult = TranslationContentFilter.filterRegionsForTranslation(
            regions = regions,
            meta = defaultMeta,
            isOnlineTarget = true
        )
        assertEquals(4, filterResult.translatableCount)
        assertEquals(8, filterResult.filteredCount)

        // 被过滤项标记 FILTERED_NON_BODY，禁止擦除且不计入成功数
        for (entry in filterResult.filteredEntries) {
            assertEquals(RegionStatus.FILTERED_NON_BODY, entry.region.status)
            assertFalse(TranslationContentFilter.shouldEraseRegion(entry.region))
            assertFalse(TranslationContentFilter.isCountableTranslatedSuccess(entry.region))
            assertTrue(entry.region.sentToTranslatorText.isEmpty())
            assertTrue(entry.region.translatedText.isEmpty())
            assertTrue(entry.region.diagnostics?.filterCategory.orEmpty().isNotBlank())
        }

        // MockWebServer 仅返回通过过滤的 4 条译文
        dispatcherHandler = { _, _ ->
            val arr = JSONArray()
                .put(JSONObject().put("id", "r_body_room").put("translation", "去 02 号房"))
                .put(JSONObject().put("id", "r_body_time").put("translation", "02:30 见"))
                .put(JSONObject().put("id", "r_body_num").put("translation", "42"))
                .put(JSONObject().put("id", "r_body_short").put("translation", "不！"))
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json; charset=utf-8")
                .setBody(openAiContentReply(arr.toString()))
        }

        val items = filterResult.translatableRegions.map {
            TranslationItem(it.regionId, it.mergedSourceText)
        }
        val outcome = TranslatorRegistry.translateRegionsWithCache(
            items = items,
            sourceLang = LangCode.AUTO,
            targetLang = LangCode.ZH_CN,
            onlineConfig = apiConfig(),
            offline = NoOpOfflineDouble(),
            online = online,
            providerId = TranslatorRegistry.PROVIDER_ONLINE,
            cache = TranslationMemoryCache()
        ).getOrThrow()

        assertEquals(1, capturedBodies.size)
        val rawRequestBody = capturedBodies.single()
        // 非正文绝不出现在实际发出的 HTTP 请求体中
        assertFalse(rawRequestBody.contains("sample-reader.example"))
        assertFalse(rawRequestBody.contains("private-mirror.localdomain"))
        assertFalse(rawRequestBody.contains("10:55"))
        assertFalse(rawRequestBody.contains("98%"))
        assertFalse(rawRequestBody.contains("12/36"))
        assertFalse(rawRequestBody.contains("r_door_01"))
        assertFalse(rawRequestBody.contains("r_door_02"))
        assertFalse(rawRequestBody.contains("r_door_04"))
        // 正文及正文内数字必须完整送达（OpenAI messages[1].content 为转义 JSON 字符串）
        assertTrue(rawRequestBody.contains("去 02 号房"))
        assertTrue(rawRequestBody.contains("Meet at 02:30"))
        assertTrue(rawRequestBody.contains("\\\"42\\\"") || rawRequestBody.contains("\"42\""))
        assertTrue(rawRequestBody.contains("No!"))

        // 统计有效翻译成功数时仅计入正文 4 条，不包含 8 条过滤项
        val mergedForUi = filterResult.allRegionsForDisplay.map { r ->
            if (r.status == RegionStatus.FILTERED_NON_BODY) r
            else r.copy(translatedText = outcome.translationsById[r.regionId].orEmpty())
        }
        assertEquals(4, TranslationContentFilter.countTranslatedSuccess(mergedForUi))
    }

    @Test
    fun mockWebServer_singleItemAndRetryAndCachePaths_neverLeakFilteredEntries() = runBlocking {
        val cache = TranslationMemoryCache()
        val cfg = apiConfig()
        val offline = NoOpOfflineDouble()

        // 1. 单条路径：非正文单条过滤后发 0 次 HTTP 请求
        val singleUrlRegion = listOf(
            region("r_single_url", "https://addr-bar.example/page/1", PixelBox(120, 130, 860, 195))
        )
        val singleFiltered = TranslationContentFilter.filterRegionsForTranslation(singleUrlRegion, defaultMeta)
        assertEquals(0, singleFiltered.translatableCount)
        assertEquals(1, singleFiltered.filteredCount)
        val singleOutcome = TranslatorRegistry.translateRegionsWithCache(
            items = singleFiltered.translatableRegions.map { TranslationItem(it.regionId, it.mergedSourceText) },
            sourceLang = LangCode.AUTO,
            targetLang = LangCode.ZH_CN,
            onlineConfig = cfg,
            offline = offline,
            online = online,
            providerId = TranslatorRegistry.PROVIDER_ONLINE,
            cache = cache
        ).getOrThrow()
        assertTrue(capturedBodies.isEmpty())
        assertTrue(singleOutcome.translationsById.isEmpty())

        // 2. 重试路径 + 纵深防御 sanitizeRequestForOnline：即使上游在重试前误带非正文，也绝不发出
        val attempts = AtomicInteger(0)
        dispatcherHandler = { _, _ ->
            if (attempts.incrementAndGet() == 1) {
                MockResponse().setResponseCode(500).setBody("{}")
            } else {
                val arr = JSONArray()
                    .put(JSONObject().put("id", "r_retry_ok").put("translation", "去 02 号房"))
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json; charset=utf-8")
                    .setBody(openAiContentReply(arr.toString()))
            }
        }
        val retryRegions = mapOf(
            "r_retry_door" to region("r_retry_door", "02", PixelBox(500, 740, 560, 790)),
            "r_retry_ok" to region("r_retry_ok", "去 02 号房", PixelBox(220, 900, 560, 970))
        )
        val dirtyRetryRequest = TranslationRequest(
            texts = listOf("https://leaked.example/read", "02", "12/36", "mirror.internalhost", "去 02 号房"),
            sourceLang = LangCode.AUTO,
            targetLang = LangCode.ZH_CN,
            items = listOf(
                TranslationItem("r_retry_url", "https://leaked.example/read"),
                TranslationItem("r_retry_door", "02"),
                TranslationItem("r_retry_page", "12/36"),
                TranslationItem("r_retry_uncertain", "mirror.internalhost"),
                TranslationItem("r_retry_ok", "去 02 号房")
            )
        )
        val sanitized = TranslationContentFilter.sanitizeRequestForOnline(
            request = dirtyRetryRequest,
            meta = defaultMeta,
            regionById = retryRegions
        )
        assertEquals(listOf(4), sanitized.keptIndices)
        assertEquals(listOf("去 02 号房"), sanitized.request.texts)

        // 模拟失败后重试一次
        val firstAttempt = online.translateBatch(sanitized.request, cfg)
        assertTrue(firstAttempt.isFailure)
        val secondAttempt = online.translateBatch(sanitized.request, cfg)
        assertEquals(listOf("去 02 号房"), secondAttempt.getOrThrow())
        assertEquals(2, capturedBodies.size)
        for (body in capturedBodies) {
            assertFalse(body.contains("leaked.example"))
            assertFalse(body.contains("r_retry_door"))
            assertFalse(body.contains("12/36"))
            assertFalse(body.contains("mirror.internalhost"))
            assertTrue(body.contains("去 02 号房"))
        }

        // 3. 缓存路径：预置 URL/门牌缓存不会被返回，也不会产生 HTTP 请求或写入缓存
        capturedBodies.clear()
        val mixedCacheRegions = listOf(
            region("r_cache_url", "https://cached-url.example/1", PixelBox(120, 130, 860, 195)),
            region("r_cache_door", "04", PixelBox(500, 740, 560, 790)),
            region("r_cache_body", "はい", PixelBox(260, 1100, 360, 1160))
        )
        val filteredCache = TranslationContentFilter.filterRegionsForTranslation(mixedCacheRegions, defaultMeta)
        val outbound = TranslationContentFilter.filterOutboundItems(
            items = filteredCache.translatableRegions.map { TranslationItem(it.regionId, it.mergedSourceText) },
            meta = defaultMeta,
            isOnlineTarget = true,
            regionById = mixedCacheRegions.associateBy { it.regionId }
        )
        assertEquals(listOf("r_cache_body"), outbound.allowedItems.map { it.regionId })
        assertTrue(outbound.blockedItems.isEmpty())

        dispatcherHandler = { _, _ ->
            val arr = JSONArray()
                .put(JSONObject().put("id", "r_cache_body").put("translation", "好的"))
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json; charset=utf-8")
                .setBody(openAiContentReply(arr.toString()))
        }
        val firstCacheRun = TranslatorRegistry.translateRegionsWithCache(
            items = outbound.allowedItems,
            sourceLang = LangCode.JA,
            targetLang = LangCode.ZH_CN,
            onlineConfig = cfg,
            offline = offline,
            online = online,
            providerId = TranslatorRegistry.PROVIDER_ONLINE,
            cache = cache
        ).getOrThrow()
        assertEquals("好的", firstCacheRun.translationsById["r_cache_body"])
        assertFalse(firstCacheRun.translationsById.containsKey("r_cache_url"))
        assertFalse(firstCacheRun.translationsById.containsKey("r_cache_door"))
        assertEquals(1, cache.size())
        assertEquals(1, capturedBodies.size)
        assertFalse(capturedBodies.single().contains("cached-url.example"))
        assertFalse(capturedBodies.single().contains("r_cache_door"))

        // 再次翻译相同帧：正文命中缓存（0 新增 HTTP 请求），URL/门牌仍被过滤且不在结果中
        val secondCacheRun = TranslatorRegistry.translateRegionsWithCache(
            items = outbound.allowedItems,
            sourceLang = LangCode.JA,
            targetLang = LangCode.ZH_CN,
            onlineConfig = cfg,
            offline = offline,
            online = online,
            providerId = TranslatorRegistry.PROVIDER_ONLINE,
            cache = cache
        ).getOrThrow()
        assertEquals(1, capturedBodies.size)
        assertTrue("r_cache_body" in secondCacheRun.cachedRegionIds)
        assertEquals(1, cache.size())
    }

    @Test
    fun sanitizeRequestForOnline_textOnlyDefenseInDepth_keepsPlainDigitsAndShortText() {
        val request = TranslationRequest(
            texts = listOf(
                "https://bad.example.com/read",
                "unknown.internal",
                "12/36",
                "10:55 5G 98%",
                "42",
                "去 02 号房",
                "No!",
                "坐！"
            ),
            sourceLang = LangCode.AUTO,
            targetLang = LangCode.ZH_CN
        )
        val sanitized = TranslationContentFilter.sanitizeRequestForOnline(request)
        assertEquals(listOf("42", "去 02 号房", "No!", "坐！"), sanitized.request.texts)
        assertEquals(listOf(4, 5, 6, 7), sanitized.keptIndices)
        assertEquals(ContentFilterCategory.UI_URL_OR_DOMAIN, sanitized.blockedByIndex[0]?.category)
        assertEquals(ContentFilterCategory.UNCERTAIN_UI_ADDRESS, sanitized.blockedByIndex[1]?.category)
        assertEquals(ContentFilterCategory.READER_PAGE_NUMBER, sanitized.blockedByIndex[2]?.category)
        assertEquals(ContentFilterCategory.SYSTEM_BAR_OR_NAV_CONTROL, sanitized.blockedByIndex[3]?.category)
    }

    @Test
    fun mockWebServer_deepLAndCustomJson_alsoExcludeFilteredItemsFromOutboundBody() = runBlocking {
        val rawReq = TranslationRequest(
            texts = listOf("https://top-bar.example/page", "去 02 号房", "12/36"),
            sourceLang = LangCode.AUTO,
            targetLang = LangCode.ZH_CN
        )
        val sanitized = TranslationContentFilter.sanitizeRequestForOnline(rawReq)
        assertEquals(listOf("去 02 号房"), sanitized.request.texts)

        dispatcherHandler = { request, _ ->
            if (request.path == "/v2/translate") {
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"translations":[{"text":"Go to room 02"}]}""")
            } else {
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"translations":["Go to room 02"]}""")
            }
        }

        val deepLCfg = apiConfig(ApiProtocol.DEEPL, "/v2/translate")
        val customCfg = apiConfig(ApiProtocol.CUSTOM_JSON, "/custom").copy(
            requestBodyTemplate = TranslatorConfig.DEFAULT_JSON_BODY_TEMPLATE,
            responseJsonPath = "translations"
        )
        assertEquals(listOf("Go to room 02"), online.translateBatch(sanitized.request, deepLCfg).getOrThrow())
        assertEquals(listOf("Go to room 02"), online.translateBatch(sanitized.request, customCfg).getOrThrow())
        assertEquals(2, capturedBodies.size)
        for (body in capturedBodies) {
            assertFalse(body.contains("top-bar.example"))
            assertFalse(body.contains("12/36"))
            assertTrue(body.contains("去 02 号房"))
        }
    }

    @Test
    fun completeOcrVariantsAreBlockedInRequestsHistoryAndRetries() = runBlocking {
        val marks = listOf("JMEOMIC", "ＪＭＥＯＭＩＥ", "jneomie", "J M · C 0 M 1 C", "18-comic", "jrnc0m1c", "JMC?MIC", "JME?MIC")
        val allowed = TranslationItem("fresh", "Good morning!")
        val stale = TranslationItem("old", marks.first())
        val answer = stale.copy(text = "unwanted-result")
        val turn = TranslationHistoryTurn("oldPage", listOf(stale), listOf(answer))
        val items = marks.mapIndexed { i, s -> TranslationItem("logo$i", s) } + allowed
        val request = TranslationRequest(
            texts = items.map { it.text }, items = items, historyTurns = listOf(turn),
            visionImageDataUrl = "data:image/jpeg;base64,QUJD"
        )
        val cleaned = TranslationContentFilter.sanitizeRequestForOnline(request)
        assertEquals(listOf(allowed), cleaned.request.items)
        assertEquals(listOf(marks.size), cleaned.keptIndices)
        assertTrue(cleaned.request.historyTurns.isEmpty())
        assertEquals(null, cleaned.request.visionImageDataUrl)
        val misaligned = request.copy(texts = listOf(allowed.text), items = listOf(stale))
        assertTrue(TranslationContentFilter.sanitizeRequestForOnline(misaligned).request.items.isEmpty())
        dispatcherHandler = { _, _ ->
            MockResponse().setBody(openAiContentReply(if (capturedBodies.size == 1) "{}" else """{"fresh":"早安"}"""))
        }
        val result = ConfigurableApiTranslator(defaultParseRetries = 1)
            .translateBatch(request, apiConfig().copy(onlineOnlyEnabled = true)).getOrThrow()
        assertEquals(List(marks.size) { "" } + "早安", result)
        assertEquals(2, capturedBodies.size)
        for (body in capturedBodies) {
            assertTrue(body.contains(allowed.text))
            assertFalse(body.contains("unwanted-result") || body.contains("base64"))
            assertTrue(marks.none { body.contains(it) })
        }
    }

    @Test
    fun translucentEdgeFragmentsUsePixelsAndRespectBubbleAndTextEvidence() {
        val box = PixelBox(985, 1190, 1065, 1230)
        fun striped(fg: Int, bg: Int): ArgbImage {
            val p = IntArray(defaultMeta.captureWidth * defaultMeta.captureHeight) { bg }
            for (y in box.top until box.bottom) for (x in box.left until box.right step 3) {
                p[y * defaultMeta.captureWidth + x] = fg
            }
            return ArgbImage(defaultMeta.captureWidth, defaultMeta.captureHeight, p)
        }
        val faint = striped(0xffc4c4c4.toInt(), -1)
        val dark = striped(0xff4a4a4a.toInt(), 0xff000000.toInt())
        val opaque = striped(0xff000000.toInt(), -1)
        val parts = listOf("mcmi", "?mic", "nic", "omic", "emie", "jmco", "@mi", "om", "mcomid", "mic", "ncomic", "omi", "mi")
        for (text in parts) {
            val r = region("part", text, box)
            assertTrue(text, TranslationContentFilter.classifyTextOnly(text).keepForTranslation)
            assertTrue(text, TranslationContentFilter.classifyRegion(r, defaultMeta, image = opaque).keepForTranslation)
            for (image in listOf(faint, dark)) {
                val result = TranslationContentFilter.filterRegionsForTranslation(listOf(r), defaultMeta, image = image)
                assertTrue(text, result.translationItems().isEmpty())
                assertFalse(TranslationContentFilter.shouldEraseRegion(result.filteredEntries.single().region))
                assertEquals(listOf(box), result.visionWatermarkBoxes())
                val inBubble = r.copy(bubbleBoundsInFrame = box.expand(15, 15),
                    bubbleMask = Mask2D(box.left, box.top, 1, 1, byteArrayOf(-1)),
                    backgroundKind = BackgroundKind.SOLID_BUBBLE)
                assertTrue(TranslationContentFilter.classifyRegion(inBubble, defaultMeta, image = image).keepForTranslation)
            }
        }
        for (word in listOf("NO", "OK", "ME", "MINA", "Nico", "Jimmy", "Mic!", "Mi casa", "my comic", "ね", "好")) {
            assertTrue(word, TranslationContentFilter.classifyRegion(region("body", word, box), defaultMeta,
                image = faint).keepForTranslation)
        }
    }

    @Test
    fun joinedSideFragmentsRequireAlignedBoxesAndVisionMaskClipsToPrivateCrop() {
        val left = region("left", "jmco", PixelBox(957, 701, 1015, 726))
        val right = region("right", "nic", PixelBox(1020, 700, 1069, 726))
        val blocked = TranslationContentFilter.filterRegionsForTranslation(listOf(left, right), defaultMeta)
        assertEquals(2, blocked.filteredCount)
        val split = TranslationContentFilter.filterRegionsForTranslation(
            listOf(left, right.copy(sourceBoundsInFrame = PixelBox(1020, 745, 1069, 771))), defaultMeta)
        assertEquals(2, split.translatableCount)
        val crop = PixelBox(900, 710, 1060, 780)
        assertEquals(listOf(PixelBox(52, 0, 120, 21), PixelBox(115, 0, 160, 21)),
            VisionContextEncoder.watermarkRects(crop, blocked.visionWatermarkBoxes()))
        assertTrue(VisionContextEncoder.watermarkRects(PixelBox(0, 25, 50, 70),
            blocked.visionWatermarkBoxes()).isEmpty())
    }

    private fun region(id: String, text: String, box: PixelBox): TextRegion = TextRegion(
        regionId = id,
        frameId = defaultMeta.frameId,
        rawOcrText = text,
        mergedSourceText = text,
        sourceBoundsInFrame = box
    )

    private fun apiConfig(
        protocol: ApiProtocol = ApiProtocol.OPENAI_COMPAT,
        path: String = "/v1/chat/completions"
    ): TranslatorConfig = TranslatorConfig(
        enabled = true,
        protocol = protocol,
        endpointUrl = server.url(path).toString(),
        apiKey = "test-secret-key-do-not-leak",
        modelOrAppId = "mock-model",
        timeoutMillis = 5_000L
    )

    private fun openAiContentReply(content: String): String = JSONObject()
        .put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", content))))
        .toString()

    private class NoOpOfflineDouble : TranslationEngine {
        override val id = TranslatorRegistry.PROVIDER_OFFLINE
        override val displayName = "离线替身"
        override val description = ""
        override fun isConfigured(config: TranslatorConfig) = true
        override suspend fun translateBatch(
            request: TranslationRequest,
            config: TranslatorConfig
        ): Result<List<String>> = Result.success(request.texts.map { "offline:$it" })
    }
}
