package com.screentrans.app.inpaint

import com.screentrans.app.model.*
import kotlin.math.abs
import kotlin.math.ceil

/** Last pass after quality checks and preferred captions. Uses only screen geometry and
 * measured glyphs. Existing lines and patches are immutable obstacles, even in card mode
 * because switching back to manga reuses this frame.
 */
internal object SupplementalTranslation {
    private val eligible = setOf(
        RegionStatus.FALLBACK_COMPLEX_BG, RegionStatus.FALLBACK_UNRELIABLE_BUBBLE,
        RegionStatus.FALLBACK_TEXT_OVERFLOW
    )

    private fun unplaced(item: InPlaceRenderItem, status: RegionStatus, reason: String): InPlaceRenderItem =
        item.copy(region = item.region.copy(
            status = status, fallbackReason = reason,
            diagnostics = item.region.diagnostics?.copy(finalFontSizePx = 0f, outcomeDetail = reason)
        ))

    fun layout(
        frame: InPlaceRenderFrame, density: Float, measure: (String, Float) -> Float, height: (Float) -> Float
    ): InPlaceRenderFrame {
        if (frame.frameId != frame.meta.frameId || !density.isFinite() || density <= 0f ||
            frame.items.none { it.region.status in eligible } ||
            frame.items.any { it.region.frameId != frame.frameId }) return frame
        val screen = PixelBox(0, 0, frame.meta.screenWidth, frame.meta.screenHeight)
        val safe = frame.meta.safeScreenBounds.intersect(screen)
        val items = frame.items.toMutableList()
        val paragraphs = if (safe == null) 0 else items.count {
            it.region.sourceLineBoxesInFrame.size >= 3 && it.screenSourceBox.width > safe.width * .33f
        }
        for ((index, item) in frame.items.withIndex()) {
            val r = item.region
            if (r.status !in eligible || item.patchArgb != null || item.patchScreenBox != null ||
                item.lines.isNotEmpty() || r.translatedText.isBlank() ||
                (!r.translationFromCache && r.translationEngineId.isNullOrBlank() && r.sentToTranslatorText.isBlank())) continue
            val source = r.mergedSourceText.ifBlank { r.rawOcrText }.trim()
            val text = r.translatedText.trim().replace(Regex("\\s+"), " ")
            val issue = when {
                source.isEmpty() -> "未识别到原文"
                text.equals(source, ignoreCase = true) -> "译文与原文相同"
                (r.confidence ?: 1f) < .42f && source.length <= 4 -> "短文本识别置信度过低"
                text.none(Char::isLetterOrDigit) || text.any(Char::isISOControl) -> "无有效译文字形"
                else -> null
            }
            if (issue != null) {
                items[index] = unplaced(item, RegionStatus.FALLBACK_UNRELIABLE_TEXT, issue)
                continue
            }
            val box = safe?.let { item.screenSourceBox.intersect(it) }
            if (safe == null || box == null || text.length > 500) {
                val reason = if (text.length > 500) "译文过长，见全文" else "原文在屏幕安全区外，见全文"
                items[index] = unplaced(item, RegionStatus.FALLBACK_TEXT_OVERFLOW, reason)
                continue
            }
            val d = maxOf(1f, density)
            val densePage = paragraphs >= 2
            val tinyNote = densePage && text.length <= 4 && maxOf(box.width, box.height) <= 36 * d
            val radius = ceil((if (tinyNote) 96f else if (densePage) 68f else 56f) * d).toInt()
            val near = box.expand(radius, radius)
            val others = items.asSequence().filterIndexed { i, _ -> i != index }
                .flatMap { sequenceOf(it.screenSourceBox, it.screenTypesetBox, it.patchScreenBox) }
                .filterNotNull().filter { it.intersect(safe) != null }.distinct().toList()
            val neighbors = others.filter { it.intersect(near) != null }.take(if (densePage) 24 else 16)
            val glyphs = BubbleTypesetter.graphemes(text)
            var best = Float.POSITIVE_INFINITY
            var result: InPlaceRenderItem? = null
            val gap = ceil(d).toInt()
            val pad = ceil(3f * d).toInt()
            val sizes = mutableListOf(11.5f * d, maxOf(11.5f, 9f * d))
            if (densePage && glyphs.size > 20) {
                sizes.add(maxOf(12f, 8f * d))
                sizes.add(maxOf(12f, 7f * d))
            }
            for (size in sizes.distinct()) {
                val step = maxOf(height(size), size * 1.25f)
                if (!step.isFinite() || step > safe.height) continue
                var prev = 0
                // A wide narration panel can fit longer lines than a dialogue balloon.
                // Use its real width before trying narrower shapes around adjacent text.
                val capacity = ((box.width - 2 * pad) / size).toInt().coerceIn(16, 40)
                val minRows = (glyphs.size + capacity - 1) / capacity
                for (rows in minRows..minOf(24, glyphs.size, (safe.height / step).toInt())) {
                    val columns = (glyphs.size + rows - 1) / rows
                    if (prev == columns) continue
                    prev = columns
                    val lines = glyphs.chunked(columns).map { it.joinToString("").trim() }.filter(String::isNotEmpty)
                    val widths = lines.map { measure(it, size) }
                    if (widths.isEmpty() || widths.any { !it.isFinite() || it <= 0 || it > safe.width }) continue
                    val w = ceil(widths.max()).toInt() + 2 * pad
                    val h = ceil(step * lines.size).toInt() + 2 * pad
                    if (w > safe.width || h > safe.height) continue
                    val x = (box.centerX - w / 2).coerceIn(safe.left, safe.right - w)
                    val y = (box.centerY - h / 2).coerceIn(safe.top, safe.bottom - h)
                    val xs = linkedSetOf(x, box.left, box.right - w, box.left - w - gap, box.right + gap)
                    val ys = linkedSetOf(y, box.top, box.bottom - h, box.top - h - gap, box.bottom + gap)
                    for (other in neighbors) {
                        xs.add(other.left - w - gap)
                        xs.add(other.right + gap)
                        ys.add(other.top - h - gap)
                        ys.add(other.bottom + gap)
                    }
                    for (left in xs) for (top in ys) {
                        if (left < safe.left || top < safe.top || left + w > safe.right || top + h > safe.bottom) continue
                        val dx = maxOf(0, box.left - left - w, left - box.right)
                        val dy = maxOf(0, box.top - top - h, top - box.bottom)
                        // A note in the gap between paragraphs may have room
                        // diagonally in the adjacent gutter. In every other case
                        // require alignment on at least one axis.
                        if (tinyNote) {
                            if (dx.toLong() * dx + dy.toLong() * dy > radius.toLong() * radius) continue
                        } else if ((dx > 0 && dy > 0) || dx + dy > radius) continue
                        val cost = abs(left - x) + abs(top - y) + 3f * (dx + dy) +
                            (11.5f * d - size) * 4f + (lines.size - 1) * 2f
                        if (cost >= best) continue
                        val slot = PixelBox(left, top, left + w, top + h)
                        if (others.any { it.intersect(slot) != null }) continue
                        best = cost
                        result = item.copy(
                            region = r.copy(status = RegionStatus.OUTLINED_TRANSLATION, fallbackReason = null,
                                diagnostics = r.diagnostics?.copy(finalFontSizePx = size,
                                    outcomeDetail = "保留原画和原字，自动描边显示译文")),
                            screenTypesetBox = slot, fontSizePx = size, textColor = 0xff64350a.toInt(),
                            textStrokeColor = -1, textStrokeWidthPx = size * .28f,
                            lines = lines.mapIndexed { i, line ->
                                TypesetLine(line, left + (w - widths[i]) / 2f, top + pad + (i + .78f) * step, widths[i])
                            }
                        )
                    }
                    if (best == 0f) break
                }
                if (best == 0f) break
            }
            items[index] = result ?: unplaced(
                item, RegionStatus.FALLBACK_TEXT_OVERFLOW, "周围没有能容纳完整译文且不遮挡其他文字的位置，见全文"
            )
        }
        return frame.copy(items = items)
    }
}
