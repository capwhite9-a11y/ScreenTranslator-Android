package com.screentrans.app.translator

import com.screentrans.app.model.GlossaryTerm
import java.util.Locale
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

data class GlossaryDraftCandidate(val src: String, val dst: String, val note: String = "")

enum class GlossaryDraftStatus { PENDING, ACCEPTED, IGNORED }

data class GlossaryDraftEntry(
    val src: String,
    val dst: String,
    val note: String = "",
    val seenCount: Int = 1,
    val status: GlossaryDraftStatus = GlossaryDraftStatus.PENDING,
    val updatedAtMs: Long = 0L
)

private fun draftKey(src: String) = src.trim().lowercase(Locale.ROOT)

/** 每批候选只索引一次正式术语，归一化规则与 TranslationGlossary 一致。 */
class GlossaryDraftFilter(existingFormalTerms: List<GlossaryTerm> = emptyList()) {
    private val formalKeys = existingFormalTerms.mapTo(HashSet()) { draftKey(it.source) }

    fun accepts(candidate: GlossaryDraftCandidate): Boolean {
        val src = candidate.src.trim()
        val dst = candidate.dst.trim()
        return isTerm(src) && isTerm(dst) && !src.equals(dst, ignoreCase = true) &&
            draftKey(src) !in formalKeys
    }

    private fun isTerm(text: String): Boolean =
        text.length in 2..24 && text.any { it.isLetter() } &&
            text.none { it == '\r' || it == '\n' || it == '\t' } && draftKey(text) !in STOP_WORDS

    private companion object {
        val STOP_WORDS = setOf(
            "私", "僕", "俺", "あなた", "あんた", "君", "彼", "彼女", "これ", "それ", "あれ", "ここ", "そこ", "はい", "いいえ",
            "わたし", "ぼく", "おれ", "うん", "ううん", "あそこ", "彼ら", "私たち",
            "나", "너", "저", "그", "그녀", "우리", "여기", "거기", "네", "아니", "저기", "당신", "그들", "아니요",
            "我", "你", "他", "她", "它", "我们", "你们", "他们", "她们", "它们", "这里", "那里", "这个", "那个", "好的", "是的",
            "我們", "你們", "他們", "她們", "它們", "這裡", "那裡", "這個", "那個",
            "i", "you", "he", "she", "it", "we", "they", "me", "him", "her", "this", "that", "yes", "no",
            "us", "them", "my", "your", "his", "its", "our", "their", "here", "there", "hey", "oh", "ok", "okay"
        )
    }
}

/** 只管理本地草稿；持久化快照和追加正式术语均由调用方负责。 */
class GlossaryDraftStore(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val maxEntries: Int = 200
) {
    private val entries = linkedMapOf<String, GlossaryDraftEntry>()

    /** 返回本批保留下来的待确认词条新增或累计出现的次数，同一原词可计多次。 */
    @Synchronized
    fun ingestCandidates(
        candidates: List<GlossaryDraftCandidate>,
        existingFormalTerms: List<GlossaryTerm> = emptyList()
    ): Int {
        if (maxEntries <= 0 || candidates.isEmpty()) return 0
        val filter = GlossaryDraftFilter(existingFormalTerms)
        val updates = mutableMapOf<String, Int>()
        for (candidate in candidates) {
            if (!filter.accepts(candidate)) continue
            val key = draftKey(candidate.src)
            val previous = entries[key]
            if (previous != null && previous.status != GlossaryDraftStatus.PENDING) continue
            entries[key] = GlossaryDraftEntry(
                src = previous?.src ?: candidate.src.trim(),
                dst = candidate.dst.trim(),
                note = candidate.note.trim().ifEmpty { previous?.note.orEmpty() },
                seenCount = if (previous?.seenCount == Int.MAX_VALUE) Int.MAX_VALUE else (previous?.seenCount ?: 0) + 1,
                updatedAtMs = clockMs()
            )
            updates[key] = (updates[key] ?: 0) + 1
        }
        // 先合并整批再淘汰，让同一页多次出现的新词也能按真实频次参与排序。
        enforceLimit()
        return updates.entries.sumOf { (key, count) -> if (key in entries) count else 0 }
    }

    @Synchronized
    fun pendingDrafts(): List<GlossaryDraftEntry> = entries.values
        .filter { it.status == GlossaryDraftStatus.PENDING }
        .sortedWith(compareByDescending<GlossaryDraftEntry> { it.seenCount }.thenByDescending { it.updatedAtMs })

    @Synchronized
    fun allDrafts(): List<GlossaryDraftEntry> = entries.values.toList()

    @Synchronized
    fun acceptDraft(src: String, editedDst: String? = null, editedNote: String? = null): String? {
        val key = draftKey(src)
        val entry = entries[key] ?: return null
        if (entry.status != GlossaryDraftStatus.PENDING) return null
        val dst = (editedDst ?: entry.dst).trim()
        val note = (editedNote ?: entry.note).trim()
        if (dst.isBlank()) return null
        val line = "${entry.src}->$dst" + if (note.isEmpty()) "" else " # $note"
        // 模型或编辑输入中的换行、分隔符不能额外生成词条或悄悄改变译词。
        if ('\n' in line || '\r' in line) return null
        val parsed = TranslationGlossary.parse(line)
        if (parsed.detectedFormat != "sakura" || parsed.terms.singleOrNull() != GlossaryTerm(entry.src, dst, note)) {
            return null
        }
        entries[key] = entry.copy(dst = dst, note = note, status = GlossaryDraftStatus.ACCEPTED, updatedAtMs = clockMs())
        return line
    }

    @Synchronized
    fun ignoreDraft(src: String): Boolean {
        val key = draftKey(src)
        val entry = entries[key] ?: return false
        if (entry.status != GlossaryDraftStatus.PENDING) return false
        entries[key] = entry.copy(status = GlossaryDraftStatus.IGNORED, updatedAtMs = clockMs())
        return true
    }

    @Synchronized
    fun clearPending() {
        entries.values.removeAll { it.status == GlossaryDraftStatus.PENDING }
    }

    @Synchronized
    fun clearAll() {
        entries.clear()
    }

    @Synchronized
    fun toJson(): String {
        val array = JSONArray()
        for (entry in entries.values) {
            array.put(
                JSONObject()
                    .put("src", entry.src)
                    .put("dst", entry.dst)
                    .put("note", entry.note)
                    .put("seenCount", entry.seenCount)
                    .put("status", entry.status.name)
                    .put("updatedAtMs", entry.updatedAtMs)
            )
        }
        return array.toString()
    }

    @Synchronized
    fun restoreFromJson(raw: String) {
        val array = try {
            JSONArray(raw)
        } catch (_: JSONException) {
            return // 损坏的快照不覆盖内存中的草稿。
        }
        val restored = linkedMapOf<String, GlossaryDraftEntry>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val src = (item.opt("src") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val dst = (item.opt("dst") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val status = GlossaryDraftStatus.entries.firstOrNull { it.name == item.opt("status") } ?: continue
            restored[draftKey(src)] = GlossaryDraftEntry(
                src = src,
                dst = dst,
                note = (item.opt("note") as? String).orEmpty().trim(),
                seenCount = item.optInt("seenCount", 1).coerceAtLeast(1),
                status = status,
                updatedAtMs = item.optLong("updatedAtMs", 0L)
            )
        }
        entries.clear()
        entries.putAll(restored)
        enforceLimit()
    }

    private fun enforceLimit() {
        val excess = entries.size - maxEntries.coerceAtLeast(0)
        if (excess <= 0) return
        val evictionOrder = compareBy<GlossaryDraftEntry> {
            when (it.status) {
                GlossaryDraftStatus.IGNORED -> 0
                GlossaryDraftStatus.PENDING -> 1
                GlossaryDraftStatus.ACCEPTED -> 2 // 仅从更大容量的快照恢复时才可能淘汰。
            }
        }.thenBy { if (it.status == GlossaryDraftStatus.PENDING) it.seenCount else 0 }
            .thenBy { it.updatedAtMs }
        for (entry in entries.values.sortedWith(evictionOrder).take(excess)) {
            entries.remove(draftKey(entry.src))
        }
    }
}
