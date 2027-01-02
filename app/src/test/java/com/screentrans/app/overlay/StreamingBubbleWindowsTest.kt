package com.screentrans.app.overlay

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.DebugPreviewStage
import com.screentrans.app.model.DisplayMode
import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.InPlaceRenderFrame
import com.screentrans.app.model.InPlaceRenderItem
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.RegionStatus
import com.screentrans.app.model.TextRegion
import com.screentrans.app.model.TypesetLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingBubbleWindowsTest {
    private val screen = PixelBox(0, 0, 1080, 1920)
    private val meta = FrameCaptureMetadata(7L, 0L, screen.width, screen.height, screen)
    private val text = PixelBox(12, 5, 44, 24)
    private val patch = PixelBox(1, 10, 9, 30)
    private val region = TextRegion(
        regionId = "a", frameId = meta.frameId, rawOcrText = "原", mergedSourceText = "原",
        translatedText = "译", sourceBoundsInFrame = patch, status = RegionStatus.TYPESET_READY
    )
    private val item = InPlaceRenderItem(
        region, patch, emptyList(), text, text, patch,
        ArgbImage(8, 20, IntArray(160) { -1 }), 12f, -16777216,
        listOf(TypesetLine("译", 12f, 18f, 12f)), textStrokeWidthPx = 1.5f
    )
    private val frame = InPlaceRenderFrame(
        meta.frameId, meta, "在线", DisplayMode.MANGA_INPLACE, false, listOf(item), emptyList()
    )
    private val windows = StreamingBubbleWindows<String>(32)
    private val installed = mutableListOf<Pair<Int, String>>()

    private fun submit(input: InPlaceRenderFrame) = windows.append(input, screen) { index, bubble, _ ->
        bubble.region.regionId.also { installed.add(index to it) }
    }

    private fun single(bubble: InPlaceRenderItem) = frame.copy(items = listOf(bubble))

    @Test fun onlyAHiddenPreviousPageWithNoDrawingCanYieldToTheNextBubble() {
        val held = item.copy(region = region.copy(status = RegionStatus.FALLBACK_UNRELIABLE_TEXT),
            lines = emptyList(), patchScreenBox = null, patchArgb = null, screenTypesetBox = null)
        val previous = single(held)
        assertTrue(previous.canYieldInvisibleFrameTo(8))
        assertFalse(previous.canYieldInvisibleFrameTo(7))
        assertFalse(frame.canYieldInvisibleFrameTo(8))
        assertFalse(single(held.copy(lines = item.lines)).canYieldInvisibleFrameTo(8))
        assertFalse(single(held.copy(patchArgb = item.patchArgb)).canYieldInvisibleFrameTo(8))
        assertFalse(single(held.copy(region = region)).canYieldInvisibleFrameTo(8))
        assertFalse(previous.copy(debugEnabled = true).canYieldInvisibleFrameTo(8))
        assertFalse(previous.copy(displayMode = DisplayMode.COMPAT_CARD).canYieldInvisibleFrameTo(8))
        assertFalse(previous.copy(frameId = 9).canYieldInvisibleFrameTo(8))
    }

    @Test fun firstBubbleIsVisibleBeforeRemainingSeventeenAndOnlyNewWindowIsInstalled() {
        val ids = (1..18).map { "b$it" }
        ids.forEachIndexed { index, id ->
            assertTrue(submit(single(item.copy(region = region.copy(regionId = id)))))
            assertTrue(windows.active)
            assertEquals(index + 1, installed.size)
            assertEquals(index to id, installed.last())
            assertEquals(index + 1, windows.occupiedBoxes().size)
        }
    }

    @Test fun excludesPatchAndTextWithStrokePaddingClippedToScreen() {
        assertTrue(submit(frame))
        assertEquals(listOf(PixelBox(0, 2, 47, 33)), windows.occupiedBoxes())
    }

    @Test fun rejectsPatchWithoutTextAndTextWithoutPatchBeforeInstallation() {
        for (invalid in listOf(
            item.copy(lines = emptyList()),
            item.copy(lines = listOf(item.lines.single().copy(text = " "))),
            item.copy(region = region.copy(translatedText = " ")),
            item.copy(fontSizePx = 0f),
            item.copy(patchArgb = null),
            item.copy(patchScreenBox = null),
            item.copy(screenTypesetBox = null),
            item.copy(screenTypesetBox = PixelBox(-60, 1, -10, 5)),
            item.copy(patchScreenBox = PixelBox(9, 1, 9, 1))
        )) assertFalse(submit(single(invalid)))
        assertFalse(windows.active)
        assertTrue(installed.isEmpty())
    }

    @Test fun defersFallbackCaptionsDebugAndCompatibilityUntilFinalFrame() {
        RegionStatus.entries.filter { it != RegionStatus.TYPESET_READY }.forEach {
            assertFalse(submit(single(item.copy(region = region.copy(status = it)))))
        }
        assertFalse(submit(frame.copy(debugEnabled = true)))
        assertFalse(submit(frame.copy(displayMode = DisplayMode.COMPAT_CARD)))
        assertFalse(submit(frame.copy(debugPreviewStage = DebugPreviewStage.ERASE_ONLY)))
        assertFalse(submit(frame.copy(items = listOf(item, item))))
        assertFalse(submit(frame.copy(items = emptyList())))
        assertTrue(installed.isEmpty())
    }

    @Test fun rejectsDuplicateAndMismatchedFrameOrGeometryWithoutChangingFirstWindow() {
        assertTrue(submit(frame))
        assertFalse(submit(frame))
        val next = single(item.copy(region = region.copy(regionId = "b")))
        val later = next.copy(frameId = 8L, meta = meta.copy(frameId = 8L))
        assertFalse(submit(next.copy(frameId = 8L)))
        assertFalse(submit(next.copy(meta = meta.copy(rotationDegrees = 90))))
        assertFalse(submit(later))
        assertFalse(submit(later.copy(items = listOf(item.copy(region = region.copy(regionId = "b", frameId = 8L))))))
        assertEquals(listOf(0 to "a"), installed)
        assertEquals(1, windows.occupiedBoxes().size)
    }

    @Test fun failedWindowDoesNotPublishOrConsumeSlot() {
        assertTrue(submit(frame))
        val second = single(item.copy(region = region.copy(regionId = "b")))
        assertFalse(windows.append(second, screen) { _, _, _ -> null })
        assertEquals(1, windows.occupiedBoxes().size)
        assertTrue(submit(second))
        assertEquals(listOf(0 to "a", 1 to "b"), installed)
    }

    @Test fun rollbackReleasesAllResourcesExactlyOnceAndRetryCanReuseFirstSlot() {
        assertTrue(submit(frame))
        assertTrue(submit(single(item.copy(region = region.copy(regionId = "b")))))
        val released = mutableListOf<String>()
        repeat(2) { windows.clear { released.add(it) } }
        assertEquals(listOf("a", "b"), released)
        assertFalse(windows.active)
        assertTrue(windows.occupiedBoxes().isEmpty())
        assertTrue(submit(frame.copy(meta = meta.copy(timestampMs = 1))))
        assertEquals(0 to "a", installed.last())
    }

    @Test fun windowsAreBoundedForDensePages() {
        val limited = StreamingBubbleWindows<String>(1)
        assertTrue(limited.append(frame, screen) { _, _, _ -> "ok" })
        val second = single(item.copy(region = region.copy(regionId = "b")))
        assertFalse(limited.append(second, screen) { _, _, _ -> error("unexpected window") })
        assertEquals(1, limited.occupiedBoxes().size)
    }
}
