package com.screentrans.app.translator

import com.screentrans.app.model.LangCode
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.TextRegion
import com.screentrans.app.model.TranslationItem
import com.screentrans.app.model.TranslationRequest
import com.screentrans.app.model.TranslatorConfig
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** An early request never owns cache, history, UI or offline fallback. If IDs are
 * renumbered by the final OCR pass, only an exact frame/text/geometry match can bind. */
internal class EarlyTranslation(
    private val request: TranslationRequest,
    private val options: TranslatorConfig,
    private val generation: Long,
    regions: List<TextRegion>,
    private val response: Deferred<Result<List<String>>>,
    private val usage: () -> Usage = { Usage() }
) {
    // Store only the counts from the assembled request. Do not retain its messages.
    internal data class Usage(val pages: Int = 0, val terms: Int = 0, val reused: Int = 0)
    private data class Proof(
        val frame: Long, val text: String, val bounds: PixelBox,
        val lines: List<PixelBox>, val source: String
    )
    private fun proof(r: TextRegion, item: TranslationItem) =
        Proof(r.frameId, item.text, r.sourceBoundsInFrame, r.sourceLineBoxesInFrame, r.rawOcrText)
    private val proofs = regions.associateBy { it.regionId }.let { byId ->
        request.items.map { proof(byId.getValue(it.regionId), it) }
    }

    fun cancel() = response.cancel()

    fun confirm(
        finalRegions: List<TextRegion>,
        items: List<TranslationItem>,
        approvedLanguages: Map<String, LangCode>,
        sourceSignature: (LangCode) -> String? = { null },
        onMatch: (Int, Int) -> Unit = { _, _ -> }
    ): Confirmed? {
        val final = finalRegions.associateBy { it.regionId }
        val matched = linkedMapOf<String, Int>()
        for (item in items) {
            val region = final[item.regionId] ?: continue
            val index = proofs.indexOf(proof(region, item))
            if (index < 0 || approvedLanguages[item.regionId] != request.sourceLang) continue
            matched[TranslationMemoryCache.normalize(item.text)] = index
        }
        if (matched.isEmpty()) {
            onMatch(0, proofs.size)
            cancel()
            return null
        }
        return Confirmed(this, matched, onMatch, sourceSignature(request.sourceLang))
    }

    /** Passed only into the final, version-checked page translation coroutine. */
    internal class Confirmed(
        private val early: EarlyTranslation,
        private val matched: Map<String, Int>,
        private val onMatch: (Int, Int) -> Unit,
        val sourcePageSignature: String?
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Confirmed>
        var acceptedUsage: Usage? = null
            private set

        // Result.failure alone would let the other half keep streaming or retrying.
        // A non-cancellation failure stops both halves of the local structured scope.
        private class AbortJoin(val error: Throwable) : RuntimeException()

        suspend fun join(
            pending: TranslationRequest,
            config: TranslatorConfig,
            historyGeneration: Long,
            preview: TranslationStreamObserver?,
            verifySourceHistory: (TranslationRequest) -> Boolean = { false },
            send: suspend (TranslationRequest, TranslationStreamObserver?) -> Result<List<String>>
        ): Result<List<String>> {
            acceptedUsage = null
            val first = early.request
            val compatible = config == early.options && historyGeneration == early.generation &&
                pending.targetLang == first.targetLang &&
                (pending.sourceLang == first.sourceLang || pending.sourceLang == LangCode.AUTO) &&
                pending.visionImageDataUrl == null && pending.glossary == first.glossary &&
                pending.glossaryTerms == first.glossaryTerms && pending.glossaryMode == first.glossaryMode &&
                // AUTO history cannot prove the head's source-language history, even if both look empty.
                (if (pending.sourceLang == LangCode.AUTO && config.historyContextEnabled && config.historyMaxPages > 0)
                    verifySourceHistory(first) else pending.historyTurns == first.historyTurns)
            val indexed = if (compatible) pending.items.mapNotNull { item ->
                val i = matched[TranslationMemoryCache.normalize(item.text)] ?: return@mapNotNull null
                if (item.text != first.texts[i]) return@mapNotNull null
                item to i
            }.toMap() else emptyMap()
            onMatch(indexed.size, first.items.size)
            if (indexed.isEmpty()) {
                early.cancel()
                return send(pending, preview)
            }
            val rest = pending.items.filterNot { it in indexed }
            fun subset(items: List<TranslationItem>) =
                pending.copy(items = items, texts = items.map { it.text })
            return try {
                coroutineScope {
                    val bridge = preview?.let { JoinedPreview(it) }
                    val lead = async {
                        try {
                            val answers = try {
                                val response = early.response.await()
                                val failure = response.exceptionOrNull()
                                if (config.onlineOnlyEnabled &&
                                    (failure is TranslationException.ApiError && failure.httpCode in setOf(401, 403, 429) ||
                                        failure is TranslationException.ParseError && failure.refused)) {
                                    throw AbortJoin(failure)
                                }
                                response.getOrNull()
                            } catch (cancelled: CancellationException) {
                                // Independent speculation can be cancelled. A cancelled page must never retry.
                                currentCoroutineContext().ensureActive()
                                null
                            }
                            currentCoroutineContext().ensureActive()
                            val accepted = if (answers?.size == first.items.size) {
                                acceptedUsage = early.usage().copy(reused = indexed.size)
                                indexed.mapValues { answers[it.value] }
                            } else {
                                // Recover only approved IDs in parallel with the remaining batch.
                                val items = indexed.keys.toList()
                                val retried = send(subset(items), null).getOrElse {
                                    throw AbortJoin(it)
                                }
                                if (retried.size != items.size) {
                                    throw AbortJoin(TranslationException.ParseError("提前翻译区域数量不符"))
                                }
                                items.zip(retried).toMap()
                            }
                            currentCoroutineContext().ensureActive()
                            bridge?.accept(accepted)
                            accepted
                        } catch (cancelled: CancellationException) {
                            // A stale-version check can throw even while this child is active.
                            // Propagate that cancellation promptly to the still-running tail.
                            currentCoroutineContext().ensureActive()
                            throw AbortJoin(cancelled)
                        }
                    }
                    // Start the tail without waiting for the early response.
                    currentCoroutineContext().ensureActive()
                    val tail = if (rest.isEmpty()) {
                        bridge?.onAttemptStart()
                        emptyList()
                    } else {
                        send(subset(rest), bridge).getOrElse { throw AbortJoin(it) }
                    }
                    if (tail.size != rest.size) {
                        throw AbortJoin(TranslationException.ParseError("剩余区域译文数量不符"))
                    }
                    val all = lead.await() + rest.zip(tail)
                    Result.success(pending.items.map { all.getValue(it) })
                }
            } catch (failure: AbortJoin) {
                early.cancel()
                currentCoroutineContext().ensureActive()
                if (failure.error is CancellationException) throw failure.error
                Result.failure(failure.error)
            } catch (cancelled: CancellationException) {
                early.cancel()
                throw cancelled
            }
        }
    }

    /** A tail retry must roll back every window, then replay already validated head
     * items in the new attempt. No observer methods may race on two dispatchers. */
    private class JoinedPreview(private val sink: TranslationStreamObserver) : TranslationStreamObserver {
        private val mutex = Mutex()
        private var open = false
        private var accepted = emptyMap<TranslationItem, String>()

        suspend fun accept(values: Map<TranslationItem, String>) = mutex.withLock {
            accepted = values
            if (open) emit()
        }
        private suspend fun emit() {
            for ((item, text) in accepted) sink.onBubble(item.regionId, text)
        }
        override suspend fun onAttemptStart(): Boolean = mutex.withLock {
            sink.onAttemptStart()
            open = true
            emit()
            // Head may arrive after this function and before the first tail token.
            true
        }
        override suspend fun onBubble(id: String, text: String) = mutex.withLock {
            if (open) sink.onBubble(id, text)
        }
        override suspend fun onRollback() = mutex.withLock {
            open = false
            sink.onRollback()
        }
    }
}
