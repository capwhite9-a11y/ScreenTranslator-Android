package com.screentrans.app.inpaint

import com.screentrans.app.model.*
import java.lang.Character.UnicodeScript
import kotlin.math.abs
import kotlin.math.ceil

/** Where erasing is unsafe, use an adjacent clear margin. Never create a repair bitmap. */
internal object NearbyCaption {
    fun place(
        item: InPlaceRenderItem, image: ArgbImage, content: PixelBox, meta: FrameCaptureMetadata,
        occupied: List<PixelBox>, density: Float, measure: (String, Float) -> Float, height: (Float) -> Float,
        avoidsNeighbors: (PixelBox) -> Boolean
    ): InPlaceRenderItem? {
        val r = item.region
        if (item.patchArgb != null || item.patchScreenBox != null || r.frameId != meta.frameId ||
            (r.translationEngineId.isNullOrBlank() && !r.translationFromCache && r.sentToTranslatorText.isBlank()) ||
            (r.confidence ?: 1f) < 0.55f || !density.isFinite() || density <= 0f) return null
        val source = r.mergedSourceText.ifBlank { r.rawOcrText }.trim()
        val text = r.translatedText.trim().replace(Regex("\\s+"), " ")
        if (source.isEmpty() || text.isEmpty() || text.length > 200 || text.equals(source, ignoreCase = true) ||
            text.none(Char::isLetterOrDigit) || text.any(Char::isISOControl)) return null
        val effect = r.role == RegionRole.SFX_OR_DISPLAY
        // Do not promote stray symbols, watermarks or mixed-script OCR fragments to captions.
        val cjk = source.count { c -> when (UnicodeScript.of(c.code)) {
            UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA, UnicodeScript.HAN, UnicodeScript.HANGUL -> true
            else -> false
        } }
        val latinWords = !effect && cjk == 0 && (r.confidence ?: 0f) >= 0.9f &&
            source.count { it in 'A'..'Z' || it in 'a'..'z' } >= 5 &&
            source.all { it.isLetter() || it.isWhitespace() || it in "'!?,.-" }
        if (!latinWords && (cjk == 0 || cjk * 2 < source.count(Char::isLetterOrDigit) ||
                (source.length <= 3 && (r.confidence ?: 1f) < 0.68f) ||
                (effect && source.any { it in 'a'..'z' || it in 'A'..'Z' }))) return null

        val screen = PixelBox(0, 0, meta.screenWidth, meta.screenHeight)
        val safe = meta.safeScreenBounds.intersect(screen) ?: return null
        val box = item.screenSourceBox.intersect(safe) ?: return null
        if (content.isEmpty || content != meta.contentBoundsInFrame ||
            content.intersect(PixelBox(0, 0, image.width, image.height)) != content) return null
        val pad = ceil(3f * density).toInt().coerceAtLeast(2)
        val minFont = BubbleTypesetter.MIN_READABLE_DP * maxOf(1f, density)
        val preferred = (minOf(box.width, box.height) * 0.38f).coerceIn(minFont, maxOf(minFont, 15f * density))
        val glyphs = BubbleTypesetter.graphemes(text)
        val minRows = (glyphs.size + 15) / 16
        var best: InPlaceRenderItem? = null
        var bestScore = Int.MAX_VALUE
        var checksRemaining = 24
        var outline: InPlaceRenderItem? = null
        var outlineCost = Float.MAX_VALUE
        val compact = maxOf(11.5f, 9f * density)
        val allowance = ceil(32f * density).toInt()
        val local = box.expand(allowance, allowance).intersect(safe) ?: return null
        val neighbors = occupied.asSequence()
            .filter { it != box && it.intersect(local) != null }.distinct().take(12).toList()
        val dialogue = r.role == RegionRole.DIALOGUE
        val balloon = item.screenBubbleBounds?.intersect(local)?.takeIf {
            dialogue && it.intersect(box) != null && it.width <= box.width * 5 && it.height <= box.height * 5
        }
        val mask = r.bubbleMask
        // A tall dialogue column with no reliable contour must not jump across
        // the panel just because the distant margin is white. Keep an outlined
        // source-anchored candidate. It never paints a background patch.
        val anchorColumn = dialogue && box.height >= box.width * 1.6f
        var withinBounds: InPlaceRenderItem? = null
        var boundsCost = Float.MAX_VALUE
        // An outline does not erase the source. Check its padded rectangle, including
        // corners and holes in a non-rectangular balloon, before allowing a side caption.
        var inset: InPlaceRenderItem? = null
        var insetScore = Float.MAX_VALUE
        val start = if (dialogue) maxOf(minFont, preferred * .9f) else preferred
        for (font in listOf(start, minFont, compact).distinct()) {
            val step = maxOf(height(font), font * 1.25f)
            if (!step.isFinite() || step > safe.height) continue
            var previous = 0
            val maxRows = minOf(16, glyphs.size, (safe.height / step).toInt())
            for (rows in minRows..maxRows) {
                val count = (glyphs.size + rows - 1) / rows
                if (previous == count) continue
                previous = count
                val lines = if (rows == 1) listOf(text) else {
                    val advance = measure(text, font) / glyphs.size
                    if (!advance.isFinite() || advance <= 0f) continue
                    BubbleTypesetter.wrapIntoWidths(text, FloatArray(rows) { (count + 0.5f) * advance }) {
                        measure(it, font)
                    } ?: continue
                }
                if (lines.joinToString("").filterNot(Char::isWhitespace) != text.filterNot(Char::isWhitespace)) continue
                val widths = lines.map { measure(it, font) }
                if (widths.any { !it.isFinite() || it <= 0 || it > safe.width }) continue
                val w = ceil(widths.max()).toInt() + 2 * pad
                val h = ceil(lines.size * step).toInt() + 2 * pad
                if (w > safe.width || h > safe.height) continue
                // For a busy background, an outlined overlay stays close to the original ink.
                // Do not erase uncertain ink. Prefer clear space inside a known balloon.
                if ((best == null || balloon != null || anchorColumn) && (r.confidence ?: 1f) >= 0.68f && w <= local.width && h <= local.height) {
                    val x = (box.centerX - w / 2).coerceIn(local.left, local.right - w)
                    val y = (box.centerY - h / 2).coerceIn(local.top, local.bottom - h)
                    val extra = sequence {
                        if (balloon != null && mask != null && w <= balloon.width && h <= balloon.height) {
                            val xs = listOf(balloon.centerX - w/2, x, box.left - w - pad, box.right + pad)
                            val ys = listOf(balloon.centerY - h/2, y, box.top - h - pad, box.bottom + pad)
                            for (left in xs.map { it.coerceIn(balloon.left, balloon.right-w) }.distinct())
                                for (top in ys.map { it.coerceIn(balloon.top, balloon.bottom-h) }.distinct())
                                    yield(PixelBox(left, top, left+w, top+h))
                        }
                    }
                    for (slot in extra + anchoredPositions(box, local, x, y, w, h, neighbors)) {
                        val inside = slot.intersect(box)
                        if (inside == null && (mask == null || balloon == null ||
                            slot.intersect(balloon) != slot || clearMargin(image, frameBox(slot, content, screen)) == null)) continue
                        val spill = if (inside == null) -1f else 1f - inside.width.toFloat() * inside.height / (w * h)
                        val shift = (abs(slot.left - x) + abs(slot.top - y)).toFloat() / maxOf(w, h)
                        val cost = spill + (preferred - font) / preferred + rows * 0.005f + shift * 0.15f
                        val inBox = balloon != null && slot.intersect(balloon) == slot
                        if ((!inBox && cost >= outlineCost) || !avoidsNeighbors(slot)) continue
                        val candidate = item.copy(
                            region = r.copy(
                                status = RegionStatus.OUTLINED_TRANSLATION, fallbackReason = null,
                                diagnostics = r.diagnostics?.copy(finalFontSizePx = font,
                                    outcomeDetail = "保留原画及原字，在原文位置显示描边译文")
                            ),
                            screenTypesetBox = slot, fontSizePx = font, textColor = 0xff101018.toInt(),
                            textStrokeColor = -1, textStrokeWidthPx = font * 0.28f,
                            lines = lines.mapIndexed { i, line ->
                                TypesetLine(line, slot.left + (w - widths[i]) / 2f,
                                    slot.top + pad + (i + 0.78f) * step, widths[i])
                            }
                        )
                        if (inBox && cost < insetScore) {
                            val sample = frameBox(slot, content, screen)
                            if (mask != null && insideMask(mask, sample)) {
                                insetScore = cost
                                inset = candidate
                            }
                        }
                        if (inBox && inside != null && cost < boundsCost) {
                            boundsCost = cost
                            withinBounds = candidate
                        }
                        if (inside != null && cost < outlineCost) {
                            outlineCost = cost
                            outline = candidate
                        }
                    }
                }
                if (inset != null || bestScore == 0) continue
                if (font < minFont || rows > 5) continue
                val slots = positions(box, safe, w, h, pad)
                for (slot in slots) {
                    if (slot.intersect(box) != null || occupied.any { it.intersect(slot) != null }) continue
                    val sample = frameBox(slot, content, screen)
                    if (sample.width.toLong() * sample.height > 160_000L) continue
                    val bg = clearMargin(image, sample)
                    val score: Int
                    val fg: Int
                    if (bg != null) {
                        score = 0
                        fg = BubbleTypesetter.selectHighContrastTextColor(bg)
                    } else {
                        // Pure blank space always wins. A second choice is a low-detail gradient
                        // or a lightly shaded gutter, with a stronger contrasting outline.
                        if (checksRemaining <= 0 || !lowDetailSample(image, sample)) continue
                        checksRemaining--
                        val margin = shadedMargin(image, sample) ?: continue
                        score = margin.first
                        if (score >= bestScore) continue
                        fg = margin.second
                    }
                    val status = if (effect) RegionStatus.SFX_CAPTION else RegionStatus.BODY_CAPTION
                    bestScore = score
                    best = item.copy(
                        region = r.copy(
                            status = status, fallbackReason = null,
                            diagnostics = r.diagnostics?.copy(finalFontSizePx = font,
                                outcomeDetail = "保留原画，在邻近留白显示完整译文")
                        ),
                        screenTypesetBox = slot, fontSizePx = font, textColor = fg,
                        textStrokeColor = if ((fg and 255) < 128) -1 else 0xff000000.toInt(),
                        textStrokeWidthPx = density * (if (bg != null) 1.35f else 2.2f),
                        lines = lines.mapIndexed { i, line ->
                            TypesetLine(line, slot.left + (w - widths[i]) / 2f,
                                slot.top + pad + (i + 0.78f) * step, widths[i])
                        }
                    )
                    if (score == 0) {
                        if (balloon == null && !anchorColumn) return best
                        break
                    }
                }
            }
        }
        return inset ?: withinBounds ?: (if (anchorColumn) outline else null) ?: best ?: outline
    }

    internal fun insideMask(mask: Mask2D, rect: PixelBox): Boolean {
        if (rect.isEmpty || rect.intersect(mask.bounds) != rect) return false
        for (y in rect.top until rect.bottom) for (x in rect.left until rect.right)
            if (mask.alphaAt(x, y) < 128) return false
        return true
    }

    private fun anchoredPositions(
        box: PixelBox, local: PixelBox, x: Int, y: Int, w: Int, h: Int, neighbors: List<PixelBox>
    ) = sequence {
        yield(PixelBox(x, y, x + w, y + h))
        // A neighbouring angled bubble often clips one corner of the original OCR box.
        // Try either end, then shift by at most half the label while it still touches the source.
        val xs = listOf(x, box.left, box.right - w, x - w / 2, x + w / 2)
            .map { it.coerceIn(local.left, local.right - w) }.distinct()
        val ys = listOf(y, box.top, box.bottom - h, y - h / 2, y + h / 2)
            .map { it.coerceIn(local.top, local.bottom - h) }.distinct()
        for (left in xs) for (top in ys) {
            if (left != x || top != y) yield(PixelBox(left, top, left + w, top + h))
        }
        // Touch the exact edge of a neighboring line when a half-step misses the available gap.
        // The caller still checks overlap with the source and excludes all other words and patches.
        for (obstacle in neighbors) {
            for (top in listOf(obstacle.bottom, obstacle.top - h)) {
                if (top in local.top..local.bottom - h && top !in ys)
                    yield(PixelBox(x, top, x + w, top + h))
            }
            for (left in listOf(obstacle.right, obstacle.left - w)) {
                if (left in local.left..local.right - w && left !in xs)
                    yield(PixelBox(left, y, left + w, y + h))
            }
        }
    }

    /** Search in increasing distance and keep the caption aligned with its anchor. */
    private fun positions(b: PixelBox, safe: PixelBox, w: Int, h: Int, pad: Int) = sequence {
        val left = b.centerX - w / 2
        val top = b.centerY - h / 2
        for (distance in listOf(pad, pad * 3, pad * 6, pad * 10, pad * 15)) {
            for (offset in listOf(0, -1, 1, -2, 2)) {
                val x = (left + b.width * offset / 4).coerceIn(safe.left, safe.right - w)
                val y = (top + b.height * offset / 4).coerceIn(safe.top, safe.bottom - h)
                val down = b.bottom + distance
                val up = b.top - distance
                val right = b.right + distance
                val fromLeft = b.left - distance
                if (down + h <= safe.bottom) yield(PixelBox(x, down, x + w, down + h))
                if (up - h >= safe.top) yield(PixelBox(x, up - h, x + w, up))
                if (right + w <= safe.right) yield(PixelBox(right, y, right + w, y + h))
                if (fromLeft - w >= safe.left) yield(PixelBox(fromLeft - w, y, fromLeft, y + h))
            }
        }
    }

    private fun frameBox(slot: PixelBox, content: PixelBox, screen: PixelBox): PixelBox {
        val left = content.left + (slot.left.toLong() * content.width / screen.width).toInt()
        val top = content.top + (slot.top.toLong() * content.height / screen.height).toInt()
        val right = content.left + ceil(slot.right.toDouble() * content.width / screen.width).toInt()
        val bottom = content.top + ceil(slot.bottom.toDouble() * content.height / screen.height).toInt()
        return PixelBox(left, top, right, bottom)
    }

    private fun lowDetailSample(image: ArgbImage, box: PixelBox): Boolean {
        var light = 0
        var dark = 0
        for (j in 0..6) for (i in 0..8) {
            val x = box.left + (2 * i + 1) * box.width / 18
            val y = box.top + (2 * j + 1) * box.height / 14
            val luma = fastLuma(image.getPixel(x, y))
            if (luma >= 165) light++
            if (luma <= 95) dark++
        }
        return maxOf(light, dark) >= 53
    }

    // Reject dense texture and strokes crossing a substantial part of any row or column.
    private fun shadedMargin(image: ArgbImage, box: PixelBox): Pair<Int, Int>? {
        val count = box.width * box.height
        val dark = fastLuma(image.getPixel(box.centerX, box.centerY)) < 128
        val columns = IntArray(box.width)
        var contrast = 0
        var jumps = 0
        for (y in box.top until box.bottom) {
            var row = 0
            var prev = 0
            for (x in box.left until box.right) {
                val v = fastLuma(image.getPixel(x, y))
                if (if (dark) v > 95 else v < 165) {
                    row++
                    if (++columns[x - box.left] * 2 > box.height) return null
                }
                if (x > box.left && abs(v - prev) >= 40) jumps++
                if (y > box.top && abs(v - fastLuma(image.getPixel(x, y - 1))) >= 40) jumps++
                prev = v
            }
            contrast += row
            if (row * 2 > box.width || contrast * 8 > count || jumps * 10 > count) return null
        }
        return (1 + (contrast + jumps) * 1000 / count) to (if (dark) -1 else 0xff000000.toInt())
    }

    /** Check the full footprint, including padding, against the original frame. */
    private fun clearMargin(image: ArgbImage, box: PixelBox): Int? {
        val (left, top, right, bottom) = box
        val ref = image.getPixel(left, top)
        fun uniform(p: Int) = abs(argbRed(p) - argbRed(ref)) <= 36 &&
            abs(argbGreen(p) - argbGreen(ref)) <= 36 && abs(argbBlue(p) - argbBlue(ref)) <= 36
        // Cheap rejection before scanning a large candidate.
        for (y in top until bottom step 7) for (x in left until right step 7) {
            if (!uniform(image.getPixel(x, y))) return null
        }
        for (y in top until bottom) for (x in left until right) {
            if (!uniform(image.getPixel(x, y))) return null
        }
        return ref
    }
}
