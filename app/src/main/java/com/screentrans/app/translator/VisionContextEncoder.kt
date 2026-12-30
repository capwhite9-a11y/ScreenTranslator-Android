package com.screentrans.app.translator

import android.graphics.Bitmap
import android.util.Base64
import com.screentrans.app.model.PixelBox
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * 视觉辅助上下文的纯几何裁剪与等比缩放规划结果。
 */
data class VisionCropPlan(
    val cropBox: PixelBox,
    val targetWidth: Int,
    val targetHeight: Int
)

/**
 * 隐私优先的视觉辅助上下文编码器。
 *
 * - 几何计算 [computeCropAndScale] 为纯 Kotlin，零 Android 依赖，供 JVM 单测直接验证；
 * - [encodeReadingAreaToDataUrl] 严格按 `effectiveReadingBoundsInFrame` 物理裁剪图像，
 *   将系统状态栏、导航栏与浏览器地址栏在离开设备前直接截掉，并等比缩放至最长边不超过 [maxLongSide]；
 * - 绝不记录 Base64 内容或像素信息，并在 `finally` 中安全回收中间创建的 Bitmap。
 */
object VisionContextEncoder {
    const val MAX_VISION_LONG_SIDE = 1280
    const val DEFAULT_JPEG_QUALITY = 80

    fun computeCropAndScale(
        frameWidth: Int,
        frameHeight: Int,
        readingBounds: PixelBox?,
        maxLongSide: Int = MAX_VISION_LONG_SIDE
    ): VisionCropPlan {
        if (frameWidth <= 0 || frameHeight <= 0) {
            return VisionCropPlan(PixelBox(0, 0, 0, 0), 0, 0)
        }
        val frameBox = PixelBox(0, 0, frameWidth, frameHeight)
        val cropBox = if (readingBounds == null) {
            frameBox
        } else {
            // 严格裁剪到阅读区与帧边界的交集；若交集为空则拒绝输出，避免泄露安全区外画面。
            readingBounds.intersect(frameBox)
                ?: return VisionCropPlan(PixelBox(0, 0, 0, 0), 0, 0)
        }
        if (cropBox.isEmpty) {
            return VisionCropPlan(PixelBox(0, 0, 0, 0), 0, 0)
        }

        val safeMax = maxLongSide.coerceAtLeast(1)
        val cropW = cropBox.width
        val cropH = cropBox.height
        val longSide = maxOf(cropW, cropH)
        if (longSide <= safeMax) {
            return VisionCropPlan(cropBox, cropW, cropH)
        }

        val scale = safeMax.toDouble() / longSide.toDouble()
        val targetW = (cropW * scale).roundToInt().coerceIn(1, safeMax)
        val targetH = (cropH * scale).roundToInt().coerceIn(1, safeMax)
        return VisionCropPlan(cropBox, targetW, targetH)
    }

    fun encodeReadingAreaToDataUrl(
        bitmap: Bitmap,
        readingBounds: PixelBox?,
        maxLongSide: Int = MAX_VISION_LONG_SIDE,
        jpegQuality: Int = DEFAULT_JPEG_QUALITY
    ): String? {
        if (bitmap.isRecycled) return null
        val plan = computeCropAndScale(
            frameWidth = bitmap.width,
            frameHeight = bitmap.height,
            readingBounds = readingBounds,
            maxLongSide = maxLongSide
        )
        if (plan.cropBox.isEmpty || plan.targetWidth <= 0 || plan.targetHeight <= 0) {
            return null
        }

        var cropped: Bitmap? = null
        var scaled: Bitmap? = null
        return try {
            val isFullFrame = plan.cropBox.left == 0 &&
                plan.cropBox.top == 0 &&
                plan.cropBox.right == bitmap.width &&
                plan.cropBox.bottom == bitmap.height

            val sourceForScale = if (isFullFrame) {
                bitmap
            } else {
                Bitmap.createBitmap(
                    bitmap,
                    plan.cropBox.left,
                    plan.cropBox.top,
                    plan.cropBox.width,
                    plan.cropBox.height
                ).also { cropped = it }
            }

            val finalBitmap = if (
                sourceForScale.width == plan.targetWidth &&
                sourceForScale.height == plan.targetHeight
            ) {
                sourceForScale
            } else {
                Bitmap.createScaledBitmap(
                    sourceForScale,
                    plan.targetWidth,
                    plan.targetHeight,
                    true
                ).also { scaled = it }
            }

            val out = ByteArrayOutputStream()
            val compressed = finalBitmap.compress(
                Bitmap.CompressFormat.JPEG,
                jpegQuality.coerceIn(1, 100),
                out
            )
            if (!compressed || out.size() == 0) return null

            val encoded = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            "data:image/jpeg;base64,$encoded"
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: RuntimeException) {
            null
        } finally {
            val scaledRef = scaled
            if (scaledRef != null && scaledRef !== bitmap && scaledRef !== cropped && !scaledRef.isRecycled) {
                scaledRef.recycle()
            }
            val croppedRef = cropped
            if (croppedRef != null && croppedRef !== bitmap && !croppedRef.isRecycled) {
                croppedRef.recycle()
            }
        }
    }
}
