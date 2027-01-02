package com.screentrans.app.translator

import com.screentrans.app.model.TranslationItem
import com.screentrans.app.model.TranslationRequest
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** A single recovery wave per confirmed failed batch. Only a timed-out
 * or explicitly oversized subset is split. An already accepted sibling, cache and history remain untouched.
 * Neither a stale window nor a partially recovered answer is ever published. */
internal class OnlineRecovery(private val alreadySplit: Boolean = false) {
    private val taken = AtomicBoolean()
    private class Abort(val error: Throwable) : RuntimeException()

    suspend fun recover(
        failed: Result<List<String>>, request: TranslationRequest,
        isStillValid: () -> Boolean, onRecovery: (Int, Int) -> Unit,
        retry: suspend (TranslationRequest) -> Result<List<String>>
    ): Result<List<String>> {
        val error = failed.exceptionOrNull() ?: return failed
        if (error is CancellationException) throw error
        val timeout = TranslationFeedback.failureCode(error) == "TIMEOUT"
        val oversized = error is TranslationException.ApiError && error.inputTooLong &&
            error.httpCode in setOf(400, 413) &&
            (request.items.size > 1 || request.visionImageDataUrl != null || request.historyTurns.isNotEmpty())
        // Large fast pages already have two in-flight batches. Retry a timeout only once
        // per half without history. Avoid resubmitting a known-oversized payload unchanged.
        val split = (timeout && !alreadySplit) || oversized
        val temporary = error is TranslationException.NetworkError ||
            error is TranslationException.ApiError && error.httpCode in setOf(502, 503)
        if ((!split && !timeout && !temporary) || request.items.isEmpty() ||
            request.items.size != request.texts.size || !taken.compareAndSet(false, true)) return failed
        suspend fun check() {
            currentCoroutineContext().ensureActive()
            if (!isStillValid()) throw CancellationException("stale_translation_version")
        }
        check()
        // Do not make an overloaded gateway handle two simultaneous retries.
        if (!split && !timeout) delay(300L)
        check()
        val batches = if (split && request.items.size >= 2) balancedHalves(request.items) else listOf(request.items)
        onRecovery(request.items.size, batches.size)
        return try {
            coroutineScope {
                suspend fun runPart(items: List<TranslationItem>): List<String> {
                    check()
                    val part = request.copy(items = items, texts = items.map { it.text },
                        historyTurns = emptyList(), visionImageDataUrl = null)
                    val result = retry(part).getOrElse {
                        if (it is CancellationException) throw it
                        throw Abort(it)
                    }
                    check()
                    if (result.size != items.size || result.any { it.isBlank() }) {
                        throw Abort(TranslationException.ParseError("在线重试返回的条目不完整"))
                    }
                    return result
                }
                // A 413 can still need smaller pieces. Never fan two lanes out to four.
                val answers = if (alreadySplit) batches.map { runPart(it) }
                    else batches.map { async { runPart(it) } }.awaitAll()
                check()
                Result.success(answers.flatten())
            }
        } catch (abort: Abort) {
            check()
            Result.failure(abort.error)
        }
    }
}
