package com.screentrans.app.translator

/** 仅存本进程中已确认的降级。键由调用方从解析后的 URL 分量构造，不保留鉴权、查询或片段。 */
internal object OnlineEndpointCapabilityCache {
    private const val MAX_ENTRIES = 64

    data class Key(val host: String, val port: Int, val path: String, val modelId: String)

    data class Capabilities(
        val supportsResponseFormat: Boolean = true,
        val supportsVision: Boolean = true,
        val supportsReasoningEffort: Boolean = true,
        val supportsStreaming: Boolean = true
    )

    private val defaults = Capabilities()
    private val entries = object : LinkedHashMap<Key, Capabilities>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Capabilities>): Boolean =
            size > MAX_ENTRIES
    }

    @Synchronized
    operator fun get(key: Key): Capabilities = entries[key] ?: defaults

    // 在锁内合并，避免并发翻页时较晚完成的请求覆盖另一条降级记录。
    @Synchronized
    fun markUnsupported(
        key: Key,
        responseFormat: Boolean = false,
        vision: Boolean = false,
        reasoningEffort: Boolean = false,
        streaming: Boolean = false
    ) {
        val current = entries[key] ?: defaults
        entries[key] = Capabilities(
            supportsResponseFormat = current.supportsResponseFormat && !responseFormat,
            supportsVision = current.supportsVision && !vision,
            supportsReasoningEffort = current.supportsReasoningEffort && !reasoningEffort,
            supportsStreaming = current.supportsStreaming && !streaming
        )
    }

    @Synchronized
    fun clearForTests() = entries.clear()
}
