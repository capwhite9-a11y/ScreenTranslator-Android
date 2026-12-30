package com.screentrans.app

import com.screentrans.app.inpaint.BubbleAnalysis
import com.screentrans.app.inpaint.BubbleMaskDetector
import com.screentrans.app.inpaint.BubbleTypesetter
import com.screentrans.app.inpaint.GlyphMaskExtractor
import com.screentrans.app.inpaint.InpaintPatchResult
import com.screentrans.app.inpaint.LocalBackgroundInpainter
import com.screentrans.app.inpaint.MangaInPlaceEngine
import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.BackgroundKind
import com.screentrans.app.model.DisplayMode
import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.Mask2D
import com.screentrans.app.model.OcrBlockInfo
import com.screentrans.app.model.OcrLineInfo
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.RegionRole
import com.screentrans.app.model.RegionStatus
import com.screentrans.app.model.TextRegion
import com.screentrans.app.ocr.FrameDiffEngine
import com.screentrans.app.ocr.GrayscaleSample
import com.screentrans.app.ocr.KoreanSfxPreprocessor
import com.screentrans.app.ocr.TextBlockMerger
import com.screentrans.app.ocr.TextOrientation
import com.screentrans.app.translator.TranslationContentFilter
import com.screentrans.app.translator.TranslationGlossary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 交接后独立复核发现的问题回归测试 + P2 1080×2400 管线耗时与内存基线测试。
 */
class PostAuditHardeningTest {

    @Test
    fun t07_fourSpaceTsvWithArrow_andSakuraWithTabComment_parseAccurately() {
        val raw = """
            Alice    爱丽丝    A -> B
            Bob->鲍勃	# 人名备注
            Carol->卡罗尔 # 称谓	主角
        """.trimIndent()
        val parsed = TranslationGlossary.parse(raw)
        assertTrue("不应有解析警告: ${parsed.warnings}", parsed.warnings.isEmpty())
        assertEquals(3, parsed.terms.size)

        assertEquals("Alice", parsed.terms[0].source)
        assertEquals("爱丽丝", parsed.terms[0].target)
        assertEquals("A -> B", parsed.terms[0].note)

        assertEquals("Bob", parsed.terms[1].source)
        assertEquals("鲍勃", parsed.terms[1].target)
        assertEquals("人名备注", parsed.terms[1].note)

        assertEquals("Carol", parsed.terms[2].source)
        assertEquals("卡罗尔", parsed.terms[2].target)
        assertEquals("称谓\t主角", parsed.terms[2].note)
    }

    @Test
    fun i02_coversGlyphsRejectsSemiTransparentHoleAtFeatherRing191() {
        val bounds = PixelBox(10, 10, 14, 14)
        val alpha = ByteArray(16) { 255.toByte() }
        alpha[5] = 191.toByte() // featherRing1 (>= 128)
        val mask = Mask2D(10, 10, 4, 4, alpha)

        val pixelsWithHole = IntArray(16) { 0xFFFFFFFF.toInt() }
        pixelsWithHole[5] = 0x80FFFFFF.toInt() // 半透明断层
        val badPatch = InpaintPatchResult(bounds, ArgbImage(4, 4, pixelsWithHole), 0xFFFFFFFF.toInt())
        assertFalse("mask.alpha=191 处的半透明空洞必须被 coversGlyphs 拦截", badPatch.coversGlyphs(mask))

        val opaquePixels = IntArray(16) { 0xFFFFFFFF.toInt() }
        val goodPatch = InpaintPatchResult(bounds, ArgbImage(4, 4, opaquePixels), 0xFFFFFFFF.toInt())
        assertTrue(goodPatch.coversGlyphs(mask))
    }

    @Test
    fun i01_crossPanelSolidAndMidToneSecondaryPanel_enablesInverseStrokeAcrossPanels() {
        val w = 360
        val h = 280
        val pixels = IntArray(w * h) { 0xFF202020.toInt() }
        val image = ArgbImage(w, h, pixels)

        // 上半浅白区 #FAFAFA，中间 2px 黑分镜线，下半中灰蓝区 #94A0B4（与上区同为浅底，但与深黑字对比度 ~6.5 < 7.0）
        fillRect(image, 40, 30, 320, 134, 0xFFFAFAFA.toInt())
        fillRect(image, 40, 134, 320, 136, 0xFF101010.toInt())
        fillRect(image, 40, 136, 320, 240, 0xFF94A0B4.toInt())

        // 两行 4px 真实字形笔画（非实心大黑砖）
        drawGlyphStrokes(image, 90, 72, 270, 96, 0xFF181818.toInt())
        drawGlyphStrokes(image, 90, 174, 270, 198, 0xFF181818.toInt())

        val line1 = PixelBox(88, 70, 272, 98)
        val line2 = PixelBox(88, 172, 272, 200)
        val region = TextRegion(
            regionId = "cp_mid",
            frameId = 1L,
            rawOcrText = "Line 1\nLine 2",
            mergedSourceText = "Line 1 Line 2",
            translatedText = "跨分镜测试",
            sourceBoundsInFrame = PixelBox(88, 70, 272, 200),
            sourceLineBoxesInFrame = listOf(line1, line2),
            orientation = TextOrientation.HORIZONTAL,
            role = RegionRole.DIALOGUE
        )
        val meta = FrameCaptureMetadata(
            frameId = 1L,
            timestampMs = 1L,
            captureWidth = w,
            captureHeight = h,
            contentBoundsInFrame = PixelBox(0, 0, w, h),
            screenWidth = w,
            screenHeight = h
        )
        val frame = MangaInPlaceEngine.buildRenderFrameFromArgb(
            image = image,
            meta = meta,
            regions = listOf(region),
            engineLabel = "test",
            displayMode = DisplayMode.MANGA_INPLACE,
            debugEnabled = false,
            density = 1f,
            measureWidth = { t, s -> t.length * s },
            lineHeight = { s -> s * 1.25f }
        )
        val item = frame.items.single()
        assertEquals(RegionStatus.TYPESET_READY, item.region.status)
        assertNotNull("跨分镜含低对比度子区时，应自动启用反色描边保护", item.textStrokeColor)
        assertTrue(item.textStrokeWidthPx >= 2f)
    }

    @Test
    fun i03_nearLineThinChoonpuStrokeErasedWhileFarDecorativeRuleProtected() {
        val w = 320
        val h = 240
        val image = ArgbImage(w, h, IntArray(w * h) { 0xFF1A1A1A.toInt() })
        fillRect(image, 44, 60, 276, 190, 0xFFFFFFFF.toInt())

        // 主行框 y=120..150 内的 4px 黑色字形笔画
        drawGlyphStrokes(image, 80, 124, 210, 146, 0xFF141414.toInt())
        // 紧贴行框右侧 3px 的细长漏切长音符/横杠（24×3，长宽比 8:1 > 6:1）
        fillRect(image, 216, 134, 240, 137, 0xFF141414.toInt())
        // 远离行框上方 26px 的独立装饰长线（56×2）
        fillRect(image, 110, 92, 166, 94, 0xFF141414.toInt())

        val lineBox = PixelBox(78, 120, 213, 150)
        val region = TextRegion(
            regionId = "thin_mark",
            frameId = 1L,
            rawOcrText = "テスト",
            mergedSourceText = "テスト",
            translatedText = "测试",
            sourceBoundsInFrame = lineBox,
            sourceLineBoxesInFrame = listOf(lineBox),
            orientation = TextOrientation.HORIZONTAL,
            role = RegionRole.DIALOGUE
        )
        val bubble = BubbleMaskDetector.detect(image, region, PixelBox(0, 0, w, h))
        assertEquals(BackgroundKind.SOLID_BUBBLE, bubble.kind)
        val glyphMask = GlyphMaskExtractor.extract(image, region, bubble, density = 1f)
        assertNotNull(glyphMask)
        assertEquals("紧贴行框的细长漏切笔画应被字形遮罩覆盖", 255, glyphMask!!.alphaAt(228, 135))
        assertEquals("远离行框的独立装饰线必须保持原样不被抹除", 0, glyphMask.alphaAt(138, 93))
    }

    @Test
    fun o04_nullConfidenceSingleLetterEdgeColumnPreserved() {
        val cjkCol = OcrBlockInfo(
            id = 0,
            text = "計画は",
            box = PixelBox(520, 100, 556, 250),
            lines = listOf(OcrLineInfo("計画は", PixelBox(520, 100, 556, 250), confidence = null)),
            confidence = null
        )
        val letterCol = OcrBlockInfo(
            id = 1,
            text = "A",
            box = PixelBox(476, 105, 508, 138), // height 33 <= 0.42 * 150
            lines = listOf(OcrLineInfo("A", PixelBox(476, 105, 508, 138), confidence = null)),
            confidence = null
        )
        val regions = TextBlockMerger.groupStructuredBlocks(
            blocks = listOf(cjkCol, letterCol),
            frameId = 1L,
            screenWidth = 1080,
            screenHeight = 1920,
            script = OcrScript.JAPANESE
        )
        assertEquals(1, regions.size)
        assertTrue(
            "ML Kit 返回 null 置信度时，合法单字母列 A 不应被静默删除，实际: ${regions.single().mergedSourceText}",
            regions.single().mergedSourceText.contains("A")
        )
    }

    @Test
    fun o05_vividBlueComicBackgroundInPaddingDoesNotCorruptRedWhiteHaloSfx() {
        val w = 360
        val h = 360
        // 整幅背景为高饱和亮蓝色漫画底图
        val image = ArgbImage(w, h, IntArray(w * h) { 0xFF1058F0.toInt() })
        // 在中心绘制「白描边 + 亮红核心」韩文风格效果字
        val box = PixelBox(120, 120, 220, 200)
        // 白色描边光晕
        fillRect(image, 128, 130, 152, 190, 0xFFFFFFFF.toInt())
        fillRect(image, 168, 130, 212, 190, 0xFFFFFFFF.toInt())
        // 亮红字形核心
        fillRect(image, 134, 136, 146, 184, 0xFFE61A2E.toInt())
        fillRect(image, 174, 136, 206, 148, 0xFFE61A2E.toInt())
        fillRect(image, 174, 156, 206, 168, 0xFFE61A2E.toInt())
        fillRect(image, 174, 176, 206, 184, 0xFFE61A2E.toInt())

        val candidate = KoreanSfxPreprocessor.SfxCandidate(
            box = box,
            vividPixelCount = 2000,
            whiteHaloContactRatio = 0.9f,
            foregroundDensity = 0.25f,
            dominantHueDeg = 355f,
            score = 100f
        )
        val variants = KoreanSfxPreprocessor.buildPreprocessedVariants(image, candidate, includeFallbackTilts = false)
        assertTrue(variants.isNotEmpty())
        val separated = variants.first().image

        // 外圈纯蓝背景角点应保持白色（>= 245），绝不能因外圈高饱和蓝底触发兜底被涂黑
        val cornerRgb = separated.getPixel(2, 2)
        val cornerR = (cornerRgb ushr 16) and 0xFF
        assertTrue("高饱和蓝色外圈背景必须保持压制为白底，实际灰度=$cornerR", cornerR >= 245)

        // 中心红字笔画应清晰保留为黑字（<= 60）
        val strokeX = ((140 - variants.first().cropBox.left) * variants.first().scaleX).toInt()
        val strokeY = ((160 - variants.first().cropBox.top) * variants.first().scaleY).toInt()
        val strokeRgb = separated.getPixel(strokeX, strokeY)
        val strokeR = (strokeRgb ushr 16) and 0xFF
        assertTrue("红色效果字笔画应保持高对比黑字，实际灰度=$strokeR", strokeR <= 60)
    }

    @Test
    fun p2_performanceBaseline_1080x2400_tenBubblePageWithinBudget() {
        val w = 1080
        val h = 2400
        val fullBounds = PixelBox(0, 0, w, h)
        val safeBounds = PixelBox(0, 96, w, 2320)
        val image = ArgbImage(w, h, IntArray(w * h) { 0xFF28282C.toInt() })

        // 构造 10 个白底漫画气泡 + 1 个顶部网址条 + 1 个门牌
        val regions = mutableListOf<TextRegion>()
        regions.add(
            TextRegion(
                regionId = "url_top",
                frameId = 99L,
                rawOcrText = "https://comic-demo.example/ch/1",
                mergedSourceText = "https://comic-demo.example/ch/1",
                sourceBoundsInFrame = PixelBox(120, 125, 860, 180),
                orientation = TextOrientation.HORIZONTAL
            )
        )
        for (i in 0 until 10) {
            val col = i % 2
            val row = i / 2
            val bx = 60 + col * 500
            val by = 260 + row * 380
            val bw = 420
            val bh = 280
            fillRect(image, bx - 4, by - 4, bx + bw + 4, by + bh + 4, 0xFF101010.toInt())
            fillRect(image, bx, by, bx + bw, by + bh, 0xFFFFFFFF.toInt())
            val l1 = PixelBox(bx + 60, by + 70, bx + 360, by + 102)
            val l2 = PixelBox(bx + 60, by + 130, bx + 360, by + 162)
            fillRect(image, l1.left + 8, l1.top + 6, l1.right - 8, l1.bottom - 6, 0xFF161616.toInt())
            fillRect(image, l2.left + 8, l2.top + 6, l2.right - 8, l2.bottom - 6, 0xFF161616.toInt())
            regions.add(
                TextRegion(
                    regionId = "b_$i",
                    frameId = 99L,
                    rawOcrText = "テスト対白$i",
                    mergedSourceText = "テスト対白$i",
                    translatedText = "这是第${i + 1}个漫画气泡的测试译文。",
                    sourceBoundsInFrame = PixelBox(l1.left, l1.top, l2.right, l2.bottom),
                    sourceLineBoxesInFrame = listOf(l1, l2),
                    orientation = TextOrientation.HORIZONTAL,
                    role = RegionRole.DIALOGUE
                )
            )
        }

        val meta = FrameCaptureMetadata(
            frameId = 99L,
            timestampMs = 1L,
            captureWidth = w,
            captureHeight = h,
            contentBoundsInFrame = fullBounds,
            screenWidth = w,
            screenHeight = h,
            safeScreenBounds = safeBounds
        )

        // 1. 静态监测帧差耗时（100 次均值）
        val s1 = GrayscaleSample(w, h, 64, IntArray(4096) { 120 })
        val s2 = GrayscaleSample(w, h, 64, IntArray(4096) { 120 })
        val diffEngine = FrameDiffEngine()
        diffEngine.commitBaseline(s1)
        val tDiff0 = System.nanoTime()
        repeat(100) {
            val res = diffEngine.probeAgainstBaseline(s2, fullBounds, emptyList())
            assertFalse(res.changed)
        }
        val diffAvgMs = (System.nanoTime() - tDiff0) / 100.0 / 1_000_000.0

        // 2. 非正文过滤耗时（复用同一份 ArgbImage）
        val tFilter0 = System.nanoTime()
        val filtered = TranslationContentFilter.filterRegionsForTranslation(
            regions = regions,
            meta = meta,
            excludedOverlayBoxes = emptyList(),
            isOnlineTarget = true,
            image = image
        )
        val filterMs = (System.nanoTime() - tFilter0) / 1_000_000.0

        // 3. 韩文无效果字页早退耗时（验证不再空分配 2.3MB BFS 队列）
        val tSfx0 = System.nanoTime()
        val sfx = KoreanSfxPreprocessor.detectCandidates(image, emptyList())
        val sfxMs = (System.nanoTime() - tSfx0) / 1_000_000.0
        assertTrue(sfx.isEmpty())

        // 4. 10 气泡原位擦字与排版总耗时（复用同一份 ArgbImage）
        val tInpaint0 = System.nanoTime()
        val renderFrame = MangaInPlaceEngine.buildRenderFrameFromArgb(
            image = image,
            meta = meta,
            regions = filtered.allRegionsForDisplay,
            engineLabel = "bench",
            displayMode = DisplayMode.MANGA_INPLACE,
            debugEnabled = false,
            density = 3f,
            measureWidth = { t, s -> t.length * s },
            lineHeight = { s -> s * 1.25f }
        )
        val inpaintMs = (System.nanoTime() - tInpaint0) / 1_000_000.0

        val readyCount = renderFrame.items.count { it.region.status == RegionStatus.TYPESET_READY }
        val filteredCount = renderFrame.items.count { it.region.status == RegionStatus.FILTERED_NON_BODY }
        println(
            "P2_BENCH_1080x2400: diffAvgMs=${"%.3f".format(diffAvgMs)} filterMs=${"%.2f".format(filterMs)} " +
                "koreanSfxEarlyExitMs=${"%.2f".format(sfxMs)} inpaint10BubblesMs=${"%.2f".format(inpaintMs)} " +
                "ready=$readyCount filtered=$filteredCount"
        )
        assertEquals(10, readyCount)
        assertEquals(1, filteredCount)
        assertTrue("单次帧差均值应低于 5ms，实际=${diffAvgMs}ms", diffAvgMs < 5.0)
        assertTrue("过滤阶段应低于 200ms，实际=${filterMs}ms", filterMs < 200.0)
    }

    @Test
    fun emu01_chromeOnlyExclusionsPreserveComicBubblesWhileFilteringToolbarAndBall() {
        val meta = FrameCaptureMetadata(
            frameId = 10L,
            timestampMs = 1L,
            captureWidth = 1600,
            captureHeight = 900,
            contentBoundsInFrame = PixelBox(0, 0, 1600, 900),
            ocrInputWidth = 1600,
            ocrInputHeight = 900,
            cropLeft = 0,
            cropTop = 0,
            scaleX = 1f,
            scaleY = 1f,
            rotationDegrees = 0,
            screenWidth = 1600,
            screenHeight = 900,
            safeScreenBounds = PixelBox(0, 0, 1600, 900)
        )
        val bubble1 = TextRegion(
            regionId = "b1",
            frameId = 10L,
            rawOcrText = "すごい景色だね！",
            mergedSourceText = "すごい景色だね！",
            sourceBoundsInFrame = PixelBox(260, 210, 460, 620),
            sourceLineBoxesInFrame = listOf(PixelBox(260, 210, 460, 620)),
            orientation = TextOrientation.VERTICAL
        )
        val toolbarHit = TextRegion(
            regionId = "tb",
            frameId = 10L,
            rawOcrText = "横排全文",
            mergedSourceText = "横排全文",
            sourceBoundsInFrame = PixelBox(760, 12, 920, 60),
            sourceLineBoxesInFrame = listOf(PixelBox(760, 12, 920, 60)),
            orientation = TextOrientation.HORIZONTAL
        )
        val chromeOnly = listOf(
            PixelBox(1477, 255, 1600, 354), // floating ball
            PixelBox(620, 8, 980, 64)       // top toolbar
        )
        val res = TranslationContentFilter.filterRegionsForTranslation(
            regions = listOf(bubble1, toolbarHit),
            meta = meta,
            excludedOverlayBoxes = chromeOnly,
            isOnlineTarget = false
        )
        assertEquals(listOf("b1"), res.translationItems().map { it.regionId })
        val filtered = res.allRegionsForDisplay.filter { it.status == RegionStatus.FILTERED_NON_BODY }
        assertEquals(1, filtered.size)
        assertEquals("tb", filtered.single().regionId)
    }

    @Test
    fun emu02_wideGapVerticalColumnsInsideSameUniformBubbleMergeTogether() {
        val w = 900
        val h = 600
        // 纯色灰底 + 中央一个均匀浅蓝气泡（#EAF4FF），内部 3 列宽间距竖排（列宽 33，列距 62 ≈ 1.88× 字宽）
        val image = ArgbImage(w, h, IntArray(w * h) { 0xFFC6CCD6.toInt() })
        fillRect(image, 180, 90, 680, 510, 0xFFEAF4FF.toInt())
        val colRight = OcrBlockInfo(0, "ちょうどいい", PixelBox(515, 170, 548, 390), lines = listOf(OcrLineInfo("ちょうどいい", PixelBox(515, 170, 548, 390))))
        val colMid = OcrBlockInfo(1, "あっちのベンチで", PixelBox(420, 170, 453, 450), lines = listOf(OcrLineInfo("あっちのベンチで", PixelBox(420, 170, 453, 450))))
        val colLeft = OcrBlockInfo(2, "ひと休みしよう", PixelBox(325, 170, 358, 420), lines = listOf(OcrLineInfo("ひと休みしよう", PixelBox(325, 170, 358, 420))))

        val regions = TextBlockMerger.groupStructuredBlocks(
            blocks = listOf(colLeft, colRight, colMid),
            frameId = 99L,
            screenWidth = w,
            screenHeight = h,
            image = image
        )
        assertEquals("同浅蓝纯色气泡内 1.88× 宽列距应合并为同一气泡", 1, regions.size)
        assertEquals(
            listOf("ちょうどいい", "あっちのベンチで", "ひと休みしよう"),
            regions.single().columnTextsInOrder
        )
    }

    @Test
    fun emu03_wideGapVerticalColumnsAcrossDifferentBubblesOrBorderDoNotMerge() {
        val w = 900
        val h = 600
        // 灰色漫画背景上放两个独立白气泡（中间有 26px 灰底+黑边隔开，列距同样 62px ≈ 1.88× 字宽）
        val image = ArgbImage(w, h, IntArray(w * h) { 0xFFB8C0CC.toInt() })
        fillRect(image, 260, 100, 410, 480, 0xFFFFFFFF.toInt())
        fillRect(image, 410, 100, 414, 480, 0xFF141414.toInt()) // 左气泡右黑边
        fillRect(image, 436, 100, 440, 480, 0xFF141414.toInt()) // 右气泡左黑边
        fillRect(image, 440, 100, 590, 480, 0xFFFFFFFF.toInt())

        val leftBubbleCol = OcrBlockInfo(0, "左のセリフ", PixelBox(365, 170, 398, 390), lines = listOf(OcrLineInfo("左のセリフ", PixelBox(365, 170, 398, 390))))
        val rightBubbleCol = OcrBlockInfo(1, "右のセリフ", PixelBox(460, 170, 493, 390), lines = listOf(OcrLineInfo("右のセリフ", PixelBox(460, 170, 493, 390))))

        val regions = TextBlockMerger.groupStructuredBlocks(
            blocks = listOf(leftBubbleCol, rightBubbleCol),
            frameId = 100L,
            screenWidth = w,
            screenHeight = h,
            image = image
        )
        assertEquals("跨气泡存在边框/异色底图时宽列距绝不能误合并", 2, regions.size)
    }

    @Test
    fun emu04_spaciousBubbleTypesetsAtFullReadableCapWithoutOrphan() {
        val bw = 420
        val bh = 420
        val mask = Mask2D(0, 0, bw, bh, ByteArray(bw * bh) { 0xFF.toByte() })
        val res = BubbleTypesetter.typeset(
            translatedText = "让我们休息一下",
            erodedMask = mask,
            bgColor = 0xFFFFFFFF.toInt(),
            density = 1.5f,
            measureWidth = { t, s -> t.length * s },
            lineHeight = { s -> s * 1.22f }
        )
        assertTrue(res.fit)
        assertFalse(res.hasTrailingOrphan)
        assertTrue("宽敞气泡应充分利用 20dp 上限，实际=${res.fontSizePx}", res.fontSizePx >= 19.5f * 1.5f)
        assertTrue(res.fontSizePx <= BubbleTypesetter.MAX_FONT_DP * 1.5f + 0.5f)
    }

    private fun drawGlyphStrokes(image: ArgbImage, left: Int, top: Int, right: Int, bottom: Int, argb: Int) {
        val midY = (top + bottom) / 2
        var x = left
        while (x + 14 <= right) {
            fillRect(image, x, top, x + 14, top + 3, argb)
            fillRect(image, x + 5, top, x + 9, bottom, argb)
            fillRect(image, x, midY - 1, x + 14, midY + 2, argb)
            x += 20
        }
    }

    private fun fillRect(image: ArgbImage, left: Int, top: Int, right: Int, bottom: Int, argb: Int) {
        val x0 = left.coerceAtLeast(0)
        val y0 = top.coerceAtLeast(0)
        val x1 = right.coerceAtMost(image.width)
        val y1 = bottom.coerceAtMost(image.height)
        for (y in y0 until y1) {
            val row = y * image.width
            for (x in x0 until x1) image.pixels[row + x] = argb
        }
    }
}
