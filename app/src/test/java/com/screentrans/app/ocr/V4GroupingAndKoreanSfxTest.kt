package com.screentrans.app.ocr

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.OcrBlockInfo
import com.screentrans.app.model.OcrElementInfo
import com.screentrans.app.model.OcrLineInfo
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.Point2i
import com.screentrans.app.model.RegionRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class V4GroupingAndKoreanSfxTest {

    // ==================== 5A: 彩色/倾斜英文对白分组、重叠去重、装饰符号 9 校验 ====================

    @Test
    fun section5A_tiltedColoredTwoLineEnglishBubble_mergesIntoOneDialogueNotSfx() {
        val poly1 = tiltedRectPoly(cx = 300.0, cy = 400.0, w = 160.0, h = 38.0, angleDeg = -16.0)
        val poly2 = tiltedRectPoly(cx = 306.0, cy = 444.0, w = 210.0, h = 38.0, angleDeg = -16.0)
        val b1 = polyBounds(poly1)
        val b2 = polyBounds(poly2)

        val blocks = listOf(
            OcrBlockInfo(
                id = 1,
                text = "But I'm",
                box = b1,
                polygon = poly1,
                lines = listOf(OcrLineInfo("But I'm", b1, poly1, confidence = 0.90f)),
                confidence = 0.90f
            ),
            OcrBlockInfo(
                id = 2,
                text = "sweating…",
                box = b2,
                polygon = poly2,
                lines = listOf(OcrLineInfo("sweating…", b2, poly2, confidence = 0.88f)),
                confidence = 0.88f
            )
        )
        val image = solidImage(1080, 1920, 0xFFFFF4F6.toInt())

        val regions = TextBlockMerger.groupStructuredBlocks(
            blocks = blocks,
            frameId = 1103L,
            screenWidth = 1080,
            screenHeight = 1920,
            script = OcrScript.LATIN,
            image = image,
            rawRecognizerLineCount = 2
        )

        assertEquals("倾斜双行英文对白必须合并为 1 个区域", 1, regions.size)
        val r = regions.single()
        assertEquals("But I'm sweating…", r.mergedSourceText)
        assertEquals("倾斜/彩色对白绝不能自动判为 SFX_OR_DISPLAY", RegionRole.DIALOGUE, r.role)
        assertEquals(TextOrientation.HORIZONTAL, r.orientation)
        assertNotNull(r.diagnostics)
        assertEquals(2, r.diagnostics!!.rawRecognizerLineCount)
        assertTrue(r.diagnostics!!.mergeDecisionNote.contains("merged="))
        assertTrue(r.diagnostics!!.mergeDecisionNote.contains("not_sfx"))
    }

    @Test
    fun section5A_tiltedTwoLineSingleBlock_keepsTogetherAsDialogue() {
        val poly1 = tiltedRectPoly(cx = 300.0, cy = 400.0, w = 150.0, h = 36.0, angleDeg = 15.0)
        val poly2 = tiltedRectPoly(cx = 308.0, cy = 440.0, w = 195.0, h = 36.0, angleDeg = 15.0)
        val b1 = polyBounds(poly1)
        val b2 = polyBounds(poly2)
        val union = b1.union(b2)
        val block = OcrBlockInfo(
            id = 1,
            text = "But I'm\nsweating…",
            box = union,
            polygon = tiltedRectPoly(cx = 304.0, cy = 420.0, w = 200.0, h = 76.0, angleDeg = 15.0),
            lines = listOf(
                OcrLineInfo("But I'm", b1, poly1, confidence = 0.91f),
                OcrLineInfo("sweating…", b2, poly2, confidence = 0.89f)
            ),
            confidence = 0.90f
        )

        val regions = TextBlockMerger.groupStructuredBlocks(
            blocks = listOf(block),
            frameId = 1104L,
            screenWidth = 1080,
            screenHeight = 1920,
            script = OcrScript.KOREAN
        )
        assertEquals(1, regions.size)
        val r = regions.single()
        assertEquals("But I'm sweating…", r.mergedSourceText)
        assertEquals(RegionRole.DIALOGUE, r.role)
    }

    @Test
    fun section5A_adjacentDistinctBubblesStaySeparate() {
        val image = solidImage(1080, 1920, 0xFFFFFFFF.toInt())
        // 两个上下相邻独立气泡，中间有一条黑色气泡轮廓分隔线
        drawRectFill(image, 120, 468, 520, 474, 0xFF101010.toInt())

        val b1 = PixelBox(160, 380, 440, 418)
        val b2 = PixelBox(160, 424, 420, 460)
        val b3 = PixelBox(180, 482, 460, 520)
        val b4 = PixelBox(180, 526, 440, 564)

        val blocks = listOf(
            OcrBlockInfo(1, "Wait a minute!", b1, confidence = 0.93f),
            OcrBlockInfo(2, "Are you okay?", b2, confidence = 0.91f),
            OcrBlockInfo(3, "Yes, I'm fine.", b3, confidence = 0.94f),
            OcrBlockInfo(4, "Just hot outside.", b4, confidence = 0.92f)
        )

        val regions = TextBlockMerger.groupStructuredBlocks(
            blocks = blocks,
            frameId = 1105L,
            screenWidth = 1080,
            screenHeight = 1920,
            script = OcrScript.LATIN,
            image = image
        )

        assertEquals("相邻两个独立气泡不得串译合并", 2, regions.size)
        assertEquals(listOf("Wait a minute! Are you okay?", "Yes, I'm fine. Just hot outside."), regions.map { it.mergedSourceText })
        assertTrue(regions.all { it.role == RegionRole.DIALOGUE })
    }

    @Test
    fun section5A_overlappingDuplicateFragmentIsDeduplicated() {
        val line1 = PixelBox(140, 360, 420, 400)
        val line2 = PixelBox(140, 408, 380, 448)
        val duplicateOverlap = PixelBox(152, 410, 336, 446) // 与 line2 高度重叠且内容为误读重复片段 "seating"

        val blocks = listOf(
            OcrBlockInfo(1, "You're", line1, lines = listOf(OcrLineInfo("You're", line1, confidence = 0.94f)), confidence = 0.94f),
            OcrBlockInfo(2, "sweating…", line2, lines = listOf(OcrLineInfo("sweating…", line2, confidence = 0.90f)), confidence = 0.90f),
            OcrBlockInfo(3, "seating", duplicateOverlap, lines = listOf(OcrLineInfo("seating", duplicateOverlap, confidence = 0.62f)), confidence = 0.62f)
        )

        val regions = TextBlockMerger.groupStructuredBlocks(
            blocks = blocks,
            frameId = 88L,
            screenWidth = 1080,
            screenHeight = 1920,
            script = OcrScript.LATIN
        )

        assertEquals(1, regions.size)
        val r = regions.single()
        assertEquals("You're sweating…", r.mergedSourceText)
        assertFalse("重复碎片 seating 不应出现在合并文本中", r.mergedSourceText.contains("seating"))
        assertTrue(r.diagnostics!!.mergeDecisionNote.contains("dedup_overlap_dropped"))
    }

    @Test
    fun section5A_trailingDecorativeHeartMisreadAs9_strippedSafelyWithoutTouchingRealNumbers() {
        // 1) 低置信度紧跟省略号后的 9（sweating..9）应剥离并记录诊断
        val misreadLowConf = TextBlockMerger.sanitizeTrailingDecorativeMisreadText(
            text = "sweating..9",
            box = PixelBox(100, 200, 320, 240),
            lineConfidence = 0.58f
        )
        assertTrue(misreadLowConf.stripped)
        assertEquals("sweating..", misreadLowConf.text)
        assertTrue(misreadLowConf.note.contains("trailing_symbol_misread_stripped"))

        // 2) 高置信度但像素色度明显不匹配（粉红爱心跟在黑色正文后）也应剥离
        val img = solidImage(360, 120, 0xFFFFFFFF.toInt())
        // 黑色正文区域
        drawRectFill(img, 100, 40, 260, 62, 0xFF1A1A1A.toInt())
        // 末尾粉红色装饰心形块
        drawRectFill(img, 272, 36, 300, 68, 0xFFFF4D88.toInt())
        val misreadChroma = TextBlockMerger.sanitizeTrailingDecorativeMisreadText(
            text = "sweating…9",
            box = PixelBox(96, 32, 304, 72),
            lineConfidence = 0.88f,
            elements = listOf(
                OcrElementInfo("sweating…", PixelBox(96, 32, 268, 72), confidence = 0.91f),
                OcrElementInfo("9", PixelBox(270, 32, 304, 72), confidence = 0.84f)
            ),
            image = img
        )
        assertTrue(misreadChroma.stripped)
        assertEquals("sweating…", misreadChroma.text)
        assertTrue(misreadChroma.note.contains("chroma_mismatch"))

        // 3) 真实数字绝不能被删除
        val realNumbers = listOf("Room 9", "at 9", "Page 9", "No. 9", "3.9", "19", "02", "2029", "Chapter 6")
        for (sample in realNumbers) {
            val res = TextBlockMerger.sanitizeTrailingDecorativeMisreadText(
                text = sample,
                box = PixelBox(100, 200, 280, 240),
                lineConfidence = 0.45f // 即使低置信度，语义上是正常数字也不删
            )
            assertFalse("真实数字不应被剥离: $sample", res.stripped)
            assertEquals(sample, res.text)
        }

        // 4) 高置信度无异常像素时，即使紧跟省略号也保守保留
        val plainBlack = solidImage(360, 120, 0xFFFFFFFF.toInt())
        drawRectFill(plainBlack, 100, 40, 290, 62, 0xFF1A1A1A.toInt())
        val highConfKeep = TextBlockMerger.sanitizeTrailingDecorativeMisreadText(
            text = "sweating...9",
            box = PixelBox(96, 32, 300, 72),
            lineConfidence = 0.92f,
            image = plainBlack
        )
        assertFalse(highConfKeep.stripped)
        assertEquals("sweating...9", highConfKeep.text)

        // 5) 验证 MlKitOcrEngine 复识触发器精准命中 sweating..9 且放过 Room 9 / 02
        assertTrue(MlKitOcrEngine.hasTrailingAsciiPunctConfusion("sweating..9"))
        assertTrue(MlKitOcrEngine.hasTrailingAsciiPunctConfusion("sweating…9"))
        assertFalse(MlKitOcrEngine.hasTrailingAsciiPunctConfusion("Room 9"))
        assertFalse(MlKitOcrEngine.hasTrailingAsciiPunctConfusion("at 9"))
        assertFalse(MlKitOcrEngine.hasTrailingAsciiPunctConfusion("3.9"))
        assertFalse(MlKitOcrEngine.hasTrailingAsciiPunctConfusion("02"))
    }

    // ==================== 5C: 彩色描边倾斜韩文效果字预处理与语种路由 ====================

    @Test
    fun section5C_koreanRedStrokedTiltedSfx_detectedSeparatedAndDeskewed() {
        val w = 720
        val h = 1280
        // 灰色背景（模拟漫画灰调/分镜背景），确保白描边与背景明确区分
        val image = solidImage(w, h, 0xFF888888.toInt())

        // 绘制倾斜 -15° 的「红字白描边」拟声词簇（多笔划韩文方块字形态）
        val sfxCenterX = 360.0
        val sfxCenterY = 580.0
        val trueTiltDeg = -15.0
        drawTiltedStrokedGlyphCluster(
            image = image,
            cx = sfxCenterX,
            cy = sfxCenterY,
            glyphCount = 4,
            glyphW = 36,
            glyphH = 44,
            gap = 12,
            angleDeg = trueTiltDeg,
            fillColor = 0xFFE52222.toInt(),
            strokeColor = 0xFFFFFFFF.toInt(),
            strokeThickness = 4
        )

        val candidates = KoreanSfxPreprocessor.detectCandidates(image, existingBoxes = emptyList())
        assertEquals("应精确检测到 1 个红字白描边效果字候选", 1, candidates.size)
        val cand = candidates.single()
        assertTrue("候选框应覆盖效果字中心", cand.box.left < 320 && cand.box.right > 400)
        assertTrue("候选框应有显著白描边接触比", cand.whiteHaloContactRatio >= 0.4f)
        // 红色色相接近 0° 或 360°
        val redHueOk = cand.dominantHueDeg <= 25f || cand.dominantHueDeg >= 335f
        assertTrue("主色相应接近红色，实际=${cand.dominantHueDeg}", redHueOk)

        // 若已被现有 OCR 框覆盖，则不再重复检出
        val skippedWhenCovered = KoreanSfxPreprocessor.detectCandidates(image, existingBoxes = listOf(cand.box))
        assertTrue("已覆盖区域不应重复触发复识", skippedWhenCovered.isEmpty())

        // 构建受控预处理变体：2× 放大 + 色度分离（黑字白底）+ 倾斜校正
        val variants = KoreanSfxPreprocessor.buildPreprocessedVariants(image, cand)
        assertTrue(variants.isNotEmpty() && variants.size <= KoreanSfxPreprocessor.MAX_VARIANTS_PER_CANDIDATE)

        val separated = variants.first().image
        assertTrue("2× 放大后宽度应明显大于原裁剪宽", separated.width >= cand.box.width * 2)

        // 检查色度分离输出：红色字心变深（< 100），白描边与灰背景均变为纯白（>= 245）
        val centerPixel = separated.getPixel(separated.width / 2, separated.height / 2)
        val cornerPixel = separated.getPixel(4, 4)
        assertEquals("角落灰背景应被压制为纯白", 255, cornerPixel and 0xFF)
        var darkCount = 0
        for (px in separated.pixels) {
            if ((px and 0xFF) < 100) darkCount++
        }
        assertTrue("色度分离后应保留清晰深色前景笔画", darkCount > 500)
        assertTrue("输出像素应为灰度", ((centerPixel ushr 16) and 0xFF) == (centerPixel and 0xFF))

        // 倾斜角估计符号应与 -15° 一致且幅度合理
        val estAngle = KoreanSfxPreprocessor.estimateSkewDegrees(separated)
        assertTrue("估计倾角应接近 $trueTiltDeg°，实际=$estAngle°", abs(estAngle - trueTiltDeg) <= 8.0)
        assertTrue("明显倾斜时应生成 deskew 校正变体", variants.any { it.label.startsWith("chroma_2x_deskew_") })
    }

    @Test
    fun section5C_candidateDetectorIgnoresBackgroundUiStripsDoorplatesAndSolidButtons() {
        val w = 720
        val h = 1280
        val image = solidImage(w, h, 0xFFEDEDED.toInt())

        // 1) 顶部浏览器地址栏红色图标/文字（位于 UI 顶部 6% 内）
        drawTiltedStrokedGlyphCluster(image, 200.0, 32.0, 3, 24, 24, 6, 0.0, 0xFFE52222.toInt(), 0xFFFFFFFF.toInt(), 3)
        // 2) 底部导航条（位于底部 7% 内）
        drawTiltedStrokedGlyphCluster(image, 360.0, 1240.0, 3, 24, 24, 6, 0.0, 0xFFE52222.toInt(), 0xFFFFFFFF.toInt(), 3)
        // 3) 实心红色 UI 按钮（无内部笔画空隙，密度极高）
        drawRectFill(image, 120, 300, 260, 360, 0xFFFFFFFF.toInt())
        drawRectFill(image, 128, 308, 252, 352, 0xFFE52222.toInt())
        // 4) 微小门牌（极小无描边数字块）
        drawRectFill(image, 520, 420, 536, 434, 0xFF333333.toInt())

        val candidates = KoreanSfxPreprocessor.detectCandidates(image, existingBoxes = emptyList())
        assertTrue("UI 栏、实心按钮和门牌均不应触发韩文 SFX 候选", candidates.isEmpty())
    }

    @Test
    fun section5C_candidateDetectorRespectsStrictMaxCap() {
        val w = 720
        val h = 1280
        val image = solidImage(w, h, 0xFF707070.toInt())
        // 放置 6 个彼此分离的红字白描边效果字簇，校验上限 <= MAX_CANDIDATES (4)
        val ys = listOf(200.0, 360.0, 520.0, 680.0, 840.0, 1000.0)
        for (y in ys) {
            drawTiltedStrokedGlyphCluster(image, 360.0, y, 3, 30, 34, 10, -10.0, 0xFFE52222.toInt(), 0xFFFFFFFF.toInt(), 4)
        }
        val candidates = KoreanSfxPreprocessor.detectCandidates(image, existingBoxes = emptyList())
        assertEquals(KoreanSfxPreprocessor.MAX_CANDIDATES, candidates.size)
    }

    @Test
    fun section5C_mixedEnglishAndKoreanScriptClassification() {
        val ko = KoreanSfxPreprocessor.classifyRegionScript("콰광!")
        assertEquals(KoreanSfxPreprocessor.RegionScriptTag.KOREAN, ko.tag)
        assertTrue(ko.uncertain) // 仅 2 个韩文字母，应标记短文本不确定

        val koLong = KoreanSfxPreprocessor.classifyRegionScript("두근두근!")
        assertEquals(KoreanSfxPreprocessor.RegionScriptTag.KOREAN, koLong.tag)
        assertFalse(koLong.uncertain)

        val en = KoreanSfxPreprocessor.classifyRegionScript("But I'm sweating…")
        assertEquals(KoreanSfxPreprocessor.RegionScriptTag.LATIN, en.tag)
        assertFalse(en.uncertain)

        val mixed = KoreanSfxPreprocessor.classifyRegionScript("쾅! Boom")
        assertEquals(KoreanSfxPreprocessor.RegionScriptTag.MIXED_KO_EN, mixed.tag)
        assertFalse(mixed.uncertain)

        val shortEn = KoreanSfxPreprocessor.classifyRegionScript("OK")
        assertEquals(KoreanSfxPreprocessor.RegionScriptTag.LATIN, shortEn.tag)
        assertTrue(shortEn.uncertain)
        assertTrue(shortEn.note.contains("short_text_script_uncertain"))

        val punct = KoreanSfxPreprocessor.classifyRegionScript("...")
        assertEquals(KoreanSfxPreprocessor.RegionScriptTag.UNKNOWN_SHORT, punct.tag)
        assertTrue(punct.uncertain)
    }

    // ==================== Helpers ====================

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

    private fun drawTiltedStrokedGlyphCluster(
        image: ArgbImage,
        cx: Double,
        cy: Double,
        glyphCount: Int,
        glyphW: Int,
        glyphH: Int,
        gap: Int,
        angleDeg: Double,
        fillColor: Int,
        strokeColor: Int,
        strokeThickness: Int
    ) {
        val totalW = glyphCount * glyphW + (glyphCount - 1) * gap
        val startX = -totalW / 2.0
        val rad = Math.toRadians(angleDeg)
        val cosA = cos(rad)
        val sinA = sin(rad)

        fun plotLocal(lx: Double, ly: Double, color: Int) {
            val gx = (cx + lx * cosA - ly * sinA).toInt()
            val gy = (cy + lx * sinA + ly * cosA).toInt()
            if (gx in 0 until image.width && gy in 0 until image.height) {
                image.setPixel(gx, gy, color)
            }
        }

        // 先画白描边光晕（模拟韩文效果字的 H/ㅁ 型多笔画轮廓）
        for (pass in 0..1) {
            val isStroke = pass == 0
            val color = if (isStroke) strokeColor else fillColor
            val pad = if (isStroke) strokeThickness else 0
            for (i in 0 until glyphCount) {
                val gx0 = startX + i * (glyphW + gap)
                val gx1 = gx0 + glyphW
                val gy0 = -glyphH / 2.0
                val gy1 = glyphH / 2.0
                val t = 6
                // 左竖画
                for (y in (gy0 - pad).toInt()..(gy1 + pad).toInt()) {
                    for (x in (gx0 - pad).toInt()..(gx0 + t + pad).toInt()) plotLocal(x.toDouble(), y.toDouble(), color)
                }
                // 右竖画
                for (y in (gy0 - pad).toInt()..(gy1 + pad).toInt()) {
                    for (x in (gx1 - t - pad).toInt()..(gx1 + pad).toInt()) plotLocal(x.toDouble(), y.toDouble(), color)
                }
                // 中横画
                for (y in (-t / 2 - pad)..(t / 2 + pad)) {
                    for (x in (gx0 - pad).toInt()..(gx1 + pad).toInt()) plotLocal(x.toDouble(), y.toDouble(), color)
                }
            }
        }
    }

    private fun tiltedRectPoly(cx: Double, cy: Double, w: Double, h: Double, angleDeg: Double): List<Point2i> {
        val rad = Math.toRadians(angleDeg)
        val c = cos(rad)
        val s = sin(rad)
        val hw = w / 2.0
        val hh = h / 2.0
        val corners = listOf(-hw to -hh, hw to -hh, hw to hh, -hw to hh)
        return corners.map { (lx, ly) ->
            Point2i((cx + lx * c - ly * s).toInt(), (cy + lx * s + ly * c).toInt())
        }
    }

    private fun polyBounds(poly: List<Point2i>): PixelBox = PixelBox(
        left = poly.minOf { it.x },
        top = poly.minOf { it.y },
        right = poly.maxOf { it.x },
        bottom = poly.maxOf { it.y }
    )
}
