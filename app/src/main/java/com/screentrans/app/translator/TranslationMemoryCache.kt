package com.screentrans.app.translator

/** 按访问顺序淘汰旧译文。读取也会改变顺序，因此所有操作都使用同一把锁。 */
class TranslationMemoryCache(private val maxSize: Int = 500) {
    init {
        require(maxSize >= 0) { "缓存容量不能为负数" }
    }

    // 用四个字段表示 providerId|source|target|normalizedText，避免原文中的分隔符产生歧义。
    private data class Key(
        val providerId: String,
        val source: String,
        val target: String,
        val normalizedText: String
    )

    private val entries = LinkedHashMap<Key, String>(16, 0.75f, true)

    @Synchronized
    fun get(providerId: String, source: String, target: String, text: String): String? =
        entries[Key(providerId, source, target, normalize(text))]

    @Synchronized
    fun put(providerId: String, source: String, target: String, text: String, translation: String) {
        // 请求过滤时的空占位和空白译文不能成为后续页面的缓存命中。
        if (translation.isBlank()) return
        entries[Key(providerId, source, target, normalize(text))] = translation
        if (entries.size > maxSize) {
            entries.remove(entries.keys.first())
        }
    }

    @Synchronized
    fun clear() = entries.clear()

    @Synchronized
    fun size(): Int = entries.size

    internal companion object {
        private val whitespace = Regex("""[\s\p{Z}]+""")

        // 忽略 OCR 换行和连续空白的波动，保留大小写和标点。发送给引擎的仍是原文。
        fun normalize(text: String): String = text.trim().replace(whitespace, " ")
    }
}
