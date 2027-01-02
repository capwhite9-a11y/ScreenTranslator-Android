package com.screentrans.app.overlay

import com.screentrans.app.model.PixelBox
import kotlin.math.abs

/** The whole draggable window, including the close button, must clear text.
 * At a fixed edge the nearest feasible top is either the current top or an
 * endpoint of a blocked interval. Never remove text to make room for the UI.
 */
internal object FloatingBallPlacement {
    fun avoid(current: PixelBox, bounds: PixelBox, boxes: List<PixelBox>, gap: Int): PixelBox {
        if (current.isEmpty || bounds.width < current.width || bounds.height < current.height ||
            boxes.none { it.intersect(current) != null }) return current
        val w = current.width
        val h = current.height
        val originalX = current.left.coerceIn(bounds.left, bounds.right - w)
        val edges = listOf(originalX, bounds.left, bounds.right - w).distinct()
        var best = current
        var least = Long.MAX_VALUE
        for (padding in listOf(gap.coerceAtLeast(0), 0).distinct()) {
            val blocked = boxes.filterNot { it.isEmpty }.map { it.expand(padding, padding) }
            for (x in edges) {
                val near = blocked.filter { it.left < x + w && it.right > x }
                val tops = (listOf(current.top, bounds.top, bounds.bottom - h) +
                    near.flatMap { listOf(it.top - h, it.bottom) })
                    .map { it.coerceIn(bounds.top, bounds.bottom - h) }.distinct()
                    .sortedBy { abs(it - current.top) }
                for (y in tops) {
                    val candidate = PixelBox(x, y, x + w, y + h)
                    val area = near.sumOf { obstacle ->
                        obstacle.intersect(candidate)?.let { it.width.toLong() * it.height } ?: 0L
                    }
                    if (area == 0L) return candidate
                    if (padding == 0 && area < least) {
                        least = area
                        best = candidate
                    }
                }
            }
        }
        return best
    }
}
