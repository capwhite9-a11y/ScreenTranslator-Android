package com.screentrans.app.service

import com.screentrans.app.model.PixelBox
import com.screentrans.app.ocr.FrameDiffEngine
import com.screentrans.app.ocr.GrayscaleSample
import com.screentrans.app.service.ReturnChangeDecision.CLEAR_IMMEDIATELY
import com.screentrans.app.service.ReturnChangeDecision.IGNORE_TRANSIENT_CHROME
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FullTextReturnGuardTest {
    private val guard = FullTextReturnGuard()

    private fun arm() = guard.armOnOverlayRestored(nowMs = 100L, contentVersion = 7L, geometryVersion = 2L)

    private fun decide(
        now: Long = 200L,
        content: Long = 7L,
        geometry: Long = 2L,
        core: Float = 0.003f,
        full: Float = 0.12f
    ) = guard.evaluateChange(now, content, geometry, core, full, coreChangeThreshold = 0.035f)

    @Test fun onlySuccessfulRestoreProtectsRepeatedToolbarChangesWithoutExtendingDeadline() {
        assertEquals(CLEAR_IMMEDIATELY, decide())
        arm()
        assertEquals(100L + FullTextReturnGuard.DEFAULT_RETURN_GRACE_MS, guard.graceUntilMs)
        assertEquals(IGNORE_TRANSIENT_CHROME, decide())
        assertEquals(IGNORE_TRANSIENT_CHROME, decide(now = guard.graceUntilMs, full = 0.22f))
        assertTrue(guard.active)
        assertEquals(CLEAR_IMMEDIATELY, decide(now = guard.graceUntilMs + 1L, full = 0.01f))
        assertFalse(guard.active)
    }

    @Test fun customWindowReplacesPreviousVersionsAndCanBeDisabled() {
        arm()
        guard.armOnOverlayRestored(300L, 9L, 5L, graceMs = 50L)
        assertTrue(guard.isInGraceWindow(350L, 9L, 5L))
        assertFalse(guard.isInGraceWindow(351L, 9L, 5L))
        guard.armOnOverlayRestored(400L, 9L, 5L, graceMs = 0L)
        assertFalse(guard.isInGraceWindow(400L, 9L, 5L))
    }

    @Test fun realPageTurnAtOrAboveCoreThresholdImmediatelyDisarms() {
        for (delta in listOf(0.035f, 0.18f)) {
            arm()
            assertEquals(CLEAR_IMMEDIATELY, decide(core = delta, full = 0.16f))
            assertFalse(guard.active)
            assertEquals(CLEAR_IMMEDIATELY, decide())
        }
    }

    @Test fun massiveChangeOrUnusableMeasurementCannotBeMistakenForChrome() {
        arm()
        assertEquals(CLEAR_IMMEDIATELY, decide(core = 0f, full = 0.221f))
        assertFalse(guard.active)
        arm()
        assertEquals(CLEAR_IMMEDIATELY, decide(core = Float.NaN))
        assertFalse(guard.active)
    }

    @Test fun explicitInvalidationsCancelGraceImmediately() {
        for (reason in listOf("user_dismissed", "left_app", "display_rotation_changed", "manual_translate")) {
            arm()
            guard.disarm(reason)
            assertFalse(guard.active)
            assertEquals(reason, CLEAR_IMMEDIATELY, decide())
        }
    }

    @Test fun eitherVersionMismatchDisarmsEvenIfOldVersionIsSeenAgain() {
        arm()
        assertEquals(CLEAR_IMMEDIATELY, decide(content = 8L))
        assertFalse(guard.active)
        assertEquals(CLEAR_IMMEDIATELY, decide())
        arm()
        assertEquals(CLEAR_IMMEDIATELY, decide(geometry = 3L))
        assertFalse(guard.active)
    }

    @Test fun coreUsesClippedContentCoordinatesAndKeepsTinyBoxes() {
        val content = PixelBox(10, 20, 110, 220)
        assertEquals(PixelBox(10, 50, 110, 190), computeCoreReadingBounds(120, 240, content))
        assertEquals(PixelBox(10, 35, 90, 105), computeCoreReadingBounds(90, 120, content))
        val tiny = PixelBox(10, 5, 14, 9)
        assertEquals(tiny, computeCoreReadingBounds(80, 80, tiny))
    }

    @Test fun sampledArgbMadDistinguishesToolbarsFromReadingCanvas() {
        val full = PixelBox(0, 0, 80, 160)
        val core = computeCoreReadingBounds(80, 160, full)
        val page = IntArray(80 * 160) { 0xff000000.toInt() }
        val bars = IntArray(page.size) { if (it / 80 in 16 until 144) page[it] else -1 }
        val turned = IntArray(page.size) { if (it / 80 in core.top until core.bottom) -1 else page[it] }
        assertEquals(0.20f, computeSampledGrayMad(page, bars, 80, 160, full), 0.0001f)
        assertEquals(0f, computeSampledGrayMad(page, bars, 80, 160, core), 0f)
        assertEquals(1f, computeSampledGrayMad(page, turned, 80, 160, core), 0f)
    }

    @Test fun sampledMadClipsBoundsIgnoresAlphaAndRejectsTruncatedInputs() {
        val region = PixelBox(-10, -10, 12, 12)
        val black = intArrayOf(0, 0)
        val colors = intArrayOf(0xffff0000.toInt(), 0xff000000.toInt())
        assertEquals(77f / 510f, computeSampledGrayMad(black, colors, 2, 1, region, 0), 0.0001f)
        assertEquals(1f, computeSampledGrayMad(black, intArrayOf(0), 2, 1, region), 0f)
        assertEquals(1f, computeSampledGrayMad(black, black, Int.MAX_VALUE, 2, region), 0f)
    }

    private val bounds = PixelBox(0, 0, 640, 1280)
    private fun grid(luma: (Int, Int) -> Int) = GrayscaleSample(
        bounds.width, bounds.height, 64, IntArray(64 * 64) { luma(it % 64, it / 64) }
    )

    @Test fun maskedRuntimeProbeReanchorsPersistentToolbarThenPassesThroughPageTurn() {
        val engine = FrameDiffEngine()
        val page = grid { _, _ -> 0 }
        engine.commitBaseline(page)
        val overlays = listOf(PixelBox(200, 400, 300, 600))
        val bars = grid { x, y ->
            if (y < 6 || y >= 58 || (x in 20..29 && y in 20..29)) 255 else 0
        }
        assertTrue(engine.probeAgainstBaseline(bars, bounds, overlays).changed)
        arm()
        // First toolbar frame is ignored AND re-anchors the baseline to the returned toolbar state.
        assertTrue(guard.shouldIgnoreProbe(200L, 7L, 2L, engine, bars, bounds, overlays))
        // Subsequent frames with the persistent toolbar no longer look changed even after grace expires.
        assertFalse(engine.probeAgainstBaseline(bars, bounds, overlays).changed)
        assertFalse(guard.shouldIgnoreProbe(1_800L, 7L, 2L, engine, bars, bounds, overlays))
        // Real page turn immediately triggers P0 clear against the re-anchored baseline.
        arm()
        val turned = grid { _, y -> if (y in 16..47) 90 else 0 }
        assertFalse(guard.shouldIgnoreProbe(960L, 7L, 2L, engine, turned, bounds, overlays))
        assertFalse(guard.active)
        assertTrue(engine.probeAgainstBaseline(turned, bounds, overlays).changed)
    }

    @Test fun activityClosingFramesDuringSettleWindowDoNotDisarmGuard() {
        val engine = FrameDiffEngine()
        val page = grid { _, _ -> 20 }
        engine.commitBaseline(page)
        val closingActivity = grid { _, _ -> 220 }
        val galleryWithToolbar = grid { _, y -> if (y < 6) 240 else 20 }
        val nextPage = grid { _, _ -> 140 }

        guard.armOnOverlayRestored(
            nowMs = 1_000L,
            contentVersion = 7L,
            geometryVersion = 2L,
            graceMs = FullTextReturnGuard.DEFAULT_RETURN_GRACE_MS,
            activitySettleMs = FullTextReturnGuard.DEFAULT_ACTIVITY_SETTLE_MS
        )
        // Dark-navy Activity closing frames at +30ms and +400ms are ignored without disarming or polluting baseline.
        assertTrue(guard.shouldIgnoreProbe(1_030L, 7L, 2L, engine, closingActivity, bounds, emptyList()))
        assertTrue(guard.active)
        assertTrue(guard.shouldIgnoreProbe(1_400L, 7L, 2L, engine, closingActivity, bounds, emptyList()))
        assertTrue(guard.active)
        assertFalse(engine.probeAgainstBaseline(page, bounds, emptyList()).changed)

        // Gallery returns early at +450ms (even before 650ms settle ends!) -> ends settle immediately & re-anchors baseline!
        assertTrue(guard.shouldIgnoreProbe(1_450L, 7L, 2L, engine, galleryWithToolbar, bounds, emptyList()))
        assertTrue(guard.active)
        assertEquals(1_450L, guard.settleUntilMs)
        assertFalse(engine.probeAgainstBaseline(galleryWithToolbar, bounds, emptyList()).changed)

        // Real page turn immediately after (+500ms, still < 1650ms!) immediately disarms and clears with zero delay!
        assertFalse(guard.shouldIgnoreProbe(1_500L, 7L, 2L, engine, nextPage, bounds, emptyList()))
        assertFalse(guard.active)
        assertTrue(engine.probeAgainstBaseline(nextPage, bounds, emptyList()).changed)
    }

    @Test fun localTileChangeBelowMeanThresholdStillTakesP0ClearPath() {
        val engine = FrameDiffEngine()
        engine.commitBaseline(grid { _, _ -> 0 })
        val edited = grid { x, y -> if (x in 20..25 && y in 20..25) 255 else 0 }
        val result = engine.probeAgainstBaseline(edited, bounds, emptyList())
        assertTrue(result.changed)
        assertTrue(result.mad < FrameDiffEngine.DEFAULT_CHANGE_THRESHOLD)
        arm()
        assertFalse(guard.shouldIgnoreProbe(200L, 7L, 2L, engine, edited, bounds, emptyList()))
        assertFalse(guard.active)
    }

    @Test fun missingBaselineOrOccludedCoreIsNotEvidenceOfMatchingContent() {
        val engine = FrameDiffEngine()
        val bars = grid { _, y -> if (y < 2) 255 else 0 }
        arm()
        assertFalse(guard.shouldIgnoreProbe(200L, 7L, 2L, engine, bars, bounds, emptyList()))
        assertFalse(guard.active)
        engine.commitBaseline(grid { _, _ -> 0 })
        val mask = listOf(computeCoreReadingBounds(bounds.width, bounds.height, bounds))
        assertTrue(engine.probeAgainstBaseline(bars, bounds, mask).changed)
        arm()
        assertFalse(guard.shouldIgnoreProbe(200L, 7L, 2L, engine, bars, bounds, mask))
        assertFalse(guard.active)
    }
}
