package com.screentrans.app.inpaint

import com.screentrans.app.capture.FrameCoordinateMapper
import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.BackgroundKind
import com.screentrans.app.model.DisplayMode
import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.Mask2D
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.RegionRole
import com.screentrans.app.model.RegionStatus
import com.screentrans.app.model.TextRegion
import com.screentrans.app.ocr.TextOrientation
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MangaInPlaceEngineTest {

    @Test
    fun whiteOvalBubbleWithBlackOutlineRestoresGlyphsWithoutTouchingBorderOrOutside() {
        val width = 400
        val height = 320
        val cx = 200
        val cy = 160
        val rx = 110
        val ry = 80
        val borderThickness = 4

        val image = blankImage(width, height, packArgb(255, 64, 68, 76))
        drawOval(image, cx, cy, rx + borderThickness, ry + borderThickness, packArgb(255, 0, 0, 0))
        drawOval(image, cx, cy, rx, ry, packArgb(255, 255, 255, 255))

        val col1 = PixelBox(208, 108, 236, 212)
        val col2 = PixelBox(164, 112, 192, 208)
        val glyphPixels = mutableListOf<Pair<Int, Int>>()
        glyphPixels += drawSyntheticGlyphColumn(image, col1, packArgb(255, 16, 16, 16))
        glyphPixels += drawSyntheticGlyphColumn(image, col2, packArgb(255, 16, 16, 16))

        val sourceBox = col1.union(col2)
        val translated = "今天天气真不错，我们一起去散步吧！"
        val region = makeRegion(
            id = "r_white_oval",
            sourceBox = sourceBox,
            lineBoxes = listOf(col1, col2),
            orientation = TextOrientation.VERTICAL,
            translatedText = translated
        )
        val meta = defaultMeta(width, height)

        val frame = MangaInPlaceEngine.buildRenderFrameFromArgb(
            image = image,
            meta = meta,
            regions = listOf(region),
            engineLabel = "test-engine",
            displayMode = DisplayMode.MANGA_INPLACE,
            debugEnabled = true,
            density = 1.0f,
            measureWidth = ::measureWidth,
            lineHeight = ::lineHeight
        )

        val item = frame.items.single()
        assertEquals(RegionStatus.TYPESET_READY, item.region.status)
        assertEquals(BackgroundKind.SOLID_BUBBLE, item.region.backgroundKind)
        assertEquals(BubbleTypesetter.DARK_TEXT_COLOR, item.textColor)
        assertNotNull(item.patchArgb)
        assertNotNull(item.patchScreenBox)
        assertNotNull(item.region.bubbleMask)
        assertNotNull(item.region.glyphMask)
        assertTrue(item.fontSizePx in 11.5f..20.0f)
        assertTrue(item.lines.isNotEmpty())

        val patch = item.patchArgb!!
        val patchBox = item.patchScreenBox!!
        val glyphMask = item.region.glyphMask!!

        // 1. 每个绘制的黑色字形像素都被精确恢复为纯白不透明底色
        assertTrue(glyphPixels.isNotEmpty())
        for ((gx, gy) in glyphPixels) {
            assertTrue("字形像素 ($gx,$gy) 应落在补丁范围内", gx in patchBox.left until patchBox.right && gy in patchBox.top until patchBox.bottom)
            val p = patch.getPixel(gx - patchBox.left, gy - patchBox.top)
            assertEquals("字形像素应以全不透明 alpha 恢复", 255, argbAlpha(p))
            assertTrue("字形位置应恢复为白底，实际 RGB=(${argbRed(p)},${argbGreen(p)},${argbBlue(p)})",
                argbRed(p) >= 252 && argbGreen(p) >= 252 && argbBlue(p) >= 252)
        }

        // 2. 遮罩 alpha == 0 处补丁像素严格为 0x00000000 全透明
        for (ly in 0 until patch.height) {
            for (lx in 0 until patch.width) {
                val gx = patchBox.left + lx
                val gy = patchBox.top + ly
                if (glyphMask.alphaAt(gx, gy) == 0) {
                    assertEquals(0x00000000, patch.getPixel(lx, ly))
                }
            }
        }

        // 3. 椭圆黑框与外部画布像素 100% 未被覆盖（alpha == 0）
        for (y in 0 until height) {
            for (x in 0 until width) {
                if (!isInsideEllipse(x, y, cx, cy, rx, ry)) {
                    assertEquals("外部或黑框像素 ($x,$y) 绝不能进入 glyphMask", 0, glyphMask.alphaAt(x, y))
                    if (x in patchBox.left until patchBox.right && y in patchBox.top until patchBox.bottom) {
                        assertEquals(
                            "外部或黑框像素 ($x,$y) 补丁必须严格全透明",
                            0,
                            argbAlpha(patch.getPixel(x - patchBox.left, y - patchBox.top))
                        )
                    }
                }
            }
        }

        // 4. 所有中文译文行均严格位于椭圆内部、水平居中且无截断
        assertEquals(translated, item.lines.joinToString("") { it.text })
        val erodedMask = item.region.bubbleMask!!
        for (line in item.lines) {
            val leftX = line.xInScreen
            val rightX = line.xInScreen + line.widthPx
            val lineCenterX = (leftX + rightX) / 2f
            val yCheck = line.baselineYInScreen.roundToInt()
            assertTrue("行左端应严格在椭圆内", isInsideEllipse(leftX.toDouble(), line.baselineYInScreen.toDouble(), cx, cy, rx - 2, ry - 2))
            assertTrue("行右端应严格在椭圆内", isInsideEllipse(rightX.toDouble(), line.baselineYInScreen.toDouble(), cx, cy, rx - 2, ry - 2))
            assertTrue("行应居中于椭圆中心附近", abs(lineCenterX - cx) <= 8f)
            val span = erodedMask.widestHorizontalSpanAt(yCheck)
            assertNotNull(span)
            assertTrue(line.widthPx <= (span!!.last - span.first + 1))
        }

        assertEquals(1, frame.compatBlocks.size)
        assertEquals(translated, frame.compatBlocks.single().translatedText)
    }

    @Test
    fun grayAndBlackSolidBubblesDetectPolarityRestoreBgAndSelectContrastText() {
        val width = 380
        val height = 300
        val cx = 190
        val cy = 150
        val rx = 105
        val ry = 75

        // 用例 A：灰底黑框气泡（浅/中亮底 + 深字）
        val grayBg = packArgb(255, 180, 180, 180)
        val grayImage = blankImage(width, height, packArgb(255, 255, 255, 255))
        drawOval(grayImage, cx, cy, rx + 4, ry + 4, packArgb(255, 0, 0, 0))
        drawOval(grayImage, cx, cy, rx, ry, grayBg)
        val grayLine = PixelBox(135, 128, 245, 172)
        val grayGlyphs = drawSyntheticHorizontalGlyphs(grayImage, grayLine, packArgb(255, 22, 22, 22))

        val grayBubble = BubbleMaskDetector.detect(
            grayImage,
            makeRegion("r_gray", grayLine, listOf(grayLine), TextOrientation.HORIZONTAL, "灰底气泡测试译文")
        )
        assertEquals(BackgroundKind.SOLID_BUBBLE, grayBubble.kind)
        assertFalse(grayBubble.isDarkBackground)

        val grayFrame = MangaInPlaceEngine.buildRenderFrameFromArgb(
            image = grayImage,
            meta = defaultMeta(width, height),
            regions = listOf(makeRegion("r_gray", grayLine, listOf(grayLine), TextOrientation.HORIZONTAL, "灰底气泡测试译文")),
            engineLabel = "test",
            displayMode = DisplayMode.MANGA_INPLACE,
            debugEnabled = false,
            density = 1.0f,
            measureWidth = ::measureWidth,
            lineHeight = ::lineHeight
        )
        val grayItem = grayFrame.items.single()
        assertEquals(RegionStatus.TYPESET_READY, grayItem.region.status)
        assertEquals(BubbleTypesetter.DARK_TEXT_COLOR, grayItem.textColor)
        val grayPatch = grayItem.patchArgb!!
        val grayPatchBox = grayItem.patchScreenBox!!
        for ((gx, gy) in grayGlyphs) {
            val p = grayPatch.getPixel(gx - grayPatchBox.left, gy - grayPatchBox.top)
            assertEquals(255, argbAlpha(p))
            assertTrue(abs(argbRed(p) - 180) <= 2 && abs(argbGreen(p) - 180) <= 2 && abs(argbBlue(p) - 180) <= 2)
        }

        // 用例 B：黑底纯色气泡（深底 + 浅色白字）
        val darkBg = packArgb(255, 22, 22, 28)
        val darkImage = blankImage(width, height, packArgb(255, 250, 250, 250))
        drawOval(darkImage, cx, cy, rx, ry, darkBg)
        val darkLine = PixelBox(135, 128, 245, 172)
        val darkGlyphs = drawSyntheticHorizontalGlyphs(darkImage, darkLine, packArgb(255, 248, 248, 248))

        val darkRegion = makeRegion("r_dark", darkLine, listOf(darkLine), TextOrientation.HORIZONTAL, "深底浅字高对比度测试")
        val darkAnalysis = BubbleMaskDetector.detect(darkImage, darkRegion)
        assertEquals(BackgroundKind.SOLID_BUBBLE, darkAnalysis.kind)
        assertTrue("黑底气泡必须识别为深底", darkAnalysis.isDarkBackground)

        val darkFrame = MangaInPlaceEngine.buildRenderFrameFromArgb(
            image = darkImage,
            meta = defaultMeta(width, height),
            regions = listOf(darkRegion),
            engineLabel = "test",
            displayMode = DisplayMode.MANGA_INPLACE,
            debugEnabled = false,
            density = 1.0f,
            measureWidth = ::measureWidth,
            lineHeight = ::lineHeight
        )
        val darkItem = darkFrame.items.single()
        assertEquals(RegionStatus.TYPESET_READY, darkItem.region.status)
        assertEquals(BackgroundKind.SOLID_BUBBLE, darkItem.region.backgroundKind)
        assertEquals("深底气泡应选择纯白高对比度字色", BubbleTypesetter.LIGHT_TEXT_COLOR, darkItem.textColor)

        val darkPatch = darkItem.patchArgb!!
        val darkPatchBox = darkItem.patchScreenBox!!
        for ((gx, gy) in darkGlyphs) {
            val p = darkPatch.getPixel(gx - darkPatchBox.left, gy - darkPatchBox.top)
            assertEquals(255, argbAlpha(p))
            assertTrue(abs(argbRed(p) - 22) <= 2 && abs(argbGreen(p) - 22) <= 2 && abs(argbBlue(p) - 28) <= 2)
        }
        // 黑底气泡外侧白色页面 100% 不被触碰
        for (y in 0 until height) {
            for (x in 0 until width) {
                if (!isInsideEllipse(x, y, cx, cy, rx, ry) &&
                    x in darkPatchBox.left until darkPatchBox.right &&
                    y in darkPatchBox.top until darkPatchBox.bottom
                ) {
                    assertEquals(0, argbAlpha(darkPatch.getPixel(x - darkPatchBox.left, y - darkPatchBox.top)))
                }
            }
        }
    }

    @Test
    fun lightGradientBubbleInterpolatesSmoothlyWithoutFlatColorBlock() {
        val width = 420
        val height = 340
        val cx = 210
        val cy = 170
        val rx = 118
        val ry = 88

        fun gradientColorAt(y: Int): Int {
            val t = ((y - (cy - ry)).toDouble() / (2 * ry)).coerceIn(0.0, 1.0)
            val r = (248 - 44 * t).roundToInt()
            val g = (250 - 34 * t).roundToInt()
            val b = (255 - 20 * t).roundToInt()
            return packArgb(255, r, g, b)
        }

        val image = blankImage(width, height, packArgb(255, 48, 48, 52))
        drawOval(image, cx, cy, rx + 4, ry + 4, packArgb(255, 0, 0, 0))
        for (y in (cy - ry)..(cy + ry)) {
            val rowColor = gradientColorAt(y)
            for (x in (cx - rx)..(cx + rx)) {
                if (isInsideEllipse(x, y, cx, cy, rx, ry)) {
                    image.setPixel(x, y, rowColor)
                }
            }
        }

        val upperLine = PixelBox(145, 118, 275, 142)
        val lowerLine = PixelBox(145, 198, 275, 222)
        val upperGlyphs = drawSyntheticHorizontalGlyphs(image, upperLine, packArgb(255, 18, 18, 24))
        val lowerGlyphs = drawSyntheticHorizontalGlyphs(image, lowerLine, packArgb(255, 18, 18, 24))

        val region = makeRegion(
            id = "r_grad",
            sourceBox = upperLine.union(lowerLine),
            lineBoxes = listOf(upperLine, lowerLine),
            orientation = TextOrientation.HORIZONTAL,
            translatedText = "轻渐变背景平滑插值，不应该出现突兀色块。"
        )
        val frame = MangaInPlaceEngine.buildRenderFrameFromArgb(
            image = image,
            meta = defaultMeta(width, height),
            regions = listOf(region),
            engineLabel = "test",
            displayMode = DisplayMode.MANGA_INPLACE,
            debugEnabled = false,
            density = 1.0f,
            measureWidth = ::measureWidth,
            lineHeight = ::lineHeight
        )

        val item = frame.items.single()
        assertEquals(RegionStatus.TYPESET_READY, item.region.status)
        assertEquals(BackgroundKind.LIGHT_GRADIENT, item.region.backgroundKind)
        val patch = item.patchArgb!!
        val patchBox = item.patchScreenBox!!

        var upperRedSum = 0.0
        for ((gx, gy) in upperGlyphs) {
            val restored = patch.getPixel(gx - patchBox.left, gy - patchBox.top)
            val expected = gradientColorAt(gy)
            assertEquals(255, argbAlpha(restored))
            assertTrue(
                "上行渐变插值偏差过大: got=(${argbRed(restored)},${argbGreen(restored)},${argbBlue(restored)}) vs exp=(${argbRed(expected)},${argbGreen(expected)},${argbBlue(expected)})",
                maxChannelDiff(restored, expected) <= 5
            )
            upperRedSum += argbRed(restored)
        }

        var lowerRedSum = 0.0
        for ((gx, gy) in lowerGlyphs) {
            val restored = patch.getPixel(gx - patchBox.left, gy - patchBox.top)
            val expected = gradientColorAt(gy)
            assertEquals(255, argbAlpha(restored))
            assertTrue(
                "下行渐变插值偏差过大: got=(${argbRed(restored)},${argbGreen(restored)},${argbBlue(restored)}) vs exp=(${argbRed(expected)},${argbGreen(expected)},${argbBlue(expected)})",
                maxChannelDiff(restored, expected) <= 5
            )
            lowerRedSum += argbRed(restored)
        }

        val upperMeanR = upperRedSum / upperGlyphs.size
        val lowerMeanR = lowerRedSum / lowerGlyphs.size
        assertTrue(
            "轻渐变上下两行恢复底色应平滑递变而非统一单色块: upper=$upperMeanR lower=$lowerMeanR",
            upperMeanR - lowerMeanR >= 14.0
        )
    }

    @Test
    fun screentoneCheckerboardAndComplexLineArtAreMarkedUnsafeAndNeverErased() {
        val width = 360
        val height = 300
        val textBox = PixelBox(120, 110, 240, 190)

        // 场景 A：2x2 黑白网点棋盘格背景
        val checker = blankImage(width, height, packArgb(255, 255, 255, 255))
        for (y in 0 until height) {
            for (x in 0 until width) {
                val dark = ((x / 2) + (y / 2)) % 2 == 0
                checker.setPixel(x, y, if (dark) packArgb(255, 40, 40, 40) else packArgb(255, 245, 245, 245))
            }
        }
        drawSyntheticHorizontalGlyphs(checker, textBox, packArgb(255, 10, 10, 10))
        val checkerRegion = makeRegion("r_checker", textBox, listOf(textBox), TextOrientation.HORIZONTAL, "网点背景保护")
        val checkerFrame = MangaInPlaceEngine.buildRenderFrameFromArgb(
            image = checker,
            meta = defaultMeta(width, height),
            regions = listOf(checkerRegion),
            engineLabel = "test",
            displayMode = DisplayMode.MANGA_INPLACE,
            debugEnabled = false,
            density = 1.0f,
            measureWidth = ::measureWidth,
            lineHeight = ::lineHeight
        )
        val checkerItem = checkerFrame.items.single()
        assertEquals(BackgroundKind.COMPLEX_OR_UNSAFE, checkerItem.region.backgroundKind)
        assertTrue(
            checkerItem.region.status == RegionStatus.FALLBACK_COMPLEX_BG ||
                checkerItem.region.status == RegionStatus.FALLBACK_UNRELIABLE_BUBBLE
        )
        assertNull("网点背景绝不生成擦除补丁", checkerItem.patchArgb)
        assertNull(checkerItem.patchScreenBox)
        assertTrue(checkerItem.lines.isEmpty())
        assertEquals("网点背景保护", checkerFrame.compatBlocks.single().translatedText)

        // 场景 B：封闭黑框内含稀疏半调网点（2x2 黑点间隔 6px）
        val halftone = blankImage(width, height, packArgb(255, 255, 255, 255))
        drawOval(halftone, 180, 150, 114, 84, packArgb(255, 0, 0, 0))
        drawOval(halftone, 180, 150, 110, 80, packArgb(255, 252, 252, 252))
        for (y in 72..228) {
            for (x in 72..288) {
                if (isInsideEllipse(x, y, 180, 150, 108, 78) && (x % 6 < 2) && (y % 6 < 2)) {
                    halftone.setPixel(x, y, packArgb(255, 45, 45, 45))
                }
            }
        }
        drawSyntheticHorizontalGlyphs(halftone, textBox, packArgb(255, 12, 12, 12))
        val halftoneRegion = makeRegion("r_halftone", textBox, listOf(textBox), TextOrientation.HORIZONTAL, "半调网点保护")
        val halftoneAnalysis = BubbleMaskDetector.detect(halftone, halftoneRegion)
        assertEquals(BackgroundKind.COMPLEX_OR_UNSAFE, halftoneAnalysis.kind)
        assertNull(halftoneAnalysis.interiorMask)

        // 场景 C：无框复杂斜线排线 / 漫画人物线稿背景
        val lineArt = blankImage(width, height, packArgb(255, 250, 250, 250))
        for (y in 0 until height) {
            for (x in 0 until width) {
                if ((x + y) % 10 == 0 || (x - y + 500) % 17 == 0) {
                    lineArt.setPixel(x, y, packArgb(255, 20, 20, 20))
                }
            }
        }
        drawSyntheticHorizontalGlyphs(lineArt, textBox, packArgb(255, 10, 10, 10))
        val lineArtRegion = makeRegion("r_lineart", textBox, listOf(textBox), TextOrientation.HORIZONTAL, "复杂线稿保护")
        val lineArtFrame = MangaInPlaceEngine.buildRenderFrameFromArgb(
            image = lineArt,
            meta = defaultMeta(width, height),
            regions = listOf(lineArtRegion),
            engineLabel = "test",
            displayMode = DisplayMode.MANGA_INPLACE,
            debugEnabled = false,
            density = 1.0f,
            measureWidth = ::measureWidth,
            lineHeight = ::lineHeight
        )
        val lineArtItem = lineArtFrame.items.single()
        assertEquals(BackgroundKind.COMPLEX_OR_UNSAFE, lineArtItem.region.backgroundKind)
        assertNull("复杂线稿背景绝不生成擦除补丁", lineArtItem.patchArgb)
        assertTrue(lineArtItem.lines.isEmpty())

        // 场景 D：拟声词 / 艺术字（SFX_OR_DISPLAY）在不封闭背景上必须安全降级
        val sfxOpen = blankImage(width, height, packArgb(255, 255, 255, 255))
        drawSyntheticHorizontalGlyphs(sfxOpen, textBox, packArgb(255, 15, 15, 15))
        val sfxRegion = makeRegion(
            id = "r_sfx",
            sourceBox = textBox,
            lineBoxes = listOf(textBox),
            orientation = TextOrientation.HORIZONTAL,
            translatedText = "轰隆！",
            role = RegionRole.SFX_OR_DISPLAY
        )
        val sfxAnalysis = BubbleMaskDetector.detect(sfxOpen, sfxRegion)
        assertEquals(BackgroundKind.COMPLEX_OR_UNSAFE, sfxAnalysis.kind)
        assertNull(sfxAnalysis.interiorMask)
    }

    @Test
    fun smallBubbleWithOverlongTranslationFallsBackWithoutErasingOriginalGlyphs() {
        val width = 300
        val height = 260
        val cx = 150
        val cy = 130
        val rx = 42
        val ry = 30

        val image = blankImage(width, height, packArgb(255, 80, 80, 84))
        drawOval(image, cx, cy, rx + 3, ry + 3, packArgb(255, 0, 0, 0))
        drawOval(image, cx, cy, rx, ry, packArgb(255, 255, 255, 255))

        val smallBox = PixelBox(124, 114, 176, 146)
        drawSyntheticHorizontalGlyphs(image, smallBox, packArgb(255, 15, 15, 15))

        val longText = "这是一段非常长的漫画台词译文，在小气泡内部即使缩到最小可读字号也绝对无法完整放下，必须保留原日文绝不先擦除。"
        val region = makeRegion("r_overflow", smallBox, listOf(smallBox), TextOrientation.HORIZONTAL, longText)

        // 先确认气泡与字形本身均有效，说明降级确实发生在排版校验阶段
        val analysis = BubbleMaskDetector.detect(image, region)
        assertEquals(BackgroundKind.SOLID_BUBBLE, analysis.kind)
        assertNotNull(GlyphMaskExtractor.extract(image, region, analysis))

        val frame = MangaInPlaceEngine.buildRenderFrameFromArgb(
            image = image,
            meta = defaultMeta(width, height),
            regions = listOf(region),
            engineLabel = "test",
            displayMode = DisplayMode.MANGA_INPLACE,
            debugEnabled = true,
            density = 2.0f,
            measureWidth = ::measureWidth,
            lineHeight = ::lineHeight
        )
        val item = frame.items.single()
        assertEquals(RegionStatus.FALLBACK_TEXT_OVERFLOW, item.region.status)
        assertNull("空间不足时绝不能先擦原文再降级，patchArgb 必须为 null", item.patchArgb)
        assertNull(item.patchScreenBox)
        assertTrue(item.lines.isEmpty())
        assertEquals("完整译文仍应保留在 compatBlocks 供横排全文展示", longText, frame.compatBlocks.single().translatedText)
    }

    @Test
    fun kinsokuPunctuationAndEnglishWordIntegrityAreStrictlyEnforcedInsideOval() {
        val noLineStart = "，。！？、；：）》」』】…—,.!?;:"
        val noLineEnd = "（《「『【(["

        // 1. 构造椭圆遮罩直接测试 BubbleTypesetter
        val mask = buildOvalMask(originX = 50, originY = 40, rx = 92, ry = 76)
        val text = "他说：「检查Translator状态，API-Key（请勿修改），Don't放弃Model12！」"

        val result = BubbleTypesetter.typeset(
            translatedText = text,
            erodedMask = mask,
            bgColor = packArgb(255, 255, 255, 255),
            density = 1.0f,
            measureWidth = ::measureWidth,
            lineHeight = ::lineHeight
        )

        assertTrue("椭圆气泡应能完整放下测试译文", result.fit)
        assertTrue("应折成多行以检验跨行避头尾约束", result.lines.size >= 2)
        assertEquals(
            text.filterNot(Char::isWhitespace),
            result.lines.joinToString("") { it.text.filterNot(Char::isWhitespace) }
        )

        // 英文单词绝不从中间断开
        for (word in listOf("Translator", "API-Key", "Don't", "Model12")) {
            assertEquals("英文单词 '$word' 必须完整出现在同一行", 1, result.lines.count { word in it.text })
        }

        // 中文标点避头尾 + 每行测量宽度 <= 气泡轮廓可用宽度 + 四角严格在椭圆内
        for ((index, line) in result.lines.withIndex()) {
            assertTrue(line.text.isNotEmpty())
            if (index > 0) {
                assertFalse("第 $index 行行首不应出现禁首标点: '${line.text}'", line.text.first() in noLineStart)
            }
            if (index < result.lines.lastIndex) {
                assertFalse("第 $index 行行尾不应出现禁尾标点: '${line.text}'", line.text.last() in noLineEnd)
            }
            val measured = measureWidth(line.text, result.fontSizePx)
            assertTrue(
                "行宽 $measured 不得超过气泡轮廓可用宽度 ${line.availableWidthPx}",
                measured <= line.availableWidthPx
            )
            val topY = floor(line.topInFrame).toInt()
            val botY = (kotlin.math.ceil(line.bottomInFrame).toInt() - 1).coerceAtLeast(topY)
            val leftX = floor(line.xInFrame).toInt()
            val rightX = (kotlin.math.ceil(line.xInFrame + line.widthPx).toInt() - 1).coerceAtLeast(leftX)
            assertTrue(mask.isInside(leftX, topY))
            assertTrue(mask.isInside(rightX, topY))
            assertTrue(mask.isInside(leftX, botY))
            assertTrue(mask.isInside(rightX, botY))
        }

        // 2. 紧逼边界宽度测试：专门在标点与英文词边界处施压
        val tightText = "测试，「你好！」（世界）API-Key与Don't。"
        val fontSize = 14f
        val widths = FloatArray(10) { 64f }
        val wrapped = BubbleTypesetter.wrapIntoWidths(tightText, widths) { s -> measureWidth(s, fontSize) }
        assertNotNull(wrapped)
        val lines = wrapped!!
        assertTrue(lines.size >= 3)
        for ((i, l) in lines.withIndex()) {
            assertTrue(measureWidth(l, fontSize) <= widths[i])
            if (i > 0) assertFalse("紧宽度测试行首出现禁首标点: '$l'", l.first() in noLineStart)
            if (i < lines.lastIndex) assertFalse("紧宽度测试行尾出现禁尾标点: '$l'", l.last() in noLineEnd)
        }
        assertEquals(1, lines.count { "API-Key" in it })
        assertEquals(1, lines.count { "Don't" in it })
    }

    @Test
    fun scaledAndLetterboxedMetadataMapsAllCoordinatesViaFrameCoordinateMapper() {
        val frameW = 400
        val frameH = 360
        val contentBox = PixelBox(0, 30, 400, 330) // 上下各 30px 留黑，内容高 300
        val screenW = 800 // 2x X 缩放
        val screenH = 600 // 2x Y 缩放
        val meta = FrameCaptureMetadata(
            frameId = 42L,
            timestampMs = 1_000L,
            captureWidth = frameW,
            captureHeight = frameH,
            contentBoundsInFrame = contentBox,
            screenWidth = screenW,
            screenHeight = screenH
        )
        val mapper = FrameCoordinateMapper(meta)

        val image = blankImage(frameW, frameH, packArgb(255, 0, 0, 0))
        // 在有效画面区内画灰背景和白底黑框椭圆
        for (y in contentBox.top until contentBox.bottom) {
            for (x in contentBox.left until contentBox.right) {
                image.setPixel(x, y, packArgb(255, 90, 90, 95))
            }
        }
        val cx = 200
        val cy = 180
        drawOval(image, cx, cy, 104, 74, packArgb(255, 0, 0, 0))
        drawOval(image, cx, cy, 100, 70, packArgb(255, 255, 255, 255))
        val lineBox = PixelBox(150, 158, 250, 202)
        drawSyntheticHorizontalGlyphs(image, lineBox, packArgb(255, 16, 16, 16))

        val region = makeRegion("r_scaled", lineBox, listOf(lineBox), TextOrientation.HORIZONTAL, "坐标统一映射验证")
        val renderFrame = MangaInPlaceEngine.buildRenderFrameFromArgb(
            image = image,
            meta = meta,
            regions = listOf(region),
            engineLabel = "test",
            displayMode = DisplayMode.MANGA_INPLACE,
            debugEnabled = true,
            density = 2.0f,
            measureWidth = ::measureWidth,
            lineHeight = ::lineHeight
        )
        val item = renderFrame.items.single()
        assertEquals(RegionStatus.TYPESET_READY, item.region.status)
        assertEquals(mapper.rawFrameBoxToScreen(lineBox), item.screenSourceBox)
        assertEquals(mapper.rawFrameBoxToScreen(item.region.bubbleBoundsInFrame!!), item.screenBubbleBounds)
        assertEquals(mapper.rawFrameBoxToScreen(item.region.glyphMask!!.bounds), item.patchScreenBox)

        // 气泡中心在帧内 (200, 180) 对应屏幕 ((200-0)*2, (180-30)*2) = (400, 300)
        val screenBubble = item.screenBubbleBounds!!
        assertTrue(abs(screenBubble.centerX - 400) <= 4)
        assertTrue(abs(screenBubble.centerY - 300) <= 4)
        for (line in item.lines) {
            assertTrue(line.xInScreen >= screenBubble.left && line.xInScreen + line.widthPx <= screenBubble.right)
            assertTrue(line.baselineYInScreen >= screenBubble.top && line.baselineYInScreen <= screenBubble.bottom)
        }
    }

    @Test
    fun whiteEraseOnlyRemovesClippedMarksAndFaintEdges() {
        verifyEraseOnly(255, 0, 170, 220)
    }

    @Test
    fun grayEraseOnlyRestoresUniformBackground() {
        verifyEraseOnly(220, 64, 154, 201)
    }

    private fun verifyEraseOnly(bg: Int, core: Int, edge: Int, faint: Int) {
        fun gray(v: Int) = packArgb(255, v, v, v)
        val image = blankImage(320, 260, gray(75))
        drawOval(image, 160, 130, 101, 77, gray(0))
        drawOval(image, 160, 130, 97, 73, gray(bg))
        val box = PixelBox(108, 110, 212, 150)
        fillRect(image, 126, 117, 139, 143, gray(edge))
        fillRect(image, 130, 121, 135, 139, gray(core))
        fillRect(image, 151, 119, 153, 141, gray(faint))
        // Detached dakuten and a question mark beyond the OCR box.
        fillRect(image, 168, 99, 170, 103, gray(edge))
        fillRect(image, 174, 100, 176, 104, gray(faint))
        fillRect(image, 217, 119, 224, 121, gray(faint))
        fillRect(image, 222, 121, 224, 126, gray(edge))
        fillRect(image, 220, 126, 222, 130, gray(edge))
        fillRect(image, 220, 135, 222, 137, gray(faint))
        val region = makeRegion("erase", box, listOf(box), TextOrientation.HORIZONTAL, "好")
        val item = renderSynthetic(image, region, false)
        assertEquals(RegionStatus.TYPESET_READY, item.region.status)
        assertEquals(BackgroundKind.SOLID_BUBBLE, item.region.backgroundKind)
        val patch = requireNotNull(item.patchArgb)
        val bounds = requireNotNull(item.patchScreenBox)
        for (y in 0 until image.height) for (x in 0 until image.width) {
            val pixel = if (x in bounds.left until bounds.right && y in bounds.top until bounds.bottom) {
                patch.getPixel(x - bounds.left, y - bounds.top)
            } else 0
            val alpha = argbAlpha(pixel)
            if (!isInsideEllipse(x, y, 160, 130, 97, 73)) {
                assertEquals(0, alpha)
                continue
            }
            val original = image.getPixel(x, y)
            val composite = (fastLuma(original) * (255 - alpha) + fastLuma(pixel) * alpha + 127) / 255
            assertTrue("Residual at ($x, $y)", abs(composite - fastLuma(gray(bg))) <= 8)
            if (original != gray(bg) || alpha != 0) assertEquals(gray(bg), pixel)
        }
    }

    @Test
    fun debugLayersMatchFrameAndAreAbsentInProduction() {
        val image = blankImage(320, 260, 0xFF444444.toInt())
        drawOval(image, 160, 130, 101, 77, 0xFF000000.toInt())
        drawOval(image, 160, 130, 97, 73, 0xFFFFFFFF.toInt())
        val box = PixelBox(108, 110, 212, 150)
        drawSyntheticHorizontalGlyphs(image, box, 0xFF111111.toInt())
        val region = makeRegion("layers", box, listOf(box), TextOrientation.HORIZONTAL, "好")
        val item = renderSynthetic(image, region, true)
        assertEquals(RegionStatus.TYPESET_READY, item.region.status)
        assertEquals(listOf(box), item.screenColumnBoxesInOrder)
        val roi = requireNotNull(item.debugOriginalRoiScreenBox)
        val original = requireNotNull(item.debugOriginalRoiArgb)
        assertEquals(image.getPixel(112, 114), original.getPixel(112 - roi.left, 114 - roi.top))
        val mask = requireNotNull(item.debugGlyphMaskArgb)
        val patch = requireNotNull(item.patchArgb)
        assertEquals(item.patchScreenBox, item.debugGlyphMaskBoundsInScreen)
        assertEquals(patch.width, mask.width)
        assertEquals(patch.height, mask.height)
        for (i in patch.pixels.indices) {
            assertEquals(if (argbAlpha(patch.pixels[i]) > 0) 0xD8FF00CC.toInt() else 0, mask.pixels[i])
        }
        val production = renderSynthetic(image, region, false)
        assertNull(production.debugOriginalRoiScreenBox)
        assertNull(production.debugOriginalRoiArgb)
        assertNull(production.debugGlyphMaskArgb)
    }

    @Test
    fun highFrequencyScreentoneRejectsErasureAsComplexBackground() {
        val image = blankImage(320, 260, 0xFFFFFFFF.toInt())
        for (y in 0 until image.height) for (x in 0 until image.width) {
            if ((x + y) % 2 == 0) image.setPixel(x, y, 0xFF333333.toInt())
        }
        val box = PixelBox(108, 110, 212, 150)
        val region = makeRegion("texture", box, listOf(box), TextOrientation.HORIZONTAL, "好")
        val item = renderSynthetic(image, region, true)
        assertEquals(RegionStatus.FALLBACK_COMPLEX_BG, item.region.status)
        assertNull(item.patchArgb)
        assertNull(item.patchScreenBox)
        val diag = requireNotNull(item.region.diagnostics)
        assertTrue(diag.protectionReason.isNotBlank())
        assertTrue(diag.outcomeDetail.contains("跳过"))
    }

    @Test
    fun connectedThreeWhiteBubblesSurroundedByDarkMangaArtworkAllTypesetIndependently() {
        // 模拟真实漫画中三个相连的白底黑字气泡（类似实测 f1_r3/f1_r4/f1_r5），四周布满复杂人物线稿与分镜黑框
        val w = 640
        val h = 420
        val image = blankImage(w, h, packArgb(255, 45, 45, 50))
        // 在画布四周绘制高密斜线/网格漫画线稿
        for (y in 0 until h) for (x in 0 until w) {
            if ((x + y) % 7 == 0 || (x - y + 1000) % 11 == 0) {
                image.setPixel(x, y, packArgb(255, 18, 18, 22))
            }
        }
        // 三个相连白底气泡外框与内部白色连通域（彼此通过白色桥接相连）
        val centers = listOf(140 to 200, 320 to 200, 500 to 200)
        for ((cx, cy) in centers) {
            drawOval(image, cx, cy, 98, 92, packArgb(255, 10, 10, 10))
        }
        fillRect(image, 210, 174, 430, 226, packArgb(255, 10, 10, 10))
        for ((cx, cy) in centers) {
            drawOval(image, cx, cy, 94, 88, packArgb(255, 255, 255, 255))
        }
        // 白色连接桥：三个气泡成为同一个白色连通域
        fillRect(image, 210, 178, 430, 222, packArgb(255, 255, 255, 255))

        val boxes = listOf(
            PixelBox(105, 148, 175, 252),
            PixelBox(285, 148, 355, 252),
            PixelBox(465, 148, 535, 252)
        )
        for (box in boxes) {
            drawSyntheticHorizontalGlyphs(image, box, packArgb(255, 14, 14, 14))
        }

        val regions = listOf(
            makeRegion("f1_r3", boxes[0], listOf(boxes[0]), TextOrientation.VERTICAL, "在房间里"),
            makeRegion("f1_r4", boxes[1], listOf(boxes[1]), TextOrientation.VERTICAL, "小绿呢？"),
            makeRegion("f1_r5", boxes[2], listOf(boxes[2]), TextOrientation.VERTICAL, "半路上")
        )
        val frame = MangaInPlaceEngine.buildRenderFrameFromArgb(
            image = image,
            meta = defaultMeta(w, h),
            regions = regions,
            engineLabel = "offline",
            displayMode = DisplayMode.MANGA_INPLACE,
            debugEnabled = true,
            density = 2.0f,
            measureWidth = ::measureWidth,
            lineHeight = ::lineHeight
        )
        assertEquals(3, frame.items.size)
        for (item in frame.items) {
            assertEquals("相连白底气泡 ${item.region.regionId} 不应被误判复杂背景", BackgroundKind.SOLID_BUBBLE, item.region.backgroundKind)
            assertEquals("相连白底气泡 ${item.region.regionId} 必须完成原位嵌字", RegionStatus.TYPESET_READY, item.region.status)
            assertNotNull(item.patchArgb)
            val diag = requireNotNull(item.region.diagnostics)
            assertTrue(diag.validBgSampleCount >= 32)
            assertTrue(diag.dominantColorRatio >= 0.88f)
            assertTrue(diag.bgLuminance >= 240f)
            assertTrue(diag.finalFontSizePx >= diag.minFontSizePx)
            assertTrue(diag.glyphMaskPixelCount > 0)
        }
        // 验证切分后的三个气泡排版框彼此不重叠
        val t0 = requireNotNull(frame.items[0].screenTypesetBox)
        val t1 = requireNotNull(frame.items[1].screenTypesetBox)
        val t2 = requireNotNull(frame.items[2].screenTypesetBox)
        assertNull("气泡 0 与气泡 1 排版区域不应重叠", t0.intersect(t1))
        assertNull("气泡 1 与气泡 2 排版区域不应重叠", t1.intersect(t2))
    }

    @Test
    fun openUnclosedWhiteBubbleWithExternalMangaArtworkStillUsesSolidFastPath() {
        // 开口白底气泡（右边界与页面白边连通，同时 ROI 左侧包含大量黑色漫画线稿）
        val w = 360
        val h = 280
        val image = blankImage(w, h, packArgb(255, 255, 255, 255))
        // 左侧为高密暗色人物线稿区域
        for (y in 0 until h) for (x in 0 until 130) {
            image.setPixel(x, y, if ((x * 3 + y) % 5 == 0) packArgb(255, 16, 16, 16) else packArgb(255, 90, 90, 96))
        }
        // 开口弧形左边框，右侧完全敞开直达 ROI 边缘
        fillRect(image, 130, 30, 135, 250, packArgb(255, 12, 12, 12))
        val textBox = PixelBox(180, 100, 290, 170)
        drawSyntheticHorizontalGlyphs(image, textBox, packArgb(255, 18, 18, 18))

        val region = makeRegion("open_white", textBox, listOf(textBox), TextOrientation.HORIZONTAL, "敞口白底对白")
        val item = renderSynthetic(image, region, true)
        assertEquals(BackgroundKind.SOLID_BUBBLE, item.region.backgroundKind)
        assertEquals(RegionStatus.TYPESET_READY, item.region.status)
        assertNotNull(item.patchArgb)
        // 验证擦字补丁严格停留在白底安全区内，绝不覆盖左侧黑框 x=130..135
        val patchBox = requireNotNull(item.patchScreenBox)
        assertTrue("擦字补丁不得越过左边框 x=135: $patchBox", patchBox.left >= 136)
    }

    @Test
    fun openBottomAndRightDoNotPullTypesettingDownOntoPanelArt() {
        val ink = 0xff101010.toInt()
        val image = blankImage(240, 2100, ink)
        val source = PixelBox(54, 1670, 120, 1886)
        // 白底在下方接入页面白边，同时触及 ROI 底边与右边，泄漏率约 19%。
        fillRect(image, 16, 1666, 196, 2100, -1)
        fillRect(image, 190, 1950, 240, 2100, -1)
        val art = PixelBox(75, 1956, 107, 2036)
        fillRect(image, art.left, art.top, art.right, art.bottom, ink)
        val safe = renderLeakingBubble(image, source, "面对第二天（我想", art)
        assertTrue(safe.bottom <= source.bottom + 48)
        assertTrue(safe.right <= source.right + 24)
        assertTrue("闭合左边应保留", safe.left < source.left - 24)
    }

    @Test
    fun singleTopLeakAlsoLimitsOversizedInkyRightFlank() {
        val ink = 0xff101010.toInt()
        val image = blankImage(800, 900, ink)
        val source = PixelBox(616, 591, 681, 745)
        // 只有顶部连通 ROI，右侧吞入的画作还未碰到 ROI 边界。
        fillRect(image, 610, 440, 676, 570, -1)
        fillRect(image, 590, 560, 750, 785, -1)
        val art = PixelBox(712, 614, 742, 654)
        fillRect(image, art.left, art.top, art.right, art.bottom, ink)
        val safe = renderLeakingBubble(image, source, "不是 n。", art)
        assertTrue(safe.top >= source.top - 43)
        assertTrue(safe.right <= source.right + 24)
    }

    @Test
    fun oversizedClosedContourWithRemoteInkKeepsCleanSideIntact() {
        val ink = 0xff101010.toInt()
        val image = blankImage(460, 380, ink)
        val source = PixelBox(122, 112, 232, 262)
        fillRect(image, 54, 80, 354, 292, -1)
        val art = PixelBox(296, 134, 338, 196)
        fillRect(image, art.left, art.top, art.right, art.bottom, ink)
        val safe = renderLeakingBubble(image, source, "别过去！", art)
        assertTrue(safe.right <= source.right + 31)
        assertTrue("无异常墨迹的闭合边应保留", safe.left < source.left - 31)
    }

    @Test
    fun voronoiClampedOpenGrayAttributePanelsLeaveSourceUntouched() {
        val source = PixelBox(100, 130, 198, 184)
        val neighbor = PixelBox(202, 125, 240, 184)
        val region = makeRegion("attributes", source, listOf(source), TextOrientation.HORIZONTAL, "MP 6")
            .copy(rawOcrText = "MP 6ようい", mergedSourceText = "MP 6ようい")
        for (openField in listOf(true, false)) {
            val image = blankImage(360, 300, 0xff202020.toInt())
            val panel = if (openField) PixelBox(0, 0, 360, 300) else PixelBox(55, 30, 250, 224)
            for (y in panel.top until panel.bottom) for (x in panel.left until panel.right) {
                val gray = (104 + (y - 135) / 4).coerceIn(80, 132)
                image.setPixel(x, y, packArgb(255, gray, gray, gray))
            }
            drawSyntheticHorizontalGlyphs(image, source, -1)
            val bubble = BubbleMaskDetector.detect(image, region, otherRegionBoxes = listOf(neighbor))
            assertEquals(bubble.boundaryEvidence, "complex_bg:open_neutral_gray_panel", bubble.reason)
            assertEquals(BackgroundKind.COMPLEX_OR_UNSAFE, bubble.kind)
            assertTrue(bubble.bgLuminance in 95f..112f)
            assertTrue(bubble.dominantColorRatio < 0.92f || bubble.bgVariance > 45f)
            assertTrue(bubble.cropReason.contains("voronoi_partition;open_clamp"))
            val expectedContour = if (openField) "type=open_or_connected" else "sides=1"
            assertTrue(bubble.boundaryEvidence, bubble.boundaryEvidence.contains(expectedContour))
            val item = renderWithNeighbor(image, region, neighbor)
            assertEquals(RegionStatus.FALLBACK_COMPLEX_BG, item.region.status)
            assertNull(item.patchArgb)
            assertTrue(item.lines.isEmpty())
        }
    }

    @Test
    fun severeVoronoiCutsOnEitherAxisNeverErasePartOfTheSource() {
        val source = PixelBox(100, 95, 200, 155)
        val image = blankImage(300, 250, 0xff202020.toInt())
        fillRect(image, 48, 45, 252, 205, -1)
        drawSyntheticHorizontalGlyphs(image, source, 0xff101010.toInt())
        val region = makeRegion("cut", source, listOf(source), TextOrientation.HORIZONTAL, "等等")
        for ((neighbor, crop) in listOf(
            PixelBox(38, 124, 272, 182) to "mask_bottom_clamped",
            PixelBox(153, 45, 260, 215) to "mask_right_clamped"
        )) {
            val bubble = BubbleMaskDetector.detect(image, region, otherRegionBoxes = listOf(neighbor))
            assertEquals(bubble.cropReason, "unreliable_bubble:source_mask_truncated", bubble.reason)
            assertTrue(bubble.cropReason, bubble.cropReason.contains(crop))
            val item = renderWithNeighbor(image, region, neighbor)
            assertEquals(RegionStatus.FALLBACK_UNRELIABLE_BUBBLE, item.region.status)
            assertNull(item.patchArgb)
            assertTrue(item.lines.isEmpty())
        }
    }

    @Test
    fun upperFlankWithFloodFilledTextureIsTrimmedEvenWhenOnlyLeftSideLeaks() {
        val ink = 0xff101010.toInt()
        val image = blankImage(250, 460, ink)
        val source = PixelBox(54, 155, 119, 311)
        fillRect(image, 20, 36, 181, 331, -1)
        fillRect(image, 0, 214, 22, 250, -1)
        val art = PixelBox(23, 39, 178, 112)
        for (y in art.top until art.bottom) for (x in art.left until art.right) {
            // Each stripe joins the background smoothly below, but the flanks have abrupt changes.
            val level = minOf(255, 201 + (x / 3 % 2) * 13 + ((y - 92).coerceAtLeast(0) * 3))
            image.setPixel(x, y, packArgb(255, level, level, level))
        }
        val safe = renderLeakingBubble(image, source, "不是韩吗？", art)
        assertTrue(safe.toString(), safe.top >= source.top - 44 + 2)
    }

    @Test
    fun oversizedClosedBubblesKeepSmoothWhitePastelAndDarkMargins() {
        val source = PixelBox(144, 139, 220, 270)
        val region = makeRegion("closed", source, listOf(source), TextOrientation.VERTICAL, "继续走吧")
        val interior = PixelBox(66, 45, 297, 363)
        for (color in listOf(-1, 0xfff8d9e6.toInt(), 0xffdadada.toInt(), 0xff111111.toInt())) {
            val dark = color == 0xff111111.toInt()
            val image = blankImage(380, 420, if (dark) 0xffa9a7a0.toInt() else 0xff161616.toInt())
            for (y in interior.top until interior.bottom) {
                val shade = if (color == -1 || dark) 0 else (y - interior.top) / 5
                val bg = packArgb(255, argbRed(color) - shade, argbGreen(color) - shade, argbBlue(color) - shade)
                image.pixels.fill(bg, y * image.width + interior.left, y * image.width + interior.right)
            }
            drawSyntheticGlyphColumn(image, source, if (dark) -1 else 0xff101010.toInt())
            val bubble = BubbleMaskDetector.detect(image, region)
            assertTrue(bubble.boundaryEvidence, bubble.boundaryEvidence.contains("sides=0"))
            assertFalse(bubble.cropReason, bubble.cropReason.contains("open_clamp"))
            assertEquals(interior.top + 3, requireNotNull(bubble.erodedMask).bounds.top)
            val item = renderSynthetic(image, region, false)
            assertEquals(item.region.fallbackReason, RegionStatus.TYPESET_READY, item.region.status)
            assertNotNull(item.patchArgb)
        }
    }

    private fun renderWithNeighbor(image: ArgbImage, region: TextRegion, neighbor: PixelBox) =
        MangaInPlaceEngine.buildRenderFrameFromArgb(
            image, defaultMeta(image.width, image.height),
            listOf(
                region,
                region.copy(
                    regionId = "neighbor", sourceBoundsInFrame = neighbor,
                    sourceLineBoxesInFrame = listOf(neighbor), translatedText = ""
                )
            ),
            "test", DisplayMode.MANGA_INPLACE, false, 1.5f, ::measureWidth, ::lineHeight
        ).items.first()

    private fun renderLeakingBubble(image: ArgbImage, source: PixelBox, text: String, art: PixelBox): PixelBox {
        val column = source.copy(left = source.centerX - 12, right = source.centerX + 12)
        val glyphs = drawSyntheticGlyphColumn(image, column, 0xff101010.toInt())
        val region = makeRegion("leak", source, listOf(source), TextOrientation.VERTICAL, text)
        val bubble = BubbleMaskDetector.detect(image, region)
        val mask = requireNotNull(bubble.erodedMask) { bubble.reason + bubble.boundaryEvidence }
        for (y in source.top until source.bottom) for (x in source.left until source.right) {
            assertTrue("原文区 ($x,$y) 不应被裁掉", mask.isInside(x, y))
        }
        val item = renderSynthetic(image, region, false)
        assertEquals(item.region.fallbackReason, RegionStatus.TYPESET_READY, item.region.status)
        val typeset = requireNotNull(item.region.typesetBoundsInFrame)
        assertEquals(mask.bounds, item.region.bubbleMask?.bounds)
        assertEquals(typeset, typeset.intersect(mask.bounds))
        assertNull(bubble.boundaryEvidence, art.intersect(mask.bounds))
        assertNull(art.intersect(typeset))
        val patch = requireNotNull(item.patchArgb)
        val bounds = requireNotNull(item.patchScreenBox)
        assertNull(art.intersect(bounds))
        for ((x, y) in glyphs) assertEquals(-1, patch.getPixel(x - bounds.left, y - bounds.top))
        return mask.bounds
    }

    @Test
    fun unchangedShortNonCjkFragmentsNeverEraseOrTypeset() {
        val image = blankImage(280, 240, 0xff101010.toInt())
        val box = PixelBox(98, 96, 182, 144)
        drawSyntheticHorizontalGlyphs(image, box, -1)
        val original = image.pixels.copyOf()
        for ((source, translation) in listOf("mc" to "mc", "X" to "x", " OK! " to "ok。", "ABC" to "abc", "×" to "×")) {
            val region = makeRegion("icon", box, listOf(box), TextOrientation.HORIZONTAL, translation)
                .copy(rawOcrText = source, mergedSourceText = source)
            val item = renderSynthetic(image, region, false)
            assertEquals(source, RegionStatus.FALLBACK_UNRELIABLE_TEXT, item.region.status)
            assertNull(item.patchArgb)
            assertNull(item.patchScreenBox)
            assertNull(item.region.glyphMask)
            assertNull(item.region.typesetBoundsInFrame)
            assertTrue(item.lines.isEmpty())
            assertTrue(original.contentEquals(image.pixels))
        }
    }

    @Test
    fun threeKoreanCaptionsStillRenderAlongsideAnUnchangedWatermark() {
        val image = blankImage(480, 800, -1)
        val effects = listOf("두근" to "扑通", "갸웃?" to "歪头？", "쿵" to "咚")
        val regions = (effects + ("mc" to "mc")).mapIndexed { i, (source, translation) ->
            val top = 100 + i * 180
            val box = PixelBox(165, top, 315, top + 72)
            drawSyntheticHorizontalGlyphs(image, box, 0xff101010.toInt())
            makeRegion("sfx$i", box, listOf(box), TextOrientation.HORIZONTAL, translation, RegionRole.SFX_OR_DISPLAY)
                .copy(rawOcrText = source, mergedSourceText = source)
        }
        val items = MangaInPlaceEngine.buildRenderFrameFromArgb(
            image, defaultMeta(image.width, image.height), regions, "offline", DisplayMode.MANGA_INPLACE,
            false, 1.5f, ::measureWidth, ::lineHeight
        ).items
        val captions = items.filter { it.region.status == RegionStatus.SFX_CAPTION }
        assertEquals(effects.map { it.second }, captions.map { it.lines.single().text })
        assertTrue(items.all { it.patchArgb == null })
        assertEquals(RegionStatus.FALLBACK_UNRELIABLE_TEXT, items.last().region.status)
        assertTrue(items.last().lines.isEmpty())
    }

    @Test
    fun onlineEchoAndSymbolOnlyResultsKeepTheArtButRealShortTextRenders() {
        val image = blankImage(320, 260, 0xff101010.toInt())
        drawOval(image, 160, 130, 104, 72, -1)
        val box = PixelBox(108, 110, 212, 150)
        drawSyntheticHorizontalGlyphs(image, box, 0xff101010.toInt())
        for ((source, text) in listOf("太郎" to "太郎", "かな" to "かな", "Luna" to "Luna", "声" to "…", "ドン" to "咚")) {
            val region = makeRegion("text", box, listOf(box), TextOrientation.HORIZONTAL, text)
                .copy(rawOcrText = source, mergedSourceText = source,
                    translationEngineId = com.screentrans.app.translator.TranslatorRegistry.PROVIDER_ONLINE)
            val item = renderSynthetic(image, region, false)
            if (text == "咚") {
                assertEquals(RegionStatus.TYPESET_READY, item.region.status)
            } else {
                assertEquals(RegionStatus.FALLBACK_UNRELIABLE_TEXT, item.region.status)
                assertTrue(item.lines.isEmpty())
                assertNull(item.patchArgb)
                assertNull(item.patchScreenBox)
                assertEquals(text, item.region.translatedText)
            }
        }
    }

    @Test
    fun cjkNamesAndChangedShortTranslationsStillTypeset() {
        val image = blankImage(320, 260, 0xff101010.toInt())
        drawOval(image, 160, 130, 104, 72, -1)
        val box = PixelBox(108, 110, 212, 150)
        drawSyntheticHorizontalGlyphs(image, box, 0xff101010.toInt())
        for ((source, translation) in listOf("好" to "好", "かな" to "かな", "쿵" to "쿵",
                "Luna" to "Luna", "ok" to "好", "X" to "Y")) {
            val region = makeRegion("text", box, listOf(box), TextOrientation.HORIZONTAL, translation)
                .copy(rawOcrText = source, mergedSourceText = source)
            val item = renderSynthetic(image, region, false)
            assertEquals(source, RegionStatus.TYPESET_READY, item.region.status)
            assertNotNull(item.patchArgb)
        }
    }

    @Test
    fun glyphGrazingBubbleInnerEdgeStillErasesCleanlyWithoutDamagingBlackOutline() {
        val w = 240
        val h = 240
        val image = blankImage(w, h, packArgb(255, 60, 60, 65))
        drawOval(image, 120, 120, 74, 74, packArgb(255, 0, 0, 0))
        drawOval(image, 120, 120, 70, 70, packArgb(255, 255, 255, 255))
        // 故意让一笔淡灰抗锯齿笔画紧贴内缘（距离黑框仅 3px）
        val box = PixelBox(70, 95, 170, 145)
        fillRect(image, 56, 114, 76, 126, packArgb(255, 195, 195, 195))
        fillRect(image, 62, 117, 72, 123, packArgb(255, 20, 20, 20))
        drawSyntheticHorizontalGlyphs(image, PixelBox(88, 102, 158, 138), packArgb(255, 20, 20, 20))

        val region = makeRegion("edge_glyph", box, listOf(box), TextOrientation.HORIZONTAL, "测试")
        val item = renderSynthetic(image, region, false)
        assertEquals(RegionStatus.TYPESET_READY, item.region.status)
        val patch = requireNotNull(item.patchArgb)
        val pb = requireNotNull(item.patchScreenBox)
        // 紧贴内沿的核心黑笔画 (66, 120) 必须被完全不透明覆盖为纯白，且外部黑框像素 (47, 120) 必须保持透明
        assertTrue(66 in pb.left until pb.right && 120 in pb.top until pb.bottom)
        assertEquals(packArgb(255, 255, 255, 255), patch.getPixel(66 - pb.left, 120 - pb.top))
        if (47 in pb.left until pb.right && 120 in pb.top until pb.bottom) {
            assertEquals(0, argbAlpha(patch.getPixel(47 - pb.left, 120 - pb.top)))
        }
    }

    @Test
    fun framelessLightGrayNarrationWithoutBlackOutlinePassesSolidFastPath() {
        // 模拟 f626_r4：右下浅灰底无独立边框旁白，左侧为暗色漫画画面
        val w = 380
        val h = 280
        val image = blankImage(w, h, packArgb(255, 236, 236, 238))
        for (y in 0 until h) for (x in 0 until 135) {
            image.setPixel(x, y, if ((x + y) % 4 == 0) packArgb(255, 24, 24, 28) else packArgb(255, 86, 88, 92))
        }
        val textBox = PixelBox(185, 110, 325, 195)
        drawSyntheticHorizontalGlyphs(image, textBox, packArgb(255, 22, 22, 26))

        val region = makeRegion("f626_r4_like", textBox, listOf(textBox), TextOrientation.VERTICAL, "要是这样下去…")
        val item = renderSynthetic(image, region, true)
        assertEquals(BackgroundKind.SOLID_BUBBLE, item.region.backgroundKind)
        assertEquals(RegionStatus.TYPESET_READY, item.region.status)
        val patchBox = requireNotNull(item.patchScreenBox)
        assertTrue("无边框旁白擦除补丁不得侵入左侧漫画画作 x<136", patchBox.left >= 136)
        assertTrue(requireNotNull(item.region.diagnostics).tracePipelineSummary.contains("候选"))
    }

    @Test
    fun denseBoldKanjiWhiteBubblePassesWithoutCoverageRejection() {
        val w = 260
        val h = 260
        val image = blankImage(w, h, packArgb(255, 50, 50, 54))
        drawOval(image, 130, 130, 92, 92, packArgb(255, 0, 0, 0))
        drawOval(image, 130, 130, 88, 88, packArgb(255, 255, 255, 255))
        // 高密粗黑汉字笔画（文本框内大部分为黑墨）
        val box = PixelBox(96, 86, 164, 174)
        for (y in box.top + 3 until box.bottom - 3 step 5) {
            fillRect(image, box.left + 3, y, box.right - 3, (y + 3).coerceAtMost(box.bottom - 2), packArgb(255, 12, 12, 12))
        }
        val region = makeRegion("dense_kanji", box, listOf(box), TextOrientation.VERTICAL, "太密了")
        val item = renderSynthetic(image, region, false)
        assertEquals(BackgroundKind.SOLID_BUBBLE, item.region.backgroundKind)
        assertEquals(RegionStatus.TYPESET_READY, item.region.status)
    }

    @Test
    fun solidBubbleSweepsClippedEdgeCharacterInsideSafeInteriorWithoutDamagingBorder() {
        val w = 280
        val h = 260
        val image = blankImage(w, h, packArgb(255, 65, 65, 70))
        drawOval(image, 140, 130, 94, 82, packArgb(255, 0, 0, 0))
        drawOval(image, 140, 130, 90, 78, packArgb(255, 255, 255, 255))
        val ocrBox = PixelBox(108, 108, 176, 152)
        drawSyntheticHorizontalGlyphs(image, ocrBox, packArgb(255, 16, 16, 16))
        // 模拟 ML Kit 漏切了气泡内上方首字（位于 ocrBox 上方 26px，但在安全白底气泡内）
        fillRect(image, 128, 76, 146, 88, packArgb(255, 30, 30, 30))

        val region = makeRegion("clipped_char", ocrBox, listOf(ocrBox), TextOrientation.HORIZONTAL, "已擦净")
        val item = renderSynthetic(image, region, false)
        assertEquals(RegionStatus.TYPESET_READY, item.region.status)
        val patch = requireNotNull(item.patchArgb)
        val pb = requireNotNull(item.patchScreenBox)
        assertTrue("漏切字符 (136, 82) 应被纯色气泡全内区清扫覆盖", 136 in pb.left until pb.right && 82 in pb.top until pb.bottom)
        assertEquals(packArgb(255, 255, 255, 255), patch.getPixel(136 - pb.left, 82 - pb.top))
    }

    @Test
    fun unreliableTextQualityGuardBlocksUntranslatedKanaAndAllowsShortDialogueAndRomaji() {
        val w = 280
        val h = 240
        val image = blankImage(w, h, packArgb(255, 60, 60, 64))
        drawOval(image, 140, 120, 96, 76, packArgb(255, 0, 0, 0))
        drawOval(image, 140, 120, 92, 72, packArgb(255, 255, 255, 255))
        val box = PixelBox(98, 96, 182, 144)
        drawSyntheticHorizontalGlyphs(image, box, packArgb(255, 16, 16, 16))

        // 1. 引擎直接吐回未翻译的日文假名长句 -> 质量保护保留原文，不擦除
        val untranslated = makeRegion(
            id = "untranslated_kana",
            sourceBox = box,
            lineBoxes = listOf(box),
            orientation = TextOrientation.HORIZONTAL,
            translatedText = "あっちのベンチでひと休みしよう"
        ).copy(mergedSourceText = "あっちのベンチでひと休みしよう")
        val blocked = renderSynthetic(image, untranslated, false)
        assertEquals(RegionStatus.FALLBACK_UNRELIABLE_TEXT, blocked.region.status)
        assertNull("质量不可靠时绝不可擦除原文", blocked.patchArgb)

        // 2. 正常短句、人名与罗马字 -> 正常通过嵌字，不误拦
        val shortName = makeRegion(
            id = "normal_short",
            sourceBox = box,
            lineBoxes = listOf(box),
            orientation = TextOrientation.HORIZONTAL,
            translatedText = "Sakura OK"
        ).copy(mergedSourceText = "では")
        val passed = renderSynthetic(image, shortName, false)
        assertEquals(RegionStatus.TYPESET_READY, passed.region.status)
        assertNotNull(passed.patchArgb)
    }

    private fun renderSynthetic(image: ArgbImage, region: TextRegion, debug: Boolean) =
        MangaInPlaceEngine.buildRenderFrameFromArgb(
            image = image,
            meta = defaultMeta(image.width, image.height),
            regions = listOf(region),
            engineLabel = "test",
            displayMode = DisplayMode.MANGA_INPLACE,
            debugEnabled = debug,
            density = 3f,
            measureWidth = ::measureWidth,
            lineHeight = ::lineHeight
        ).items.single()

    private fun defaultMeta(width: Int, height: Int): FrameCaptureMetadata = FrameCaptureMetadata(
        frameId = 1L,
        timestampMs = 0L,
        captureWidth = width,
        captureHeight = height,
        contentBoundsInFrame = PixelBox(0, 0, width, height),
        screenWidth = width,
        screenHeight = height
    )

    private fun makeRegion(
        id: String,
        sourceBox: PixelBox,
        lineBoxes: List<PixelBox>,
        orientation: TextOrientation,
        translatedText: String,
        role: RegionRole = RegionRole.DIALOGUE
    ): TextRegion = TextRegion(
        regionId = id,
        frameId = 1L,
        rawOcrText = "テスト原文",
        mergedSourceText = "テスト原文",
        translatedText = translatedText,
        sourceBoundsInFrame = sourceBox,
        orientation = orientation,
        role = role,
        sourceLineBoxesInFrame = lineBoxes
    )

    private fun blankImage(width: Int, height: Int, fillArgb: Int): ArgbImage =
        ArgbImage(width, height, IntArray(width * height) { fillArgb })

    private fun drawOval(image: ArgbImage, cx: Int, cy: Int, rx: Int, ry: Int, argb: Int) {
        val minY = (cy - ry).coerceAtLeast(0)
        val maxY = (cy + ry).coerceAtMost(image.height - 1)
        val minX = (cx - rx).coerceAtLeast(0)
        val maxX = (cx + rx).coerceAtMost(image.width - 1)
        for (y in minY..maxY) {
            for (x in minX..maxX) {
                if (isInsideEllipse(x, y, cx, cy, rx, ry)) {
                    image.setPixel(x, y, argb)
                }
            }
        }
    }

    private fun buildOvalMask(originX: Int, originY: Int, rx: Int, ry: Int): Mask2D {
        val w = rx * 2 + 1
        val h = ry * 2 + 1
        val alpha = ByteArray(w * h)
        for (ly in 0 until h) {
            for (lx in 0 until w) {
                if (isInsideEllipse(lx, ly, rx, ry, rx, ry)) {
                    alpha[ly * w + lx] = 0xFF.toByte()
                }
            }
        }
        return Mask2D(originX, originY, w, h, alpha)
    }

    private fun isInsideEllipse(x: Int, y: Int, cx: Int, cy: Int, rx: Int, ry: Int): Boolean =
        isInsideEllipse(x.toDouble(), y.toDouble(), cx, cy, rx, ry)

    private fun isInsideEllipse(x: Double, y: Double, cx: Int, cy: Int, rx: Int, ry: Int): Boolean {
        val dx = (x - cx) / rx.toDouble()
        val dy = (y - cy) / ry.toDouble()
        return dx * dx + dy * dy <= 1.0
    }

    private fun drawSyntheticGlyphColumn(image: ArgbImage, box: PixelBox, color: Int): List<Pair<Int, Int>> {
        val drawn = mutableListOf<Pair<Int, Int>>()
        val cellH = 22
        var top = box.top + 4
        while (top + 16 <= box.bottom - 2) {
            val l = box.left + 4
            val r = box.right - 4
            val midX = (l + r) / 2
            val midY = top + 8
            // 绘制类似「日/十/口」的横竖笔画（宽 3px）
            drawn += fillRect(image, l, top, r, top + 3, color)
            drawn += fillRect(image, l, top + 13, r, top + 16, color)
            drawn += fillRect(image, midX - 1, top, midX + 2, top + 16, color)
            drawn += fillRect(image, l, midY - 1, r, midY + 2, color)
            top += cellH
        }
        return drawn
    }

    private fun drawSyntheticHorizontalGlyphs(image: ArgbImage, box: PixelBox, color: Int): List<Pair<Int, Int>> {
        val drawn = mutableListOf<Pair<Int, Int>>()
        val cellW = 20
        var left = box.left + 4
        val top = box.top + 4
        val bottom = (box.bottom - 4).coerceAtLeast(top + 10)
        val midY = (top + bottom) / 2
        while (left + 14 <= box.right - 2) {
            val r = left + 14
            val midX = (left + r) / 2
            drawn += fillRect(image, left, top, r, top + 3, color)
            drawn += fillRect(image, left, bottom - 3, r, bottom, color)
            drawn += fillRect(image, left, top, left + 3, bottom, color)
            drawn += fillRect(image, midX - 1, top, midX + 2, bottom, color)
            drawn += fillRect(image, left, midY - 1, r, midY + 2, color)
            left += cellW
        }
        return drawn
    }

    private fun fillRect(image: ArgbImage, left: Int, top: Int, right: Int, bottom: Int, color: Int): List<Pair<Int, Int>> {
        val out = mutableListOf<Pair<Int, Int>>()
        for (y in top.coerceAtLeast(0) until bottom.coerceAtMost(image.height)) {
            for (x in left.coerceAtLeast(0) until right.coerceAtMost(image.width)) {
                image.setPixel(x, y, color)
                out.add(x to y)
            }
        }
        return out
    }

    private fun measureWidth(text: String, fontSize: Float): Float = text.sumOf { c ->
        when {
            c.isWhitespace() -> 0.32
            c.code < 128 -> 0.55
            else -> 1.0
        }
    }.toFloat() * fontSize

    private fun lineHeight(fontSize: Float): Float = fontSize * 1.25f
}
