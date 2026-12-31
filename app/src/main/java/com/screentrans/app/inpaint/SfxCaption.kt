package com.screentrans.app.inpaint

import com.screentrans.app.model.*
import kotlin.math.ceil

/** A separate, non-erasing line beside protected Korean display text. */
internal object SfxCaption {
    fun place(
        item: InPlaceRenderItem, image: ArgbImage, content: PixelBox, meta: FrameCaptureMetadata,
        occupied: List<PixelBox>, density: Float, measure: (String, Float) -> Float, height: (Float) -> Float
    ): InPlaceRenderItem? {
        val region = item.region
        val source = region.mergedSourceText.ifBlank { region.rawOcrText }.trim()
        val text = region.translatedText.trim()
        if (source.length !in 1..10 || source.none { it in '가'..'힣' } ||
            source.any { it.isLetterOrDigit() && it !in '가'..'힣' } || text == source ||
            text.length !in 1..12 || text.any { it.isISOControl() } || text.none { it.isLetterOrDigit() }) return null
        val box = item.screenSourceBox
        val safe = meta.safeScreenBounds.intersect(PixelBox(0, 0, meta.screenWidth, meta.screenHeight)) ?: return null
        if (box.isEmpty || content.isEmpty || meta.contentBoundsInFrame != content) return null
        val minimum = BubbleTypesetter.MIN_READABLE_DP * density
        val preferred = (box.height * 0.22f).coerceIn(minimum, 18f * density)
        val pad = ceil(3 * density).toInt().coerceAtLeast(2)
        val topLimit = if (meta.screenHeight >= 320 * density) maxOf(safe.top, ceil(52 * density).toInt()) else safe.top
        for (font in listOf(preferred, (preferred + minimum) / 2, minimum).distinct()) {
            val width = measure(text, font)
            val line = maxOf(height(font), font * 1.2f)
            if (!width.isFinite() || width <= 0 || !line.isFinite() || width > safe.width || line > safe.height) continue
            val w = ceil(width).toInt() + 2 * pad
            val h = ceil(line).toInt() + 2 * pad
            fun at(x: Int, y: Int) = PixelBox(x, y, x + w, y + h)
            val x = box.centerX - w / 2
            val y = box.centerY - h / 2
            val candidates = buildList {
                for (shift in listOf(0, -1, 1, -2, 2, -3, 3, -4, 4)) {
                    val cx = x + box.width * shift / 8
                    val cy = maxOf(topLimit, y + box.height * shift / 8)
                    add(at(cx, box.bottom + pad))
                    add(at(cx, box.top - pad - h))
                    add(at(box.right + pad, cy))
                    add(at(box.left - pad - w, cy))
                }
                // A gradient or a border at the source edge can hide a usable margin.
                for (step in 1..6) {
                    val dx = step * box.width / 16
                    val dy = step * box.height / 16
                    for (shift in listOf(0, -1, 1, -2, 2)) {
                        val cy = maxOf(topLimit, y) + shift * pad
                        val cx = x + shift * box.width / 8
                        add(at(box.left - pad - w - dx, cy))
                        add(at(box.right + pad + dx, cy))
                        add(at(cx, box.top - pad - h - dy))
                        add(at(cx, box.bottom + pad + dy))
                    }
                }
            }
            for (candidate in candidates) {
                if (candidate.top < topLimit || candidate.intersect(safe) != candidate || occupied.any { it.intersect(candidate) != null }) continue
                // Only allow a flat neighboring margin. Reject line art even if its mean is bright.
                val left = content.left + candidate.left * content.width / meta.screenWidth
                val top = content.top + candidate.top * content.height / meta.screenHeight
                val right = content.left + ceil(candidate.right.toDouble() * content.width / meta.screenWidth).toInt()
                val bottom = content.top + ceil(candidate.bottom.toDouble() * content.height / meta.screenHeight).toInt()
                if ((right - left).toLong() * (bottom - top) > 100_000L) continue
                val ref = image.pixels[top * image.width + left]
                if (!flat(image, PixelBox(left, top, right, bottom), ref)) continue
                val fg = BubbleTypesetter.selectHighContrastTextColor(ref)
                val stroke = if ((fg and 255) < 128) -1 else 0xff000000.toInt()
                return item.copy(
                    region = region.copy(status = RegionStatus.SFX_CAPTION, fallbackReason = null,
                        diagnostics = region.diagnostics?.copy(finalFontSizePx = font, outcomeDetail = "保留原画，邻近空白处显示译文")),
                    screenTypesetBox = candidate, fontSizePx = font, textColor = fg,
                    textStrokeColor = stroke, textStrokeWidthPx = density * 1.5f,
                    lines = listOf(TypesetLine(text, (candidate.left + pad).toFloat(), candidate.top + pad + line * 0.78f, width))
                )
            }
        }
        return null
    }

    private fun flat(image: ArgbImage, box: PixelBox, ref: Int): Boolean {
        for (y in box.top until box.bottom) for (x in box.left until box.right) {
            val p = image.pixels[y * image.width + x]
            for (shift in 0..16 step 8) {
                if (kotlin.math.abs(((p ushr shift) and 255) - ((ref ushr shift) and 255)) > 32) return false
            }
        }
        return true
    }
}
