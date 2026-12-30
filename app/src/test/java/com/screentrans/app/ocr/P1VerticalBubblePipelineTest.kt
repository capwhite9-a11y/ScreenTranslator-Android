package com.screentrans.app.ocr

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.OcrBlockInfo
import com.screentrans.app.model.OcrElementInfo
import com.screentrans.app.model.OcrLineInfo
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.Point2i
import com.screentrans.app.model.RegionRole
import com.screentrans.app.overlay.LayoutBlockInput
import com.screentrans.app.overlay.OverlayLayoutPlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class P1VerticalBubblePipelineTest {
    @Test
    fun stage1And2_threeRawColumnsBecomeOneBubbleInReadingOrder() {
        // 夏目漱石《吾輩は猫である》开篇（公版），人为划成漫画气泡的三列。
        val raw = listOf(
            OcrRawItem(11, "吾輩は猫", PixelBox(520, 104, 544, 196)),
            OcrRawItem(22, "である。名", PixelBox(483, 100, 507, 216)),
            OcrRawItem(33, "前はまだ無い。", PixelBox(446, 103, 470, 263))
        )
        val expected = "吾輩は猫である。名前はまだ無い。"
        assertEquals(listOf("吾輩は猫", "である。名", "前はまだ無い。"), raw.map { it.text })
        assertNotEquals(expected, raw.sortedBy { it.box.left }.joinToString("") { it.text })

        val bubbles = merge(raw)
        assertEquals(1, bubbles.size)
        val bubble = bubbles.single()
        assertEquals(TextOrientation.VERTICAL, bubble.orientation)
        assertEquals(11, bubble.id)
        assertEquals(listOf(11, 22, 33), bubble.sourceIds)
        assertEquals(expected, bubble.text)
        assertEquals(PixelBox(446, 100, 544, 263), bubble.box)
        assertEquals(3, bubble.lineCount)
        assertEquals(bubbles, merge(raw.reversed()))
    }

    @Test
    fun stage2_splitColumnReadsTopToBottomBeforeMovingLeft() {
        val raw = listOf(
            OcrRawItem(2, "猫", PixelBox(519, 177, 541, 201)),
            OcrRawItem(3, "である。", PixelBox(483, 106, 506, 201)),
            OcrRawItem(1, "吾輩は", PixelBox(520, 100, 544, 167)),
            OcrRawItem(90, "・", PixelBox(480, 106, 483, 111)),
            OcrRawItem(91, " ", PixelBox(450, 105, 474, 172))
        )
        val bubble = merge(raw).single()
        assertEquals(listOf(1, 2, 3), bubble.sourceIds)
        assertEquals("吾輩は猫である。", bubble.text)
        assertEquals(PixelBox(483, 100, 544, 201), bubble.box)
        assertEquals(2, bubble.lineCount)
    }

    @Test
    fun stage3_panelGutterKeepsTwoBubblesSeparateAndRightBubbleFirst() {
        val raw = listOf(
            OcrRawItem(1, "左の", PixelBox(386, 100, 410, 157)),
            OcrRawItem(2, "気泡。", PixelBox(350, 105, 374, 181)),
            OcrRawItem(3, "右の", PixelBox(486, 113, 510, 170)),
            OcrRawItem(4, "気泡。", PixelBox(450, 112, 474, 188))
        )
        val bubbles = merge(raw)
        assertEquals(listOf(listOf(3, 4), listOf(1, 2)), bubbles.map { it.sourceIds })
        assertEquals(listOf("右の気泡。", "左の気泡。"), bubbles.map { it.text })
        assertTrue(bubbles.all { it.orientation == TextOrientation.VERTICAL && it.lineCount == 2 })
    }

    @Test
    fun stage3_staggeredBubblesWithSomeOverlapStaySeparateInTopToBottomOrder() {
        val raw = listOf(
            OcrRawItem(1, "先に読む。", PixelBox(460, 100, 480, 220)),
            OcrRawItem(2, "次に読む。", PixelBox(491, 176, 511, 296))
        )
        val bubbles = merge(raw.reversed())
        assertEquals(listOf(listOf(1), listOf(2)), bubbles.map { it.sourceIds })
    }

    @Test
    fun stage3_aChainOfCloseColumnsCannotBecomeOnePageWideBubble() {
        val raw = (0 until 18).map { index ->
            val left = 300 + index * 33
            OcrRawItem(index, "日本語", PixelBox(left, 200, left + 24, 272))
        }
        val groups = merge(raw)
        assertTrue(groups.size > 1)
        assertTrue(groups.all { it.orientation == TextOrientation.VERTICAL && it.lineCount > 1 })
        assertEquals(raw.map { it.id }.reversed(), groups.flatMap { it.sourceIds })
    }

    @Test
    fun stage4_englishTokensKeepTheirSpaceWithinAVerticalBubble() {
        val raw = listOf(
            OcrRawItem(4, "を確認。", PixelBox(610, 102, 634, 194)),
            OcrRawItem(3, "System", PixelBox(645, 195, 670, 222)),
            OcrRawItem(2, "OK", PixelBox(645, 165, 669, 190)),
            OcrRawItem(1, "端末は", PixelBox(645, 98, 669, 161))
        )
        val bubble = merge(raw).single()
        assertEquals(TextOrientation.VERTICAL, bubble.orientation)
        assertEquals(2, bubble.lineCount)
        assertEquals(listOf(1, 2, 3, 4), bubble.sourceIds)
        assertEquals("端末はOK Systemを確認。", bubble.text)
    }

    @Test
    fun stage4_horizontalMixedParagraphsAndVerticalBubbleFollowPageOrder() {
        val heading = OcrRawItem(1, "設定は System", PixelBox(90, 45, 278, 69))
        val nextLine = OcrRawItem(2, "Ready を確認。", PixelBox(94, 76, 276, 100))
        val right = OcrRawItem(3, "右の", PixelBox(660, 160, 684, 216))
        val left = OcrRawItem(4, "気泡。", PixelBox(624, 159, 648, 236))
        val footer = OcrRawItem(5, "Engine Ready", PixelBox(90, 320, 255, 344))
        val otherFooter = OcrRawItem(6, "次のページ Next", PixelBox(610, 320, 795, 344))
        val raw = listOf(otherFooter, left, nextLine, footer, right, heading)

        val groups = merge(raw)
        assertEquals(listOf(listOf(1, 2), listOf(3, 4), listOf(5), listOf(6)), groups.map { it.sourceIds })
        assertEquals(listOf("設定は System Ready を確認。", "右の気泡。", "Engine Ready", "次のページ Next"),
            groups.map { it.text })
        assertEquals(listOf(TextOrientation.HORIZONTAL, TextOrientation.VERTICAL,
            TextOrientation.HORIZONTAL, TextOrientation.HORIZONTAL), groups.map { it.orientation })
        assertEquals(groups, merge(raw.reversed()))
    }

    @Test
    fun stage4_chineseUsesVerticalOrderAndLatinUsesHorizontalOrder() {
        val raw = listOf(
            OcrRawItem(1, "世界。", PixelBox(405, 110, 429, 180)),
            OcrRawItem(2, "你好", PixelBox(440, 110, 464, 162))
        )
        val chinese = merge(raw, OcrScript.CHINESE).single()
        assertEquals(TextOrientation.VERTICAL, chinese.orientation)
        assertEquals("你好世界。", chinese.text)
        val latin = merge(raw, OcrScript.LATIN)
        assertEquals(listOf(1, 2), latin.map { it.id })
        assertTrue(latin.all { it.orientation == TextOrientation.HORIZONTAL })
    }

    @Test
    fun stage1To5_publicJapaneseVerticalSample_endToEndOverlayPlan() {
        // 端到端对照：公版夏目漱石《吾輩は猫である》开篇竖排三列 + 贴边含英文气泡
        val raw = listOf(
            // 气泡 1（右侧）：3 列竖排
            OcrRawItem(11, "吾輩は猫", PixelBox(960, 140, 996, 300)),
            OcrRawItem(12, "である。名", PixelBox(912, 136, 948, 326)),
            OcrRawItem(13, "前はまだ無い。", PixelBox(864, 140, 900, 380)),
            // 气泡 2（左侧）：中英混排竖排窄框
            OcrRawItem(21, "端末は", PixelBox(42, 220, 78, 310)),
            OcrRawItem(22, "Status", PixelBox(42, 316, 80, 352)),
            OcrRawItem(23, "正常です。", PixelBox(2, 224, 38, 360))
        )

        val merged = merge(raw)
        assertEquals(2, merged.size)
        assertEquals("吾輩は猫である。名前はまだ無い。", merged[0].text)
        assertEquals("端末はStatus正常です。", merged[1].text)
        assertEquals(listOf(11, 12, 13), merged[0].sourceIds)
        assertEquals(listOf(21, 22, 23), merged[1].sourceIds)

        val translations = mapOf(
            "吾輩は猫である。名前はまだ無い。" to "我是猫，还没有名字。",
            "端末はStatus正常です。" to "终端 Status 正常。"
        )
        val density = 2f
        val safeBounds = PixelBox(12, 96, 1068, 1840)
        val planned = OverlayLayoutPlanner.plan(
            blocks = merged.map { g ->
                LayoutBlockInput(
                    id = g.id,
                    originalText = g.text,
                    translatedText = translations.getValue(g.text),
                    anchorBox = g.box,
                    backgroundColor = 0xE6FFFFFF.toInt(),
                    textColor = 0xFF181818.toInt()
                )
            },
            safeBounds = safeBounds,
            density = density,
            measureWidth = { s, size ->
                s.sumOf { c -> if (c.code < 128) 0.54 else 1.0 }.toFloat() * size
            }
        )
        assertEquals(2, planned.size)
        for (p in planned) {
            assertTrue("字号不低于 12dp", p.fontSizePx >= 12f * density)
            assertFalse("不应静默截断", p.overflowed)
            assertEquals("扩框不得越出屏幕安全区", p.box, p.box.intersect(safeBounds))
        }
        assertEquals("英文词 Status 不得被拆断", 1, planned[1].lines.count { "Status" in it })
    }

    @Test
    fun structured_blackBubbleBorderBetweenAdjacentVerticalBubblesPreventsCrossMerge() {
        val width = 640
        val height = 400
        // 两个极近竖排气泡：气泡间水平缝隙仅 24px（<= 1.35 * 24px），仅靠几何约束会合并；
        // 在缝隙中间画一条黑色气泡轮廓线后，传入 ArgbImage 必须拒绝跨泡合并。
        val blocks = listOf(
            OcrBlockInfo(1, "右の", PixelBox(520, 100, 544, 210), confidence = 0.92f),
            OcrBlockInfo(2, "気泡。", PixelBox(486, 102, 510, 218), confidence = 0.88f),
            OcrBlockInfo(3, "左の", PixelBox(438, 100, 462, 212), confidence = 0.91f),
            OcrBlockInfo(4, "気泡。", PixelBox(404, 104, 428, 220), confidence = 0.89f)
        )

        val plainWhite = solidImage(width, height, 0xFFFFFFFF.toInt())
        val mergedWithoutBorder = TextBlockMerger.groupStructuredBlocks(
            blocks = blocks,
            frameId = 7L,
            screenWidth = width,
            screenHeight = height,
            script = OcrScript.JAPANESE,
            image = plainWhite
        )
        assertEquals("无边框白底且极近时几何上会合并为 1 个气泡", 1, mergedWithoutBorder.size)

        val bordered = solidImage(width, height, 0xFFFFFFFF.toInt())
        drawRectFill(bordered, left = 472, top = 80, right = 476, bottom = 240, color = 0xFF101010.toInt())
        val splitWithBorder = TextBlockMerger.groupStructuredBlocks(
            blocks = blocks,
            frameId = 7L,
            screenWidth = width,
            screenHeight = height,
            script = OcrScript.JAPANESE,
            image = bordered
        )

        assertEquals("存在黑色气泡边框时必须拒绝跨泡合并", 2, splitWithBorder.size)
        assertEquals(listOf("f7_r0", "f7_r1"), splitWithBorder.map { it.regionId })
        assertEquals(listOf("右の気泡。", "左の気泡。"), splitWithBorder.map { it.mergedSourceText })
        assertTrue(splitWithBorder.all { it.orientation == TextOrientation.VERTICAL && it.role == RegionRole.DIALOGUE })
        assertEquals(listOf(PixelBox(520, 100, 544, 210), PixelBox(486, 102, 510, 218)), splitWithBorder[0].sourceLineBoxesInFrame)
        assertEquals(listOf(PixelBox(438, 100, 462, 212), PixelBox(404, 104, 428, 220)), splitWithBorder[1].sourceLineBoxesInFrame)
    }

    @Test
    fun structured_curvedBubbleBorderPreventsCrossMerge() {
        val width = 640
        val height = 400
        val blocks = listOf(
            OcrBlockInfo(1, "右の言葉", PixelBox(490, 100, 514, 220)),
            OcrBlockInfo(2, "左の言葉", PixelBox(442, 100, 466, 220))
        )
        val curvedBorder = solidImage(width, height, 0xFFFFFFFF.toInt())
        for (y in 90..230) {
            val dy = (y - 160) / 70.0
            val curveX = (476 + (dy * dy * 4.0)).toInt()
            drawRectFill(curvedBorder, curveX, y, curveX + 2, y + 1, 0xFF141414.toInt())
        }

        val regions = TextBlockMerger.groupStructuredBlocks(
            blocks = blocks,
            frameId = 8L,
            screenWidth = width,
            screenHeight = height,
            script = OcrScript.JAPANESE,
            image = curvedBorder
        )
        assertEquals(2, regions.size)
        assertEquals(listOf("右の言葉", "左の言葉"), regions.map { it.mergedSourceText })
    }

    @Test
    fun structured_furiganaSmallNoteDoesNotMergeWithMainDialogue() {
        val width = 800
        val height = 600
        val blocks = listOf(
            // 主竖排对白（列宽 28px）
            OcrBlockInfo(1, "吾輩は猫", PixelBox(500, 100, 528, 240), confidence = 0.94f),
            OcrBlockInfo(2, "である。", PixelBox(462, 102, 490, 236), confidence = 0.92f),
            // 紧贴主列右侧的振假名小注（列宽 12px <= 0.55 * 28 = 15.4px）
            OcrBlockInfo(3, "わがはい", PixelBox(532, 104, 544, 168), confidence = 0.80f),
            // 横排主对白 + 顶部小注
            OcrBlockInfo(4, "次の章へ進む", PixelBox(100, 420, 320, 448), confidence = 0.95f),
            OcrBlockInfo(5, "つぎのしょう", PixelBox(110, 402, 196, 414), confidence = 0.78f)
        )

        val regions = TextBlockMerger.groupStructuredBlocks(
            blocks = blocks,
            frameId = 12L,
            screenWidth = width,
            screenHeight = height,
            script = OcrScript.JAPANESE
        )

        val mainVertical = regions.firstOrNull { it.mergedSourceText == "吾輩は猫である。" }
        assertNotNull("主对白应正常合并且不包含振假名", mainVertical)
        assertEquals(RegionRole.DIALOGUE, mainVertical!!.role)
        assertEquals(2, mainVertical.sourceLineBoxesInFrame.size)

        val verticalFurigana = regions.firstOrNull { it.mergedSourceText == "わがはい" }
        assertNotNull("竖排振假名应独立保留而不被删除或误并", verticalFurigana)
        assertEquals(RegionRole.SMALL_NOTE, verticalFurigana!!.role)

        val mainHorizontal = regions.firstOrNull { it.mergedSourceText == "次の章へ進む" }
        assertNotNull(mainHorizontal)
        assertEquals(RegionRole.DIALOGUE, mainHorizontal!!.role)

        val horizontalNote = regions.firstOrNull { it.mergedSourceText == "つぎのしょう" }
        assertNotNull("横排小注应独立保留", horizontalNote)
        assertEquals(RegionRole.SMALL_NOTE, horizontalNote!!.role)
    }

    @Test
    fun structured_preservesEnglishRomajiNamesKatakanaSfxAndStructuredFields() {
        val width = 1080
        val height = 1920
        val canvas = solidImage(width, height, 0xFFFFFFFF.toInt())
        // 为规整旁白框绘制黑色矩形四边边框
        drawRectBorder(canvas, left = 96, top = 760, right = 440, bottom = 840, thickness = 3, color = 0xFF101010.toInt())

        val colLeft = PixelBox(610, 102, 634, 194)
        val colRightTop = PixelBox(645, 98, 669, 170)
        val colRightMid = PixelBox(645, 174, 669, 198)
        val colRightBot = PixelBox(645, 202, 670, 227)

        // 明显倾斜（约 25°）的拟声词多边形
        val tiltedSfxPoly = listOf(
            Point2i(160, 420),
            Point2i(268, 370),
            Point2i(288, 414),
            Point2i(180, 464)
        )
        val tiltedSfxBox = PixelBox(160, 370, 288, 464)

        val blocks = listOf(
            // 故意按从左到右未重排顺序输入，检验 rawOcrText 与 mergedSourceText 区分及片假名人名/英文/罗马音保留
            OcrBlockInfo(10, "を確認。", colLeft, lines = listOf(OcrLineInfo("を確認。", colLeft, confidence = 0.90f)), confidence = 0.90f),
            OcrBlockInfo(11, "ナルトの", colRightTop, lines = listOf(OcrLineInfo("ナルトの", colRightTop, confidence = 0.80f)), confidence = 0.80f),
            OcrBlockInfo(12, "HP", colRightMid, lines = listOf(OcrLineInfo("HP", colRightMid, confidence = 0.85f)), confidence = 0.85f),
            OcrBlockInfo(13, "Kage", colRightBot, lines = listOf(OcrLineInfo("Kage", colRightBot, confidence = 0.95f)), confidence = 0.95f),
            // 倾斜拟声词
            OcrBlockInfo(20, "ゴゴゴ", tiltedSfxBox, polygon = tiltedSfxPoly, confidence = 0.78f),
            // 超大号孤立拟声词
            OcrBlockInfo(21, "ドン!!", PixelBox(760, 520, 880, 620), confidence = 0.92f),
            // 横排罗马音 + 英文
            OcrBlockInfo(30, "Sakura OK", PixelBox(120, 650, 300, 678), confidence = 0.88f),
            // 规整矩形旁白框内的旁白
            OcrBlockInfo(40, "その夜、風が吹いた。", PixelBox(118, 784, 418, 816), confidence = 0.96f)
        )

        val regions = TextBlockMerger.groupStructuredBlocks(
            blocks = blocks,
            frameId = 42L,
            screenWidth = width,
            screenHeight = height,
            script = OcrScript.JAPANESE,
            image = canvas
        )

        assertEquals(5, regions.size)
        assertEquals((0 until 5).map { "f42_r$it" }, regions.map { it.regionId })

        val dialogue = regions.first { it.mergedSourceText == "ナルトのHP Kageを確認。" }
        assertEquals(TextOrientation.VERTICAL, dialogue.orientation)
        assertEquals(RegionRole.DIALOGUE, dialogue.role)
        assertEquals("を確認。\nナルトの\nHP\nKage", dialogue.rawOcrText)
        assertEquals(listOf(colRightTop, colRightMid, colRightBot, colLeft), dialogue.sourceLineBoxesInFrame)
        assertEquals(PixelBox(610, 98, 670, 227), dialogue.sourceBoundsInFrame)
        assertNotNull(dialogue.confidence)
        assertEquals(0.875f, dialogue.confidence!!, 0.001f)

        val tiltedSfx = regions.first { it.mergedSourceText == "ゴゴゴ" }
        assertEquals(RegionRole.SFX_OR_DISPLAY, tiltedSfx.role)
        assertEquals(tiltedSfxPoly, tiltedSfx.sourcePolygonInFrame)
        assertEquals("ゴゴゴ", tiltedSfx.rawOcrText)

        val bigSfx = regions.first { it.mergedSourceText == "ドン!!" }
        assertEquals(RegionRole.SFX_OR_DISPLAY, bigSfx.role)
        assertEquals("ドン!!", bigSfx.rawOcrText)

        val romajiEnglish = regions.first { it.mergedSourceText == "Sakura OK" }
        assertEquals(RegionRole.DIALOGUE, romajiEnglish.role)
        assertEquals("Sakura OK", romajiEnglish.rawOcrText)
        assertEquals(listOf(PixelBox(120, 650, 300, 678)), romajiEnglish.sourceLineBoxesInFrame)

        val narration = regions.first { it.mergedSourceText == "その夜、風が吹いた。" }
        assertEquals(RegionRole.NARRATION, narration.role)
    }

    @Test
    fun structured_threeColumnVerticalBubble_allSixPermutationsProduceIdenticalOrder() {
        val colRight = PixelBox(620, 120, 650, 290)
        val colMid = PixelBox(580, 118, 610, 305)
        val colLeft = PixelBox(540, 124, 570, 285)
        val baseColumns = listOf(
            OcrBlockInfo(1, "記憶力しか", colRight, lines = listOf(OcrLineInfo("記憶力しか", colRight, confidence = 0.92f)), confidence = 0.92f),
            OcrBlockInfo(2, "取り柄のない", colMid, lines = listOf(OcrLineInfo("取り柄のない", colMid, confidence = 0.91f)), confidence = 0.91f),
            OcrBlockInfo(3, "私ですが…", colLeft, lines = listOf(OcrLineInfo("私ですが…", colLeft, confidence = 0.90f)), confidence = 0.90f)
        )
        val permutations = listOf(
            listOf(0, 1, 2),
            listOf(0, 2, 1),
            listOf(1, 0, 2),
            listOf(1, 2, 0),
            listOf(2, 0, 1),
            listOf(2, 1, 0)
        )
        val expectedText = "記憶力しか取り柄のない私ですが…"
        val expectedColBoxes = listOf(colRight, colMid, colLeft)
        val expectedColTexts = listOf("記憶力しか", "取り柄のない", "私ですが…")

        for (perm in permutations) {
            val input = perm.mapIndexed { idx, colIdx -> baseColumns[colIdx].copy(id = idx + 1) }
            val regions = TextBlockMerger.groupStructuredBlocks(
                blocks = input,
                frameId = 100L,
                screenWidth = 1080,
                screenHeight = 1920,
                script = OcrScript.JAPANESE
            )
            assertEquals("排列 $perm 必须归为同一气泡", 1, regions.size)
            val region = regions.single()
            assertEquals("排列 $perm 合并送译文本必须一致", expectedText, region.mergedSourceText)
            assertEquals("排列 $perm 逐列坐标必须严格从右到左", expectedColBoxes, region.columnBoxesInOrder)
            assertEquals("排列 $perm 逐列文本必须严格从右到左", expectedColTexts, region.columnTextsInOrder)
            assertEquals(TextOrientation.VERTICAL, region.orientation)
        }
    }

    @Test
    fun structured_unevenTopsAndViewportTruncatedVerticalColumns_preserveRightToLeftOrder() {
        // 顶部高低错落 + 贴近画面顶部/底部截断的竖排三列
        val c1 = PixelBox(720, 0, 750, 150)     // 贴上边缘截断
        val c2 = PixelBox(680, 38, 710, 210)    // 顶部更低
        val c3 = PixelBox(640, 22, 670, 230)
        val blocks = listOf(
            OcrBlockInfo(1, "味なら", c3),
            OcrBlockInfo(2, "好まれている", c2),
            OcrBlockInfo(3, "それでも先生が", c1)
        )
        val regions = TextBlockMerger.groupStructuredBlocks(
            blocks = blocks,
            frameId = 101L,
            screenWidth = 1080,
            screenHeight = 1920,
            script = OcrScript.JAPANESE
        )
        assertEquals(1, regions.size)
        val r = regions.single()
        assertEquals("それでも先生が好まれている味なら", r.mergedSourceText)
        assertEquals(listOf(c1, c2, c3), r.columnBoxesInOrder)
        assertEquals(listOf("それでも先生が", "好まれている", "味なら"), r.columnTextsInOrder)
    }

    @Test
    fun structured_twoColumnsMergedIntoSingleWideLineBox_splitByElementsRightToLeft() {
        val leftColTop = PixelBox(420, 100, 448, 175)
        val leftColBot = PixelBox(420, 180, 448, 260)
        val rightColTop = PixelBox(462, 102, 490, 180)
        val rightColBot = PixelBox(462, 185, 490, 262)
        val mergedWideBox = PixelBox(420, 100, 490, 262)
        val wideLine = OcrLineInfo(
            text = "淹れたコーヒーですが…所詮コーヒーメーカーで",
            box = mergedWideBox,
            confidence = 0.86f,
            elements = listOf(
                OcrElementInfo("淹れた", leftColTop, confidence = 0.85f),
                OcrElementInfo("コーヒーですが…", leftColBot, confidence = 0.87f),
                OcrElementInfo("所詮コーヒー", rightColTop, confidence = 0.86f),
                OcrElementInfo("メーカーで", rightColBot, confidence = 0.86f)
            )
        )
        val regions = TextBlockMerger.groupStructuredBlocks(
            blocks = listOf(OcrBlockInfo(1, wideLine.text, mergedWideBox, lines = listOf(wideLine), confidence = 0.86f)),
            frameId = 102L,
            screenWidth = 1080,
            screenHeight = 1920,
            script = OcrScript.JAPANESE
        )
        assertEquals(1, regions.size)
        val r = regions.single()
        assertEquals("所詮コーヒーメーカーで淹れたコーヒーですが…", r.mergedSourceText)
        assertEquals(2, r.columnBoxesInOrder.size)
        assertTrue("首列应在右、次列应在左", r.columnBoxesInOrder[0].centerX > r.columnBoxesInOrder[1].centerX)
    }

    @Test
    fun structured_mixedHorizontalAndVerticalAndNoiseArtifactFiltering() {
        val col1 = PixelBox(800, 160, 830, 320)
        val col2 = PixelBox(760, 165, 790, 325)
        val strayNoise = PixelBox(730, 170, 748, 198) // 边缘极小低置信度单字母噪声 T
        val horizLine1 = PixelBox(120, 620, 420, 650)
        val horizLine2 = PixelBox(120, 658, 390, 688)

        val blocks = listOf(
            OcrBlockInfo(1, "コーヒーでも", col1, lines = listOf(OcrLineInfo("コーヒーでも", col1, confidence = 0.94f)), confidence = 0.94f),
            OcrBlockInfo(2, "淹れましょうか", col2, lines = listOf(OcrLineInfo("淹れましょうか", col2, confidence = 0.92f)), confidence = 0.92f),
            OcrBlockInfo(3, "T", strayNoise, lines = listOf(OcrLineInfo("T", strayNoise, confidence = 0.42f)), confidence = 0.42f),
            OcrBlockInfo(4, "第一行横排说明", horizLine1, lines = listOf(OcrLineInfo("第一行横排说明", horizLine1, confidence = 0.95f)), confidence = 0.95f),
            OcrBlockInfo(5, "第二行继续。", horizLine2, lines = listOf(OcrLineInfo("第二行继续。", horizLine2, confidence = 0.95f)), confidence = 0.95f)
        )
        val regions = TextBlockMerger.groupStructuredBlocks(
            blocks = blocks,
            frameId = 103L,
            screenWidth = 1080,
            screenHeight = 1920,
            script = OcrScript.JAPANESE
        )
        val vertical = regions.first { it.orientation == TextOrientation.VERTICAL }
        val horizontal = regions.first { it.orientation == TextOrientation.HORIZONTAL }
        assertEquals("コーヒーでも淹れましょうか", vertical.mergedSourceText)
        assertEquals(listOf("コーヒーでも", "淹れましょうか"), vertical.columnTextsInOrder)
        assertEquals("第一行横排说明第二行继续。", horizontal.mergedSourceText)
        assertEquals(listOf(horizLine1, horizLine2), horizontal.columnBoxesInOrder)
    }

    private val dialogueBoxes = listOf(
        PixelBox(620, 120, 650, 290),
        PixelBox(580, 118, 610, 305),
        PixelBox(540, 124, 570, 285)
    )

    private fun dialogueRegion(texts: List<String>, order: List<Int>) =
        TextBlockMerger.groupStructuredBlocks(
            blocks = order.mapIndexed { index, column ->
                val box = dialogueBoxes[column]
                val text = texts[column]
                OcrBlockInfo(index + 1, text, box,
                    lines = listOf(OcrLineInfo(text, box, confidence = 0.92f)), confidence = 0.92f)
            },
            frameId = 100L,
            screenWidth = 1080,
            screenHeight = 1920,
            script = OcrScript.JAPANESE
        ).single()

    @Test
    fun structured_threeColumnVerticalBubble_sixPermutationsForDialogueWithPunctuation() {
        val texts = listOf("なんでもない！", "急に虫が飛んできて", "びっくりしただけだから！")
        for (first in texts.indices) {
            val rest = texts.indices.filter { it != first }
            for (order in listOf(listOf(first) + rest, listOf(first) + rest.reversed())) {
                val region = dialogueRegion(texts, order)
                assertEquals("order=$order", texts.joinToString(""), region.mergedSourceText)
                assertEquals("order=$order", dialogueBoxes, region.columnBoxesInOrder)
                assertEquals("order=$order", texts, region.columnTextsInOrder)
            }
        }
    }

    @Test
    fun structured_threeColumnBenchDialogue_preservesExactColumnOrderAndBoxes() {
        val texts = listOf("ちょうどいい", "あっちのベンチで", "ひと休みしよう")
        val region = dialogueRegion(texts, listOf(2, 0, 1))
        assertEquals(texts, region.columnTextsInOrder)
        assertEquals(dialogueBoxes, region.columnBoxesInOrder)
        assertEquals("ちょうどいいあっちのベンチでひと休みしよう", region.mergedSourceText)
    }

    @Test
    fun bubbleCropExpansionIncludesDroppedRightColumnAndClipsNeighborBubble() {
        val region = dialogueRegion(listOf("ちょうどいい", "あっちのベンチで", "ひと休みしよう"), listOf(1, 2))
        val bubble = PixelBox(510, 65, 670, 360)
        val neighbor = PixelBox(672, 90, 720, 320)
        val neighbors = listOf(neighbor)
        val standard = requireNotNull(MlKitOcrEngine.computeSafeClusterCrop(region, neighbors, 1080, 1920))
        val crop = requireNotNull(MlKitOcrEngine.computeSafeClusterCrop(region, neighbors, 1080, 1920, bubble))
        assertTrue(standard.right < dialogueBoxes.first().right)
        assertEquals(PixelBox(506, 61, 670, 364), crop)
        assertTrue(crop.right >= dialogueBoxes.first().right && crop.right < neighbor.left)
    }

    @Test
    fun structured_shortRightColumnWithTallLeftColumnInSingleBlock_splitsRightToLeftAndPopulatesDiagnostics() {
        val shortRight = PixelBox(620, 120, 650, 152) // height 32, width 30 -> aspect 1.07 (< 1.35)
        val tallLeft = PixelBox(580, 118, 610, 290)   // height 172, width 30 -> aspect 5.73 (>= 1.35)
        val union = shortRight.union(tallLeft)
        val block = OcrBlockInfo(
            id = 1,
            text = "急に虫が飛んできてえっ",
            box = union,
            lines = listOf(
                OcrLineInfo("急に虫が飛んできて", tallLeft, confidence = 0.91f),
                OcrLineInfo("えっ", shortRight, confidence = 0.87f)
            ),
            confidence = 0.89f
        )
        val regions = TextBlockMerger.groupStructuredBlocks(
            blocks = listOf(block),
            frameId = 104L,
            screenWidth = 1080,
            screenHeight = 1920,
            script = OcrScript.JAPANESE,
            rawRecognizerLineCount = 2
        )
        assertEquals(1, regions.size)
        val r = regions.single()
        assertEquals(TextOrientation.VERTICAL, r.orientation)
        assertEquals("えっ急に虫が飛んできて", r.mergedSourceText)
        assertEquals(listOf("えっ", "急に虫が飛んできて"), r.columnTextsInOrder)
        assertEquals(listOf(shortRight, tallLeft), r.columnBoxesInOrder)
        assertNotNull(r.diagnostics)
        assertEquals(2, r.diagnostics!!.rawRecognizerLineCount)
        assertTrue(r.diagnostics!!.mergeDecisionNote.contains("merged="))
    }

    private fun solidImage(width: Int, height: Int, argb: Int): ArgbImage =
        ArgbImage(width, height, IntArray(width * height) { argb })

    private fun drawRectFill(image: ArgbImage, left: Int, top: Int, right: Int, bottom: Int, color: Int) {
        val l = left.coerceIn(0, image.width)
        val t = top.coerceIn(0, image.height)
        val r = right.coerceIn(0, image.width)
        val b = bottom.coerceIn(0, image.height)
        for (y in t until b) {
            for (x in l until r) {
                image.setPixel(x, y, color)
            }
        }
    }

    private fun drawRectBorder(
        image: ArgbImage,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        thickness: Int,
        color: Int
    ) {
        drawRectFill(image, left, top, right, top + thickness, color)
        drawRectFill(image, left, bottom - thickness, right, bottom, color)
        drawRectFill(image, left, top, left + thickness, bottom, color)
        drawRectFill(image, right - thickness, top, right, bottom, color)
    }

    private fun merge(items: List<OcrRawItem>, script: OcrScript = OcrScript.JAPANESE): List<MergedTextGroup> =
        TextBlockMerger.mergeBoxes(items, screenWidth = 1080, screenHeight = 1920, script = script)
}
