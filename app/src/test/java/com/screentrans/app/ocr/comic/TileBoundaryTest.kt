package com.screentrans.app.ocr.comic

import com.screentrans.app.model.OcrBlockInfo
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.RegionRole
import com.screentrans.app.ocr.TextBlockMerger
import com.screentrans.app.translator.TranslationContentFilter
import org.junit.Assert.*
import org.junit.Test

class TileBoundaryTest {
    private val top = PixelBox(0, 0, 900, 1100)
    private val bottom = PixelBox(0, 880, 900, 1980)
    private val full = PixelBox(620, 760, 656, 980)
    private val part = PixelBox(621, 881, 657, 980)
    private fun PixelBox.transpose() = PixelBox(top, left, bottom, right)

    @Test fun croppedTailOrHeadInTheOtherTileIsTheSameLine() {
        assertTrue(isClippedTileFragment(part, bottom, full, top))
        assertTrue(isClippedTileFragment(part.transpose(), bottom.transpose(), full.transpose(), top.transpose()))
        val long = PixelBox(72, 960, 104, 1150)
        assertTrue(isClippedTileFragment(long.copy(bottom = 1099), top, long, bottom))
        assertFalse(isClippedTileFragment(full, top, part, bottom))
    }

    @Test fun nearButDifferentColumnsPartialOverlapsAndNotesSurvive() {
        assertFalse(isClippedTileFragment(part, top, full, top))
        assertFalse(isClippedTileFragment(part.copy(top = 908), bottom, full, top))
        assertFalse(isClippedTileFragment(part.copy(left = 643, right = 679), bottom, full, top))
        assertFalse(isClippedTileFragment(part.copy(bottom = 929), bottom, full, top))
        assertFalse(isClippedTileFragment(part.copy(right = 632), bottom, full, top))
        assertFalse(isClippedTileFragment(part, bottom, full.copy(top = 879), top))
    }

    @Test fun enclosedNarrowColumnKeepsItsWordsInsideTheDialogue() {
        val main = listOf(
            OcrBlockInfo(1, "早く", PixelBox(580, 142, 610, 220), confidence = .97f),
            OcrBlockInfo(2, "この道を", PixelBox(536, 140, 576, 310), confidence = .97f),
            OcrBlockInfo(3, "行こう", PixelBox(506, 140, 546, 292), confidence = .97f)
        )
        val note = OcrBlockInfo(4, "Aライン", PixelBox(566, 143, 588, 243), confidence = .95f)
        val regions = TextBlockMerger.groupStructuredBlocks(main + note, 1L, 900, 1860)
        assertEquals(1, regions.size)
        assertEquals(RegionRole.DIALOGUE, regions.single().role)
        assertTrue(regions.single().mergedSourceText.contains("Aライン"))
        assertEquals(4, regions.single().sourceLineBoxesInFrame.size)
    }

    @Test fun touchingLatinMisreadCannotDisplaceTheAdjacentJapaneseGlyph() {
        val blocks = listOf(
            OcrBlockInfo(1, "行こうよ", PixelBox(270, 150, 305, 328), confidence = .98f),
            OcrBlockInfo(2, "今", PixelBox(246, 152, 274, 182), confidence = .97f),
            OcrBlockInfo(3, "T", PixelBox(248, 173, 274, 202), confidence = .95f)
        )
        val groups = TextBlockMerger.groupStructuredBlocks(blocks, 1, 480, 720)
        assertTrue(groups.any { it.mergedSourceText == "行こうよ今" })
        assertTrue(groups.any { it.mergedSourceText == "T" })
    }

    @Test fun siteMarkBelowHorizontalTextDoesNotConsumeTheBodyLine() {
        val lines = listOf(
            OcrBlockInfo(1, "A good day", PixelBox(40, 804, 174, 828), confidence = .97f),
            OcrBlockInfo(2, "JMEOMIE", PixelBox(42, 830, 168, 854), confidence = .97f)
        )
        val groups = TextBlockMerger.groupStructuredBlocks(lines, 91, 900, 1860)
        assertEquals(2, groups.size)
        assertEquals(listOf("A good day"), groups.map { it.mergedSourceText }
            .filter { TranslationContentFilter.classifyTextOnly(it).keepForTranslation })
    }
}
