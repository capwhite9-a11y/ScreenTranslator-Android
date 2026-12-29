package com.screentrans.app.model

import android.graphics.Rect

/**
 * 纯 Kotlin 整数矩形（不依赖 Android Framework），供帧差掩码、气泡聚合与排版规划
 * 在真机与纯 JVM 单元测试中共用同一套几何算法。
 */
data class PixelBox(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val isEmpty: Boolean get() = left >= right || top >= bottom
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2

    fun intersect(other: PixelBox): PixelBox? {
        val l = maxOf(left, other.left)
        val t = maxOf(top, other.top)
        val r = minOf(right, other.right)
        val b = minOf(bottom, other.bottom)
        return if (l < r && t < b) PixelBox(l, t, r, b) else null
    }

    fun union(other: PixelBox): PixelBox = PixelBox(
        left = minOf(left, other.left),
        top = minOf(top, other.top),
        right = maxOf(right, other.right),
        bottom = maxOf(bottom, other.bottom)
    )

    fun expand(dx: Int, dy: Int): PixelBox = PixelBox(
        left = left - dx,
        top = top - dy,
        right = right + dx,
        bottom = bottom + dy
    )

    fun clampTo(bounds: PixelBox): PixelBox {
        val w = width.coerceAtMost(bounds.width)
        val h = height.coerceAtMost(bounds.height)
        val l = left.coerceIn(bounds.left, (bounds.right - w).coerceAtLeast(bounds.left))
        val t = top.coerceIn(bounds.top, (bounds.bottom - h).coerceAtLeast(bounds.top))
        return PixelBox(l, t, l + w, t + h)
    }

    fun toAndroidRect(): Rect = Rect(left, top, right, bottom)

    companion object {
        fun fromAndroidRect(rect: Rect): PixelBox = PixelBox(rect.left, rect.top, rect.right, rect.bottom)
    }
}
