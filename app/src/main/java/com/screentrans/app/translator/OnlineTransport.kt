package com.screentrans.app.translator

import com.screentrans.app.model.TranslationItem
import com.screentrans.app.model.TranslationRequest
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Response

/** Canonical frame + slot IDs. Never reuse an alias across frames. Both parsers
 * validate wire IDs as usual. Bind previews to local IDs before exposing them. */
internal class CompactPageIds private constructor(
    val request: TranslationRequest,
    private val originals: Map<String, String>
) {
    fun restore(observer: TranslationStreamObserver): TranslationStreamObserver =
        object : TranslationStreamObserver by observer {
            override suspend fun onBubble(id: String, text: String) {
                val local = originals[id] ?: throw TranslationException.ParseError("未知的气泡编号")
                observer.onBubble(local, text)
            }
        }

    companion object {
        private val canonical = Regex("""f(0|[1-9][0-9]{0,18})_r(0|[1-9][0-9]{0,8})""")
        private fun compact(id: String): String? {
            val parts = canonical.matchEntire(id) ?: return null
            var frame = parts.groupValues[1].toLongOrNull() ?: return null
            val prefix = StringBuilder()
            do {
                prefix.append('A' + (frame % 26).toInt())
                frame /= 26
            } while (frame > 0)
            return prefix.reverse().append(parts.groupValues[2]).toString()
        }

        fun create(source: TranslationRequest): CompactPageIds? {
            if (source.items.isEmpty() || source.items.size != source.texts.size ||
                !source.visionImageDataUrl.isNullOrBlank()) return null
            val originals = linkedMapOf<String, String>()
            val items = source.items.mapIndexed { index, item ->
                if (item.text != source.texts[index]) return null
                val alias = compact(item.regionId) ?: return null
                if (originals.put(alias, item.regionId) != null) return null
                item.copy(regionId = alias)
            }
            // Never let a custom history key look like a key on the current page.
            fun encode(list: List<TranslationItem>): List<TranslationItem>? = list.map { item ->
                val alias = compact(item.regionId) ?: return null
                if (alias in originals) return null
                item.copy(regionId = alias)
            }
            val history = source.historyTurns.map { turn ->
                turn.copy(items = encode(turn.items) ?: return null,
                    translations = encode(turn.translations) ?: return null)
            }
            return CompactPageIds(source.copy(items = items, historyTurns = history), originals)
        }
    }
}

/** One sample per actual OkHttp Call, including a retry. No URL, text, key, or error message. */
internal data class HttpSample(
    val startNs: Long, val endNs: Long, val headersNs: Long?, val count: Int,
    val stream: Boolean, val head: Boolean, val completed: Boolean, val idChars: Int,
    val status: Int, val failure: String?,
    val uploadStarted: Boolean = false, val uploaded: Boolean = false
)

/** Share the safe client's pool, dispatcher, timeouts and DNS policy. */
internal class HttpTimings(
    private val head: Boolean,
    private val report: (HttpSample) -> Unit
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<HttpTimings>

    fun observe(client: OkHttpClient, count: Int, stream: Boolean, idChars: Int): OkHttpClient {
        val observer = object : EventListener() {
            private val finished = AtomicBoolean()
            @Volatile private var start: Long? = null
            @Volatile private var headers: Long? = null
            @Volatile private var status = 0
            @Volatile private var uploading = false
            @Volatile private var uploaded = false
            override fun requestBodyStart(call: Call) { uploading = true }
            override fun requestBodyEnd(call: Call, byteCount: Long) { uploaded = true }
            override fun callStart(call: Call) { start = System.nanoTime() }
            override fun responseHeadersEnd(call: Call, response: Response) {
                headers = System.nanoTime()
                status = response.code
            }
            private fun finish(ok: Boolean, failure: String? = null) {
                val end = System.nanoTime()
                val begin = start ?: return
                if (!finished.compareAndSet(false, true)) return
                try {
                    report(HttpSample(begin, end, headers, count, stream, head, ok, idChars, status, failure, uploading, uploaded))
                } catch (_: Exception) {
                    // An observation must not affect response handling.
                }
            }
            override fun callEnd(call: Call) = finish(true)
            override fun callFailed(call: Call, ioe: IOException) = finish(false, when {
                ioe is java.io.InterruptedIOException -> "TIMEOUT"
                call.isCanceled() -> "CANCELLED"
                ioe is java.net.UnknownHostException -> "DNS"
                ioe is java.net.ConnectException -> "CONNECT"
                else -> "IO"
            })
        }
        return client.newBuilder().eventListener(observer).build()
    }
}
