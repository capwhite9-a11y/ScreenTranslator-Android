package com.screentrans.app.translator

import com.screentrans.app.model.ApiProtocol
import com.screentrans.app.model.LangCode
import com.screentrans.app.model.TranslationItem
import com.screentrans.app.model.TranslationRequest
import com.screentrans.app.model.TranslatorConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Shared across the final tail, a recovered head and the quality pass. */
internal class PageRepairBudget(
    private val emit: ((OnlineRequestStageTiming) -> Unit)?
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<PageRepairBudget>
    private val taken = AtomicBoolean()
    fun tryClaim(): Boolean = taken.compareAndSet(false, true)
    // Observes the final streamed batch only. Does not consume a repair or change its budget.
    fun reportIssue(reason: AttemptIssue, attempt: Int, count: Int) {
        try {
            emit?.invoke(OnlineRequestStageTiming(
                "API_ATTEMPT_ISSUE", count, attemptCount = attempt, success = false, failureKind = reason.name
            ))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Diagnostic failure must not change translation or retry behavior.
        }
    }

    fun outcome(candidates: Int, accepted: Int) {
        try {
            emit?.invoke(OnlineRequestStageTiming(
                "API_REPAIR_DECISION", candidates, acceptedCount = accepted
            ))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // An observer cannot change billing or the translated page.
        }
    }
    fun report(missing: Boolean, count: Int, start: Long, success: Boolean) {
        try {
            emit?.invoke(OnlineRequestStageTiming(
                if (missing) "API_REPAIR_MISSING" else "API_REPAIR_QUALITY",
                count, (System.nanoTime() - start) / 1_000_000L, success = success
            ))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Diagnostics must not alter the result.
        }
    }
}

/** One optional, bounded quality pass per validated page, after joining all parallel batches. */
internal object OnlinePageRepair {
    private const val LIMIT_MS = 2_000L

    private fun Char.isKana() = this in 'ぁ'..'ゖ' || this in 'ァ'..'ヺ' || this in 'ｦ'..'ﾝ'
    private fun Char.isHangul() = this in '가'..'힣'
    private fun Char.isHan() = this in '㐀'..'鿿' || this in '豈'..'﫿'

    // Only trim marks around a standalone term. A word inside a sentence or a numeric
    // separator must never exempt the rest of the sentence from quality checks.
    private fun String.trimDialogueEdges(): String = trim {
        it.isWhitespace() || it in ".,!?:;。、，！？：；…‥⋯｡､「」『』【】（）()[]〈〉《》“”‘’"
    }

    private fun glossaryMatch(source: String, result: String, glossary: Map<String, String>): Boolean {
        if (glossary.isEmpty()) return false
        val expected = glossary[source.trim()] ?: glossary[source.trimDialogueEdges()] ?: return false
        return expected.isNotBlank() && (expected == result.trim() || expected == result.trimDialogueEdges())
    }

    /** The API changed one Japanese spelling to another without delivering Chinese.
     * Exact echoes have their own rules below. Do not guess from numbers, Latin names,
     * punctuation changes, an isolated effect glyph or a glossary spelling. */
    internal fun changedKanaOnly(
        source: String, result: String, target: LangCode, glossary: Map<String, String> = emptyMap()
    ): Boolean {
        if (target != LangCode.ZH_CN && target != LangCode.ZH_TW) return false
        val src = source.filter(Char::isLetterOrDigit)
        val dst = result.filter(Char::isLetterOrDigit)
        // Prolonged marks do not raise a short effect above the minimum. Three- or
        // four-katakana variants may be a name or a sound rather than dialogue.
        if (src.none { it in 'ぁ'..'ゖ' || it.isHan() } && src.count { it.isKana() } <= 4) return false
        return src.count { it.isKana() || it.isHan() } >= 3 && src.count { it.isKana() } >= 2 &&
            src.all { it.isKana() || it.isHan() || it == 'ー' || it == 'ｰ' } &&
            dst.count { it.isKana() } >= 2 && dst.all { it.isKana() || it == 'ー' || it == 'ｰ' } &&
            src != dst && !isKanaHangulPunctuationEcho(source, result) &&
            !glossaryMatch(source, result, glossary)
    }

    internal fun needsRepair(
        source: String, result: String, target: LangCode, glossary: Map<String, String> = emptyMap()
    ): Boolean {
        if (target != LangCode.ZH_CN && target != LangCode.ZH_TW) return false
        val words = source.filter(Char::isLetterOrDigit)
        if (words.none { it.isKana() || it.isHangul() || it.isHan() }) return false
        val output = result.filter(Char::isLetterOrDigit)
        if (output.isEmpty() || isTranslationPlaceholder(result)) return true
        if (hasRunawayTranslation(source.filterNot(Char::isWhitespace), result.filterNot(Char::isWhitespace))) return true
        if (!isKanaHangulPunctuationEcho(source, result)) return changedKanaOnly(source, result, target, glossary)
        // Leave shared Han spellings, short names, acronyms and isolated sound glyphs alone.
        return words.any { it in 'ぁ'..'ゖ' } && words.length >= 3 ||
            words.count { it.isHangul() } >= 4 ||
            words.length >= 4 && words.any { it.isKana() } && source.any { it in "!?！？…〜～ーっッ" }
    }

    suspend fun improve(
        request: TranslationRequest,
        config: TranslatorConfig,
        original: List<String>,
        isStillValid: () -> Boolean,
        onHttpAttempt: ((Int) -> Unit)?,
        onAccepted: suspend (String, String) -> Unit
    ): List<String> {
        if (!config.repairTranslationEnabled || config.protocol != ApiProtocol.OPENAI_COMPAT ||
            request.items.size != original.size || original.isEmpty()) return original
        val indices = original.indices.filter { i ->
            val text = request.items[i].text
            needsRepair(text, original[i], request.targetLang, request.glossary) &&
                !glossaryMatch(text, text, request.glossary) &&
                !glossaryMatch(text, original[i], request.glossary)
        }
        if (indices.isEmpty()) return original
        val budget = currentCoroutineContext()[PageRepairBudget]
        val selected = indices.map { request.items[it] }
        val repaired = askOnce(
            request, selected, config, isStillValid, onHttpAttempt, false,
            "Translate these missed lines into natural Chinese. Render speech, cries and sound effects " +
                "with short Chinese words. Avoid repeated loops. Preserve appropriate names and glossary entries. Do not guess illegible text."
        ) ?: run {
            budget?.outcome(indices.size, 0)
            return original
        }
        var accepted = 0
        val out = original.toMutableList()
        for ((j, i) in indices.withIndex()) {
            val text = repaired[j].trim()
            val src = request.items[i]
            if (text.none { it.isHan() } || text.any { it.isKana() || it.isHangul() } ||
                translationDisplayIssue(src.text, text) != null ||
                hasRunawayTranslation(src.text.filterNot(Char::isWhitespace), text.filterNot(Char::isWhitespace))) continue
            currentCoroutineContext().ensureActive()
            if (!isStillValid()) throw CancellationException("stale_translation_version")
            out[i] = text
            ++accepted
            onAccepted(src.regionId, text)
        }
        budget?.outcome(indices.size, accepted)
        return out
    }

    /** Reuse only a syntactically complete, unambiguous proper subset. All other failures
     * retain the existing full-batch retry. No preview or partial record is committed here. */
    suspend fun missing(
        raw: String,
        request: TranslationRequest,
        config: TranslatorConfig,
        onHttpAttempt: ((Int) -> Unit)?
    ): Result<List<String>>? {
        if (!config.repairTranslationEnabled || request.items.size < 2 ||
            request.visionImageDataUrl != null || config.autoGlossaryExtractEnabled) return null
        val seen = linkedMapOf<String, String>()
        val reader = StreamingBubbleJson(request.items, config.apiKey.trim(), StreamPreview(object : TranslationStreamObserver {
            override suspend fun onBubble(id: String, text: String) { seen[id] = text }
            override suspend fun onRollback() { seen.clear() }
        }))
        try {
            reader.append(raw)
            reader.finish()
        } catch (_: JSONException) {
            return null
        } catch (_: TranslationException.ParseError) {
            return null
        }
        if (seen.isEmpty() || seen.size >= request.items.size) return null
        val valid = request.items.filter { it.regionId in seen }
        val checked = OnlineTranslationContract.parseAndValidateResponse(raw, valid.size, valid).getOrNull()
            ?: return null
        if (checked.translations != valid.map { seen[it.regionId] }) return null
        val missing = request.items.filterNot { it.regionId in seen }
        val recovered = askOnce(
            request, missing, config, { true }, onHttpAttempt, true,
            "These are missing items. Return exactly these current IDs, each once."
        ) ?: return Result.failure(TranslationException.ParseError("补译仍未完整返回对应区域"))
        missing.forEachIndexed { i, item -> seen[item.regionId] = recovered[i] }
        return Result.success(request.items.map { seen.getValue(it.regionId) })
    }

    private suspend fun askOnce(
        request: TranslationRequest,
        selected: List<TranslationItem>,
        config: TranslatorConfig,
        isStillValid: () -> Boolean,
        onHttpAttempt: ((Int) -> Unit)?,
        missing: Boolean,
        instruction: String
    ): List<String>? {
        currentCoroutineContext().ensureActive()
        val budget = currentCoroutineContext()[PageRepairBudget]
        if (budget?.tryClaim() == false) return null
        val started = System.nanoTime()
        val subset = request.copy(
            texts = selected.map { it.text }, items = selected, historyTurns = emptyList(),
            visionImageDataUrl = null
        )
        val options = config.copy(
            repairTranslationEnabled = false, earlyTranslationEnabled = false,
            visionContextEnabled = false, historyContextEnabled = false, autoGlossaryExtractEnabled = false,
            systemPrompt = listOf(config.systemPrompt.trim(), instruction).filter(String::isNotEmpty).joinToString("\n")
        )
        var sent = false
        val answer = withTimeoutOrNull(LIMIT_MS) {
            ConfigurableApiTranslator().translateBatchWithContext(
                subset, options, onHttpAttempt = { count ->
                    if (!isStillValid()) throw CancellationException("stale_translation_version")
                    if (sent || count != selected.size) throw TranslationException.ParseError("补译次数或条目不符")
                    sent = true
                    onHttpAttempt?.invoke(count)
                }
            ) {}.getOrNull()
        }
        currentCoroutineContext().ensureActive()
        if (!isStillValid()) throw CancellationException("stale_translation_version")
        val valid = answer?.takeIf { it.size == selected.size && it.none(String::isBlank) }
        if (sent) budget?.report(missing, selected.size, started, valid != null)
        return valid
    }
}
