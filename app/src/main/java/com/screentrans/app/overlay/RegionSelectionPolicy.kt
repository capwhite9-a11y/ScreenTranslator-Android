package com.screentrans.app.overlay

import com.screentrans.app.model.PixelBox
import kotlin.math.roundToInt

object RegionSelectionPolicy {
    const val MIN_SELECTION_SIDE_PX = 36

    fun normalizeScreenSelection(
        startX: Float, startY: Float, endX: Float, endY: Float, screenBounds: PixelBox
    ): PixelBox? {
        if (screenBounds.isEmpty || !startX.isFinite() || !startY.isFinite() ||
            !endX.isFinite() || !endY.isFinite()
        ) return null
        val left = maxOf(screenBounds.left.toFloat(), minOf(startX, endX))
        val top = maxOf(screenBounds.top.toFloat(), minOf(startY, endY))
        val right = minOf(screenBounds.right.toFloat(), maxOf(startX, endX))
        val bottom = minOf(screenBounds.bottom.toFloat(), maxOf(startY, endY))
        if (right - left < MIN_SELECTION_SIDE_PX || bottom - top < MIN_SELECTION_SIDE_PX) return null
        return PixelBox(left.roundToInt(), top.roundToInt(), right.roundToInt(), bottom.roundToInt())
    }

    fun mapScreenSelectionToFrame(
        screenBox: PixelBox, frameWidth: Int, frameHeight: Int, screenBounds: PixelBox
    ): PixelBox? {
        if (frameWidth <= 0 || frameHeight <= 0 || screenBounds.isEmpty) return null
        val box = screenBox.intersect(screenBounds) ?: return null
        val scaleX = frameWidth.toDouble() / screenBounds.width
        val scaleY = frameHeight.toDouble() / screenBounds.height
        return PixelBox(
            ((box.left - screenBounds.left) * scaleX).roundToInt(),
            ((box.top - screenBounds.top) * scaleY).roundToInt(),
            ((box.right - screenBounds.left) * scaleX).roundToInt(),
            ((box.bottom - screenBounds.top) * scaleY).roundToInt()
        ).intersect(PixelBox(0, 0, frameWidth, frameHeight))
    }

    fun isSelectionOverlapSignificant(regionBox: PixelBox, cropBox: PixelBox): Boolean {
        val overlap = regionBox.intersect(cropBox) ?: return false
        if (regionBox.centerX in cropBox.left until cropBox.right &&
            regionBox.centerY in cropBox.top until cropBox.bottom
        ) return true
        val area = regionBox.width.toLong() * regionBox.height
        return overlap.width.toLong() * overlap.height * 100 >= area * 35
    }
}
