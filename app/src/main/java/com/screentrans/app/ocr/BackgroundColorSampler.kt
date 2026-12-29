package com.screentrans.app.ocr

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import kotlin.math.pow

object BackgroundColorSampler {
    private const val PER_EDGE = 8
    private const val OUTSET = 3
    private const val DARK = 24
    private val fallback = Color.argb(230, 24, 24, 28) to Color.WHITE

    fun sampleColors(bitmap: Bitmap, rect: Rect): Pair<Int, Int> {
        if (bitmap.isRecycled) return fallback
        val box = Rect(rect)
        if (!box.intersect(0, 0, bitmap.width, bitmap.height) || box.isEmpty) return fallback
        return bitmap.withReadablePixels { sampleEdges(it, box) }
    }

    private fun sampleEdges(bitmap: Bitmap, box: Rect): Pair<Int, Int> {
        // Rect 的右、下边界不包含在框内。外扩不足时仅将对应一边退回框内。
        val left = if (box.left >= OUTSET) box.left - OUTSET else box.left
        val top = if (box.top >= OUTSET) box.top - OUTSET else box.top
        val right = if (box.right <= bitmap.width - OUTSET) box.right - 1 + OUTSET else box.right - 1
        val bottom = if (box.bottom <= bitmap.height - OUTSET) box.bottom - 1 + OUTSET else box.bottom - 1

        val red = IntArray(PER_EDGE * 4)
        val green = IntArray(red.size)
        val blue = IntArray(red.size)
        fun sample(index: Int, x: Int, y: Int) {
            val color = bitmap.getPixel(x, y)
            red[index] = Color.red(color)
            green[index] = Color.green(color)
            blue[index] = Color.blue(color)
        }

        for (i in 0 until PER_EDGE) {
            val x = box.left + (2 * i + 1) * box.width() / (2 * PER_EDGE)
            val y = box.top + (2 * i + 1) * box.height() / (2 * PER_EDGE)
            sample(4 * i, x, top)
            sample(4 * i + 1, x, bottom)
            sample(4 * i + 2, left, y)
            sample(4 * i + 3, right, y)
        }

        val r = median(red)
        val g = median(green)
        val b = median(blue)
        val luminance = 0.2126 * linear(r) + 0.7152 * linear(g) + 0.0722 * linear(b)
        val whiteContrast = 1.05 / (luminance + 0.05)
        val darkContrast = (luminance + 0.05) / (linear(DARK) + 0.05)
        val foreground = if (darkContrast > whiteContrast) Color.rgb(DARK, DARK, DARK) else Color.WHITE
        return Color.argb(230, r, g, b) to foreground
    }

    private fun median(values: IntArray): Int {
        values.sort()
        val mid = values.size / 2
        return (values[mid - 1] + values[mid]) / 2
    }

    private fun linear(channel: Int): Double {
        val s = channel / 255.0
        return if (s <= 0.04045) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
    }
}

// 硬件位图不能直接读取像素。只回收为读取像素创建的软件副本。
internal inline fun <T> Bitmap.withReadablePixels(read: (Bitmap) -> T): T {
    if (config != Bitmap.Config.HARDWARE) return read(this)
    val software = checkNotNull(copy(Bitmap.Config.ARGB_8888, false))
    return try {
        read(software)
    } finally {
        software.recycle()
    }
}
