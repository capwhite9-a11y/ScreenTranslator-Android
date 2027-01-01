package com.screentrans.app.service

import com.screentrans.app.service.AutoTranslateCoordinator.Companion.EVT_CLEAN_CAPTURE_START
import com.screentrans.app.service.PipelineDiagnostics.Companion.EVT_API_REQUEST_START
import com.screentrans.app.service.PipelineDiagnostics.Companion.EVT_API_RESPONSE_RECEIVED
import com.screentrans.app.service.PipelineDiagnostics.Companion.EVT_CAPTURE_READY
import com.screentrans.app.service.PipelineDiagnostics.Companion.EVT_INPAINT_PREP_DONE
import com.screentrans.app.service.PipelineDiagnostics.Companion.EVT_LAYOUT_FINISHED
import com.screentrans.app.service.PipelineDiagnostics.Companion.EVT_OVERLAY_FIRST_FRAME
import com.screentrans.app.service.PipelineDiagnostics.Companion.EVT_TRANSLATION_BATCH_READY
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PipelineStageTimingTest {
    private var nowMs = 0L
    private val diagnostics = PipelineDiagnostics(
        logToLogcat = false,
        clockMs = { 100L },
        nanoClock = { nowMs * 1_000_000L }
    )

    @Test fun allStageNamesAreRecordedInOrder() {
        val stages = listOf(
            EVT_CAPTURE_READY, EVT_TRANSLATION_BATCH_READY, EVT_API_REQUEST_START,
            EVT_API_RESPONSE_RECEIVED, EVT_INPAINT_PREP_DONE, EVT_LAYOUT_FINISHED,
            EVT_OVERLAY_FIRST_FRAME
        )
        for (stage in stages) diagnostics.recordStageTiming(stage, 1L, 2L)
        assertEquals(
            listOf(
                "CAPTURE_READY", "TRANSLATION_BATCH_READY", "API_REQUEST_START",
                "API_RESPONSE_RECEIVED", "INPAINT_PREP_DONE", "LAYOUT_FINISHED",
                "OVERLAY_FIRST_FRAME"
            ),
            diagnostics.snapshot().map { it.kind }
        )
    }

    @Test fun stagePreservesCountersAndVersionMetadata() {
        val event = diagnostics.recordStageTiming(
            EVT_API_RESPONSE_RECEIVED, taskId = 11L, generation = 7L, durationMs = 412L,
            itemCount = 4, detail = "cached=2,attempts=1,ok=true", frameId = 12L, geometryVersion = 3L
        )
        assertEquals(event, diagnostics.snapshot().single())
        assertEquals("ms=412,cached=2,attempts=1,ok=true", event.reason)
        assertEquals(4, event.blockCount)
        assertEquals(11L, event.taskId)
        assertEquals(7L, event.generation)
        assertEquals(7L, event.contentVersion)
        assertEquals(12L, event.frameId)
        assertEquals(3L, event.geometryVersion)
    }

    @Test fun optionalValuesOmitSeparatorsAndPreserveZeroDuration() {
        val empty = diagnostics.recordStageTiming(EVT_CAPTURE_READY, 1L, 1L)
        assertEquals("", empty.reason)
        assertNull(empty.blockCount)
        assertEquals("ms=0", diagnostics.recordStageTiming(EVT_CAPTURE_READY, 1L, 1L, 0L).reason)
        assertEquals("ok=false", diagnostics.recordStageTiming(EVT_CAPTURE_READY, 1L, 1L, detail = "ok=false").reason)
    }

    private fun assertStageStats(start: String, end: String, vararg samplesMs: Long) {
        for ((index, elapsed) in samplesMs.withIndex()) {
            val id = index + 1L
            diagnostics.recordStageTiming(start, id, 1L)
            nowMs += elapsed
            diagnostics.recordStageTiming(end, id, 1L)
        }
        assertEquals(LatencyStatsMs(samplesMs.size, 15.0, 40.0), diagnostics.computeStageLatencyMs(start, end))
    }

    @Test fun apiLatencyUsesMonotonicClockAndEvenMedian() {
        assertStageStats(EVT_API_REQUEST_START, EVT_API_RESPONSE_RECEIVED, 40L, 10L, 5L, 20L)
    }

    @Test fun batchToLayoutLatencyUsesOddMedian() {
        assertStageStats(EVT_TRANSLATION_BATCH_READY, EVT_LAYOUT_FINISHED, 40L, 5L, 15L)
    }

    @Test fun capturePairsWithCoordinatorEvenWhenReadyOmitsFrameMetadata() {
        diagnostics.record(EVT_CLEAN_CAPTURE_START, 5L, 2L, frameId = 7L, geometryVersion = 4L)
        nowMs += 23
        diagnostics.recordStageTiming(EVT_CAPTURE_READY, 5L, 2L)
        assertEquals(
            LatencyStatsMs(1, 23.0, 23.0),
            diagnostics.computeStageLatencyMs(EVT_CLEAN_CAPTURE_START, EVT_CAPTURE_READY)
        )
    }

    @Test fun interleavedTasksDoNotShareStartsOrReuseResponses() {
        diagnostics.recordStageTiming(EVT_API_REQUEST_START, 1L, 3L)
        nowMs += 5
        diagnostics.recordStageTiming(EVT_API_REQUEST_START, 2L, 3L)
        nowMs += 2
        diagnostics.recordStageTiming(EVT_API_RESPONSE_RECEIVED, 1L, 4L)
        diagnostics.recordStageTiming(EVT_API_RESPONSE_RECEIVED, 2L, 3L)
        nowMs += 3
        diagnostics.recordStageTiming(EVT_API_RESPONSE_RECEIVED, 1L, 3L)
        diagnostics.recordStageTiming(EVT_API_RESPONSE_RECEIVED, 1L, 3L)
        assertEquals(
            LatencyStatsMs(2, 6.0, 10.0),
            diagnostics.computeStageLatencyMs(EVT_API_REQUEST_START, EVT_API_RESPONSE_RECEIVED)
        )
    }

    @Test fun dropsTextUrlsHeadersAndAsciiSecretsBeforeRecording() {
        for (unsafe in listOf(
            "屏幕正文", "translated text", "translatedText", "cached=secret",
            "https://example.test/?key=private", "ok=true\nAuthorization: Bearer abc",
            "sk-private123", "apiKey=12345", "token=true", "attempts=123456789"
        )) {
            diagnostics.recordStageTiming(EVT_API_REQUEST_START, 1L, 2L, 8L, detail = unsafe)
        }
        assertEquals(setOf("ms=8"), diagnostics.snapshot().map { it.reason }.toSet())
    }

    @Test fun keepsOnlyCompleteSafeFieldsAndBoundsLongInput() {
        val mixed = "cached=1,中文,ok=true,secret=123,attempts=2"
        val event = diagnostics.recordStageTiming(EVT_TRANSLATION_BATCH_READY, 1L, 2L, detail = mixed)
        assertEquals("cached=1,ok=true,attempts=2", event.reason)
        val longDetail = "ok=true,".repeat(11) + "cached=2secret" + "x".repeat(10000)
        val limited = diagnostics.recordStageTiming(EVT_TRANSLATION_BATCH_READY, 1L, 2L, detail = longDetail)
        assertEquals(List(11) { "ok=true" }.joinToString(","), limited.reason)
    }

    @Test fun arbitraryKindCannotBypassPrivacyFilter() {
        val event = diagnostics.recordStageTiming("https://example.test/secret", 1L, 1L)
        assertEquals("UNKNOWN_STAGE", event.kind)
    }
}
