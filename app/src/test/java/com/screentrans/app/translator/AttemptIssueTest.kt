package com.screentrans.app.translator

import com.screentrans.app.model.TranslationItem
import com.screentrans.app.service.PipelineDiagnostics
import com.screentrans.app.service.recordOnlineStage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AttemptIssueTest {
    private val sink = object : TranslationStreamObserver {
        override suspend fun onBubble(id: String, text: String) = Unit
        override suspend fun onRollback() = Unit
    }

    @Test fun failuresStayStrictAndClassificationResetsPerAttempt() = runBlocking {
        val preview = StreamPreview(sink)
        val inputs = listOf(TranslationItem("known", "test_input"))
        for ((json, reason) in listOf(
            """{"other":"test_output"}""" to AttemptIssue.ID_UNKNOWN,
            """{"known":"a","known":"b"}""" to AttemptIssue.ID_DUPLICATE,
            """{"known":"a" """ to AttemptIssue.SSE_PARTIAL,
            """{"known":"example_token"}""" to AttemptIssue.SSE_SHAPE,
            """{"known":false}""" to AttemptIssue.SSE_SHAPE
        )) {
            preview.beginAttempt()
            val parser = StreamingBubbleJson(inputs, "example_token", preview)
            try {
                parser.append(json)
                parser.finish()
                fail("invalid stream accepted")
            } catch (_: TranslationException.ParseError) {
                assertEquals(reason, preview.issue)
            }
        }
    }

    @Test fun onlyKnownIssueCodesAndCountsReachTheLog() {
        val log = PipelineDiagnostics(logToLogcat = false)
        val budget = PageRepairBudget { log.recordOnlineStage(it, 1, 2, 3, 4) }
        AttemptIssue.entries.forEach { budget.reportIssue(it, 2, 8) }
        assertTrue(budget.tryClaim())
        assertFalse(budget.tryClaim())
        val forged = "ID_UNKNOWN,items=8,private_value"
        log.recordOnlineStage(OnlineRequestStageTiming(
            "API_ATTEMPT_ISSUE", 8, failureKind = forged
        ), 1, 2, 3, 4)
        val events = log.snapshot()
        assertEquals(AttemptIssue.entries.size, events.size)
        for ((code, event) in AttemptIssue.entries.zip(events)) {
            assertEquals("API_ATTEMPT_ISSUE", event.kind)
            assertEquals("attempts=2,issue=" + code.name, event.reason)
            assertEquals(8, event.blockCount)
            assertEquals(3L, event.frameId)
            assertEquals(4L, event.geometryVersion)
        }
        assertEquals("", log.recordStageTiming("API_ATTEMPT_ISSUE", 1, 2,
            detail = "issue=private_value,issue=ID_UNKNOWN_extra,attempts=19x").reason)
    }

    @Test fun aBrokenObserverDoesNotConsumeARepairOrAbortThePage() {
        val budget = PageRepairBudget { error("test observer") }
        budget.reportIssue(AttemptIssue.CONTRACT, 1, 4)
        assertTrue(budget.tryClaim())
    }
}
