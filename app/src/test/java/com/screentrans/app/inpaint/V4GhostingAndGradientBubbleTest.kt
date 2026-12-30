package com.screentrans.app.inpaint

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
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 第 4 版 P0 第三节（消除残影）与 P1 第四节（彩色渐变气泡与跨分镜对白）+ DeepTranslate 轻量渲染回归测试。
 */
class V4GhostingAndGradientBubbleTest {

    @Test
    fun whiteSolidBubbleWithAntiAliasedGlyphLeavesZeroResidualAfterComposite() {
        val w = 280
        val h = 280
        val cx = 140
        val cy = 140
        val rx = 86
        val ry = 92
        val image = blankImage(w, h, packArgb(255, 40, 44, 52))
        drawOval(image, cx, cy, rx + 4, ry + 4, packArgb(255, 10, 10, 10))
        drawOval(image, cx, cy, rx, ry, packArgb(255, 255, 255, 255))

        // 模拟「坐！」风格粗黑日文字形 + 外围 1~2px 抗锯齿灰边（80/165/225）
        val box = PixelBox(102, 74, 178, 206)
        fillRect(image, 114, 88, 166, 104, packArgb(255, 220, 220, 220))
        fillRect(image, 116, 90, 164, 102, packArgb(255, 150, 150, 150))
        fillRect(image, 118, 92, 162, 100, packArgb(255, 16, 16, 16))
        fillRect(image, 132, 86, 148, 158, packArgb(255, 205, 205, 205))
        fillRect(image, 135, 88, 145, 156, packArgb(255, 14, 14, 14))
        fillRect(image, 112, 138, 168, 154, packArgb(255, 185, 185, 185))
        fillRect(image, 115, 141, 165, 151, packArgb(255, 18, 18, 18))
        // 感叹号主体与圆点
        fillRect(image, 134, 166, 146, 190, packArgb(255, 195, 195, 195))
        fillRect(image, 136, 168, 144, 188, packArgb(255, 14, 14, 14))
        fillRect(image, 135, 194, 145, 204, packArgb(255, 210, 210, 210))
        fillRect(image, 137, 196, 143, 202, packArgb(255, 14, 14, 14))

        val region = makeRegion("f33_sit", box, listOf(box), TextOrientation.VERTICAL, "坐！")
        val item = render(image, region, debug = true)
        assertEquals(RegionStatus.TYPESET_READY, item.region.status)
        assertEquals(BackgroundKind.SOLID_BUBBLE, item.region.backgroundKind)
        assertNull("纯白均匀气泡不应附加描边兜底", item.textStrokeColor)

        val patch = requireNotNull(item.patchArgb)
        val pb = requireNotNull(item.patchScreenBox)
        var residualCount = 0
        for (y in box.top until box.bottom) {
            for (x in box.left until box.right) {
                val comp = compositePixel(image.getPixel(x, y), patch, pb, x, y)
                if (fastLuma(comp) < 248) residualCount++
            }
        }
        assertEquals("白底纯色气泡只擦字后不得有任何深色/抗锯齿残影", 0, residualCount)
        assertTrue(requireNotNull(item.region.diagnostics).boundaryEvidence.isNotBlank())
    }

    @Test
    fun lightBlueGradientOvalWithColoredBlueContourPassesAndErasesCleanly() {
        // 模拟 f1103_r2：肉眼可见蓝色轮廓的浅蓝渐变椭圆气泡 + 英文三行文字
        val w = 440
        val h = 340
        val cx = 220
        val cy = 170
        val rx = 132
        val ry = 96

        fun bgAt(y: Int): Int {
            val t = ((y - (cy - ry)).toDouble() / (2.0 * ry)).coerceIn(0.0, 1.0)
            val r = (232 - 52 * t).roundToInt()
            val g = (244 - 32 * t).roundToInt()
            val b = (255 - 10 * t).roundToInt()
            return packArgb(255, r, g, b)
        }

        val image = blankImage(w, h, packArgb(255, 250, 250, 252))
        // 彩色（非黑色）蓝色轮廓线
        drawOval(image, cx, cy, rx + 5, ry + 5, packArgb(255, 88, 148, 224))
        for (y in (cy - ry)..(cy + ry)) {
            val rowBg = bgAt(y)
            for (x in (cx - rx)..(cx + rx)) {
                if (isInsideEllipse(x, y, cx, cy, rx, ry)) {
                    image.setPixel(x, y, rowBg)
                }
            }
        }

        val lines = listOf(
            PixelBox(132, 114, 308, 134),
            PixelBox(128, 152, 312, 172),
            PixelBox(148, 190, 292, 210)
        )
        val glyphPixels = mutableListOf<Pair<Int, Int>>()
        for (lb in lines) {
            glyphPixels += drawAntiAliasedGlyphBar(image, lb, packArgb(255, 36, 48, 72), ::bgAt)
        }

        val region = makeRegion(
            id = "f1103_r2_like",
            sourceBox = lines.reduce(PixelBox::union),
            lineBoxes = lines,
            orientation = TextOrientation.HORIZONTAL,
            translatedText = "尹慧润，你现在闻起来好甜。"
        )
        val item = render(image, region, debug = true)
        assertEquals("彩色蓝色轮廓渐变气泡不应因 unframed_boundary_leak 被跳过", RegionStatus.TYPESET_READY, item.region.status)
        assertEquals(BackgroundKind.LIGHT_GRADIENT, item.region.backgroundKind)

        val diag = requireNotNull(item.region.diagnostics)
        assertTrue(
            "诊断 boundaryEvidence 应记录彩色轮廓证据: ${diag.boundaryEvidence}",
            diag.boundaryEvidence.contains("colored_contour") || diag.boundaryEvidence.contains("coloredHits=")
        )
        assertTrue("应记录每行可用宽度", diag.perLineAvailableWidthsPx.isNotEmpty())

        val patch = requireNotNull(item.patchArgb)
        val pb = requireNotNull(item.patchScreenBox)

        // 1. 所有原英文字形核心像素必须以 alpha=255 完整覆盖，且恢复色紧贴原始渐变
        for ((gx, gy) in glyphPixels) {
            assertTrue("字形 ($gx,$gy) 应落在补丁内", gx in pb.left until pb.right && gy in pb.top until pb.bottom)
            val p = patch.getPixel(gx - pb.left, gy - pb.top)
            assertEquals("字形核心必须全不透明覆盖", 255, argbAlpha(p))
            val expected = bgAt(gy)
            assertTrue(
                "渐变重建偏差过大 at ($gx,$gy): got=(${argbRed(p)},${argbGreen(p)},${argbBlue(p)}) vs exp=(${argbRed(expected)},${argbGreen(expected)},${argbBlue(expected)})",
                maxChannelDiff(p, expected) <= 10
            )
        }

        // 2. 蓝色轮廓线与外部区域 100% 未受损
        for (y in 0 until h) {
            for (x in 0 until w) {
                if (!isInsideEllipse(x, y, cx, cy, rx, ry) && x in pb.left until pb.right && y in pb.top until pb.bottom) {
                    assertEquals("蓝色轮廓/外部像素 ($x,$y) 补丁必须全透明", 0, argbAlpha(patch.getPixel(x - pb.left, y - pb.top)))
                }
            }
        }
    }

    @Test
    fun connectedOpenLightBlueGradientFrameNotRejectedByUnframedLeak() {
        // 模拟 f502_r1/r2：向右或向下开口相连的浅蓝渐变框，内部文字周围背景平滑
        val w = 420
        val h = 300
        fun bgAt(y: Int): Int {
            val t = (y.toDouble() / h).coerceIn(0.0, 1.0)
            val r = (230 - 54 * t).roundToInt()
            val g = (242 - 36 * t).roundToInt()
            val b = (255 - 14 * t).roundToInt()
            return packArgb(255, r, g, b)
        }
        val image = blankImage(w, h, packArgb(255, 255, 255, 255))
        for (y in 0 until h) {
            val rowBg = bgAt(y)
            for (x in 0 until w) image.setPixel(x, y, rowBg)
        }
        val textBox = PixelBox(120, 108, 300, 186)
        val glyphs = drawAntiAliasedGlyphBar(image, PixelBox(132, 118, 288, 138), packArgb(255, 28, 42, 68), ::bgAt) +
            drawAntiAliasedGlyphBar(image, PixelBox(136, 152, 284, 172), packArgb(255, 28, 42, 68), ::bgAt)

        val region = makeRegion(
            id = "f502_r1_like",
            sourceBox = textBox,
            lineBoxes = listOf(PixelBox(132, 118, 288, 138), PixelBox(136, 152, 284, 172)),
            orientation = TextOrientation.HORIZONTAL,
            translatedText = "闻起来很甜。"
        )
        val item = render(image, region, debug = true)
        assertEquals("开口相连的浅蓝平滑渐变框不应被 unframed_boundary_leak 拒绝", RegionStatus.TYPESET_READY, item.region.status)
        assertEquals(BackgroundKind.LIGHT_GRADIENT, item.region.backgroundKind)

        val patch = requireNotNull(item.patchArgb)
        val pb = requireNotNull(item.patchScreenBox)
        for ((gx, gy) in glyphs) {
            val comp = compositePixel(image.getPixel(gx, gy), patch, pb, gx, gy)
            assertTrue(
                "合成后字形 ($gx,$gy) 应完全消除残影",
                maxChannelDiff(comp, bgAt(gy)) <= 10
            )
        }
    }

    @Test
    fun strokedDarkTextWithWhiteHaloOnLightBlueGradientErasedCompletely() {
        val w = 380
        val h = 280
        val cx = 190
        val cy = 140
        val rx = 120
        val ry = 82
        val tintBg = packArgb(255, 198, 224, 246)
        val image = blankImage(w, h, packArgb(255, 50, 52, 58))
        drawOval(image, cx, cy, rx + 4, ry + 4, packArgb(255, 80, 130, 200))
        drawOval(image, cx, cy, rx, ry, tintBg)

        val box = PixelBox(120, 116, 260, 164)
        // 先画纯白粗描边，再画深色字芯
        val strokedPixels = mutableListOf<Pair<Int, Int>>()
        var x = box.left + 8
        while (x + 22 <= box.right - 8) {
            strokedPixels += fillRect(image, x - 2, box.top + 8, x + 18, box.bottom - 8, packArgb(255, 255, 255, 255))
            fillRect(image, x, box.top + 10, x + 16, box.bottom - 10, packArgb(255, 20, 28, 42))
            x += 28
        }

        val region = makeRegion("stroked_text", box, listOf(box), TextOrientation.HORIZONTAL, "描边清除")
        val item = render(image, region, debug = false)
        assertEquals(RegionStatus.TYPESET_READY, item.region.status)

        val patch = requireNotNull(item.patchArgb)
        val pb = requireNotNull(item.patchScreenBox)
        for ((gx, gy) in strokedPixels) {
            val comp = compositePixel(image.getPixel(gx, gy), patch, pb, gx, gy)
            assertTrue(
                "带白描边深色字形 ($gx,$gy) 应完全擦除: got=(${argbRed(comp)},${argbGreen(comp)},${argbBlue(comp)})",
                maxChannelDiff(comp, tintBg) <= 10
            )
        }
    }

    @Test
    fun crossPanelDialoguePreservesPanelDividerLinePixelForPixel() {
        // 模拟 f88_r2：两行英文对白跨越中间黑色分镜边线 y=138..143
        val w = 420
        val h = 280
        val image = blankImage(w, h, packArgb(255, 250, 250, 250))
        // 水平黑色分镜分隔线
        fillRect(image, 0, 138, w, 144, packArgb(255, 8, 8, 10))
        val line1 = PixelBox(100, 92, 320, 120)
        val line2 = PixelBox(110, 160, 310, 188)
        drawAntiAliasedGlyphBar(image, line1, packArgb(255, 20, 20, 24)) { packArgb(255, 250, 250, 250) }
        drawAntiAliasedGlyphBar(image, line2, packArgb(255, 20, 20, 24)) { packArgb(255, 250, 250, 250) }

        val region = makeRegion(
            id = "f88_r2_like",
            sourceBox = line1.union(line2),
            lineBoxes = listOf(line1, line2),
            orientation = TextOrientation.HORIZONTAL,
            translatedText = "不过外面是不是太热了？你都在出汗了……"
        )
        val item = render(image, region, debug = true)
        val patch = item.patchArgb
        val pb = item.patchScreenBox
        if (item.region.status == RegionStatus.TYPESET_READY && patch != null && pb != null) {
            // 若成功嵌字，必须 100% 保留中间黑色分镜边线 y=138..143
            for (y in 138 until 144) {
                for (x in 0 until w) {
                    if (x in pb.left until pb.right && y in pb.top until pb.bottom) {
                        assertEquals(
                            "跨分镜补丁绝不可擦除分镜线 ($x,$y)",
                            0,
                            argbAlpha(patch.getPixel(x - pb.left, y - pb.top))
                        )
                    }
                }
            }
        } else {
            // 若因排版间距不足而回退，必须保留原图且给出明确诊断原因
            assertNull(item.patchArgb)
            assertTrue(requireNotNull(item.region.diagnostics).outcomeDetail.isNotBlank())
        }
    }

    @Test
    fun crossPanelSolidBackgroundsRestoreEachLineInItsOwnColor() {
        val white = 0xFFFAFAFA.toInt()
        val blue = 0xFFBDD7F8.toInt()
        val ink = 0xFF141418.toInt()
        val image = blankImage(420, 280, white)
        image.pixels.fill(blue, 140 * image.width)
        val top = PixelBox(100, 100, 320, 128)
        val bottom = PixelBox(110, 152, 310, 180)
        drawAntiAliasedGlyphBar(image, top, ink) { white }
        drawAntiAliasedGlyphBar(image, bottom, ink) { blue }

        val region = makeRegion("tint", top.union(bottom), listOf(top, bottom), TextOrientation.HORIZONTAL, "好啊")
        val item = render(image, region, debug = true)
        assertEquals(RegionStatus.TYPESET_READY, item.region.status)
        val patch = requireNotNull(item.patchArgb)
        val box = requireNotNull(item.patchScreenBox)
        assertEquals(0, requireNotNull(item.region.glyphMask).alphaAt(105, 147))
        for (y in 0 until image.height) for (x in 0 until image.width) {
            val expected = if (y < 140) white else blue
            assertEquals(expected, compositePixel(image.getPixel(x, y), patch, box, x, y))
        }
    }

    @Test
    fun incompleteSecondLineLeavesEntireGroupUntouched() {
        val white = 0xFFFAFAFA.toInt()
        val ink = 0xFF141418.toInt()
        val top = PixelBox(100, 100, 320, 128)
        val bottom = PixelBox(110, 152, 310, 180)
        val region = makeRegion("partial", top.union(bottom), listOf(top, bottom), TextOrientation.HORIZONTAL, "好啊")
        for (textured in listOf(true, false)) {
            val image = blankImage(420, 280, white)
            drawAntiAliasedGlyphBar(image, top, ink) { white }
            if (textured) {
                for (y in 148 until image.height) for (x in 0 until image.width) {
                    image.setPixel(x, y, if ((x + y) % 2 == 0) 0xFF999999.toInt() else 0xFFEEEEEE.toInt())
                }
                drawAntiAliasedGlyphBar(image, bottom, ink) { 0xFFEEEEEE.toInt() }
            }
            val item = render(image, region, debug = true)
            assertFalse(item.region.status == RegionStatus.TYPESET_READY)
            assertNull(item.patchArgb)
            assertNull(item.patchScreenBox)
            assertTrue(item.lines.isEmpty())
            assertEquals("好啊", item.region.translatedText)
        }
    }

    @Test
    fun transparentGapInsidePatchCannotCountAsCoveredGlyphs() {
        val mask = Mask2D(25, 50, 2, 3, byteArrayOf(-1, -1, 0, 0, -1, -1))
        val patch = ArgbImage(2, 3, intArrayOf(-1, -1, 0, 0, 0, 0))
        val result = InpaintPatchResult(mask.bounds, patch, -1)
        assertFalse(result.coversGlyphs(mask))
        patch.pixels.fill(-1, 4)
        assertTrue(result.coversGlyphs(mask))
    }

    @Test
    fun detachedRulesSurviveWhileConnectedOutlineIsErased() {
        val white = 0xFFFAFAFA.toInt()
        val ink = 0xFF141418.toInt()
        val image = blankImage(420, 280, 0xFF2A2A2A.toInt())
        fillRect(image, 40, 76, 380, 206, white)
        val line = PixelBox(100, 120, 320, 148)
        drawAntiAliasedGlyphBar(image, line, ink) { white }
        val rules = listOf(93, 112).flatMap { y -> fillRect(image, 177, y, 223, y + 2, 0xFF333333.toInt()) }
        val outline = fillRect(image, 103, 116, 108, 123, 0xFF888888.toInt())

        val region = makeRegion("rule", line, listOf(line), TextOrientation.HORIZONTAL, "好啊")
        val item = render(image, region, debug = true)
        assertEquals(RegionStatus.TYPESET_READY, item.region.status)
        val mask = requireNotNull(item.region.glyphMask)
        val patch = requireNotNull(item.patchArgb)
        val box = requireNotNull(item.patchScreenBox)
        for ((x, y) in rules) {
            assertEquals(0, mask.alphaAt(x, y))
            assertEquals(image.getPixel(x, y), compositePixel(image.getPixel(x, y), patch, box, x, y))
        }
        for ((x, y) in outline) assertEquals(white, compositePixel(image.getPixel(x, y), patch, box, x, y))
        assertEquals(white, compositePixel(ink, patch, box, 105, 130))
    }

    @Test
    fun explicitBreaksDoNotMergeShortParagraphs() {
        val mask = Mask2D(0, 0, 180, 110, ByteArray(180 * 110) { -1 })
        for (input in listOf("确定\n吗", "不要去\r\n好", "A\n好", "我\n好", "谢谢\n好吧", "确定\n\n吗")) {
            val layout = BubbleTypesetter.typeset(input, mask, -1, 1f, { s, size -> s.length * size }, ::lineHeight)
            assertTrue(input, layout.fit)
            assertEquals(input.lines(), layout.lines.map { it.text })
            assertFalse(layout.hasTrailingOrphan)
        }
    }

    @Test
    fun genuineComplexTexturedBackgroundRemainsProtected() {
        val w = 360
        val h = 280
        val image = blankImage(w, h, packArgb(255, 245, 245, 245))
        for (y in 0 until h) {
            for (x in 0 until w) {
                if ((x + y) % 6 == 0 || (x - y + 600) % 9 == 0) {
                    image.setPixel(x, y, packArgb(255, 20, 20, 24))
                }
            }
        }
        val box = PixelBox(100, 96, 260, 184)
        val region = makeRegion("complex_lineart", box, listOf(box), TextOrientation.HORIZONTAL, "不应擦除")
        val item = render(image, region, debug = true)
        assertEquals(BackgroundKind.COMPLEX_OR_UNSAFE, item.region.backgroundKind)
        assertTrue(
            item.region.status == RegionStatus.FALLBACK_COMPLEX_BG ||
                item.region.status == RegionStatus.FALLBACK_UNRELIABLE_BUBBLE
        )
        assertNull(item.patchArgb)
        assertTrue(requireNotNull(item.region.diagnostics).boundaryEvidence.isNotBlank())
    }

    @Test
    fun kinsokuOrphanVerticalPunctuationInverseStrokeAndOverflowDiagnostics() {
        // 1. 竖排标点映射辅助
        assertEquals("﹁︵测试︙︶﹂", BubbleTypesetter.mapVerticalPunctuation("「（测试…）」"))

        // 2. 反色描边兜底：纯色气泡 null，高方差渐变非 null 且宽度 >= 2px
        val (solidStroke, solidWidth) = BubbleTypesetter.selectInverseStroke(
            textColor = BubbleTypesetter.DARK_TEXT_COLOR,
            bgColor = packArgb(255, 255, 255, 255),
            backgroundKind = BackgroundKind.SOLID_BUBBLE,
            bgVariance = 12f,
            fontSizePx = 16f
        )
        assertNull(solidStroke)
        assertEquals(0f, solidWidth, 0.001f)

        val (gradStroke, gradWidth) = BubbleTypesetter.selectInverseStroke(
            textColor = BubbleTypesetter.DARK_TEXT_COLOR,
            bgColor = packArgb(255, 190, 215, 240),
            backgroundKind = BackgroundKind.LIGHT_GRADIENT,
            bgVariance = 135f,
            fontSizePx = 16f
        )
        assertNotNull(gradStroke)
        assertTrue(gradWidth >= 2f)

        // 3. 避头尾新增字符（·、{）与防孤字
        val oval = buildOvalMask(0, 0, 74, 62)
        val ts = BubbleTypesetter.typeset(
            translatedText = "阿明·小李说：{今天真的好热啊，快进屋}",
            erodedMask = oval,
            bgColor = packArgb(255, 255, 255, 255),
            density = 1.0f,
            measureWidth = ::measureWidth,
            lineHeight = ::lineHeight
        )
        assertTrue(ts.fit)
        assertEquals(ts.lines.size, ts.perLineAvailableWidthsPx.size)
        for ((i, line) in ts.lines.withIndex()) {
            if (i > 0) assertFalse(line.text.first() in "·，。！？、；：）》」』】}")
            if (i < ts.lines.lastIndex) assertFalse(line.text.last() in "{（《「『【")
        }

        // 4. f33_r5 线索回归：overflow 时诊断明确记录 cropReason、perLineAvailableWidthsPx 与底部差值
        val w = 300
        val h = 300
        val img = blankImage(w, h, packArgb(255, 45, 45, 48))
        drawOval(img, 150, 140, 44, 34, packArgb(255, 0, 0, 0))
        drawOval(img, 150, 140, 40, 30, packArgb(255, 255, 255, 255))
        val ocrBox = PixelBox(122, 122, 178, 196) // 故意让原框底 196 超出气泡内底 170
        fillRect(img, 132, 132, 168, 150, packArgb(255, 16, 16, 16))
        val overflowRegion = makeRegion(
            id = "f33_r5_like",
            sourceBox = ocrBox,
            lineBoxes = listOf(ocrBox),
            orientation = TextOrientation.VERTICAL,
            translatedText = "这是一句非常长无法在小气泡内以最小字号放下的台词译文，必须完整记录原因和逐行宽度。"
        )
        val overflowItem = render(img, overflowRegion, debug = true)
        assertEquals(RegionStatus.FALLBACK_TEXT_OVERFLOW, overflowItem.region.status)
        val diag = requireNotNull(overflowItem.region.diagnostics)
        assertTrue("应记录裁剪原因: ${diag.cropReason}", diag.cropReason.isNotBlank())
        assertTrue("应记录逐行可用宽度: ${diag.perLineAvailableWidthsPx}", diag.perLineAvailableWidthsPx.isNotEmpty())
        assertTrue("应记录最小字号", diag.minFontSizePx > 0f)
        assertTrue("outcomeDetail 应揭示原框底与遮罩底差值: ${diag.outcomeDetail}", diag.outcomeDetail.contains("遮罩底="))
    }

    private fun render(image: ArgbImage, region: TextRegion, debug: Boolean) =
        MangaInPlaceEngine.buildRenderFrameFromArgb(
            image = image,
            meta = FrameCaptureMetadata(
                frameId = 1L,
                timestampMs = 0L,
                captureWidth = image.width,
                captureHeight = image.height,
                contentBoundsInFrame = PixelBox(0, 0, image.width, image.height),
                screenWidth = image.width,
                screenHeight = image.height
            ),
            regions = listOf(region),
            engineLabel = "test",
            displayMode = DisplayMode.MANGA_INPLACE,
            debugEnabled = debug,
            density = 1.0f,
            measureWidth = ::measureWidth,
            lineHeight = ::lineHeight
        ).items.single()

    private fun compositePixel(orig: Int, patch: ArgbImage, pb: PixelBox, x: Int, y: Int): Int {
        if (x !in pb.left until pb.right || y !in pb.top until pb.bottom) return orig
        val p = patch.getPixel(x - pb.left, y - pb.top)
        val a = argbAlpha(p)
        if (a == 0) return orig
        if (a == 255) return p
        val r = (argbRed(orig) * (255 - a) + argbRed(p) * a + 127) / 255
        val g = (argbGreen(orig) * (255 - a) + argbGreen(p) * a + 127) / 255
        val b = (argbBlue(orig) * (255 - a) + argbBlue(p) * a + 127) / 255
        return packArgb(255, r, g, b)
    }

    private fun drawAntiAliasedGlyphBar(
        image: ArgbImage,
        box: PixelBox,
        inkColor: Int,
        bgAt: (Int) -> Int
    ): List<Pair<Int, Int>> {
        val core = mutableListOf<Pair<Int, Int>>()
        var x = box.left + 4
        val top = box.top + 3
        val bottom = box.bottom - 3
        while (x + 12 <= box.right - 2) {
            // 1px 抗锯齿外环
            for (py in (top - 1)..bottom) {
                val bg = bgAt(py)
                val aa = packArgb(
                    255,
                    (argbRed(bg) + argbRed(inkColor)) / 2,
                    (argbGreen(bg) + argbGreen(inkColor)) / 2,
                    (argbBlue(bg) + argbBlue(inkColor)) / 2
                )
                for (px in (x - 1)..(x + 11)) {
                    if (px == x - 1 || px == x + 11 || py == top - 1 || py == bottom) {
                        image.setPixel(px, py, aa)
                    }
                }
            }
            core += fillRect(image, x, top, x + 3, bottom, inkColor)
            core += fillRect(image, x, top, x + 10, top + 3, inkColor)
            core += fillRect(image, x, bottom - 3, x + 10, bottom, inkColor)
            x += 18
        }
        return core
    }

    private fun makeRegion(
        id: String,
        sourceBox: PixelBox,
        lineBoxes: List<PixelBox>,
        orientation: TextOrientation,
        translatedText: String,
        role: RegionRole = RegionRole.DIALOGUE
    ) = TextRegion(
        regionId = id,
        frameId = 1L,
        rawOcrText = "source",
        mergedSourceText = "source",
        translatedText = translatedText,
        sourceBoundsInFrame = sourceBox,
        orientation = orientation,
        role = role,
        sourceLineBoxesInFrame = lineBoxes
    )

    private fun blankImage(w: Int, h: Int, fill: Int) = ArgbImage(w, h, IntArray(w * h) { fill })

    private fun fillRect(image: ArgbImage, l: Int, t: Int, r: Int, b: Int, color: Int): List<Pair<Int, Int>> {
        val out = mutableListOf<Pair<Int, Int>>()
        for (y in t.coerceAtLeast(0) until b.coerceAtMost(image.height)) {
            for (x in l.coerceAtLeast(0) until r.coerceAtMost(image.width)) {
                image.setPixel(x, y, color)
                out.add(x to y)
            }
        }
        return out
    }

    private fun drawOval(image: ArgbImage, cx: Int, cy: Int, rx: Int, ry: Int, color: Int) {
        for (y in (cy - ry).coerceAtLeast(0)..(cy + ry).coerceAtMost(image.height - 1)) {
            for (x in (cx - rx).coerceAtLeast(0)..(cx + rx).coerceAtMost(image.width - 1)) {
                if (isInsideEllipse(x, y, cx, cy, rx, ry)) image.setPixel(x, y, color)
            }
        }
    }

    private fun isInsideEllipse(x: Int, y: Int, cx: Int, cy: Int, rx: Int, ry: Int): Boolean {
        val dx = (x - cx).toDouble() / rx
        val dy = (y - cy).toDouble() / ry
        return dx * dx + dy * dy <= 1.0
    }

    private fun buildOvalMask(originX: Int, originY: Int, rx: Int, ry: Int): Mask2D {
        val w = rx * 2 + 1
        val h = ry * 2 + 1
        val alpha = ByteArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            if (isInsideEllipse(x, y, rx, ry, rx, ry)) alpha[y * w + x] = 0xFF.toByte()
        }
        return Mask2D(originX, originY, w, h, alpha)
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
