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
internal class OnlineRecovery {
    private val taken = AtomicBoolean()
    private class Abort(val error: Throwable) : RuntimeException()

    private fun parts(items: List<TranslationItem>, split: Boolean): List<List<TranslationItem>> {
        if (!split || items.size < 2) return listOf(items)
        val total = items.sumOf { 4L + it.text.length }
        var prefix = 0L
        val cut = (1 until items.size).minBy { at ->
            prefix += 4L + items[at - 1].text.length
            kotlin.math.abs(2L * prefix - total)
        }
        return listOf(items.take(cut), items.drop(cut))
    }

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
        val split = timeout || oversized
        val temporary = error is TranslationException.NetworkError ||
            error is TranslationException.ApiError && error.httpCode in setOf(502, 503)
        if ((!split && !temporary) || request.items.isEmpty() ||
            request.items.size != request.texts.size || !taken.compareAndSet(false, true)) return failed
        suspend fun check() {
            currentCoroutineContext().ensureActive()
            if (!isStillValid()) throw CancellationException("stale_translation_version")
        }
        check()
        // Do not make an overloaded gateway handle two simultaneous retries.
        if (!split) delay(300L)
        check()
        val batches = parts(request.items, split)
        onRecovery(request.items.size, batches.size)
        return try {
            coroutineScope {
                val answers = batches.map { items ->
                    async {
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
                        result
                    }
                }.awaitAll()
                check()
                Result.success(answers.flatten())
            }
        } catch (abort: Abort) {
            check()
            Result.failure(abort.error)
        }
    }
}
