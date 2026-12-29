package com.screentrans.app.capture

import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.Point2i
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 统一全链路坐标映射器：
 * OCR 输入坐标系 <-> 捕获原帧坐标系 <-> 物理屏幕坐标系 <-> 悬浮窗局部坐标系。
 *
 * 所有几何变换均严格基于同一份 [FrameCaptureMetadata]，不硬编码任何状态栏或导航栏偏移。
 */
class FrameCoordinateMapper(val meta: FrameCaptureMetadata) {

    /**
     * 将 OCR 输入坐标系中的点逆映射回捕获原帧像素坐标系：
     * 逆转 0/90/180/270° 旋转 -> 逆转 scaleX/scaleY -> 加回 cropLeft/cropTop。
     */
    fun ocrPointToRawFrame(x: Float, y: Float): Pair<Float, Float> {
        val ocrW = meta.ocrInputWidth.coerceAtLeast(1).toFloat()
        val ocrH = meta.ocrInputHeight.coerceAtLeast(1).toFloat()
        val normalizedRotation = ((meta.rotationDegrees % 360) + 360) % 360
        val (unrotX, unrotY) = when (normalizedRotation) {
            90 -> y to (ocrW - x)
            180 -> (ocrW - x) to (ocrH - y)
            270 -> (ocrH - y) to x
            else -> x to y
        }
        val sx = if (meta.scaleX > 0f && meta.scaleX.isFinite()) meta.scaleX else 1f
        val sy = if (meta.scaleY > 0f && meta.scaleY.isFinite()) meta.scaleY else 1f
        val rawX = unrotX / sx + meta.cropLeft.toFloat()
        val rawY = unrotY / sy + meta.cropTop.toFloat()
        return rawX to rawY
    }

    /**
     * 将 OCR 输入坐标系中的矩形逆映射回捕获原帧像素坐标系。
     */
    fun ocrBoxToRawFrame(box: PixelBox): PixelBox {
        val (x0, y0) = ocrPointToRawFrame(box.left.toFloat(), box.top.toFloat())
        val (x1, y1) = ocrPointToRawFrame(box.right.toFloat(), box.top.toFloat())
        val (x2, y2) = ocrPointToRawFrame(box.right.toFloat(), box.bottom.toFloat())
        val (x3, y3) = ocrPointToRawFrame(box.left.toFloat(), box.bottom.toFloat())
        val maxW = meta.captureWidth.coerceAtLeast(0)
        val maxH = meta.captureHeight.coerceAtLeast(0)
        val left = minOf(minOf(x0, x1), minOf(x2, x3)).roundToInt().coerceIn(0, maxW)
        val top = minOf(minOf(y0, y1), minOf(y2, y3)).roundToInt().coerceIn(0, maxH)
        val right = maxOf(maxOf(x0, x1), maxOf(x2, x3)).roundToInt().coerceIn(left, maxW)
        val bottom = maxOf(maxOf(y0, y1), maxOf(y2, y3)).roundToInt().coerceIn(top, maxH)
        return PixelBox(left, top, right, bottom)
    }

    /**
     * 将 OCR 输入坐标系中的多边形顶点逆映射回捕获原帧像素坐标系。
     */
    fun ocrPolygonToRawFrame(polygon: List<Point2i>): List<Point2i> {
        if (polygon.isEmpty()) return emptyList()
        val maxW = meta.captureWidth.coerceAtLeast(0)
        val maxH = meta.captureHeight.coerceAtLeast(0)
        return polygon.map { pt ->
            val (rx, ry) = ocrPointToRawFrame(pt.x.toFloat(), pt.y.toFloat())
            Point2i(
                x = rx.roundToInt().coerceIn(0, maxW),
                y = ry.roundToInt().coerceIn(0, maxH)
            )
        }
    }

    /**
     * 将捕获原帧中的点线性映射到物理屏幕坐标系 [0..screenWidth, 0..screenHeight]：
     * 以 [FrameCaptureMetadata.contentBoundsInFrame] 对齐物理屏幕，兼容 MediaProjection 缩放与留黑。
     */
    fun rawFramePointToScreen(x: Float, y: Float): Pair<Float, Float> {
        val content = effectiveContentBounds()
        val screenW = meta.screenWidth.coerceAtLeast(1).toFloat()
        val screenH = meta.screenHeight.coerceAtLeast(1).toFloat()
        val sx = (x - content.left.toFloat()) * screenW / content.width.toFloat()
        val sy = (y - content.top.toFloat()) * screenH / content.height.toFloat()
        return sx to sy
    }

    /**
     * 将捕获原帧中的矩形映射到物理屏幕坐标系。
     */
    fun rawFrameBoxToScreen(box: PixelBox): PixelBox {
        val (x0, y0) = rawFramePointToScreen(box.left.toFloat(), box.top.toFloat())
        val (x1, y1) = rawFramePointToScreen(box.right.toFloat(), box.bottom.toFloat())
        val maxW = meta.screenWidth.coerceAtLeast(0)
        val maxH = meta.screenHeight.coerceAtLeast(0)
        val left = minOf(x0, x1).roundToInt().coerceIn(0, maxW)
        val top = minOf(y0, y1).roundToInt().coerceIn(0, maxH)
        val right = maxOf(x0, x1).roundToInt().coerceIn(left, maxW)
        val bottom = maxOf(y0, y1).roundToInt().coerceIn(top, maxH)
        return PixelBox(left, top, right, bottom)
    }

    /**
     * 将捕获原帧中的多边形顶点映射到物理屏幕坐标系。
     */
    fun rawFramePolygonToScreen(polygon: List<Point2i>): List<Point2i> {
        if (polygon.isEmpty()) return emptyList()
        val maxW = meta.screenWidth.coerceAtLeast(0)
        val maxH = meta.screenHeight.coerceAtLeast(0)
        return polygon.map { pt ->
            val (sx, sy) = rawFramePointToScreen(pt.x.toFloat(), pt.y.toFloat())
            Point2i(
                x = sx.roundToInt().coerceIn(0, maxW),
                y = sy.roundToInt().coerceIn(0, maxH)
            )
        }
    }

    /**
     * 将 OCR 输入坐标系中的矩形直接映射到物理屏幕坐标系（浮点串联避免二次取整误差）。
     */
    fun ocrBoxToScreen(box: PixelBox): PixelBox {
        val (x0, y0) = ocrPointToScreen(box.left.toFloat(), box.top.toFloat())
        val (x1, y1) = ocrPointToScreen(box.right.toFloat(), box.top.toFloat())
        val (x2, y2) = ocrPointToScreen(box.right.toFloat(), box.bottom.toFloat())
        val (x3, y3) = ocrPointToScreen(box.left.toFloat(), box.bottom.toFloat())
        val maxW = meta.screenWidth.coerceAtLeast(0)
        val maxH = meta.screenHeight.coerceAtLeast(0)
        val left = minOf(minOf(x0, x1), minOf(x2, x3)).roundToInt().coerceIn(0, maxW)
        val top = minOf(minOf(y0, y1), minOf(y2, y3)).roundToInt().coerceIn(0, maxH)
        val right = maxOf(maxOf(x0, x1), maxOf(x2, x3)).roundToInt().coerceIn(left, maxW)
        val bottom = maxOf(maxOf(y0, y1), maxOf(y2, y3)).roundToInt().coerceIn(top, maxH)
        return PixelBox(left, top, right, bottom)
    }

    /**
     * 将物理屏幕坐标点转换为悬浮窗 View 局部坐标。
     */
    fun screenPointToOverlayLocal(
        x: Float,
        y: Float,
        overlayWindowOrigin: Point2i
    ): Pair<Float, Float> = (x - overlayWindowOrigin.x.toFloat()) to (y - overlayWindowOrigin.y.toFloat())

    /**
     * 将物理屏幕矩形转换为悬浮窗 View 局部坐标矩形。
     */
    fun screenBoxToOverlayLocal(
        box: PixelBox,
        overlayWindowOrigin: Point2i
    ): PixelBox = PixelBox(
        left = box.left - overlayWindowOrigin.x,
        top = box.top - overlayWindowOrigin.y,
        right = box.right - overlayWindowOrigin.x,
        bottom = box.bottom - overlayWindowOrigin.y
    )

    private fun ocrPointToScreen(x: Float, y: Float): Pair<Float, Float> {
        val (rx, ry) = ocrPointToRawFrame(x, y)
        return rawFramePointToScreen(rx, ry)
    }

    private fun effectiveContentBounds(): PixelBox {
        val frameW = meta.captureWidth.coerceAtLeast(1)
        val frameH = meta.captureHeight.coerceAtLeast(1)
        val full = PixelBox(0, 0, frameW, frameH)
        val clipped = meta.contentBoundsInFrame.intersect(full)
        return if (clipped != null && !clipped.isEmpty) clipped else full
    }

    companion object {
        private const val SAMPLE_COUNT = 64
        private const val BLACK_CHANNEL_MAX = 6
        private const val MIN_BAR_PX = 4
        private const val MAX_BAR_RATIO_PER_SIDE = 0.30f
        private const val MIN_CONTENT_RATIO = 0.40f
        private const val MAX_ASYMMETRY_RATIO = 0.15f
        private const val MIN_ASYMMETRY_TOLERANCE_PX = 4

        /**
         * 通过边界采样识别 MediaProjection 等比缩放产生的上下/左右纯黑留黑边：
         * - 仅在整条边近似纯黑（R,G,B <= 6）、成对对称出现且占比合理时裁去留黑；
         * - 拒绝单边黑边（如状态栏/导航栏/顶部黑分镜）、深灰漫画页面与四边纯黑漫画回忆页，避免误裁。
         */
        fun detectContentBounds(
            width: Int,
            height: Int,
            getPixel: (Int, Int) -> Int
        ): PixelBox {
            val safeW = width.coerceAtLeast(0)
            val safeH = height.coerceAtLeast(0)
            val full = PixelBox(0, 0, safeW, safeH)
            if (safeW < 16 || safeH < 16) return full

            val maxVBar = (safeH * MAX_BAR_RATIO_PER_SIDE).toInt()
            val maxHBar = (safeW * MAX_BAR_RATIO_PER_SIDE).toInt()

            val checkVertical = isNearBlackRow(0, safeW, getPixel) &&
                isNearBlackRow(safeH - 1, safeW, getPixel)
            val checkHorizontal = isNearBlackCol(0, safeH, getPixel) &&
                isNearBlackCol(safeW - 1, safeH, getPixel)

            if (!checkVertical && !checkHorizontal) return full

            val top = if (checkVertical) countBlackRowsFromTop(safeW, safeH, maxVBar + 1, getPixel) else 0
            val bottom = if (checkVertical) countBlackRowsFromBottom(safeW, safeH, maxVBar + 1, getPixel) else 0
            val left = if (checkHorizontal) countBlackColsFromLeft(safeW, safeH, maxHBar + 1, getPixel) else 0
            val right = if (checkHorizontal) countBlackColsFromRight(safeW, safeH, maxHBar + 1, getPixel) else 0

            val hasBothVerticalMargins = top >= MIN_BAR_PX && bottom >= MIN_BAR_PX
            val hasBothHorizontalMargins = left >= MIN_BAR_PX && right >= MIN_BAR_PX

            // MediaProjection 等比居中适配不会同时在四条边产生留黑，四边黑框视为暗色漫画页。
            if (hasBothVerticalMargins && hasBothHorizontalMargins) return full

            val validLetterbox = hasBothVerticalMargins &&
                top <= maxVBar &&
                bottom <= maxVBar &&
                isSymmetricBar(top, bottom) &&
                (safeH - top - bottom) >= (safeH * MIN_CONTENT_RATIO).toInt()

            if (validLetterbox) {
                return PixelBox(0, top, safeW, safeH - bottom)
            }

            val validPillarbox = hasBothHorizontalMargins &&
                left <= maxHBar &&
                right <= maxHBar &&
                isSymmetricBar(left, right) &&
                (safeW - left - right) >= (safeW * MIN_CONTENT_RATIO).toInt()

            if (validPillarbox) {
                return PixelBox(left, 0, safeW - right, safeH)
            }

            return full
        }

        private fun countBlackRowsFromTop(
            width: Int,
            height: Int,
            limit: Int,
            getPixel: (Int, Int) -> Int
        ): Int {
            val maxRows = limit.coerceAtMost(height)
            var count = 0
            while (count < maxRows && isNearBlackRow(count, width, getPixel)) {
                count++
            }
            return count
        }

        private fun countBlackRowsFromBottom(
            width: Int,
            height: Int,
            limit: Int,
            getPixel: (Int, Int) -> Int
        ): Int {
            val maxRows = limit.coerceAtMost(height)
            var count = 0
            while (count < maxRows && isNearBlackRow(height - 1 - count, width, getPixel)) {
                count++
            }
            return count
        }

        private fun countBlackColsFromLeft(
            width: Int,
            height: Int,
            limit: Int,
            getPixel: (Int, Int) -> Int
        ): Int {
            val maxCols = limit.coerceAtMost(width)
            var count = 0
            while (count < maxCols && isNearBlackCol(count, height, getPixel)) {
                count++
            }
            return count
        }

        private fun countBlackColsFromRight(
            width: Int,
            height: Int,
            limit: Int,
            getPixel: (Int, Int) -> Int
        ): Int {
            val maxCols = limit.coerceAtMost(width)
            var count = 0
            while (count < maxCols && isNearBlackCol(width - 1 - count, height, getPixel)) {
                count++
            }
            return count
        }

        private fun isNearBlackRow(y: Int, width: Int, getPixel: (Int, Int) -> Int): Boolean {
            if (width <= SAMPLE_COUNT) {
                for (x in 0 until width) {
                    if (!isNearPureBlack(getPixel(x, y))) return false
                }
                return true
            }
            val maxX = (width - 1).toLong()
            val denom = (SAMPLE_COUNT - 1).toLong()
            for (i in 0 until SAMPLE_COUNT) {
                val x = (i.toLong() * maxX / denom).toInt()
                if (!isNearPureBlack(getPixel(x, y))) return false
            }
            return true
        }

        private fun isNearBlackCol(x: Int, height: Int, getPixel: (Int, Int) -> Int): Boolean {
            if (height <= SAMPLE_COUNT) {
                for (y in 0 until height) {
                    if (!isNearPureBlack(getPixel(x, y))) return false
                }
                return true
            }
            val maxY = (height - 1).toLong()
            val denom = (SAMPLE_COUNT - 1).toLong()
            for (i in 0 until SAMPLE_COUNT) {
                val y = (i.toLong() * maxY / denom).toInt()
                if (!isNearPureBlack(getPixel(x, y))) return false
            }
            return true
        }

        private fun isNearPureBlack(argb: Int): Boolean {
            val alpha = (argb ushr 24) and 0xFF
            if (alpha == 0) return true
            val r = (argb ushr 16) and 0xFF
            val g = (argb ushr 8) and 0xFF
            val b = argb and 0xFF
            return r <= BLACK_CHANNEL_MAX && g <= BLACK_CHANNEL_MAX && b <= BLACK_CHANNEL_MAX
        }

        private fun isSymmetricBar(a: Int, b: Int): Boolean {
            val tolerance = maxOf(
                MIN_ASYMMETRY_TOLERANCE_PX,
                ((a + b) * MAX_ASYMMETRY_RATIO).roundToInt()
            )
            return abs(a - b) <= tolerance
        }
    }
}
