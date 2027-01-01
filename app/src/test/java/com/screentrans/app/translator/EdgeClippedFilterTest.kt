package com.screentrans.app.translator

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.RegionRole
import com.screentrans.app.model.RegionStatus
import com.screentrans.app.model.TextRegion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EdgeClippedFilterTest {
    private val width = 320
    private val height = 480
    private val meta = FrameCaptureMetadata(7L, 0L, width, height, PixelBox(0, 0, width, height))
    private val white = -1
    private val black = 0xff101010.toInt()
    private val pixels = IntArray(width * height) { 0xff787878.toInt() }
    private val image get() = ArgbImage(width, height, pixels)

    private fun paint(box: PixelBox, color: Int) {
        for (y in box.top until box.bottom) {
            pixels.fill(color, y * width + box.left, y * width + box.right)
        }
    }

    private fun region(id: String, text: String, box: PixelBox) = TextRegion(
        regionId = id, frameId = meta.frameId, rawOcrText = text, mergedSourceText = text,
        sourceBoundsInFrame = box
    )

    private val body = region("body", "待って！", PixelBox(20, 392, 130, 440))
    private val bottom = region("bottom", "お前だけでも逃げろ！", PixelBox(170, 430, 300, 474))

    private fun drawBottomBubbles() {
        paint(PixelBox(4, 370, 146, 462), black)
        paint(PixelBox(7, 373, 143, 459), white)
        paint(PixelBox(155, 408, 315, height), black)
        paint(PixelBox(158, 411, 312, height), white)
        paint(PixelBox(185, 440, 189, 474), black)
    }

    @Test
    fun openWhiteBottomSkipsOnlyClippedBubbleAndLeavesVisionCropUnchanged() {
        drawBottomBubbles()
        // 两框在纵向上重叠，若把右框当作隐私遮挡，左框的视觉阅读区会直接失效。
        val baseline = TranslationContentFilter.filterRegionsForTranslation(listOf(body), meta, image = image)
        val result = TranslationContentFilter.filterRegionsForTranslation(listOf(bottom, body), meta, image = image)
        assertEquals(listOf(body), result.translatableRegions)
        assertEquals(listOf("body"), result.translationItems().map { it.regionId })
        assertEquals(requireNotNull(baseline.visionReadingBoundsInFrame), result.visionReadingBoundsInFrame)
        val entry = result.filteredEntries.single()
        assertEquals(ContentFilterCategory.EDGE_CLIPPED_INCOMPLETE, entry.category)
        assertEquals("edge_clipped_incomplete", entry.region.diagnostics?.filterCategory)
        assertEquals("视口边缘未显示完整，暂不翻译", entry.region.fallbackReason)
        assertEquals(RegionStatus.FILTERED_NON_BODY, entry.region.status)
        assertFalse(TranslationContentFilter.shouldEraseRegion(entry.region))
        assertFalse(TranslationContentFilter.isCountableTranslatedSuccess(entry.region))
        assertEquals(listOf(entry.region, body), result.allRegionsForDisplay)
    }

    @Test
    fun inkAtMappedTopCutsEvenTheOnlyNarration() {
        val scaled = meta.copy(
            contentBoundsInFrame = PixelBox(20, 20, 300, 460),
            screenWidth = 560, screenHeight = 880, safeScreenBounds = PixelBox(0, 40, 560, 840)
        )
        val top = region("top", "魔物の脅威は日に日に増していた", PixelBox(60, 40, 260, 78))
            .copy(role = RegionRole.NARRATION)
        paint(PixelBox(40, 40, 280, 100), white)
        paint(PixelBox(71, 40, 75, 64), black)
        val result = TranslationContentFilter.filterRegionsForTranslation(listOf(top), scaled, image = image)
        assertEquals(PixelBox(20, 40, 300, 440), result.effectiveReadingBoundsInFrame)
        assertEquals(ContentFilterCategory.EDGE_CLIPPED_INCOMPLETE, result.filteredEntries.single().category)
        assertTrue(result.translationItems().isEmpty())
    }

    @Test
    fun closingOutlineBetweenTextAndBottomTakesPriorityOverDarkRim() {
        drawBottomBubbles()
        paint(PixelBox(155, 477, 315, 479), black)
        val result = TranslationContentFilter.filterRegionsForTranslation(listOf(bottom, body), meta, image = image)
        assertEquals(listOf(bottom, body), result.translatableRegions)
        assertTrue(result.filteredEntries.isEmpty())
    }

    @Test
    fun onePixelBottomGapWithPartialStrokeIsNotAClosingOutline() {
        val h = 1263
        val full = FrameCaptureMetadata(7L, 0L, width, h, PixelBox(0, 0, width, h))
        val clipped = region("bottom", "逃げ", PixelBox(204, 1198, 242, 1262))
        val frame = ArgbImage(width, h, IntArray(width * h) { white })
        // 最后一行的字横穿过中央采样带，却没有横贯气泡的闭合线。
        for (x in 214 until 232) frame.setPixel(x, h - 1, black)
        val result = TranslationContentFilter.filterRegionsForTranslation(listOf(body, clipped), full, image = frame)
        assertEquals(listOf(body), result.translatableRegions)
        assertEquals(ContentFilterCategory.EDGE_CLIPPED_INCOMPLETE, result.filteredEntries.single().category)
    }

    @Test
    fun twoPixelGapWithFullWidthShadingAndContinuousInkBlocksF6R10() {
        val w = 1080
        val h = 1263
        val full = FrameCaptureMetadata(6L, 0L, w, h, PixelBox(0, 0, w, h))
        val clipped = region("f6_r10", "拉逃げ", PixelBox(204, 1198, 263, 1261)).copy(frameId = 6L)
        val frame = ArgbImage(w, h, IntArray(w * h) { white })
        fun gray(value: Int) = 0xff000000.toInt() or (value * 0x010101)
        for ((y, value) in listOf(1262 to 110, 1261 to 145, 1260 to 200)) {
            for (x in 0 until w) frame.setPixel(x, y, gray(value))
        }
        // MuMu's frame-wide dark rows still contain local strokes from inside the OCR box to the rim.
        for (y in 1255 until h) {
            for (x in 217..221) frame.setPixel(x, y, gray(35))
            for (x in 245..248) frame.setPixel(x, y, gray(45))
        }
        val result = TranslationContentFilter.filterRegionsForTranslation(listOf(clipped, body), full, image = frame)
        assertEquals(listOf(body), result.translatableRegions)
        assertEquals(listOf("body"), result.translationItems().map { it.regionId })
        assertEquals(ContentFilterCategory.EDGE_CLIPPED_INCOMPLETE, result.filteredEntries.single().category)
        val alone = TranslationContentFilter.filterRegionsForTranslation(listOf(clipped), full, image = frame)
        assertTrue(alone.translationItems().isEmpty())
    }

    @Test
    fun curvedLocalOutlineKeepsCompleteBubbleWithTwoPixelBottomGap() {
        val clipped = region("end", "次の日", PixelBox(204, 416, 263, height - 2))
        // The same near-edge region has an interior margin, a curved outline wider than
        // the OCR box and pixels outside the outline wherever it curves inwards.
        for (x in 195 until 272) {
            val outlineY = if (x < 215 || x >= 252) height - 2 else height - 1
            paint(PixelBox(x, 405, x + 1, outlineY), white)
            paint(PixelBox(x, outlineY, x + 1, outlineY + 1), black)
        }
        val result = TranslationContentFilter.filterRegionsForTranslation(listOf(body, clipped), meta, image = image)
        assertEquals(listOf(body, clipped), result.translatableRegions)
        assertTrue(result.filteredEntries.isEmpty())
    }

    @Test
    fun tinyTopAndBottomGapsAreWeakEvidenceEvenWithUnevenOrMissingPixels() {
        for (gap in 1..3) {
            val top = region("top", "逃げ", PixelBox(40, gap, 78, gap + 64))
            val end = region("end", "次の", PixelBox(204, height - gap - 64, 242, height - gap))
            for (frame in listOf(image, null)) {
                val result = TranslationContentFilter.filterRegionsForTranslation(listOf(top, body, end), meta, image = frame)
                assertEquals("gap=$gap", listOf(body), result.translatableRegions)
                assertEquals(List(2) { ContentFilterCategory.EDGE_CLIPPED_INCOMPLETE }, result.filteredEntries.map { it.category })
                val alone = TranslationContentFilter.filterRegionsForTranslation(listOf(top, end), meta, image = frame)
                assertEquals(listOf(top, end), alone.translatableRegions)
            }
        }
    }

    @Test
    fun clearOutlinesInOneToThreePixelGapsKeepCompleteBubbles() {
        for (gap in 1..3) {
            val top = region("top", "逃げろ", PixelBox(40, gap, 78, gap + 64))
            val end = region("end", "次の日", PixelBox(204, height - gap - 64, 242, height - gap))
            paint(PixelBox(20, 0, 98, 90), black)
            paint(PixelBox(22, 1, 96, 88), white)
            paint(PixelBox(184, height - 90, 262, height), black)
            paint(PixelBox(186, height - 88, 260, height - 1), white)
            val all = listOf(top, body, end)
            val result = TranslationContentFilter.filterRegionsForTranslation(all, meta, image = image)
            assertEquals("gap=$gap", all, result.translatableRegions)
            assertTrue(result.filteredEntries.isEmpty())
        }
    }

    @Test
    fun onlyWeakEdgeEvidenceDoesNotEmptyAPageOrCountPageNumbersAsBody() {
        drawBottomBubbles()
        val page = region("page", "12/36", PixelBox(245, 383, 305, 403))
        val top = region("top", "次の日", PixelBox(70, 0, 156, 34))
        paint(PixelBox(55, 0, 174, 64), white)
        for (candidates in listOf(listOf(bottom), listOf(page, bottom), listOf(top, bottom))) {
            val result = TranslationContentFilter.filterRegionsForTranslation(candidates, meta, image = image)
            assertEquals(candidates.filterNot { it == page }, result.translatableRegions)
        }
        // 两个不相邻的散点不能把弱证据升级为确凿断笔。
        pixels[78] = black
        pixels[131] = black
        val single = TranslationContentFilter.filterRegionsForTranslation(listOf(top), meta, image = image)
        assertEquals(listOf(top), single.translatableRegions)
    }

    @Test
    fun inkAtBottomOfDarkBubbleIsConclusiveEvenOffline() {
        val cut = bottom.copy(sourceBoundsInFrame = bottom.sourceBoundsInFrame.copy(bottom = height))
        paint(PixelBox(155, 408, 315, height), black)
        paint(PixelBox(282, 457, 286, height), white)
        val result = TranslationContentFilter.filterRegionsForTranslation(
            listOf(cut), meta, isOnlineTarget = false, image = image
        )
        assertEquals(ContentFilterCategory.EDGE_CLIPPED_INCOMPLETE, result.filteredEntries.single().category)
    }

    @Test
    fun toleranceUsesColumnWidthAndDoesNotTreatGrayArtworkAsAnOpenBubble() {
        fun vertical(end: Int) = region("bottom", "ぐっ…コイツ攻撃が効かない…！", PixelBox(190, 398, 255, end))
            .copy(columnBoxesInOrder = listOf(PixelBox(190, 398, 210, end), PixelBox(235, 398, 255, end)))
        fun kept(candidate: TextRegion) = TranslationContentFilter.filterRegionsForTranslation(
            listOf(body, candidate), meta, image = image
        ).translatableIds
        assertEquals(setOf("body", "bottom"), kept(vertical(473)))
        paint(PixelBox(155, 385, 315, height), black)
        assertEquals(setOf("body"), kept(vertical(473)))
        assertEquals(setOf("body", "bottom"), kept(vertical(472)))
    }

    @Test
    fun withoutPixelsOnlyActualEdgeContactAndTinyFragmentsAreSuspect() {
        val touch = region("touch", "逃げろ！", PixelBox(170, 430, 300, height))
        val tiny = region("tiny", "九、", PixelBox(44, 99, 52, 107))
        val large = region("large", "九、", PixelBox(30, 180, 80, 230))
        val result = TranslationContentFilter.filterRegionsForTranslation(listOf(touch, tiny, large, bottom), meta)
        assertEquals(listOf(large, bottom), result.translatableRegions)
        assertEquals(
            listOf(ContentFilterCategory.EDGE_CLIPPED_INCOMPLETE, ContentFilterCategory.WATERMARK_OR_CHROME_NOISE),
            result.filteredEntries.map { it.category }
        )
        assertEquals(listOf(touch), TranslationContentFilter.filterRegionsForTranslation(listOf(touch), meta).translatableRegions)
    }

    @Test
    fun onlyPrivacySensitiveRegionsInterruptVisionBetweenTwoBodyLines() {
        val first = region("first", "Wait!", PixelBox(60, 60, 180, 94))
        val page = region("page", "12/36", PixelBox(80, 190, 140, 213))
        val mark = region("mark", "jmcomic", PixelBox(40, 251, 142, 282))
        val url = region("url", "https://example.org", PixelBox(60, 295, 280, 326))
        fun crop(vararg items: TextRegion) =
            TranslationContentFilter.filterRegionsForTranslation(items.toList(), meta).visionReadingBoundsInFrame
        assertEquals(requireNotNull(crop(first, body)), crop(first, page, mark, body))
        assertNull(crop(first, page, mark, url, body))
    }

    @Test
    fun isolatedStrokeNextToSoundEffectIsNoiseButMeaningfulShortTextSurvives() {
        pixels.fill(white)
        val sfx = region("sfx", "ヤッ", PixelBox(64, 180, 176, 280))
        val stroke = region("stroke", "九、", PixelBox(182, 224, 212, 257))
        for (i in 0..24) pixels[(227 + i) * width + 185 + i / 2] = black
        for (text in listOf("九、", "一、", "口.", "十、", "３，")) {
            val fragment = stroke.copy(rawOcrText = text, mergedSourceText = text)
            val result = TranslationContentFilter.filterRegionsForTranslation(listOf(sfx, fragment), meta, image = image)
            assertEquals(listOf(sfx), result.translatableRegions)
            assertEquals(ContentFilterCategory.WATERMARK_OR_CHROME_NOISE, result.filteredEntries.single().category)
            assertTrue(TranslationContentFilter.classifyTextOnly(text).keepForTranslation)
        }
        for (text in listOf("두근", "갸웃?", "ヤッ", "ドッ", "哈哈", "啊？", "走！", "九人、")) {
            val candidate = region("short", text, stroke.sourceBoundsInFrame)
            assertEquals(text, ContentFilterCategory.KEEP,
                TranslationContentFilter.classifyRegion(candidate, meta, image = image).category)
        }
    }

    @Test
    fun closedBubbleProtectsSingleCharactersIncludingAmbiguousStrokes() {
        paint(PixelBox(40, 130, 244, 295), black)
        paint(PixelBox(43, 133, 241, 292), white)
        paint(PixelBox(131, 201, 135, 229), black)
        for (text in listOf("嗯！", "好", "啊？", "走！", "九、", "1.")) {
            val candidate = region("single", text, PixelBox(124, 200, 160, 232))
            val result = TranslationContentFilter.filterRegionsForTranslation(listOf(candidate), meta, image = image)
            assertEquals(text, listOf(candidate), result.translatableRegions)
        }
    }
}
