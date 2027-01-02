package com.screentrans.app.service

import com.screentrans.app.translator.OnlineRequestStageTiming
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import kotlin.system.measureTimeMillis

class PipelineOverlapAndTimingTest {
    @Test fun parallelHeadAndTailCannotStealOneAnothersTimingEnd() {
        var time = 0L
        val log = PipelineDiagnostics(logToLogcat = false, nanoClock = { time * 1_000_000L })
        fun record(at: Long, done: Boolean, head: Boolean) {
            time = at
            val phase = if (done) "API_RESPONSE_RECEIVED" else "API_REQUEST_START"
            log.recordOnlineStage(OnlineRequestStageTiming(phase, if (head) 1 else 4, head = head,
                attemptedItems = if (done) 5 else null), 2, 3, 4, 5)
        }
        record(10, false, true)
        record(110, false, false)
        record(160, true, false)
        record(210, true, true)
        val result = log.computeStageLatencyMs("API_REQUEST_START", "API_RESPONSE_RECEIVED")
        assertEquals(2, result.sampleCount)
        assertEquals(125.0, result.medianMs, 0.0)
        assertEquals(200.0, result.maxMs, 0.0)
        assertTrue(log.snapshot().last().reason.contains("items=5"))
    }

    @Test fun onlyAllowedApiStagesAndCountersReachDiagnostics() {
        val log = PipelineDiagnostics(logToLogcat = false)
        val start = OnlineRequestStageTiming("API_REQUEST_START", itemCount = 3, cachedCount = 2)
        log.recordOnlineStage(start, 12L, 4L, 19L, 5L)
        log.recordOnlineStage(start.copy(phase = "unexpected"), 12L, 4L, 19L, 5L)
        log.recordOnlineStage(
            start.copy(phase = "API_RESPONSE_RECEIVED", durationMs = 150, attemptCount = 2, success = false),
            12L, 4L, 19L, 5L
        )
        val events = log.snapshot()
        assertEquals(listOf("API_REQUEST_START", "API_RESPONSE_RECEIVED"), events.map { it.kind })
        assertEquals("ms=150,cached=2,attempts=2,ok=false", events.last().reason)
        for (event in events) {
            assertEquals(3, event.blockCount)
            assertEquals(12L, event.taskId)
            assertEquals(4L, event.generation)
            assertEquals(19L, event.frameId)
            assertEquals(5L, event.geometryVersion)
        }
    }

    @Test fun failureDetailsStayAnonymousAndSeparateFromOfflineTime() {
        val log = PipelineDiagnostics(logToLogcat = false)
        val event = OnlineRequestStageTiming("API_RESPONSE_RECEIVED", 11, 2093, attemptCount = 2,
            success = false, failureKind = "PARSE")
        log.recordOnlineStage(event, 1, 1, 1, 1)
        log.recordOnlineStage(event.copy(failureKind = "PARSE,items=77"), 1, 1, 1, 1)
        log.recordStageTiming(PipelineDiagnostics.EVT_OFFLINE_FALLBACK_DONE, 1, 1, 45, 11, "ok=false")
        val rows = log.snapshot()
        assertTrue(rows[0].reason.endsWith("failure=PARSE"))
        assertFalse(rows[1].reason.contains("failure"))
        assertFalse(rows[1].reason.contains("77"))
        assertEquals("OFFLINE_FALLBACK_DONE", rows[2].kind)
        assertEquals("ms=45,ok=false", rows[2].reason)
    }

    @Test fun simulatedHttpAndPreparationOverlap() = runBlocking {
        // Warm both dispatchers before measuring. The rendezvous also catches serial execution.
        overlapTranslationAndPreparation({ Unit }, { true }, { true }) { Unit }
        val elapsed = withTimeout(5000) {
            (1..3).minOf {
                val started = CompletableDeferred<Unit>()
                val httpStarted = CompletableDeferred<Unit>()
                measureTimeMillis {
                    val result = overlapTranslationAndPreparation(
                        prepare = {
                            started.complete(Unit)
                            httpStarted.await()
                            delay(100)
                            7
                        },
                        isStillValid = { true },
                        hasTranslation = { it: String -> it.isNotBlank() }
                    ) {
                        httpStarted.complete(Unit)
                        started.await()
                        delay(150)
                        "ok"
                    }
                    assertEquals("ok" to 7, result)
                }
            }
        }
        assertTrue("150 ms HTTP + 100 ms preparation took $elapsed ms", elapsed < 225)
    }

    private suspend fun verifyCancellation(fail: Boolean, valid: Boolean, value: String) {
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        withTimeout(3000) {
            try {
                val result = overlapTranslationAndPreparation<String, Unit>(
                    prepare = {
                        try {
                            started.complete(Unit)
                            awaitCancellation()
                        } finally {
                            stopped.complete(Unit)
                        }
                    },
                    isStillValid = { valid },
                    hasTranslation = String::isNotBlank
                ) {
                    started.await()
                    if (fail) error("request failed")
                    value
                }
                assertFalse(fail)
                assertNull(result.second)
            } catch (error: IllegalStateException) {
                assertTrue(fail)
                assertEquals("request failed", error.message)
            }
            assertTrue(stopped.isCompleted)
        }
    }

    @Test fun requestFailureCancelsPreparation() = runBlocking {
        verifyCancellation(true, true, "")
    }

    @Test fun emptyResultAndStaleVersionCancelPreparation() = runBlocking {
        verifyCancellation(false, true, "  ")
        verifyCancellation(false, false, "ok")
    }

    @Test fun cancellingParentStopsBothChildren() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val httpStarted = CompletableDeferred<Unit>()
        val httpStopped = CompletableDeferred<Unit>()
        val task = async {
            overlapTranslationAndPreparation<Unit, Unit>(
                prepare = {
                    try {
                        started.complete(Unit)
                        awaitCancellation()
                    } finally {
                        stopped.complete(Unit)
                    }
                },
                isStillValid = { true }, hasTranslation = { true }
            ) {
                try {
                    httpStarted.complete(Unit)
                    awaitCancellation()
                } finally {
                    httpStopped.complete(Unit)
                }
            }
        }
        withTimeout(3000) {
            started.await()
            httpStarted.await()
            task.cancelAndJoin()
            assertTrue(stopped.isCompleted && httpStopped.isCompleted)
        }
    }

    @Test fun compatibilityPathNeedsNoPreparationAndSignalsTypesettingOnce() = runBlocking {
        val stages = mutableListOf<String>()
        val result = overlapTranslationAndPreparation<String, Unit>(
            prepare = null, isStillValid = { true }, hasTranslation = String::isNotBlank,
            onTranslated = { stages.add("typesetting") }
        ) {
            stages.add("translating")
            "ok"
        }
        assertEquals(listOf("translating", "typesetting"), stages)
        assertEquals("ok" to null, result)
    }
}
