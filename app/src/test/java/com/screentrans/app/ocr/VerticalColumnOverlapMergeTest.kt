package com.screentrans.app.ocr

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.OcrBlockInfo
import com.screentrans.app.model.OcrLineInfo
import com.screentrans.app.model.PixelBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VerticalColumnOverlapMergeTest {
    private fun group(blocks: List<OcrBlockInfo>, image: ArgbImage? = null) =
        TextBlockMerger.groupStructuredBlocks(blocks, 3L, 1080, 2404, image = image)

    private fun raw(blocks: List<OcrBlockInfo>, image: ArgbImage? = null) =
        TextBlockMerger.mergeBoxes(blocks.map { OcrRawItem(it.id, it.text, it.box) }, 1080, 2404, image = image)

    private fun assertOneBubble(vararg columns: OcrBlockInfo) {
        val input = columns.reversed()
        val boxes = columns.map { it.box }
        val texts = columns.map { it.text }
        val regions = group(input)
        assertEquals("columns=$boxes", 1, regions.size)
        val region = regions.single()
        assertEquals(TextOrientation.VERTICAL, region.orientation)
        assertEquals(boxes, region.columnBoxesInOrder)
        assertEquals(boxes, region.sourceLineBoxesInFrame)
        assertEquals(boxes.reduce(PixelBox::union), region.sourceBoundsInFrame)
        assertEquals(texts, region.columnTextsInOrder)
        assertEquals(texts.joinToString(""), region.mergedSourceText)

        val merged = raw(input).single()
        assertEquals(TextOrientation.VERTICAL, merged.orientation)
        assertEquals(columns.map { it.id }, merged.sourceIds)
        assertEquals(columns.size, merged.lineCount)
        assertEquals(region.mergedSourceText, merged.text)
    }

    @Test fun muMuUnequalWidthsMergeInReadingOrder() = assertOneBubble(
        OcrBlockInfo(1, "ぐっ…コイツ攻撃が", PixelBox(864, 1162, 930, 1315)),
        OcrBlockInfo(2, "効かない…！", PixelBox(838, 1165, 880, 1307))
    )

    @Test fun muMuUnevenBottomsMergeInReadingOrder() = assertOneBubble(
        OcrBlockInfo(1, "お前だけでも", PixelBox(238, 1162, 277, 1317)),
        OcrBlockInfo(2, "逃げろ！", PixelBox(215, 1165, 249, 1272))
    )

    @Test fun muMuEqualWidthsMergeInReadingOrder() = assertOneBubble(
        OcrBlockInfo(1, "ボクは絶対", PixelBox(419, 1417, 459, 1549)),
        OcrBlockInfo(2, "諦めない！", PixelBox(392, 1419, 432, 1549))
    )

    // MuMu 只记录了跳过中列后的外框和孤立中列，按相邻列宽还原左右两列。
    @Test fun muMuTallMiddleColumnStaysBetweenOuterColumns() = assertOneBubble(
        OcrBlockInfo(1, "倒れた仲間や", PixelBox(730, 1405, 772, 1569)),
        OcrBlockInfo(2, "帰りを待つ人達の", PixelBox(704, 1404, 745, 1599)),
        OcrBlockInfo(3, "為にも…", PixelBox(680, 1405, 720, 1510))
    )

    private val shortMiddleColumns = arrayOf(
        OcrBlockInfo(1, "これでも", PixelBox(388, 1950, 429, 2062)),
        OcrBlockInfo(2, "諦めずに", PixelBox(364, 1949, 403, 2062)),
        OcrBlockInfo(3, "いられるかな？", PixelBox(340, 1950, 380, 2117))
    )

    @Test fun muMuShortMiddleColumnStaysBetweenOuterColumns() = assertOneBubble(*shortMiddleColumns)

    @Test fun muMuMisreadMiddleColumnJoinsEvenWithoutCjkCharacters() {
        val texts = listOf("れでt", "S[", "5れなo")
        val input = shortMiddleColumns.mapIndexed { index, block -> block.copy(text = texts[index]) }.reversed()
        val region = group(input).single()
        assertEquals(texts, region.columnTextsInOrder)
        assertEquals(shortMiddleColumns.map { it.box }, region.columnBoxesInOrder)
        assertEquals(listOf(1, 2, 3), raw(input).single().sourceIds)
    }

    @Test fun clippedPairKeepsBothFragmentsAtFrameBottom() {
        // 截断图只记录了左列坐标，按截图还原右列，模拟检测框越过画面底边。
        val image = ArgbImage(1080, 1263, IntArray(1080 * 1263) { -1 })
        val blocks = listOf(
            OcrBlockInfo(1, "お前", PixelBox(229, 1195, 268, 1266)),
            OcrBlockInfo(2, "逃げ", PixelBox(204, 1198, 242, 1262))
        )
        val region = TextBlockMerger.groupStructuredBlocks(
            blocks, 300L, image.width, image.height, image = image
        ).single()
        assertEquals(listOf("お前", "逃げ"), region.columnTextsInOrder)
        assertEquals(PixelBox(204, 1195, 268, 1263), region.sourceBoundsInFrame)
    }

    @Test fun fullColumnsAcceptExactly55PercentButNoMore() {
        val right = OcrBlockInfo(1, "右列", PixelBox(100, 20, 140, 160))
        val left = OcrBlockInfo(2, "左列", PixelBox(82, 20, 122, 160))
        assertOneBubble(right, left)
        // 加宽右列，中心仍然分离，但重叠增加到 23/40。
        val tooClose = listOf(right.copy(box = PixelBox(99, 20, 145, 160)), left)
        assertEquals(2, group(tooClose).size)
        assertEquals(2, raw(tooClose).size)
    }

    @Test fun shortSideColumnAcceptsExactly45PercentInSeparateOrSharedBlocks() {
        val right = OcrBlockInfo(1, "v….", PixelBox(100, 20, 140, 60))
        val left = OcrBlockInfo(2, "コイツ攻撃が", PixelBox(78, 20, 118, 160))
        assertOneBubble(right, left)
        val block = OcrBlockInfo(1, left.text + right.text, left.box.union(right.box),
            lines = listOf(OcrLineInfo(left.text, left.box), OcrLineInfo(right.text, right.box)))
        assertEquals(listOf(right.box, left.box), group(listOf(block)).single().columnBoxesInOrder)
        val tooClose = listOf(right, left.copy(box = PixelBox(79, 20, 119, 160)))
        assertEquals(2, group(tooClose).size)
        assertEquals(2, raw(tooClose).size)
    }

    @Test fun overlappingColumnsRespectContinuousBorderButIgnoreSeparateGlyphStrokes() {
        val blocks = listOf(
            OcrBlockInfo(1, "右の列", PixelBox(100, 20, 140, 120)),
            OcrBlockInfo(2, "左の列", PixelBox(74, 20, 114, 120))
        )
        val image = ArgbImage(180, 140, IntArray(180 * 140) { -1 })
        val black = 0xff101010.toInt()
        for (y in 20 until 120) {
            if ((y - 20) % 50 < 40) image.setPixel(98, y, black)
        }
        assertEquals(1, group(blocks, image).size)
        assertEquals(1, raw(blocks, image).size)
        for (y in 10 until 130) image.setPixel(107, y, black)
        assertEquals(blocks.map { it.text }, group(blocks, image).map { it.mergedSourceText })
        assertEquals(blocks.map { it.text }, raw(blocks, image).map { it.text })
    }

    @Test fun nearCoincidentDuplicateIsNeverAppendedAsAnotherColumn() {
        val first = OcrBlockInfo(1, "逃げろ！", PixelBox(100, 20, 140, 160), confidence = 0.96f)
        val duplicate = OcrBlockInfo(2, first.text, PixelBox(102, 21, 142, 159), confidence = 0.72f)
        val blocks = listOf(duplicate, first)
        val region = group(blocks).single()
        assertEquals(listOf(first.box), region.columnBoxesInOrder)
        assertEquals(first.text, region.mergedSourceText)
        assertTrue(region.diagnostics!!.mergeDecisionNote.contains("dedup_overlap_dropped"))
        assertEquals(2, raw(blocks).size)
    }
}
