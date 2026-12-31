package com.screentrans.app.ocr

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.ComicDetectorHints
import com.screentrans.app.model.DetectorBubbleHint
import com.screentrans.app.model.DetectorLineHint
import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.LangCode
import com.screentrans.app.model.Mask2D
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.TextRegion
import com.screentrans.app.ocr.b3.B3AutoOcrRouter
import com.screentrans.app.ocr.b3.B3DetectionOutput
import com.screentrans.app.ocr.b3.B3ModelDriver
import com.screentrans.app.ocr.b3.B3RecognitionOutput
import com.screentrans.app.ocr.b3.B3RouterConfig
import com.screentrans.app.ocr.b3.B3SessionMemory
import com.screentrans.app.ocr.b3.DetectedRegionLanguage
import com.screentrans.app.ocr.b3.OcrModelFamily
import com.screentrans.app.ocr.b3.RegionTranslationDecision
import com.screentrans.app.ocr.b3.SourceScriptChoice
import com.screentrans.app.ocr.b3.looksSuspiciousForFamily
import com.screentrans.app.ocr.b3.looksSuspiciousForLine
import com.screentrans.app.ocr.b3.scoreCandidateText
import com.screentrans.app.ocr.comic.ReaderViewport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class B3AutoOcrRouterTest {

    private data class ScriptedLine(
        val hint: DetectorLineHint,
        val jpOutput: String,
        val koOutput: String
    )

    private class FakeB3ModelDriver(
        var b2Enabled: Boolean = true,
        var available: Set<OcrModelFamily> = setOf(OcrModelFamily.JP_ZH_EN, OcrModelFamily.KO_EN),
        var sharedDetector: Boolean = true,
        var baseFallbackRegions: List<TextRegion> = emptyList()
    ) : B3ModelDriver {
        var scriptedLines: List<ScriptedLine> = emptyList()
        var onRecognizeHook: ((OcrModelFamily, List<DetectorLineHint>) -> Unit)? = null

        val detectCalls = mutableListOf<OcrModelFamily>()
        val recognizeCalls = mutableListOf<Pair<OcrModelFamily, List<PixelBox>>>()
        val baseFallbackCalls = mutableListOf<OcrScript>()

        fun resetCounters() {
            detectCalls.clear()
            recognizeCalls.clear()
            baseFallbackCalls.clear()
        }

        fun linesRecognizedBy(family: OcrModelFamily): List<PixelBox> =
            recognizeCalls.filter { it.first == family }.flatMap { it.second }

        fun recognizeCallCount(family: OcrModelFamily): Int =
            recognizeCalls.count { it.first == family }

        override fun isB2Enabled(): Boolean = b2Enabled

        override fun availableFamilies(): Set<OcrModelFamily> = available

        override fun sharesDetector(a: OcrModelFamily, b: OcrModelFamily): Boolean = sharedDetector

        override suspend fun detect(
            image: ArgbImage,
            bounds: PixelBox,
            family: OcrModelFamily,
            isStillValid: () -> Boolean
        ): B3DetectionOutput {
            checkOcrFrame(isStillValid)
            detectCalls.add(family)
            val lines = scriptedLines.map { it.hint }
            val bubbles = lines.mapIndexed { idx, line ->
                DetectorBubbleHint(
                    bubbleId = line.bubbleId ?: (idx + 1),
                    bounds = line.bounds.expand(8, 8).clampTo(bounds),
                    confidence = 0.95f
                )
            }
            return B3DetectionOutput(
                hints = ComicDetectorHints(bubbles = bubbles, lines = lines),
                lines = lines,
                detectorMs = 12L,
                thermalLabel = "NORMAL",
                sharedDetector = sharedDetector
            )
        }

        override suspend fun recognizeLines(
            image: ArgbImage,
            lines: List<DetectorLineHint>,
            family: OcrModelFamily,
            isStillValid: () -> Boolean
        ): B3RecognitionOutput {
            checkOcrFrame(isStillValid)
            onRecognizeHook?.invoke(family, lines)
            recognizeCalls.add(family to lines.map { it.bounds })
            val byBox = scriptedLines.associateBy { it.hint.bounds }
            val texts = lines.map { line ->
                val spec = byBox[line.bounds]
                when (family) {
                    OcrModelFamily.JP_ZH_EN -> spec?.jpOutput.orEmpty()
                    OcrModelFamily.KO_EN -> spec?.koOutput.orEmpty()
                    OcrModelFamily.MLKIT_BASE -> spec?.jpOutput.orEmpty()
                }
            }
            return B3RecognitionOutput(
                texts = texts,
                recognizerMs = 8L * lines.size,
                bucketCount = 1,
                paddingSavingsPercent = 25,
                edgeReOcrCount = 0,
                packId = family.id,
                packVersion = "1.0"
            )
        }

        override suspend fun recognizeWithBaseFallback(
            image: ArgbImage,
            meta: FrameCaptureMetadata,
            script: OcrScript,
            isStillValid: () -> Boolean
        ): List<TextRegion> {
            checkOcrFrame(isStillValid)
            baseFallbackCalls.add(script)
            return baseFallbackRegions
        }
    }

    private fun whiteCanvas(width: Int = 640, height: Int = 960): ArgbImage =
        ArgbImage(width, height, IntArray(width * height) { 0xFFFFFFFF.toInt() })

    private fun frameMeta(frameId: Long, width: Int = 640, height: Int = 960): FrameCaptureMetadata =
        FrameCaptureMetadata(
            frameId = frameId,
            timestampMs = frameId * 1_000L,
            captureWidth = width,
            captureHeight = height,
            contentBoundsInFrame = PixelBox(0, 0, width, height)
        )

    private fun solidMask(box: PixelBox, alphaValue: Int = 210): Mask2D =
        Mask2D(
            originX = box.left,
            originY = box.top,
            width = box.width,
            height = box.height,
            alpha = ByteArray(box.width * box.height) { alphaValue.toByte() }
        )

    private fun makeHorizontalLines(
        specs: List<Pair<String, String>>,
        confidence: Float = 0.94f,
        withMasks: Boolean = false
    ): List<ScriptedLine> = specs.mapIndexed { idx, (jp, ko) ->
        val top = 40 + idx * 140
        val box = PixelBox(40, top, 360, top + 44)
        val hint = DetectorLineHint(
            bounds = box,
            bubbleId = idx + 1,
            confidence = confidence,
            glyphMask = if (withMasks) solidMask(box, alphaValue = 180 + idx * 10) else null
        )
        ScriptedLine(hint = hint, jpOutput = jp, koOutput = ko)
    }

    private fun makeVerticalLines(
        specs: List<Pair<String, String>>,
        confidence: Float = 0.95f
    ): List<ScriptedLine> = specs.mapIndexed { idx, (jp, ko) ->
        val left = 60 + idx * 110
        val box = PixelBox(left, 80, left + 40, 320)
        val hint = DetectorLineHint(
            bounds = box,
            bubbleId = idx + 1,
            confidence = confidence,
            glyphMask = solidMask(box)
        )
        ScriptedLine(hint = hint, jpOutput = jp, koOutput = ko)
    }

    @Test
    fun coldStartJapaneseSharesSingleDetectorAndNeverDoubleRecognizesSampledLines() = runBlocking {
        val driver = FakeB3ModelDriver(sharedDetector = true)
        // 横排日语行，验证绝不依赖“竖排=日语”硬编码
        driver.scriptedLines = makeHorizontalLines(
            listOf(
                "おはよう！" to "ㄱㄴㄷ",
                "今日はいい天気だね" to "기기기기",
                "早く行こう！" to "|||",
                "何だこれ？" to "",
                "待ってくれ！" to "ㅁㅇㅏ",
                "大丈夫だよ" to "||"
            )
        )
        val router = B3AutoOcrRouter(driver)
        val result = router.routeFrame(
            image = whiteCanvas(),
            meta = frameMeta(1L),
            choice = SourceScriptChoice.AUTO,
            targetLang = LangCode.ZH_CN
        )

        assertEquals(1, driver.detectCalls.size)
        assertTrue(result.summary.sharedDetectorUsed)
        assertEquals(OcrModelFamily.JP_ZH_EN, result.summary.primaryFamily)
        assertEquals(DetectedRegionLanguage.JA, result.summary.dominantLanguage)
        assertEquals(4, result.summary.sampledLineCount)
        assertEquals(0, result.summary.secondaryReOcrCount)
        assertFalse(result.summary.switchedThisPage)
        assertFalse(result.summary.isMixedPage)
        assertEquals("自动识别 · 本页日语为主", result.summary.statusText)

        // 抽样过的 4 行复用结果，主模型总共只识别 6 行且无任何重复框
        val jpRecognized = driver.linesRecognizedBy(OcrModelFamily.JP_ZH_EN)
        assertEquals(6, jpRecognized.size)
        assertEquals(6, jpRecognized.toSet().size)
        assertEquals(4, driver.linesRecognizedBy(OcrModelFamily.KO_EN).size)
        assertEquals(6, result.regions.size)

        val snap = router.sessionMemory.snapshot()
        assertEquals(OcrModelFamily.JP_ZH_EN, snap.primaryFamily)
        assertEquals(DetectedRegionLanguage.JA, snap.dominantLanguage)
        assertEquals(1, snap.consecutiveValidPages)
    }

    @Test
    fun coldStartKoreanVerticalLinesSelectsKoEnWithoutOrientationBias() = runBlocking {
        val driver = FakeB3ModelDriver(sharedDetector = true)
        // 竖排韩语行，验证绝不硬编码“横排=韩语”
        driver.scriptedLines = makeVerticalLines(
            listOf(
                "口三丁" to "안녕하세요!",
                "一工口" to "잠깐만요!",
                "|||" to "무슨 일이야?",
                "ロニ" to "빨리 가자!",
                "" to "정말 괜찮아?"
            )
        )
        val router = B3AutoOcrRouter(driver)
        val result = router.routeFrame(
            image = whiteCanvas(),
            meta = frameMeta(2L),
            choice = SourceScriptChoice.AUTO,
            targetLang = LangCode.ZH_CN
        )

        assertEquals(1, driver.detectCalls.size)
        assertTrue(result.summary.sharedDetectorUsed)
        assertEquals(OcrModelFamily.KO_EN, result.summary.primaryFamily)
        assertEquals(DetectedRegionLanguage.KO, result.summary.dominantLanguage)
        assertEquals(4, result.summary.sampledLineCount)
        assertEquals(0, result.summary.secondaryReOcrCount)
        assertEquals("自动识别 · 本页韩语为主", result.summary.statusText)

        val koRecognized = driver.linesRecognizedBy(OcrModelFamily.KO_EN)
        assertEquals(5, koRecognized.size)
        assertEquals(5, koRecognized.toSet().size)
        assertEquals(5, result.regions.size)
    }

    @Test
    fun hotPathConsecutiveSameLanguagePagesMakeZeroSecondaryCalls() = runBlocking {
        val driver = FakeB3ModelDriver(sharedDetector = true)
        val router = B3AutoOcrRouter(driver)

        driver.scriptedLines = makeHorizontalLines(
            listOf(
                "おはよう！" to "ㄱㄴㄷ",
                "今日は学校へ行く" to "ㅁㅇ",
                "行こう！" to "||"
            )
        )
        router.routeFrame(whiteCanvas(), frameMeta(1L), SourceScriptChoice.AUTO, LangCode.ZH_CN)
        driver.resetCounters()

        // 连续第 2、3 页均为干净日语页
        for (page in 2L..3L) {
            driver.scriptedLines = makeHorizontalLines(
                listOf(
                    "ちょっと待って！" to "ㄱㄴ",
                    "本当に大丈夫？" to "|||",
                    "わかってるよ" to ""
                )
            )
            val result = router.routeFrame(whiteCanvas(), frameMeta(page), SourceScriptChoice.AUTO, LangCode.ZH_CN)
            assertEquals(OcrModelFamily.JP_ZH_EN, result.summary.primaryFamily)
            assertEquals(DetectedRegionLanguage.JA, result.summary.dominantLanguage)
            assertEquals(0, result.summary.sampledLineCount)
            assertEquals(0, result.summary.secondaryReOcrCount)
            assertFalse(result.summary.switchedThisPage)
        }

        assertEquals(2, driver.detectCalls.size)
        assertEquals(2, driver.recognizeCallCount(OcrModelFamily.JP_ZH_EN))
        assertEquals(0, driver.recognizeCallCount(OcrModelFamily.KO_EN))
        assertEquals(3, router.sessionMemory.snapshot().consecutiveValidPages)
    }

    @Test fun toolbarVotesCannotPinJapaneseWhenSwitchingToKorean() = runBlocking {
        val driver = FakeB3ModelDriver()
        val router = B3AutoOcrRouter(driver)
        val jp = OcrModelFamily.JP_ZH_EN
        val ko = OcrModelFamily.KO_EN
        driver.scriptedLines = makeHorizontalLines(listOf("こんにちは" to "", "行こう！" to ""))
        router.routeFrame(whiteCanvas(), frameMeta(1), SourceScriptChoice.AUTO, LangCode.ZH_CN)
        assertEquals(jp, router.sessionMemory.snapshot().primaryFamily)
        val img = whiteCanvas()
        for (y in 0 until 72) for (x in 0 until 640) {
            img.setPixel(x, y, if (y in 20..50 && x % 120 in 15..45) -1 else 0xff151515.toInt())
        }
        fun line(x: Int, y: Int, a: String, b: String) =
            ScriptedLine(DetectorLineHint(PixelBox(x, y, x + 90, y + 26)), a, b)
        val controls = listOf(line(20, 20, "保存", ""), line(180, 20, "返回", ""), line(390, 20, "新增", ""))
        driver.resetCounters()
        driver.scriptedLines = controls + listOf(line(110, 250, "", "여기요"), line(280, 410, "口一", "안녕하세요"))
        val page = router.routeFrame(img, frameMeta(2), SourceScriptChoice.AUTO, LangCode.ZH_CN)
        assertTrue(page.summary.switchedThisPage)
        assertEquals(ko, page.summary.primaryFamily)
        assertEquals(ko, router.sessionMemory.snapshot().primaryFamily)
        assertEquals(2, page.summary.sampledLineCount)
        assertEquals(2, driver.linesRecognizedBy(ko).distinct().size)
        assertTrue(driver.recognizeCalls.flatMap { it.second }.all { it.top >= 72 })

        driver.resetCounters()
        driver.scriptedLines = controls + listOf(line(80, 240, "大丈夫だよ", "ㄱ"), line(120, 380, "元気です", ""))
        assertEquals(jp, router.routeFrame(img, frameMeta(3), SourceScriptChoice.AUTO, LangCode.ZH_CN).summary.primaryFamily)
        driver.resetCounters()
        router.routeFrame(img, frameMeta(4), SourceScriptChoice.AUTO, LangCode.ZH_CN)
        assertEquals(0, driver.recognizeCallCount(ko))
    }

    @Test fun clearKoreanProbesDiscountTinySymbolsAndDigitNoiseButKeepJapaneseAndChineseBodyText() = runBlocking {
        suspend fun route(first: String, second: String, shortProbe: Boolean = false): OcrModelFamily? {
            val driver = FakeB3ModelDriver()
            val router = B3AutoOcrRouter(driver)
            router.sessionMemory.recordValidPage(OcrModelFamily.JP_ZH_EN, DetectedRegionLanguage.JA, 0.95f)
            driver.scriptedLines = listOf(
                ScriptedLine(DetectorLineHint(PixelBox(70, 160, 350, 220)), "?", "기다려요"),
                ScriptedLine(DetectorLineHint(PixelBox(70, 240, 350, 300)), "", if (shortProbe) "네!" else "어디야"),
                ScriptedLine(DetectorLineHint(PixelBox(70, 400, 350, 460)), first, ""),
                ScriptedLine(DetectorLineHint(PixelBox(70, 480, 350, 540)), second, ""),
                ScriptedLine(DetectorLineHint(PixelBox(510, 180, 530, 194)), "文字", ""),
                ScriptedLine(DetectorLineHint(PixelBox(510, 280, 530, 294)), "時計", ""),
                ScriptedLine(DetectorLineHint(PixelBox(510, 380, 530, 394)), "", ""),
                ScriptedLine(DetectorLineHint(PixelBox(510, 480, 530, 494)), "", "")
            )
            val result = router.routeFrame(whiteCanvas(), frameMeta(2), SourceScriptChoice.AUTO, LangCode.ZH_CN)
            assertEquals(2, result.summary.sampledLineCount)
            return result.summary.primaryFamily
        }
        assertEquals(OcrModelFamily.KO_EN, route("3門山6", "山4雨"))
        assertEquals(OcrModelFamily.JP_ZH_EN, route("3門山6", "山4雨", shortProbe = true))
        assertEquals(OcrModelFamily.JP_ZH_EN, route("まだかな？", "もうすぐだよ"))
        assertEquals(OcrModelFamily.JP_ZH_EN, route("你好", "明天再见"))
    }

    @Test fun readerInsetsScaleButDoNotClipImmersivePagesOrExplicitSelections() {
        val image = whiteCanvas(400, 600)
        val meta = frameMeta(1, 400, 600).copy(screenWidth = 800, screenHeight = 1200,
            safeScreenBounds = PixelBox(0, 40, 800, 1140))
        assertEquals(meta.contentBoundsInFrame, ReaderViewport.autoBounds(image, meta))
        for (y in 0 until 600) for (x in 0 until 400) {
            if (y < 20 || y >= 570) image.setPixel(x, y, 0xff282828.toInt())
        }
        assertEquals(PixelBox(0, 20, 400, 570), ReaderViewport.autoBounds(image, meta))
        val roi = PixelBox(80, 0, 260, 180)
        assertEquals(roi, ReaderViewport.autoBounds(image, meta.copy(contentBoundsInFrame = roi)))
        assertEquals(meta.contentBoundsInFrame, ReaderViewport.autoBounds(image, frameMeta(2, 400, 600)))
    }

    @Test fun toolbarSpanningDarkGuttersAndBrightPageIsRecognizedWithoutTrimmingPanelRules() {
        val frame = PixelBox(0, 0, 600, 500)
        val image = ArgbImage(600, 500, IntArray(600 * 500) { i ->
            val x = i % 600
            val y = i / 600
            when {
                y in 14..28 && x in 240..315 -> -1
                y < 45 -> 0xff383838.toInt()
                x in 130..469 -> -1
                else -> 0xff161616.toInt()
            }
        })
        assertEquals(frame.copy(top = 45), ReaderViewport.contentBounds(image, frame))
        for (y in 0 until 45) for (x in 0 until 600) {
            image.setPixel(x, y, if (y < 15) -1 else 0xff383838.toInt())
        }
        assertEquals(frame, ReaderViewport.contentBounds(image, frame))
    }

    @Test fun coldSampleIncludesJoinedFragmentsWithinOriginalLimit() = runBlocking {
        val driver = FakeB3ModelDriver()
        val router = B3AutoOcrRouter(driver)
        val fragment = ScriptedLine(DetectorLineHint(PixelBox(98, 105, 124, 135)), "?", "사락")
        driver.scriptedLines = listOf(
            ScriptedLine(DetectorLineHint(PixelBox(20, 205, 200, 260)), "", "여기는"),
            fragment
        )
        router.routeFrame(letteringPage(true), frameMeta(1, 300, 300), SourceScriptChoice.AUTO,
            LangCode.ZH_CN, B3RouterConfig(sampleLineCount = 1))
        assertEquals(listOf(fragment.hint.bounds), driver.recognizeCalls.first { it.first == OcrModelFamily.KO_EN }.second)
    }

    @Test fun hotProbeIncludesSupplementalKoreanWithoutReplacingExistingEvidence() = runBlocking {
        val driver = FakeB3ModelDriver()
        val router = B3AutoOcrRouter(driver)
        router.sessionMemory.recordValidPage(OcrModelFamily.JP_ZH_EN, DetectedRegionLanguage.JA, 0.95f)
        val body = ScriptedLine(DetectorLineHint(PixelBox(185, 180, 230, 227)), "", "")
        driver.scriptedLines = listOf(body)
        driver.onRecognizeHook = { family, lines ->
            if (family == OcrModelFamily.KO_EN) {
                val newLine = lines.single { it.supplementalGlow }
                driver.scriptedLines = listOf(body, ScriptedLine(newLine, "", "살짝"))
            }
        }
        val result = router.routeFrame(letteringPage(true), frameMeta(2, 300, 300),
            SourceScriptChoice.AUTO, LangCode.ZH_CN)
        assertTrue(result.summary.switchedThisPage)
        assertEquals(OcrModelFamily.KO_EN, result.summary.primaryFamily)
        assertEquals(2, driver.linesRecognizedBy(OcrModelFamily.KO_EN).size)
        assertEquals("살짝", result.regions.single().mergedSourceText)
    }

    @Test
    fun samePageCrossLanguageSwitchJaToKoAndBackToJa() = runBlocking {
        val driver = FakeB3ModelDriver(sharedDetector = true)
        val router = B3AutoOcrRouter(driver)

        // Page 1: JA 冷启动建立记忆
        driver.scriptedLines = makeHorizontalLines(
            listOf(
                "おはよう！" to "ㄱㄴㄷ",
                "今日はどう？" to "ㅁㅇ",
                "元気だよ！" to "||"
            )
        )
        val p1 = router.routeFrame(whiteCanvas(), frameMeta(1L), SourceScriptChoice.AUTO, LangCode.ZH_CN)
        assertEquals(OcrModelFamily.JP_ZH_EN, p1.summary.primaryFamily)

        // Page 2: 直接切到韩漫 -> 当页触发 2 行探针并即时切至 KO_EN
        driver.resetCounters()
        driver.scriptedLines = makeHorizontalLines(
            listOf(
                "口三丁" to "안녕하세요!",
                "一工口" to "잠깐만요!",
                "ロニ" to "무슨 일이야?",
                "|||" to "빨리 도망쳐!"
            )
        )
        val p2 = router.routeFrame(whiteCanvas(), frameMeta(2L), SourceScriptChoice.AUTO, LangCode.ZH_CN)
        assertEquals(1, driver.detectCalls.size)
        assertTrue(p2.summary.switchedThisPage)
        assertEquals(OcrModelFamily.KO_EN, p2.summary.primaryFamily)
        assertEquals(DetectedRegionLanguage.KO, p2.summary.dominantLanguage)
        assertEquals(2, p2.summary.sampledLineCount)
        assertEquals("自动识别 · 本页韩语为主", p2.summary.statusText)
        val p2Texts = p2.regions.map { it.mergedSourceText }.toSet()
        assertTrue("안녕하세요!" in p2Texts)
        assertTrue("빨리 도망쳐!" in p2Texts)
        // KO_EN 探针 2 行 + 剩余 2 行，绝不重复识别同一行
        val koLinesP2 = driver.linesRecognizedBy(OcrModelFamily.KO_EN)
        assertEquals(4, koLinesP2.size)
        assertEquals(4, koLinesP2.toSet().size)

        // Page 3: 连续韩漫热路径，零次调用 JP_ZH_EN
        driver.resetCounters()
        driver.scriptedLines = makeHorizontalLines(
            listOf(
                "口二" to "여기가 어디야?",
                "一工" to "조심해!"
            )
        )
        val p3 = router.routeFrame(whiteCanvas(), frameMeta(3L), SourceScriptChoice.AUTO, LangCode.ZH_CN)
        assertEquals(OcrModelFamily.KO_EN, p3.summary.primaryFamily)
        assertEquals(0, driver.recognizeCallCount(OcrModelFamily.JP_ZH_EN))
        assertFalse(p3.summary.switchedThisPage)

        // Page 4: 再切回日漫 -> 当页即时切回 JP_ZH_EN
        driver.resetCounters()
        driver.scriptedLines = makeHorizontalLines(
            listOf(
                "ただいま！" to "ㄱㄴㄷ",
                "おかえりなさい！" to "ㅁㅇㅏ",
                "ご飯できてるよ" to "|||"
            )
        )
        val p4 = router.routeFrame(whiteCanvas(), frameMeta(4L), SourceScriptChoice.AUTO, LangCode.ZH_CN)
        assertEquals(1, driver.detectCalls.size)
        assertTrue(p4.summary.switchedThisPage)
        assertEquals(OcrModelFamily.JP_ZH_EN, p4.summary.primaryFamily)
        assertEquals(DetectedRegionLanguage.JA, p4.summary.dominantLanguage)
        assertEquals("自动识别 · 本页日语为主", p4.summary.statusText)
        assertTrue("ただいま！" in p4.regions.map { it.mergedSourceText })
    }

    @Test
    fun highConfidenceWrongModelLockInEscapesOnCurrentPage() = runBlocking {
        val driver = FakeB3ModelDriver(sharedDetector = true)
        val memory = B3SessionMemory()
        // 模拟连续 5 页强记忆锁死在 JP_ZH_EN
        repeat(5) {
            memory.recordValidPage(OcrModelFamily.JP_ZH_EN, DetectedRegionLanguage.JA, 0.96f)
        }
        assertEquals(5, memory.snapshot().consecutiveValidPages)

        // 切到韩语页，且检测置信度高达 0.99f，JP_ZH_EN 输出无母语命中的数字/笔画碎片
        driver.scriptedLines = makeHorizontalLines(
            specs = listOf(
                "123" to "안녕하세요!",
                "口二" to "지금 어디 가요?",
                "456" to "조금만 기다려!"
            ),
            confidence = 0.99f
        )

        val router = B3AutoOcrRouter(driver, memory)
        val result = router.routeFrame(whiteCanvas(), frameMeta(10L), SourceScriptChoice.AUTO, LangCode.ZH_CN)

        assertTrue(result.summary.switchedThisPage)
        assertEquals(OcrModelFamily.KO_EN, result.summary.primaryFamily)
        assertEquals(DetectedRegionLanguage.KO, result.summary.dominantLanguage)
        assertEquals(3, result.regions.size)
        assertTrue(result.regions.any { it.mergedSourceText == "안녕하세요!" })
        assertEquals(OcrModelFamily.KO_EN, memory.snapshot().primaryFamily)
        assertEquals(DetectedRegionLanguage.KO, memory.snapshot().dominantLanguage)
    }

    @Test
    fun blankDigitAndEnglishPagesPreserveExistingSessionMemory() = runBlocking {
        val driver = FakeB3ModelDriver(sharedDetector = true)
        val memory = B3SessionMemory()
        memory.recordValidPage(OcrModelFamily.KO_EN, DetectedRegionLanguage.KO, 0.92f)
        memory.recordValidPage(OcrModelFamily.KO_EN, DetectedRegionLanguage.KO, 0.94f)
        val beforeSnap = memory.snapshot()
        assertEquals(2, beforeSnap.consecutiveValidPages)

        val router = B3AutoOcrRouter(driver, memory)

        // 1. 空白页（0 行）
        driver.scriptedLines = emptyList()
        val blankRes = router.routeFrame(whiteCanvas(), frameMeta(20L), SourceScriptChoice.AUTO, LangCode.ZH_CN)
        assertEquals(DetectedRegionLanguage.UNKNOWN, blankRes.summary.dominantLanguage)
        assertEquals("自动识别 · 暂未判定", blankRes.summary.statusText)
        assertEquals(beforeSnap, memory.snapshot())

        // 2. 纯数字/标点页
        driver.scriptedLines = makeHorizontalLines(
            listOf(
                "12" to "12",
                "..." to "...",
                "2026" to "2026"
            )
        )
        val digitRes = router.routeFrame(whiteCanvas(), frameMeta(21L), SourceScriptChoice.AUTO, LangCode.ZH_CN)
        assertEquals(DetectedRegionLanguage.UNKNOWN, digitRes.summary.dominantLanguage)
        assertEquals(beforeSnap, memory.snapshot())

        // 3. 纯英文页：英文对双模型中性，不翻模型且不覆写原有韩语记忆
        driver.scriptedLines = makeHorizontalLines(
            listOf(
                "HELLO!" to "HELLO!",
                "WAIT A SECOND" to "WAIT A SECOND"
            )
        )
        val enRes = router.routeFrame(whiteCanvas(), frameMeta(22L), SourceScriptChoice.AUTO, LangCode.ZH_CN)
        assertEquals(DetectedRegionLanguage.EN, enRes.summary.dominantLanguage)
        assertFalse(enRes.summary.switchedThisPage)
        assertEquals(OcrModelFamily.KO_EN, enRes.summary.primaryFamily)
        assertEquals(beforeSnap, memory.snapshot())
    }

    @Test
    fun sessionMemoryExpiresAfterIdleTimeoutAndIgnoresWeakOrUnknownPages() {
        var now = 10_000L
        val memory = B3SessionMemory(idleExpiryMs = 15L * 60L * 1000L, clockMs = { now })

        // 未知与弱证据被严格忽略
        memory.recordValidPage(OcrModelFamily.JP_ZH_EN, DetectedRegionLanguage.UNKNOWN, 0.95f)
        memory.recordValidPage(OcrModelFamily.JP_ZH_EN, DetectedRegionLanguage.JA, 0.34f)
        assertNull(memory.snapshot().primaryFamily)

        // 有效记录生效
        memory.recordValidPage(OcrModelFamily.JP_ZH_EN, DetectedRegionLanguage.JA, 0.85f)
        assertEquals(OcrModelFamily.JP_ZH_EN, memory.snapshot().primaryFamily)
        assertEquals(1, memory.snapshot().consecutiveValidPages)

        // 再次弱证据不强化也不清空
        now += 1_000L
        memory.recordValidPage(OcrModelFamily.KO_EN, DetectedRegionLanguage.KO, 0.20f)
        assertEquals(OcrModelFamily.JP_ZH_EN, memory.snapshot().primaryFamily)
        assertEquals(1, memory.snapshot().consecutiveValidPages)

        // 超时自动清空
        now += 15L * 60L * 1000L + 1L
        val expired = memory.snapshot()
        assertNull(expired.primaryFamily)
        assertEquals(DetectedRegionLanguage.UNKNOWN, expired.dominantLanguage)
        assertEquals(0, expired.consecutiveValidPages)

        // 手动 clear 立即清空
        memory.recordValidPage(OcrModelFamily.KO_EN, DetectedRegionLanguage.KO, 0.90f)
        memory.clear("session_stop")
        assertNull(memory.snapshot().primaryFamily)
    }

    @Test
    fun mixedScriptPageLocallyReOcrsKoreanLinePreservesBoxAndGlyphMaskAndSkipsTargetChinese() = runBlocking {
        val driver = FakeB3ModelDriver(sharedDetector = true)
        val memory = B3SessionMemory()
        memory.recordValidPage(OcrModelFamily.JP_ZH_EN, DetectedRegionLanguage.JA, 0.92f)

        val scripted = makeHorizontalLines(
            specs = listOf(
                "おはよう！" to "ㄱㄴㄷ",
                "口三丁" to "안녕하세요!",
                "HELLO!" to "HELLO!",
                "这里怎么回事？" to "ㅁㅇㅏ",
                "先生" to "||"
            ),
            withMasks = true
        )
        driver.scriptedLines = scripted
        val expectedKoreanLine = scripted[1].hint

        val router = B3AutoOcrRouter(driver, memory)
        val result = router.routeFrame(
            image = whiteCanvas(),
            meta = frameMeta(30L),
            choice = SourceScriptChoice.AUTO,
            targetLang = LangCode.ZH_CN,
            config = B3RouterConfig(mixedScriptEnabled = true, smartSkipTargetEnabled = true)
        )

        assertEquals(1, driver.detectCalls.size)
        assertEquals(OcrModelFamily.JP_ZH_EN, result.summary.primaryFamily)
        assertTrue(result.summary.isMixedPage)
        assertFalse(result.summary.switchedThisPage)
        assertEquals(1, result.summary.secondaryReOcrCount)
        assertEquals("自动识别 · 混合语种", result.summary.statusText)
        assertEquals(listOf(expectedKoreanLine.bounds), driver.linesRecognizedBy(OcrModelFamily.KO_EN))

        val regionByText = result.regions.associateBy { it.mergedSourceText }
        assertEquals(setOf("おはよう！", "안녕하세요!", "HELLO!", "这里怎么回事？", "先生"), regionByText.keys)

        // 局部复识保留精确几何框与字形遮罩
        val koreanRegion = regionByText.getValue("안녕하세요!")
        assertEquals(expectedKoreanLine.bounds, koreanRegion.sourceBoundsInFrame)
        assertNotNull(koreanRegion.detectorGlyphMask)
        assertEquals(expectedKoreanLine.glyphMask!!.bounds, koreanRegion.detectorGlyphMask!!.bounds)
        assertArrayEquals(expectedKoreanLine.glyphMask!!.alpha, koreanRegion.detectorGlyphMask!!.alpha)

        // 逐区域语言评估与目标语种智能跳过
        val jaAssess = result.assessmentsByRegionId.getValue(regionByText.getValue("おはよう！").regionId)
        val koAssess = result.assessmentsByRegionId.getValue(koreanRegion.regionId)
        val enAssess = result.assessmentsByRegionId.getValue(regionByText.getValue("HELLO!").regionId)
        val zhAssess = result.assessmentsByRegionId.getValue(regionByText.getValue("这里怎么回事？").regionId)
        val ambiguousHanAssess = result.assessmentsByRegionId.getValue(regionByText.getValue("先生").regionId)

        assertEquals(DetectedRegionLanguage.JA, jaAssess.language)
        assertEquals(RegionTranslationDecision.TRANSLATE, jaAssess.decision)
        assertEquals(DetectedRegionLanguage.KO, koAssess.language)
        assertEquals(RegionTranslationDecision.TRANSLATE, koAssess.decision)
        assertEquals(DetectedRegionLanguage.EN, enAssess.language)
        assertEquals(RegionTranslationDecision.TRANSLATE, enAssess.decision)
        assertEquals(DetectedRegionLanguage.ZH, zhAssess.language)
        assertEquals(RegionTranslationDecision.SKIP_ALREADY_TARGET, zhAssess.decision)
        assertEquals(DetectedRegionLanguage.JA, ambiguousHanAssess.language)
        assertEquals(RegionTranslationDecision.TRANSLATE, ambiguousHanAssess.decision)
    }

    @Test
    fun mixedScriptDisabledSkipsSecondaryReOcrOnMixedPage() = runBlocking {
        val driver = FakeB3ModelDriver(sharedDetector = true)
        val memory = B3SessionMemory()
        memory.recordValidPage(OcrModelFamily.JP_ZH_EN, DetectedRegionLanguage.JA, 0.92f)

        driver.scriptedLines = makeHorizontalLines(
            listOf(
                "おはよう！" to "ㄱㄴㄷ",
                "口三丁" to "안녕하세요!",
                "HELLO!" to "HELLO!",
                "这里怎么回事？" to "ㅁㅇ",
                "先生" to "||"
            )
        )

        val router = B3AutoOcrRouter(driver, memory)
        val result = router.routeFrame(
            image = whiteCanvas(),
            meta = frameMeta(31L),
            choice = SourceScriptChoice.AUTO,
            targetLang = LangCode.ZH_CN,
            config = B3RouterConfig(mixedScriptEnabled = false)
        )

        assertEquals(0, driver.recognizeCallCount(OcrModelFamily.KO_EN))
        assertEquals(0, result.summary.secondaryReOcrCount)
        assertFalse(result.regions.any { it.mergedSourceText == "안녕하세요!" })
    }

    @Test
    fun lowMemoryModeSkipsOptionalSecondaryReOcrOnHealthyPage() = runBlocking {
        val driver = FakeB3ModelDriver(sharedDetector = true)
        val memory = B3SessionMemory()
        memory.recordValidPage(OcrModelFamily.JP_ZH_EN, DetectedRegionLanguage.JA, 0.92f)

        driver.scriptedLines = makeHorizontalLines(
            listOf(
                "おはよう！" to "ㄱㄴㄷ",
                "今日はいい天気だね" to "ㅁㅇ",
                "口三丁" to "안녕하세요!",
                "行こう！" to "||"
            )
        )

        val router = B3AutoOcrRouter(driver, memory)
        val result = router.routeFrame(
            image = whiteCanvas(),
            meta = frameMeta(32L),
            choice = SourceScriptChoice.AUTO,
            targetLang = LangCode.ZH_CN,
            config = B3RouterConfig(lowMemoryMode = true, mixedScriptEnabled = true)
        )

        assertEquals(0, driver.recognizeCallCount(OcrModelFamily.KO_EN))
        assertEquals(0, result.summary.secondaryReOcrCount)
    }

    @Test
    fun staleCancelledFrameNeverMutatesSessionMemory() = runBlocking {
        val driver = FakeB3ModelDriver(sharedDetector = true)
        val memory = B3SessionMemory()
        memory.recordValidPage(OcrModelFamily.JP_ZH_EN, DetectedRegionLanguage.JA, 0.90f)
        val before = memory.snapshot()

        driver.scriptedLines = makeHorizontalLines(
            listOf(
                "口三丁" to "안녕하세요!",
                "一工口" to "잠깐만요!",
                "|||" to "무슨 일이야?"
            )
        )

        var stillValid = true
        driver.onRecognizeHook = { family, _ ->
            if (family == OcrModelFamily.KO_EN) {
                stillValid = false
            }
        }

        val router = B3AutoOcrRouter(driver, memory)
        try {
            router.routeFrame(
                image = whiteCanvas(),
                meta = frameMeta(40L),
                choice = SourceScriptChoice.AUTO,
                targetLang = LangCode.ZH_CN,
                isStillValid = { stillValid }
            )
            fail("Expected CancellationException for stale frame")
        } catch (_: CancellationException) {
            // expected
        }

        assertEquals(before, memory.snapshot())
    }

    @Test
    fun manualModeStrictlyObeysChosenScriptAndNeverAutoSwitches() = runBlocking {
        val driver = FakeB3ModelDriver(sharedDetector = true)
        // 页面实际是韩语，但用户手动锁定了日语模式 -> 绝不调用 KO_EN
        driver.scriptedLines = makeHorizontalLines(
            listOf(
                "口三丁" to "안녕하세요!",
                "一工口" to "잠깐만요!"
            )
        )

        val router = B3AutoOcrRouter(driver)
        val jpManual = router.routeFrame(
            image = whiteCanvas(),
            meta = frameMeta(50L),
            choice = SourceScriptChoice.JAPANESE,
            targetLang = LangCode.ZH_CN
        )

        assertEquals(SourceScriptChoice.JAPANESE, jpManual.summary.mode)
        assertEquals(OcrModelFamily.JP_ZH_EN, jpManual.summary.primaryFamily)
        assertFalse(jpManual.summary.switchedThisPage)
        assertEquals(0, driver.recognizeCallCount(OcrModelFamily.KO_EN))
        assertEquals(listOf(OcrModelFamily.JP_ZH_EN), driver.detectCalls)
        assertNull(router.sessionMemory.snapshot().primaryFamily)

        // 手动拉丁模式直走基础 OCR，不触碰任何 B2 模型
        driver.resetCounters()
        driver.baseFallbackRegions = listOf(
            TextRegion(
                regionId = "f51_r0",
                frameId = 51L,
                rawOcrText = "HELLO!",
                mergedSourceText = "HELLO!",
                sourceBoundsInFrame = PixelBox(20, 20, 180, 60)
            )
        )
        val latinManual = router.routeFrame(
            image = whiteCanvas(),
            meta = frameMeta(51L),
            choice = SourceScriptChoice.LATIN,
            targetLang = LangCode.ZH_CN
        )
        assertEquals(0, driver.detectCalls.size)
        assertEquals(0, driver.recognizeCalls.size)
        assertEquals(listOf(OcrScript.LATIN), driver.baseFallbackCalls)
        assertEquals(OcrModelFamily.MLKIT_BASE, latinManual.summary.primaryFamily)
        assertEquals(B2FallbackReason.LATIN_SCRIPT, latinManual.frameStats.telemetry?.fallbackReason)
    }

    @Test
    fun b2DisabledNeverSecretlyCallsB2InAutoMode() = runBlocking {
        val driver = FakeB3ModelDriver(
            b2Enabled = false,
            available = setOf(OcrModelFamily.JP_ZH_EN, OcrModelFamily.KO_EN),
            baseFallbackRegions = listOf(
                TextRegion(
                    regionId = "f60_r0",
                    frameId = 60L,
                    rawOcrText = "おはよう！",
                    mergedSourceText = "おはよう！",
                    sourceBoundsInFrame = PixelBox(20, 20, 200, 60)
                )
            )
        )
        val router = B3AutoOcrRouter(driver)
        val result = router.routeFrame(
            image = whiteCanvas(),
            meta = frameMeta(60L),
            choice = SourceScriptChoice.AUTO,
            targetLang = LangCode.ZH_CN
        )

        assertEquals(0, driver.detectCalls.size)
        assertEquals(0, driver.recognizeCalls.size)
        assertEquals(1, driver.baseFallbackCalls.size)
        assertEquals(OcrModelFamily.MLKIT_BASE, result.summary.primaryFamily)
        assertEquals(DetectedRegionLanguage.JA, result.summary.dominantLanguage)
        assertEquals("mlkit", result.frameStats.backendName)
        assertEquals(B2FallbackReason.DISABLED_BY_USER, result.frameStats.telemetry?.fallbackReason)
    }

    @Test
    fun standardSinglePackAndLiteZeroPackOnlyUseLocallyAvailableCapabilities() = runBlocking {
        // Standard：仅安装 JP_ZH_EN
        val jpOnlyDriver = FakeB3ModelDriver(
            b2Enabled = true,
            available = setOf(OcrModelFamily.JP_ZH_EN)
        )
        jpOnlyDriver.scriptedLines = makeHorizontalLines(listOf("おはよう！" to "ignored", "行こう！" to "ignored"))
        val jpOnlyRouter = B3AutoOcrRouter(jpOnlyDriver)
        val jpRes = jpOnlyRouter.routeFrame(whiteCanvas(), frameMeta(70L), SourceScriptChoice.AUTO, LangCode.ZH_CN)
        assertEquals(OcrModelFamily.JP_ZH_EN, jpRes.summary.primaryFamily)
        assertEquals(DetectedRegionLanguage.JA, jpRes.summary.dominantLanguage)
        assertEquals(0, jpOnlyDriver.recognizeCallCount(OcrModelFamily.KO_EN))
        assertEquals(0, jpOnlyDriver.baseFallbackCalls.size)

        // Standard：仅安装 KO_EN
        val koOnlyDriver = FakeB3ModelDriver(
            b2Enabled = true,
            available = setOf(OcrModelFamily.KO_EN)
        )
        koOnlyDriver.scriptedLines = makeHorizontalLines(listOf("ignored" to "안녕하세요!", "ignored" to "잠깐만요!"))
        val koOnlyRouter = B3AutoOcrRouter(koOnlyDriver)
        val koRes = koOnlyRouter.routeFrame(whiteCanvas(), frameMeta(71L), SourceScriptChoice.AUTO, LangCode.ZH_CN)
        assertEquals(OcrModelFamily.KO_EN, koRes.summary.primaryFamily)
        assertEquals(DetectedRegionLanguage.KO, koRes.summary.dominantLanguage)
        assertEquals(0, koOnlyDriver.recognizeCallCount(OcrModelFamily.JP_ZH_EN))
        assertEquals(0, koOnlyDriver.baseFallbackCalls.size)

        // Lite：0 个 B2 包，平稳回落基础 OCR，绝不崩溃
        val liteDriver = FakeB3ModelDriver(
            b2Enabled = true,
            available = emptySet(),
            baseFallbackRegions = listOf(
                TextRegion(
                    regionId = "f72_r0",
                    frameId = 72L,
                    rawOcrText = "안녕하세요!",
                    mergedSourceText = "안녕하세요!",
                    sourceBoundsInFrame = PixelBox(20, 20, 220, 60)
                )
            )
        )
        val liteRouter = B3AutoOcrRouter(liteDriver)
        val liteRes = liteRouter.routeFrame(whiteCanvas(), frameMeta(72L), SourceScriptChoice.AUTO, LangCode.ZH_CN)
        assertEquals(0, liteDriver.detectCalls.size)
        assertEquals(0, liteDriver.recognizeCalls.size)
        assertEquals(1, liteDriver.baseFallbackCalls.size)
        assertEquals(OcrModelFamily.MLKIT_BASE, liteRes.summary.primaryFamily)
        assertEquals(DetectedRegionLanguage.KO, liteRes.summary.dominantLanguage)
        assertEquals(B2FallbackReason.MODEL_NOT_READY, liteRes.frameStats.telemetry?.fallbackReason)
    }

    @Test
    fun textQualityScorerIsNeutralForEnglishAndDetectsCrossModelHallucinations() {
        // 英文严格中性：在 JP_ZH_EN 与 KO_EN 上同分且不被标记为可疑
        for (en in listOf("HELLO!", "Wait a second", "OK")) {
            val jpScore = scoreCandidateText(en, OcrModelFamily.JP_ZH_EN)
            val koScore = scoreCandidateText(en, OcrModelFamily.KO_EN)
            assertEquals("English score must be model-neutral for '$en'", jpScore, koScore, 0.0001f)
            assertFalse(looksSuspiciousForFamily(en, OcrModelFamily.JP_ZH_EN))
            assertFalse(looksSuspiciousForFamily(en, OcrModelFamily.KO_EN))
        }

        // 日语自然文本偏向 JP_ZH_EN，韩语自然文本偏向 KO_EN
        assertTrue(
            scoreCandidateText("おはよう！", OcrModelFamily.JP_ZH_EN) >
                scoreCandidateText("おはよう！", OcrModelFamily.KO_EN) + 0.5f
        )
        assertTrue(
            scoreCandidateText("안녕하세요!", OcrModelFamily.KO_EN) >
                scoreCandidateText("안녕하세요!", OcrModelFamily.JP_ZH_EN) + 0.5f
        )

        // 异语种笔画噪声、孤立 Jamo 与重复乱码被判为可疑；纯数字不判为局部复识目标
        assertTrue(looksSuspiciousForFamily("口三丁", OcrModelFamily.JP_ZH_EN))
        assertTrue(looksSuspiciousForFamily("ロニ", OcrModelFamily.JP_ZH_EN))
        assertTrue(looksSuspiciousForFamily("", OcrModelFamily.JP_ZH_EN))
        assertTrue(looksSuspiciousForFamily("ㄱㄴㄷ", OcrModelFamily.KO_EN))
        assertTrue(looksSuspiciousForFamily("기기기기", OcrModelFamily.KO_EN))
        assertFalse(looksSuspiciousForFamily("123", OcrModelFamily.JP_ZH_EN))
        assertFalse(looksSuspiciousForFamily("先生", OcrModelFamily.JP_ZH_EN))

        // 宽检测框内仅残留单个标点（如 KO 模型吞掉日语/中文只剩 "!"/"?"）必须识别为可疑；
        // 方框独立标点与纯数字框不受影响
        val wideBox = PixelBox(188, 182, 452, 241) // 264x59, aspect=4.47
        val squarePunctBox = PixelBox(100, 100, 148, 152) // 48x52, aspect=1.08
        assertTrue(looksSuspiciousForLine("!", OcrModelFamily.KO_EN, wideBox))
        assertTrue(looksSuspiciousForLine("?", OcrModelFamily.KO_EN, wideBox))
        assertFalse(looksSuspiciousForLine("!", OcrModelFamily.KO_EN, squarePunctBox))
        assertFalse(looksSuspiciousForLine("...", OcrModelFamily.KO_EN, wideBox))
        assertFalse(looksSuspiciousForLine("12", OcrModelFamily.KO_EN, wideBox))
    }

    @Test
    fun mixedPageWithUiIconNoiseNeverFlipFlopsToKoAndKeepsJapaneseStable() = runBlocking {
        val driver = FakeB3ModelDriver(sharedDetector = true)
        val memory = B3SessionMemory()
        memory.recordValidPage(OcrModelFamily.JP_ZH_EN, DetectedRegionLanguage.JA, 0.85f)

        // 复现 MuMu 实测：5 个混合气泡 + 1 个顶部图库图标噪声，导致 avgPrimaryScore < 0.58 触发探针
        driver.scriptedLines = listOf(
            ScriptedLine(DetectorLineHint(PixelBox(188, 182, 452, 241), bubbleId = 1, confidence = 0.99f), "おはよう！", "!"),
            ScriptedLine(DetectorLineHint(PixelBox(735, 178, 1031, 243), bubbleId = 2, confidence = 0.99f), "", "안녕하세요!"),
            ScriptedLine(DetectorLineHint(PixelBox(1236, 180, 1463, 241), bubbleId = 3, confidence = 0.99f), "HELLO!", "HELLO!"),
            ScriptedLine(DetectorLineHint(PixelBox(321, 570, 672, 636), bubbleId = 4, confidence = 0.99f), "这里怎么回事?", "?"),
            ScriptedLine(DetectorLineHint(PixelBox(1148, 567, 1272, 634), bubbleId = 5, confidence = 0.99f), "先生", ""),
            ScriptedLine(DetectorLineHint(PixelBox(7, 0, 99, 86), bubbleId = 6, confidence = 0.98f), "", "")
        )

        val router = B3AutoOcrRouter(driver, memory)
        repeat(5) { idx ->
            val res = router.routeFrame(
                image = whiteCanvas(1600, 900),
                meta = frameMeta(100L + idx, 1600, 900),
                choice = SourceScriptChoice.AUTO,
                targetLang = LangCode.ZH_CN
            )
            assertEquals("Run $idx must stay on JP_ZH_EN without flip-flop", OcrModelFamily.JP_ZH_EN, res.summary.primaryFamily)
            assertFalse("Run $idx should not flip primary to KO_EN", res.summary.switchedThisPage)
            val texts = res.regions.map { it.mergedSourceText }.toSet()
            assertTrue("Run $idx missing Japanese text", "おはよう！" in texts)
            assertTrue("Run $idx missing Korean text", "안녕하세요!" in texts)
            assertTrue("Run $idx missing English text", "HELLO!" in texts)
            assertTrue("Run $idx missing Chinese text", "这里怎么回事?" in texts)
            assertTrue("Run $idx missing Kanji text", "先生" in texts)
        }
    }

    @Test
    fun koPrimaryRescuesPunctuationTruncatedJapaneseAndSwitchesCleanly() = runBlocking {
        val driver = FakeB3ModelDriver(sharedDetector = true)
        val memory = B3SessionMemory()
        memory.recordValidPage(OcrModelFamily.KO_EN, DetectedRegionLanguage.KO, 0.90f)

        // 场景 1：KO 先验进入 5 气泡混合页，KO 把日/中气泡截断为 "!" / "?" -> 应判定可疑并稳定切至 JP_ZH_EN
        driver.scriptedLines = listOf(
            ScriptedLine(DetectorLineHint(PixelBox(188, 182, 452, 241), bubbleId = 1, confidence = 0.99f), "おはよう！", "!"),
            ScriptedLine(DetectorLineHint(PixelBox(735, 178, 1031, 243), bubbleId = 2, confidence = 0.99f), "", "안녕하세요!"),
            ScriptedLine(DetectorLineHint(PixelBox(1236, 180, 1463, 241), bubbleId = 3, confidence = 0.99f), "HELLO!", "HELLO!"),
            ScriptedLine(DetectorLineHint(PixelBox(321, 570, 672, 636), bubbleId = 4, confidence = 0.99f), "这里怎么回事?", "?"),
            ScriptedLine(DetectorLineHint(PixelBox(1148, 567, 1272, 634), bubbleId = 5, confidence = 0.99f), "先生", "")
        )
        val router = B3AutoOcrRouter(driver, memory)
        val switched = router.routeFrame(
            image = whiteCanvas(1600, 900),
            meta = frameMeta(200L, 1600, 900),
            choice = SourceScriptChoice.AUTO,
            targetLang = LangCode.ZH_CN
        )
        assertTrue(switched.summary.switchedThisPage)
        assertEquals(OcrModelFamily.JP_ZH_EN, switched.summary.primaryFamily)
        val switchedTexts = switched.regions.map { it.mergedSourceText }.toSet()
        assertEquals(setOf("おはよう！", "안녕하세요!", "HELLO!", "这里怎么回事?", "先生"), switchedTexts)

        // 场景 2：韩语占优页（3 韩 1 日），KO 把日语气泡截断为 "!" -> 保持 KO 主模型但必须局部补识出日语
        val koMemory = B3SessionMemory()
        koMemory.recordValidPage(OcrModelFamily.KO_EN, DetectedRegionLanguage.KO, 0.92f)
        driver.resetCounters()
        driver.scriptedLines = listOf(
            ScriptedLine(DetectorLineHint(PixelBox(100, 100, 400, 160), bubbleId = 1, confidence = 0.99f), "", "안녕하세요!"),
            ScriptedLine(DetectorLineHint(PixelBox(100, 260, 400, 320), bubbleId = 2, confidence = 0.99f), "", "잠깐만요!"),
            ScriptedLine(DetectorLineHint(PixelBox(100, 420, 400, 480), bubbleId = 3, confidence = 0.99f), "", "무슨 일이야?"),
            ScriptedLine(DetectorLineHint(PixelBox(188, 580, 452, 639), bubbleId = 4, confidence = 0.99f), "おはよう！", "!")
        )
        val koRouter = B3AutoOcrRouter(driver, koMemory)
        val koMajority = koRouter.routeFrame(
            image = whiteCanvas(1600, 900),
            meta = frameMeta(201L, 1600, 900),
            choice = SourceScriptChoice.AUTO,
            targetLang = LangCode.ZH_CN
        )
        assertEquals(OcrModelFamily.KO_EN, koMajority.summary.primaryFamily)
        assertFalse(koMajority.summary.switchedThisPage)
        assertTrue("おはよう！" in koMajority.regions.map { it.mergedSourceText })
    }

    @Test fun rejectedSupplementCannotShiftSampledText() = runBlocking {
        val driver = FakeB3ModelDriver()
        val box = PixelBox(40, 212, 160, 244)
        driver.scriptedLines = listOf(ScriptedLine(DetectorLineHint(box), "", "안녕하세요"))
        val result = B3AutoOcrRouter(driver).routeFrame(letteringPage(true), frameMeta(1, 300, 300),
            SourceScriptChoice.AUTO, LangCode.ZH_CN)
        assertEquals(OcrModelFamily.KO_EN, result.summary.primaryFamily)
        assertEquals(2, driver.linesRecognizedBy(OcrModelFamily.KO_EN).size)
        assertEquals(listOf("안녕하세요"), result.regions.map { it.mergedSourceText })
    }

    @Test fun sharedDetectorPreservesSampleOrderAndReusesKoreanCandidates() = runBlocking {
        val driver = FakeB3ModelDriver()
        val boxes = listOf(PixelBox(98, 105, 124, 135), PixelBox(40, 212, 160, 244))
        driver.scriptedLines = boxes.mapIndexed { i, box ->
            ScriptedLine(DetectorLineHint(box, glyphMask = solidMask(box)), "", if (i == 0) "두근" else "안녕하세요")
        }
        driver.onRecognizeHook = { family, lines ->
            assertEquals(boxes, lines.map { it.bounds })
            assertEquals(family == OcrModelFamily.KO_EN, lines.first().glowInput != null)
            assertNull(lines.last().glowInput)
        }
        val result = B3AutoOcrRouter(driver).routeFrame(letteringPage(true), frameMeta(1, 300, 300),
            SourceScriptChoice.AUTO, LangCode.ZH_CN)
        assertEquals(OcrModelFamily.KO_EN, result.summary.primaryFamily)
        assertEquals(1, driver.detectCalls.size)
        assertEquals(boxes, driver.linesRecognizedBy(OcrModelFamily.KO_EN))
        assertTrue(result.regions.any { "안녕하세요" in it.mergedSourceText })
    }
}
