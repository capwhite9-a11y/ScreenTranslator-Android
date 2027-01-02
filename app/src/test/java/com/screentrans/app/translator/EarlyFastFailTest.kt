package com.screentrans.app.translator

import com.screentrans.app.model.LangCode
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.TextRegion
import com.screentrans.app.model.TranslationItem
import com.screentrans.app.model.TranslationRequest
import com.screentrans.app.model.TranslatorConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class EarlyFastFailTest {
    private val config = TranslatorConfig(earlyTranslationEnabled = true)
    private val region = TextRegion("a", 7, "青い", "青い", sourceBoundsInFrame = PixelBox(1, 1, 8, 8))
    private val head = TranslationItem("a", region.rawOcrText)
    private val tail = TranslationItem("b", "赤い")
    private fun request(vararg rows: TranslationItem) = TranslationRequest(
        rows.map { it.text }, LangCode.JA, LangCode.ZH_CN, items = rows.toList()
    )
    private val speculative = CompletableDeferred<Result<List<String>>>()
    private val failure = TranslationException.NetworkError("local")
    private val stale = CancellationException("stale_translation_version")
    private val stopped = CompletableDeferred<Unit>()

    private fun assertStaleCancellation(cancelled: CancellationException) {
        // Coroutine stack-trace recovery can wrap the original at a suspension boundary.
        assertEquals(stale.message, cancelled.message)
        assertTrue(generateSequence<Throwable>(cancelled) { it.cause }.take(8).any { it === stale })
    }
    private suspend fun join(
        send: suspend (TranslationItem) -> Result<List<String>>
    ): Result<List<String>> {
        val early = EarlyTranslation(request(head), config, 12, listOf(region), speculative)
        val matched = requireNotNull(early.confirm(listOf(region), listOf(head, tail), mapOf("a" to LangCode.JA)))
        return matched.join(request(head, tail), config, 12, null) { part, _ -> send(part.items.single()) }
    }

    private suspend fun suspendedTail(retry: () -> Result<List<String>>): Result<List<String>> {
        val started = CompletableDeferred<Unit>()
        return withTimeout(2500L) {
            join { item ->
                if (item == tail) {
                    try {
                        started.complete(Unit)
                        speculative.complete(Result.failure(failure))
                        awaitCancellation()
                    } finally {
                        stopped.complete(Unit)
                    }
                } else {
                    started.await()
                    retry()
                }
            }
        }
    }

    @Test fun failedRecoveryCancelsHangingTailWithoutCancellingPage() = runBlocking {
        val result = suspendedTail { Result.failure(failure) }
        assertSame(failure, result.exceptionOrNull())
        assertTrue(stopped.isCompleted)
        currentCoroutineContext().ensureActive()
    }

    @Test fun badRecoveryCountAlsoCancelsHangingTail() = runBlocking {
        val result = suspendedTail { Result.success(emptyList()) }
        assertTrue(result.exceptionOrNull() is TranslationException.ParseError)
        assertTrue(stopped.isCompleted)
    }

    @Test fun staleHeadCancelsTailAndPropagatesCancellation() = runBlocking {
        try {
            suspendedTail { throw stale }
            fail("stale check must not become fallback")
        } catch (cancelled: CancellationException) {
            assertStaleCancellation(cancelled)
        }
        assertTrue(stopped.isCompleted)
    }

    @Test fun cancellationReturnedAsFailureNeverTriggersFallback() = runBlocking {
        try {
            suspendedTail { Result.failure(stale) }
            fail("cancellation must not become fallback")
        } catch (cancelled: CancellationException) {
            assertStaleCancellation(cancelled)
        }
        assertTrue(stopped.isCompleted)
    }

    @Test fun failedTailStopsHangingHeadRecoveryBeforeReturning() = runBlocking {
        val recovering = CompletableDeferred<Unit>()
        speculative.complete(Result.failure(failure))
        val result = withTimeout(2500L) {
            join { item ->
                if (item == head) {
                    try {
                        recovering.complete(Unit)
                        awaitCancellation()
                    } finally {
                        stopped.complete(Unit)
                    }
                } else {
                    recovering.await()
                    Result.failure(failure)
                }
            }
        }
        assertSame(failure, result.exceptionOrNull())
        assertTrue(stopped.isCompleted)
    }

    @Test fun badTailCountCancelsOutstandingSpeculation() = runBlocking {
        val result = withTimeout(2500L) {
            join { item ->
                assertEquals(tail, item)
                Result.success(emptyList())
            }
        }
        assertTrue(result.exceptionOrNull() is TranslationException.ParseError)
        assertTrue(speculative.isCancelled)
    }

    @Test fun staleTailCancelsOutstandingSpeculation() = runBlocking {
        try {
            join { throw stale }
            fail("stale check must not become fallback")
        } catch (cancelled: CancellationException) {
            assertStaleCancellation(cancelled)
        }
        assertTrue(speculative.isCancelled)
    }

    @Test fun wholePageCancellationDoesNotRetryAndReleasesSpeculation() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val calls = mutableListOf<TranslationItem>()
        val page = async {
            join {
                calls.add(it)
                started.complete(Unit)
                awaitCancellation()
            }
        }
        withTimeout(2500L) {
            started.await()
            page.cancelAndJoin()
        }
        assertTrue(page.isCancelled)
        assertTrue(speculative.isCancelled)
        assertEquals(listOf(tail), calls)
    }
}
