package com.screentrans.app.inpaint

import com.screentrans.app.model.*
import com.screentrans.app.ocr.TextOrientation
import kotlin.math.ceil
import kotlin.math.floor
import org.junit.Assert.*
import org.junit.Test

class ContourAndSourceCoverageTest {
    private val black = 0xff101010.toInt()
    private fun image(w: Int, h: Int, color: Int) = ArgbImage(w, h, IntArray(w * h) { color })

    private fun fill(image: ArgbImage, box: PixelBox, color: Int) {
        for (y in box.top until box.bottom) {
            image.pixels.fill(color, y * image.width + box.left, y * image.width + box.right)
        }
    }

    private fun render(image: ArgbImage, region: TextRegion) =
        MangaInPlaceEngine.buildRenderFrameFromArgb(
            image, FrameCaptureMetadata(1, 0, image.width, image.height, PixelBox(0, 0, image.width, image.height)),
            listOf(region), "test", DisplayMode.MANGA_INPLACE, false, 2.75f,
            { s, size -> s.length * size }, { ceil(it * 1.25f) }
        ).items.single()

    @Test fun measuredPunctuationOverhangAndStrokeReflowInsideEveryScanline() {
        val mask = Mask2D(17, 37, 94, 148, ByteArray(94 * 148) { i ->
            val x = i % 94
            val y = i / 94
            if (x < 25 && y >= 134 || x >= 72 && y < 10) 0 else -1
        })
        fun layout(extra: Float) = BubbleTypesetter.typeset(
            "你不明\n白吗？", mask, -1, 2.75f, { s, size -> s.length * size },
            preferVertical = true, reserveStroke = true,
            measureInk = { s, font, vertical ->
                if (!vertical) BubbleTypesetter.InkBounds(0f, -font, s.length * font, font * 0.25f)
                else BubbleTypesetter.InkBounds(-font / 2, -font * 0.6f, font / 2,
                    font * 0.6f + if (s == "？") extra else 0f)
            }
        )
        val result = layout(10f)
        assertTrue(result.reason, result.fit)
        assertTrue(result.toString(), result.lines.all { it.isVertical })
        assertTrue(result.fontSizePx < layout(0f).fontSizePx)
        val font = result.fontSizePx
        val pad = maxOf(1f, font * 0.07f) + 1f
        for (line in result.lines) {
            val left = floor(line.xInFrame - pad).toInt()
            val right = ceil(line.xInFrame + font + pad).toInt()
            val top = floor(line.topInFrame + line.charStepInFrame / 2 - font * 0.6f - pad).toInt()
            val bottom = ceil(line.bottomInFrame - line.charStepInFrame / 2 + font * 0.6f +
                (if (line.text.endsWith("？")) 10f else 0f) + pad).toInt()
            for (y in top until bottom) for (x in left until right) assertTrue(mask.isInside(x, y))
        }
    }

    @Test fun impossibleMeasuredBoundsRejectTheEntireLayout() {
        val mask = Mask2D(0, 0, 88, 180, ByteArray(88 * 180) { -1 })
        val result = BubbleTypesetter.typeset("我是这么想的", mask, -1, 2.75f, { s, p -> s.length * p },
            preferVertical = true, measureInk = { _, _, _ -> BubbleTypesetter.InkBounds(-100f, -100f, 100f, 100f) })
        assertFalse(result.fit)
        assertTrue(result.lines.isEmpty())
        assertNull(result.typesetBoundsInFrame)
    }

    @Test fun unstainedWhiteSpaceBeyondAnOpenColumnCannotPullItsLastGlyphOutside() {
        val img = image(260, 390, black)
        val source = PixelBox(105, 123, 167, 274)
        fill(img, PixelBox(76, 0, 193, 354), -1)
        for (x in listOf(110, 145)) for (y in 134..250 step 26) {
            fill(img, PixelBox(x, y, x + 12, y + 12), black)
        }
        for (text in listOf("你不明白吗？", "我是这么想的")) {
            val region = TextRegion("open", 1, "らないの?", "らないの?", text,
                sourceBoundsInFrame = source, orientation = TextOrientation.VERTICAL)
            val item = render(img, region)
            assertEquals(item.region.fallbackReason, RegionStatus.TYPESET_READY, item.region.status)
            assertTrue(item.lines.all { it.isVertical })
            val drawn = requireNotNull(item.region.typesetBoundsInFrame)
            assertTrue(drawn.toString(), drawn.top >= source.top && drawn.bottom <= source.bottom)
        }
    }

    @Test fun anOpaquePatchOverOnlyExtractedInkCannotHideMissingInnerHalfColumns() {
        val img = image(120, 180, -1)
        val right = PixelBox(49, 17, 89, 149)
        val left = PixelBox(22, 18, 62, 148)
        val region = TextRegion("r14", 1, "ポクは対", "ポクは対蹄めない!", "我不会退缩！",
            sourceBoundsInFrame = right.union(left), orientation = TextOrientation.VERTICAL,
            sourceLineBoxesInFrame = listOf(right, left))
        for (x in listOf(32, 59)) for (y in 30..130 step 25) {
            fill(img, PixelBox(x, y, x + 19, y + 12), black)
        }
        val safe = Mask2D(0, 0, 120, 180, ByteArray(120 * 180) { -1 })
        val panel = BubbleAnalysis(BackgroundKind.SOLID_BUBBLE, safe.bounds, safe, safe, -1, false, "ok")
        val grouped = panel.copy(panels = listOf(panel, panel))
        val cut = Mask2D(0, 0, 120, 180, ByteArray(120 * 180) { if (it % 120 in 47..63) 0 else -1 })
        val patch = InpaintPatchResult(safe.bounds, ArgbImage(120, 180,
            IntArray(120 * 180) { if (cut.alpha[it].toInt() == 0) 0 else -1 }), -1)
        assertTrue(patch.coversGlyphs(cut))
        assertFalse(patch.coversSourceLines(img, grouped, region))
        assertFalse(patch.copy(patchImage = img).coversSourceLines(img, grouped, region))
        assertFalse(patch.coversSourceLines(img, panel, region))
        assertFalse(BubbleMaskDetector.coversSourceInk(img, right, panel) { x, y -> cut.isInside(x, y) })
        val complete = patch.copy(patchImage = image(120, 180, -1))
        assertTrue(complete.coversSourceLines(img, grouped, region))
        // 远处网点令大 ROI 触发复杂背景回退，整组紧致 ROI 内仍是同一片干净白底。
        for (y in 3 until 177) for (x in 106 until 113) {
            if ((x + y) % 2 == 0) img.setPixel(x, y, black)
        }
        val item = render(img, region)
        assertEquals(item.region.fallbackReason, RegionStatus.TYPESET_READY, item.region.status)
        val reason = requireNotNull(item.region.diagnostics).cropReason
        assertTrue(reason, reason.contains("joint_line_roi"))
        assertEquals(2, item.lines.size)
        assertTrue(item.lines.all { it.isVertical })
        val mask = requireNotNull(item.region.glyphMask)
        for (y in 17 until 149) for (x in 22 until 89) {
            if (img.getPixel(x, y) == black) assertEquals(255, mask.alphaAt(x, y))
        }
    }

    @Test fun distantScreentoneDoesNotBlockIsolatedWhiteDialogueOrLoseProtection() {
        val img = image(180, 230, -1)
        val source = PixelBox(72, 40, 106, 188)
        val region = TextRegion("solo", 1, "そうです", "そうです", "是这样",
            sourceBoundsInFrame = source, orientation = TextOrientation.VERTICAL)
        for (y in 52..165 step 34) fill(img, PixelBox(78, y, 98, y + 15), black)
        for (y in 8..218) for (x in 120..136) {
            if ((x + y) % 2 == 0) img.setPixel(x, y, black)
        }
        val item = render(img, region)
        assertEquals(item.region.fallbackReason, RegionStatus.TYPESET_READY, item.region.status)
        val reason = requireNotNull(item.region.diagnostics).cropReason
        assertTrue(reason, reason.contains("local_solid_roi"))
        assertTrue(item.patchScreenBox!!.right <= 120)
        assertTrue(item.region.typesetBoundsInFrame!!.right <= 120)
        assertNull(BubbleMaskDetector.detect(img, region.copy(role = RegionRole.SFX_OR_DISPLAY)).erodedMask)
        assertNull(BubbleMaskDetector.detect(img, region, otherRegionBoxes = listOf(source.expand(1, 1))).erodedMask)
        for (y in 0 until img.height) for (x in 60..118) {
            if ((x + y) % 2 == 0) img.setPixel(x, y, black)
        }
        assertNull(BubbleMaskDetector.detect(img, region).erodedMask)
    }

    @Test fun missingHalfALineOnGradientWithdrawsBothPatchAndTranslation() {
        val img = image(260, 240, black)
        for (y in 36 until 204) {
            val v = 212 + (y - 36) / 4
            fill(img, PixelBox(50, y, 210, y + 1), packArgb(255, v, v, v))
        }
        val top = PixelBox(80, 80, 180, 108)
        val bottom = PixelBox(80, 132, 180, 160)
        for (y in listOf(88, 140)) for (x in listOf(90, 145)) {
            fill(img, PixelBox(x, y, x + 20, y + 12), black)
        }
        val region = TextRegion("partial", 1, "原文", "原文", "我不会退缩！",
            sourceBoundsInFrame = top.union(bottom), sourceLineBoxesInFrame = listOf(top, bottom))
        val control = render(img, region)
        assertEquals(RegionStatus.TYPESET_READY, control.region.status)
        assertEquals(BackgroundKind.LIGHT_GRADIENT, control.region.backgroundKind)
        // 弱前景没有连接强种子，提取器会丢弃它。同一行仍有另一笔，原有每行四像素检查会通过。
        val weak = Mask2D(145, 140, 20, 12, ByteArray(20 * 12) { 80 })
        val rejected = render(img, region.copy(detectorGlyphMask = weak))
        assertEquals("inpaint_uncovered_source_ink", rejected.region.diagnostics?.protectionReason)
        assertNull(rejected.patchArgb)
        assertNull(rejected.screenTypesetBox)
        assertTrue(rejected.lines.isEmpty())
    }

    @Test fun darkLeakingGradientIsRejectedButClosedNarrationAndKoreanEffectsKeepTheirPolarity() {
        val box = PixelBox(85, 80, 137, 100)
        val region = TextRegion("nc", 1, "nc", "nc", "嗤", sourceBoundsInFrame = box)
        val noisy = image(220, 180, black)
        for (y in 0 until noisy.height) for (x in 0 until noisy.width) {
            val v = ((x - 136) * 4).coerceIn(4, 66)
            noisy.setPixel(x, y, packArgb(255, v, v, v))
        }
        fill(noisy, PixelBox(94, 85, 114, 95), -1)
        val bad = BubbleMaskDetector.detect(noisy, region)
        assertEquals(bad.boundaryEvidence, "complex_bg:dark_open_high_variance", bad.reason)
        assertTrue(bad.bgLuminance < 45 && bad.bgVariance > 200)
        assertNull(render(noisy, region).patchArgb)
        for (bg in listOf(-1, 0xffe0e0e0.toInt(), 0xffbbddff.toInt(), black)) {
            val img = image(220, 180, 0xff777777.toInt())
            fill(img, PixelBox(55, 44, 167, 136), bg)
            fill(img, PixelBox(94, 85, 114, 95), if (bg == black) -1 else black)
            for ((source, role) in listOf("しかしー" to RegionRole.DIALOGUE, "두근" to RegionRole.SFX_OR_DISPLAY)) {
                val item = render(img, region.copy(rawOcrText = source, mergedSourceText = source, role = role,
                    translatedText = if (role == RegionRole.DIALOGUE) "但是" else "扑通"))
                assertEquals(item.region.fallbackReason, RegionStatus.TYPESET_READY, item.region.status)
                assertEquals(if (bg == black) -1 else BubbleTypesetter.DARK_TEXT_COLOR, item.textColor)
                assertNotNull(item.patchArgb)
            }
        }
    }
}
