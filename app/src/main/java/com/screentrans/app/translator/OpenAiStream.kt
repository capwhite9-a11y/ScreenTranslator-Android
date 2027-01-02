package com.screentrans.app.translator

import com.screentrans.app.model.TranslationItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okio.BufferedSource
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/** Provisional results only. The validated batch remains the sole authority for history and cache. */
interface TranslationStreamObserver {
    /** Return true if this attempt has already published cached items before the first byte. */
    suspend fun onAttemptStart(): Boolean = false
    suspend fun onBubble(id: String, text: String)
    suspend fun onRollback()
}

internal enum class AttemptIssue {
    SSE_EOF_OR_LIMIT, SSE_PARTIAL, SSE_SHAPE, ID_UNKNOWN, ID_DUPLICATE, CONTRACT, PARAM_FALLBACK
}

internal class StreamPreview(private val observer: TranslationStreamObserver) {
    var issue = AttemptIssue.SSE_SHAPE
        private set

    fun reject(reason: AttemptIssue): Nothing {
        issue = reason
        invalidStream()
    }

    private var hasPreview = false

    suspend fun beginAttempt() {
        rollback()
        issue = AttemptIssue.SSE_SHAPE
        hasPreview = observer.onAttemptStart()
    }

    suspend fun emit(id: String, text: String) {
        currentCoroutineContext().ensureActive()
        hasPreview = true
        observer.onBubble(id, text)
    }

    suspend fun rollback() {
        if (!hasPreview) return
        hasPreview = false
        withContext(NonCancellable) { observer.onRollback() }
    }
}

internal data class StreamPage(val content: String, val model: String?)
internal data class ChatResponse(val raw: RawHttpResponse, val page: StreamPage? = null)

private const val MAX_EVENT_BYTES = 1024L * 1024
private const val MAX_CONTENT_CHARS = 1024 * 1024

internal fun refusedResponse(): Nothing =
    throw TranslationException.ParseError("在线接口拒绝了请求", refused = true)

/** Some compatible gateways return ordered text blocks even for plain text
 * input. Never reinterpret tools, metadata, reasoning or a refusal as a translation.
 * The concatenated payload still has to pass normal validation of every region ID. */
internal fun chatTextContent(content: Any?): String {
    fun invalid(): Nothing = throw TranslationException.ParseError("在线接口未返回有效的文字内容")
    if (content is String) return content
    if (content !is JSONArray || content.length() == 0) invalid()
    val out = StringBuilder()
    for (index in 0 until content.length()) {
        val part = content.optJSONObject(index) ?: invalid()
        val type = part.optString("type")
        if (type == "refusal" || !part.isNull("refusal")) refusedResponse()
        if (type != "text" && type != "output_text") invalid()
        val text = part.opt("text") as? String ?: invalid()
        if (text.length > MAX_CONTENT_CHARS - out.length) invalid()
        out.append(text)
    }
    return out.toString()
}

private fun invalidStream(): Nothing =
    throw TranslationException.ParseError("在线流式响应不完整或格式无效")

/**
 * Runs on the translator's IO dispatcher. A child waiting on cancellation closes the socket
 * immediately, even while execute() or readUtf8LineStrict() is blocked waiting for bytes.
 */
internal suspend fun Call.readChatStream(
    items: List<TranslationItem>,
    secret: String,
    preview: StreamPreview
): ChatResponse = coroutineScope {
    val closed = CompletableDeferred<Unit>()
    launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            closed.await()
        } catch (e: CancellationException) {
            this@readChatStream.cancel()
            throw e
        }
    }
    try {
        currentCoroutineContext().ensureActive()
        execute().use { response ->
            val body = response.body
            if (!response.isSuccessful || body == null || !body.source().isEventStream()) {
                return@use ChatResponse(RawHttpResponse(response.code, body?.string().orEmpty()))
            }
            val decoder = OpenAiEvents(items, secret, preview)
            val page = try {
                decoder.read(body.source())
            } catch (_: JSONException) {
                invalidStream()
            } catch (_: java.io.EOFException) {
                preview.reject(AttemptIssue.SSE_EOF_OR_LIMIT)
            }
            ChatResponse(RawHttpResponse(response.code, ""), page)
        }
    } finally {
        closed.complete(Unit)
        currentCoroutineContext().ensureActive()
    }
}

// Some compatible gateways omit Content-Type or return ordinary JSON despite stream=true.
// Peek without consuming any bytes, including a possible UTF-8 BOM.
private fun BufferedSource.isEventStream(): Boolean {
    val probe = peek()
    if (probe.request(3) && probe.buffer[0] == 0xef.toByte() &&
        probe.buffer[1] == 0xbb.toByte() && probe.buffer[2] == 0xbf.toByte()
    ) probe.skip(3)
    var skipped = 0L
    while (!probe.exhausted()) {
        if (++skipped > MAX_EVENT_BYTES) invalidStream()
        when (probe.readByte().toInt().toChar()) {
            ' ', '\r', '\n', '\t' -> continue
            '{', '[' -> return false
            else -> return true
        }
    }
    return false
}

private class OpenAiEvents(
    items: List<TranslationItem>,
    secret: String,
    preview: StreamPreview
) {
    private val json = StreamingBubbleJson(items, secret, preview)
    private var model: String? = null
    private var finished = false

    suspend fun read(source: BufferedSource): StreamPage {
        val data = StringBuilder()
        var first = true
        while (true) {
            currentCoroutineContext().ensureActive()
            val raw = source.readUtf8LineStrict(MAX_EVENT_BYTES)
            val line = if (first) raw.removePrefix("\uFEFF") else raw
            first = false
            when {
                line.isEmpty() -> {
                    if (data.isEmpty()) continue
                    val payload = data.toString().trim()
                    data.setLength(0)
                    if (payload == "[DONE]") return StreamPage(json.finish(), model)
                    if (payload.isNotEmpty()) decode(JSONObject(payload))
                }
                line.startsWith("data:") -> {
                    if (data.length + line.length > MAX_EVENT_BYTES) invalidStream()
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(line.substring(5).removePrefix(" "))
                }
                line.startsWith("event:") && line.substring(6).trim() == "error" -> invalidStream()
            }
        }
    }

    private suspend fun decode(event: JSONObject) {
        if (!event.isNull("error")) {
            // A generic server error may be transient. Do not replay explicit
            // authentication, quota or policy failures wrapped in a 200 response.
            val error = event.optJSONObject("error")
            if (error != null && listOf("code", "type", "status").any { name ->
                    error.optString(name).lowercase() in setOf("401", "403", "429", "content_filter",
                        "content_policy_violation", "invalid_api_key", "permission_denied",
                        "authentication_error", "rate_limit_error", "rate_limit_exceeded", "insufficient_quota")
                }) refusedResponse()
            invalidStream()
        }
        if (model == null) model = ApiTestClient.extractResponseModel(event)
        val choices = event.optJSONArray("choices") ?: invalidStream()
        if (choices.length() == 0) return // usage-only event
        val choice = choices.optJSONObject(0) ?: invalidStream()
        if (choices.length() != 1 || choice.optInt("index", 0) != 0 || finished) invalidStream()
        if (choice.optString("finish_reason") == "content_filter") refusedResponse()
        val delta = choice.optJSONObject("delta")
        if (delta != null) {
            if (!delta.isNull("refusal")) refusedResponse()
            if (!delta.isNull("content")) json.append(chatTextContent(delta.opt("content")))
        } else if (!choice.isNull("delta") || choice.opt("finish_reason") != "stop") {
            invalidStream()
        }
        if (!choice.isNull("finish_reason")) {
            if (choice.opt("finish_reason") != "stop") invalidStream()
            finished = true
        }
    }
}

/**
 * Incremental tokenizer for the two requested ID-map shapes plus the legacy object array.
 * Only completed strings and completed legacy rows can emit. Metadata is skipped structurally;
 * markdown / thought-prefixed legacy responses go through the final contract only.
 */
internal class StreamingBubbleJson(
    items: List<TranslationItem>,
    private val secret: String,
    private val preview: StreamPreview
) {
    private enum class Scope { ROOT, MAP, ROWS, ROW, META }
    private enum class State { START, KEY, COLON, VALUE, END, DONE, LEGACY }
    private val byId = items.associateBy { it.regionId }
    private val ids = byId.keys
    private val seen = HashSet<String>()
    private val text = StringBuilder()
    private val scopes = mutableListOf<Scope>()
    private var state = State.START
    private var key = ""
    private var stringStart = -1
    private var rowStart = -1
    private var escaped = false
    private var wrapped = false
    private var metaDepth = 0
    private var afterComma = false
    private var termsSeen = false

    suspend fun append(chunk: String) {
        if (text.length + chunk.length > MAX_CONTENT_CHARS) invalidStream()
        for (ch in chunk) {
            text.append(ch)
            if (state == State.LEGACY) continue
            if (stringStart >= 0) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> {
                        val start = stringStart
                        stringStart = -1
                        if (metaDepth == 0) {
                            val value = JSONTokener(text.substring(start)).nextValue() as? String ?: invalidStream()
                            if (state == State.KEY) {
                                key = value
                                state = State.COLON
                            } else {
                                publish(key, value)
                                state = State.END
                            }
                        }
                    }
                    ch < ' ' -> invalidStream()
                }
                continue
            }
            if (metaDepth > 0) {
                when (ch) {
                    '"' -> stringStart = text.lastIndex
                    '{', '[' -> if (++metaDepth > 64) invalidStream()
                    '}', ']' -> if (--metaDepth == 0) {
                        val scope = scopes.removeAt(scopes.lastIndex)
                        if (scope == Scope.ROW) {
                            val row = text.substring(rowStart)
                            val id = JSONObject(row).opt("id") as? String ?: invalidStream()
                            val item = byId[id] ?: preview.reject(AttemptIssue.ID_UNKNOWN)
                            // Android's JSONObject silently overwrites duplicate keys. Check this
                            // entire row before emitting, including duplicate escaped IDs.
                            val parsed = OnlineTranslationContract.parseAndValidateResponse(
                                "[$row]", 1, listOf(item)
                            ).getOrNull() ?: invalidStream()
                            publish(id, parsed.translations.single())
                        }
                        state = State.END
                    }
                }
                continue
            }
            if (ch.isWhitespace()) continue
            val scope = scopes.lastOrNull()
            when {
                state == State.START -> when (ch) {
                    '{' -> open(Scope.ROOT)
                    '[' -> open(Scope.ROWS)
                    else -> state = State.LEGACY
                }
                ch == '}' || ch == ']' -> {
                    if (scope == null || (ch == ']') != (scope == Scope.ROWS) || afterComma ||
                        (state != State.END && !(scope == Scope.ROWS && state == State.VALUE))) invalidStream()
                    scopes.removeAt(scopes.lastIndex)
                    state = if (scopes.isEmpty()) State.DONE else State.END
                }
                state == State.KEY && ch == '"' -> {
                    afterComma = false
                    stringStart = text.lastIndex
                }
                state == State.COLON && ch == ':' -> state = State.VALUE
                state == State.END && ch == ',' -> {
                    afterComma = true
                    state = if (scope == Scope.ROWS) State.VALUE else State.KEY
                }
                state == State.VALUE -> {
                    afterComma = false
                    when {
                        scope == Scope.ROWS && ch == '{' -> {
                            rowStart = text.lastIndex
                            open(Scope.ROW)
                        }
                        scope == Scope.ROWS && ch == '"' && ids.size == 1 -> {
                            key = ids.single()
                            stringStart = text.lastIndex
                        }
                        scope == Scope.ROOT && key == "translations" && ch in "{[" -> {
                            if (wrapped || seen.isNotEmpty()) invalidStream()
                            wrapped = true
                            open(if (ch == '{') Scope.MAP else Scope.ROWS)
                        }
                        scope == Scope.ROOT && key == "new_terms" && key !in ids && ch == '[' -> {
                            if (termsSeen) invalidStream()
                            termsSeen = true
                            open(Scope.META)
                        }
                        ch == '"' && scope != Scope.ROWS && !(scope == Scope.ROOT && wrapped) ->
                            stringStart = text.lastIndex
                        else -> invalidStream()
                    }
                }
                else -> invalidStream()
            }
        }
    }

    private fun open(scope: Scope) {
        scopes.add(scope)
        when (scope) {
            Scope.ROOT, Scope.MAP -> state = State.KEY
            Scope.ROWS -> state = State.VALUE
            Scope.ROW, Scope.META -> metaDepth = 1
        }
    }

    private suspend fun publish(id: String, value: String) {
        if (id !in ids) preview.reject(AttemptIssue.ID_UNKNOWN)
        if (!seen.add(id)) preview.reject(AttemptIssue.ID_DUPLICATE)
        if (value.isBlank() || (secret.isNotEmpty() && value.contains(secret))) invalidStream()
        // The final compatibility parser strips model-inserted thought blocks and code fences.
        // Defer ambiguous values so raw thought text cannot appear on the overlay.
        if (!value.contains("<think>", ignoreCase = true) && !value.contains("```")) preview.emit(id, value)
    }

    fun finish(): String {
        // [DONE] terminates transport. An intact JSON subset may be repaired, but the
        // downstream response contract must still establish the full ID bijection.
        if (state != State.LEGACY && state != State.DONE) preview.reject(AttemptIssue.SSE_PARTIAL)
        return text.toString()
    }
}
