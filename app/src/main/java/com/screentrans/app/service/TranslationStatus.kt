package com.screentrans.app.service

import com.screentrans.app.translator.RegionTranslationOutcome
import com.screentrans.app.translator.HttpSample
import com.screentrans.app.translator.TranslationFeedback.TimeoutStage

/** Only fixed UI labels are retained. A result never applies to settings saved later. */
internal data class TranslationStatus(private val revision: Long, private val label: String) {
    fun labelFor(currentRevision: Long): String? = label.takeIf { revision == currentRevision && it.isNotBlank() }
}

/** A source label by itself cannot distinguish a cache-only page from a new API call. */
internal fun RegionTranslationOutcome.cacheLabel(): String? = when {
    cachedRegionIds.isEmpty() -> null
    requestedInputsById.isEmpty() && translationsById.isNotEmpty() &&
        cachedRegionIds.containsAll(translationsById.keys) -> "全部来自缓存"
    else -> "缓存${cachedRegionIds.size}处"
}

/** One clean capture, including any speculative, parallel or recovery calls. No user data. */
internal class PageHttpStatus {
    private var start = Long.MAX_VALUE
    private var end = Long.MIN_VALUE
    private var calls = 0
    @Volatile var timeout: TimeoutStage? = null
        private set

    @Synchronized
    fun record(sample: HttpSample) {
        calls++
        start = minOf(start, sample.startNs)
        end = maxOf(end, sample.endNs)
        timeout = when {
            sample.status == 504 -> TimeoutStage.GATEWAY
            sample.status == 408 -> TimeoutStage.REQUEST
            sample.failure != "TIMEOUT" -> timeout
            sample.headersNs != null -> TimeoutStage.READ
            sample.uploaded -> TimeoutStage.WAIT
            sample.uploadStarted -> TimeoutStage.WRITE
            else -> TimeoutStage.CONNECT
        }
    }

    @Synchronized
    fun label(): String? {
        if (calls == 0) return null
        val millis = (end - start).coerceAtLeast(0L) / 1_000_000L
        return "请求${calls}次 · ${millis}毫秒" + (timeout?.let { " · ${it.label}" } ?: "")
    }
}
