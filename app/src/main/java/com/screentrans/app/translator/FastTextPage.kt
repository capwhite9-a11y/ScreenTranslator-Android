package com.screentrans.app.translator

import com.screentrans.app.model.ApiProtocol
import com.screentrans.app.model.TranslationItem
import com.screentrans.app.model.TranslationRequest
import com.screentrans.app.model.TranslatorConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.abs

/** Applied only after filtering, deduplication and cache lookup. Never split an individual bubble. */
internal object FastTextPage {
    fun enabled(c: TranslatorConfig) =
        c.enabled && c.fastTextEnabled && c.protocol == ApiProtocol.OPENAI_COMPAT

    fun effective(c: TranslatorConfig): TranslatorConfig = if (!enabled(c)) c else c.copy(
        visionContextEnabled = false,
        autoGlossaryExtractEnabled = false,
        earlyTranslationEnabled = false,
        historyMaxPages = c.historyMaxPages.coerceIn(0, 1),
        historyContextEnabled = c.historyContextEnabled && c.historyMaxPages > 0
    )

    // Keep ordinary pages in one request. Also handle fewer, unusually long paragraphs.
    fun shouldSplit(items: List<TranslationItem>): Boolean =
        items.size >= 14 || (items.size >= 6 && items.sumOf { it.text.length.toLong() } >= 260L)

    private class Abort(val failure: Throwable) : RuntimeException()

    suspend fun translate(
        request: TranslationRequest,
        observer: TranslationStreamObserver?,
        send: suspend (TranslationRequest, TranslationStreamObserver?) -> Result<List<String>>
    ): Result<List<String>> {
        val preview = observer?.let { SharedPreview(it) }
        return try {
            coroutineScope {
                val answers = balancedHalves(request.items).map { group ->
                    async {
                        currentCoroutineContext().ensureActive()
                        val part = request.copy(items = group, texts = group.map { it.text })
                        val result = send(part, preview).getOrElse { throw Abort(it) }
                        if (result.size != group.size || result.any { it.isBlank() }) {
                            throw Abort(TranslationException.ParseError("并行批次返回不完整"))
                        }
                        result
                    }
                }.awaitAll()
                currentCoroutineContext().ensureActive()
                // awaitAll preserves the original contiguous order even when the second call wins.
                Result.success(answers.flatten())
            }
        } catch (abort: Abort) {
            currentCoroutineContext().ensureActive()
            if (abort.failure is CancellationException) throw abort.failure
            Result.failure(abort.failure)
        }
    }

    // Both streams refer to the same page. Replay cached bubbles once. After either stream
    // rolls back, wait for the validated final page instead of showing a stale partial view.
    private class SharedPreview(private val sink: TranslationStreamObserver) : TranslationStreamObserver {
        private val mutex = Mutex()
        private var started = false
        private var stopped = false

        override suspend fun onAttemptStart(): Boolean = mutex.withLock {
            if (stopped) return@withLock false
            if (!started) {
                sink.onAttemptStart()
                started = true
            }
            true
        }

        override suspend fun onBubble(id: String, text: String) = mutex.withLock {
            if (!stopped) sink.onBubble(id, text)
        }

        override suspend fun onRollback() = mutex.withLock {
            if (!stopped) {
                stopped = true
                sink.onRollback()
            }
        }
    }
}

/** Split at the nearest text-weight midpoint, preserving reading order and both nonempty sides. */
internal fun balancedHalves(items: List<TranslationItem>): List<List<TranslationItem>> {
    require(items.size >= 2)
    val total = items.sumOf { 4L + it.text.length }
    var prefix = 0L
    var best = Long.MAX_VALUE
    var cut = 1
    for (at in 1 until items.size) {
        prefix += 4L + items[at - 1].text.length
        val distance = abs(2L * prefix - total)
        if (distance < best) {
            best = distance
            cut = at
        }
    }
    return listOf(items.take(cut), items.drop(cut))
}
