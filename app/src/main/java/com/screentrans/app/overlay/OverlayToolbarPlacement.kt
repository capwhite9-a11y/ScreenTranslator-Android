package com.screentrans.app.overlay

import com.screentrans.app.model.PixelBox

internal object OverlayToolbarPlacement {
    fun chooseBounds(
        safeBounds: PixelBox,
        toolbarWidth: Int,
        toolbarHeight: Int,
        occupiedTextBoxes: List<PixelBox>
    ): PixelBox {
        val width = toolbarWidth.coerceIn(0, safeBounds.width.coerceAtLeast(0))
        val height = toolbarHeight.coerceIn(0, safeBounds.height.coerceAtLeast(0))
        val centerLeft = safeBounds.left + (safeBounds.width - width) / 2
        fun at(left: Int, top: Int) = PixelBox(left, top, left + width, top + height)
        fun overlap(box: PixelBox) = occupiedTextBoxes.sumOf { text ->
            val common = box.intersect(text)
            if (common == null) 0L else common.width.toLong() * common.height
        }

        var best = at(centerLeft, safeBounds.top)
        var least = overlap(best)
        if (least == 0L) return best
        // Equal scores keep the earlier candidate, including on full-width toolbars.
        for (candidate in listOf(
            at(safeBounds.left, safeBounds.top),
            at(safeBounds.right - width, safeBounds.top),
            at(centerLeft, safeBounds.bottom - height)
        )) {
            val score = overlap(candidate)
            if (score == 0L) return candidate
            if (score < least) {
                best = candidate
                least = score
            }
        }
        return best
    }
}
