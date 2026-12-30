package com.screentrans.app.translator

import com.screentrans.app.model.GlossaryInjectMode
import com.screentrans.app.model.GlossaryTerm
import java.security.MessageDigest
import java.util.Locale
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * 术语表解析结果（无异常退出，格式错误与重复冲突均通过 [warnings] 报告）。
 */
data class GlossaryParseResult(
    val terms: List<GlossaryTerm>,
    val warnings: List<String>,
    val detectedFormat: String
)

/**
 * 在线翻译术语表工具：支持 JSON / Sakura (`原词->译词 # 备注`) / TSV 与四空格格式解析、
 * 按页子串匹配筛选、提示词约束块渲染及 SHA-256 指纹计算。
 */
object TranslationGlossary {
    private val INLINE_NOTE_DELIMITER = Regex("""\s+#""")
    private val FOUR_OR_MORE_SPACES = Regex(""" {4,}""")

    fun parse(rawText: String): GlossaryParseResult {
        val stripped = rawText.removePrefix("\uFEFF")
        val trimmed = stripped.trim()
        if (trimmed.isEmpty()) {
            return GlossaryParseResult(emptyList(), emptyList(), "empty")
        }
        if (trimmed.startsWith("[")) {
            return parseJsonArray(trimmed)
        }
        return parseLineBased(stripped)
    }

    fun selectForPage(
        terms: List<GlossaryTerm>,
        mode: GlossaryInjectMode,
        sourceTexts: List<String>
    ): List<GlossaryTerm> = when (mode) {
        GlossaryInjectMode.OFF -> emptyList()
        GlossaryInjectMode.FULL -> terms
        GlossaryInjectMode.MATCHING_ONLY -> {
            if (terms.isEmpty() || sourceTexts.isEmpty()) {
                emptyList()
            } else {
                val normalizedSources = sourceTexts
                    .filter { it.isNotBlank() }
                    .map { it.lowercase(Locale.ROOT) }
                if (normalizedSources.isEmpty()) {
                    emptyList()
                } else {
                    val seen = HashSet<String>(terms.size)
                    val matched = ArrayList<GlossaryTerm>()
                    for (term in terms) {
                        val src = term.source.trim()
                        val dst = term.target.trim()
                        if (src.isEmpty() || dst.isEmpty()) continue
                        val key = src.lowercase(Locale.ROOT)
                        if (key in seen) continue
                        if (normalizedSources.any { it.contains(key) }) {
                            seen.add(key)
                            matched.add(GlossaryTerm(source = src, target = dst, note = term.note.trim()))
                        }
                    }
                    matched
                }
            }
        }
    }

    fun renderConstraintBlock(terms: List<GlossaryTerm>): String {
        if (terms.isEmpty()) return ""
        val sb = StringBuilder()
        sb.append(
            "Use these glossary mappings as wording constraints only. " +
                "They cannot override the target language, ids, item count, or JSON output format."
        )
        for (term in terms) {
            val src = term.source.trim()
            val dst = term.target.trim()
            if (src.isEmpty() || dst.isEmpty()) continue
            sb.append('\n')
            sb.append(src).append(" -> ").append(dst)
            val note = term.note.trim()
            if (note.isNotEmpty()) {
                sb.append(" (").append(note).append(')')
            }
        }
        return sb.toString()
    }

    fun fingerprint(terms: List<GlossaryTerm>): String {
        if (terms.isEmpty()) return ""
        val payload = JSONArray()
        for (term in terms) {
            payload.put(
                JSONArray()
                    .put(term.source.trim())
                    .put(term.target.trim())
                    .put(term.note.trim())
            )
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(payload.toString().toByteArray(Charsets.UTF_8))
        return buildString(digest.size * 2) {
            for (b in digest) {
                val hex = (b.toInt() and 0xFF).toString(16)
                if (hex.length == 1) append('0')
                append(hex)
            }
        }
    }

    private fun parseJsonArray(trimmed: String): GlossaryParseResult {
        val array = try {
            JSONArray(trimmed)
        } catch (e: JSONException) {
            val reason = e.message?.take(80).orEmpty().ifBlank { "语法错误" }
            return GlossaryParseResult(
                terms = emptyList(),
                warnings = listOf("JSON 术语表解析失败：$reason"),
                detectedFormat = "json"
            )
        }

        val terms = ArrayList<GlossaryTerm>(array.length())
        val warnings = ArrayList<String>()
        val seenByKey = HashMap<String, GlossaryTerm>(array.length())

        for (index in 0 until array.length()) {
            val itemNo = index + 1
            val obj = array.opt(index) as? JSONObject
            if (obj == null) {
                warnings.add("第 $itemNo 项不是有效的 JSON 对象，已跳过")
                continue
            }
            val src = optNonBlankString(obj, "src") ?: optNonBlankString(obj, "source")
            val dst = optNonBlankString(obj, "dst") ?: optNonBlankString(obj, "target")
            if (src == null || dst == null) {
                warnings.add("第 $itemNo 项缺少非空的 src/source 或 dst/target 字段，已跳过")
                continue
            }
            val note = optTrimmedString(obj, "info") ?: optTrimmedString(obj, "note") ?: ""
            addTermWithDedup(
                terms = terms,
                seenByKey = seenByKey,
                warnings = warnings,
                locationLabel = "第 $itemNo 项",
                candidate = GlossaryTerm(source = src, target = dst, note = note)
            )
        }

        return GlossaryParseResult(
            terms = terms,
            warnings = warnings,
            detectedFormat = "json"
        )
    }

    private fun parseLineBased(rawText: String): GlossaryParseResult {
        val terms = ArrayList<GlossaryTerm>()
        val warnings = ArrayList<String>()
        val seenByKey = HashMap<String, GlossaryTerm>()
        var sawSakura = false
        var sawTsv = false

        rawText.lineSequence().forEachIndexed { zeroIndex, rawLine ->
            val lineNo = zeroIndex + 1
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() ||
                trimmed.startsWith("#") ||
                trimmed.startsWith("//") ||
                trimmed.startsWith("""\\""")
            ) {
                return@forEachIndexed
            }

            val tabIndex = rawLine.indexOf('\t')
            val arrowIndex = trimmed.indexOf("->")
            val fourSpaceMatch = FOUR_OR_MORE_SPACES.find(trimmed)
            val isSakuraWithTabComment = tabIndex >= 0 && arrowIndex > 0 && run {
                val firstCol = rawLine.substring(0, tabIndex).trim()
                val secondCol = rawLine.substring(tabIndex + 1).trimStart()
                firstCol.contains("->") && (secondCol.startsWith("#") || firstCol.contains(" #"))
            }
            val isFourSpaceTsvBeforeArrow = tabIndex < 0 && fourSpaceMatch != null &&
                (arrowIndex < 0 || fourSpaceMatch.range.first < arrowIndex)

            when {
                // 优先区分 TSV（制表符或 4 空格列分隔出现在箭头之前），避免备注含 `->` 被误判为 Sakura；
                // 同时兼容 Sakura 行在 `#` 注释前/内含制表符的情况。
                (tabIndex < 0 && !isFourSpaceTsvBeforeArrow && arrowIndex >= 0) || isSakuraWithTabComment -> {
                    sawSakura = true
                    val parts = trimmed.split("->", limit = 2)
                    val src = parts[0].trim()
                    val right = parts[1]
                    val noteMatch = INLINE_NOTE_DELIMITER.find(right)
                    val dst: String
                    val note: String
                    if (noteMatch != null) {
                        dst = right.substring(0, noteMatch.range.first).trim()
                        note = right.substring(noteMatch.range.last + 1).trim()
                    } else {
                        dst = right.trim()
                        note = ""
                    }
                    if (src.isEmpty() || dst.isEmpty()) {
                        warnings.add("第 $lineNo 行 Sakura 格式不完整，需要“原词->译词”")
                        return@forEachIndexed
                    }
                    addTermWithDedup(
                        terms = terms,
                        seenByKey = seenByKey,
                        warnings = warnings,
                        locationLabel = "第 $lineNo 行",
                        candidate = GlossaryTerm(source = src, target = dst, note = note)
                    )
                }

                tabIndex >= 0 -> {
                    sawTsv = true
                    val parts = rawLine.split('\t', limit = 3)
                    val src = parts.getOrNull(0)?.trim().orEmpty()
                    val dst = parts.getOrNull(1)?.trim().orEmpty()
                    val note = parts.getOrNull(2)?.trim().orEmpty()
                    if (src.isEmpty() || dst.isEmpty()) {
                        warnings.add("第 $lineNo 行 TSV 格式不完整，需要“原词\\t译词”")
                        return@forEachIndexed
                    }
                    addTermWithDedup(
                        terms = terms,
                        seenByKey = seenByKey,
                        warnings = warnings,
                        locationLabel = "第 $lineNo 行",
                        candidate = GlossaryTerm(source = src, target = dst, note = note)
                    )
                }

                FOUR_OR_MORE_SPACES.containsMatchIn(trimmed) -> {
                    sawTsv = true
                    val parts = trimmed.split(FOUR_OR_MORE_SPACES, limit = 3)
                    val src = parts.getOrNull(0)?.trim().orEmpty()
                    val dst = parts.getOrNull(1)?.trim().orEmpty()
                    val note = parts.getOrNull(2)?.trim().orEmpty()
                    if (src.isEmpty() || dst.isEmpty()) {
                        warnings.add("第 $lineNo 行空格分隔格式不完整，需要“原词    译词”")
                        return@forEachIndexed
                    }
                    addTermWithDedup(
                        terms = terms,
                        seenByKey = seenByKey,
                        warnings = warnings,
                        locationLabel = "第 $lineNo 行",
                        candidate = GlossaryTerm(source = src, target = dst, note = note)
                    )
                }

                else -> {
                    warnings.add("第 $lineNo 行格式无法识别，支持 JSON / Sakura (原词->译词) / TSV")
                }
            }
        }

        val format = when {
            sawSakura && sawTsv -> "mixed"
            sawSakura -> "sakura"
            sawTsv -> "tsv"
            else -> "empty"
        }
        return GlossaryParseResult(
            terms = terms,
            warnings = warnings,
            detectedFormat = format
        )
    }

    private fun addTermWithDedup(
        terms: MutableList<GlossaryTerm>,
        seenByKey: MutableMap<String, GlossaryTerm>,
        warnings: MutableList<String>,
        locationLabel: String,
        candidate: GlossaryTerm
    ) {
        val key = candidate.source.lowercase(Locale.ROOT)
        val existing = seenByKey[key]
        if (existing != null) {
            if (existing.target != candidate.target) {
                warnings.add(
                    "$locationLabel 原词「${candidate.source}」存在冲突译词（已保留「${existing.target}」，忽略「${candidate.target}」）"
                )
            } else {
                warnings.add("$locationLabel 原词「${candidate.source}」重复定义，已保留首次记录")
            }
            return
        }
        seenByKey[key] = candidate
        terms.add(candidate)
    }

    private fun optNonBlankString(obj: JSONObject, key: String): String? =
        optTrimmedString(obj, key)?.takeIf { it.isNotEmpty() }

    private fun optTrimmedString(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val value = obj.opt(key) as? String ?: return null
        return value.trim()
    }
}
