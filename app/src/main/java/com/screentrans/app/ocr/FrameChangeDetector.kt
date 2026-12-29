package com.screentrans.app.ocr

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import com.screentrans.app.model.PixelBox
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/**
 * 帧变化探测结果（仅含数值指标与原因，不含图像像素）。
 */
data class FrameProbeResult(
    val changed: Boolean,
    val mad: Double,
    val activePixelRatio: Double,
    val reason: String
)

/**
 * 64×64 灰度采样帧（供真机 Bitmap 与纯 JVM 单元测试统一比较）。
 */
class GrayscaleSample(
    val width: Int,
    val height: Int,
    val gridSize: Int,
    val luma: IntArray
)

/**
 * 纯 Kotlin 帧差引擎：
 * 1. 只在合法内容区域（排除状态栏、导航栏、异形屏切口）内计算像素差；
 * 2. 支持排除 App 自有覆盖层矩形（悬浮球、译文块、顶部提示条），避免自触发刷新；
 * 3. 区分「无侵入探测（不修改基准）」与「干净帧提交基准（commitBaseline）」，并支持翻页稳定判定。
 */
class FrameDiffEngine(private val gridSize: Int = DEFAULT_GRID_SIZE) {
    private var baseline: GrayscaleSample? = null
    private var pendingProbe: GrayscaleSample? = null

    @Synchronized
    fun hasBaseline(): Boolean = baseline != null

    @Synchronized
    fun probeAgainstBaseline(
        sample: GrayscaleSample,
        contentBounds: PixelBox,
        excludedBoxes: List<PixelBox>,
        changeThreshold: Double = DEFAULT_CHANGE_THRESHOLD
    ): FrameProbeResult {
        val base = baseline
            ?: return FrameProbeResult(
                changed = true,
                mad = 1.0,
                activePixelRatio = 1.0,
                reason = "no_baseline"
            )
        if (base.width != sample.width || base.height != sample.height || base.gridSize != sample.gridSize) {
            return FrameProbeResult(
                changed = true,
                mad = 1.0,
                activePixelRatio = 1.0,
                reason = "screen_resized"
            )
        }
        val diff = computeMaskedMad(base, sample, contentBounds, excludedBoxes)
        if (diff.activeRatio < MIN_ACTIVE_PIXEL_RATIO) {
            return FrameProbeResult(
                changed = false,
                mad = diff.mad,
                activePixelRatio = diff.activeRatio,
                reason = "insufficient_unmasked_area"
            )
        }
        return if (diff.mad >= changeThreshold) {
            FrameProbeResult(
                changed = true,
                mad = diff.mad,
                activePixelRatio = diff.activeRatio,
                reason = "content_changed"
            )
        } else {
            pendingProbe = null
            FrameProbeResult(
                changed = false,
                mad = diff.mad,
                activePixelRatio = diff.activeRatio,
                reason = "below_threshold"
            )
        }
    }

    /**
     * 翻页稳定判定：比较当前探测帧与上一探测帧在合法未遮挡内容区的差异。
     * 只有差异低于 [stabilityThreshold] 时才认为翻页/滚动动画已停稳。
     */
    @Synchronized
    fun evaluateStability(
        sample: GrayscaleSample,
        contentBounds: PixelBox,
        excludedBoxes: List<PixelBox>,
        stabilityThreshold: Double = DEFAULT_STABILITY_THRESHOLD
    ): FrameProbeResult {
        val prev = pendingProbe
        pendingProbe = sample
        if (prev == null || prev.width != sample.width || prev.height != sample.height) {
            return FrameProbeResult(
                changed = false,
                mad = 1.0,
                activePixelRatio = 1.0,
                reason = "awaiting_next_frame"
            )
        }
        val diff = computeMaskedMad(prev, sample, contentBounds, excludedBoxes)
        if (diff.activeRatio < MIN_ACTIVE_PIXEL_RATIO) {
            return FrameProbeResult(
                changed = false,
                mad = diff.mad,
                activePixelRatio = diff.activeRatio,
                reason = "insufficient_unmasked_area"
            )
        }
        val stable = diff.mad <= stabilityThreshold
        return FrameProbeResult(
            changed = stable,
            mad = diff.mad,
            activePixelRatio = diff.activeRatio,
            reason = if (stable) "page_stabilized" else "still_animating"
        )
    }

    @Synchronized
    fun commitBaseline(sample: GrayscaleSample) {
        baseline = sample
        pendingProbe = null
    }

    @Synchronized
    fun clearPendingProbe() {
        pendingProbe = null
    }

    @Synchronized
    fun reset() {
        baseline = null
        pendingProbe = null
    }

    private data class MaskedDiff(val mad: Double, val activeRatio: Double)

    private fun computeMaskedMad(
        a: GrayscaleSample,
        b: GrayscaleSample,
        contentBounds: PixelBox,
        excludedBoxes: List<PixelBox>
    ): MaskedDiff {
        val g = gridSize
        val safe = contentBounds.intersect(PixelBox(0, 0, a.width, a.height))
            ?: PixelBox(0, 0, a.width, a.height)
        if (safe.isEmpty || a.width <= 0 || a.height <= 0) {
            return MaskedDiff(0.0, 0.0)
        }

        val minGx = floor(safe.left.toDouble() * g / a.width).toInt().coerceIn(0, g - 1)
        val maxGx = (ceil(safe.right.toDouble() * g / a.width).toInt() - 1).coerceIn(minGx, g - 1)
        val minGy = floor(safe.top.toDouble() * g / a.height).toInt().coerceIn(0, g - 1)
        val maxGy = (ceil(safe.bottom.toDouble() * g / a.height).toInt() - 1).coerceIn(minGy, g - 1)

        // 把自有覆盖层外扩 1 个网格单元，防止 64×64 双线性缩放把覆盖层边缘渗入相邻格子。
        val maskedGridBoxes = excludedBoxes.mapNotNull { raw ->
            val clipped = raw.intersect(safe) ?: return@mapNotNull null
            val gx0 = (floor(clipped.left.toDouble() * g / a.width).toInt() - 1).coerceIn(0, g - 1)
            val gx1 = (ceil(clipped.right.toDouble() * g / a.width).toInt()).coerceIn(gx0, g - 1)
            val gy0 = (floor(clipped.top.toDouble() * g / a.height).toInt() - 1).coerceIn(0, g - 1)
            val gy1 = (ceil(clipped.bottom.toDouble() * g / a.height).toInt()).coerceIn(gy0, g - 1)
            PixelBox(gx0, gy0, gx1 + 1, gy1 + 1)
        }

        var contentCells = 0
        var activeCells = 0
        var diffSum = 0L
        for (gy in minGy..maxGy) {
            val rowOffset = gy * g
            for (gx in minGx..maxGx) {
                contentCells++
                var excluded = false
                for (mask in maskedGridBoxes) {
                    if (gx in mask.left until mask.right && gy in mask.top until mask.bottom) {
                        excluded = true
                        break
                    }
                }
                if (excluded) continue
                activeCells++
                val idx = rowOffset + gx
                diffSum += abs(a.luma[idx] - b.luma[idx])
            }
        }
        if (contentCells == 0 || activeCells == 0) {
            return MaskedDiff(0.0, 0.0)
        }
        val mad = diffSum.toDouble() / (activeCells * 255.0)
        val ratio = activeCells.toDouble() / contentCells.toDouble()
        return MaskedDiff(mad, ratio)
    }

    companion object {
        const val DEFAULT_GRID_SIZE = 64
        const val DEFAULT_CHANGE_THRESHOLD = 0.035
        const val DEFAULT_STABILITY_THRESHOLD = 0.012
        const val MIN_ACTIVE_PIXEL_RATIO = 0.12
    }
}

/**
 * Android Bitmap 适配器，复用 [FrameDiffEngine] 实现合法内容区与自有覆盖层排除。
 */
class FrameChangeDetector {
    private val engine = FrameDiffEngine(FrameDiffEngine.DEFAULT_GRID_SIZE)

    fun extractSample(bitmap: Bitmap): GrayscaleSample {
        require(!bitmap.isRecycled) { "无法采样已回收的位图" }
        val size = FrameDiffEngine.DEFAULT_GRID_SIZE
        val pixels = IntArray(size * size)
        val scaled = Bitmap.createScaledBitmap(bitmap, size, size, true)
        try {
            scaled.withReadablePixels {
                it.getPixels(pixels, 0, size, 0, 0, size, size)
            }
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
        val luma = IntArray(size * size)
        for (i in pixels.indices) {
            val p = pixels[i]
            luma[i] = (77 * Color.red(p) + 150 * Color.green(p) + 29 * Color.blue(p) + 128) shr 8
        }
        return GrayscaleSample(bitmap.width, bitmap.height, size, luma)
    }

    fun hasBaseline(): Boolean = engine.hasBaseline()

    fun probeAgainstBaseline(
        bitmap: Bitmap,
        contentBounds: Rect,
        excludedRects: List<Rect>,
        threshold: Double = FrameDiffEngine.DEFAULT_CHANGE_THRESHOLD
    ): Pair<GrayscaleSample, FrameProbeResult> {
        val sample = extractSample(bitmap)
        val result = engine.probeAgainstBaseline(
            sample = sample,
            contentBounds = PixelBox.fromAndroidRect(contentBounds),
            excludedBoxes = excludedRects.map(PixelBox::fromAndroidRect),
            changeThreshold = threshold
        )
        return sample to result
    }

    fun evaluateStability(
        sample: GrayscaleSample,
        contentBounds: Rect,
        excludedRects: List<Rect>,
        stabilityThreshold: Double = FrameDiffEngine.DEFAULT_STABILITY_THRESHOLD
    ): FrameProbeResult = engine.evaluateStability(
        sample = sample,
        contentBounds = PixelBox.fromAndroidRect(contentBounds),
        excludedBoxes = excludedRects.map(PixelBox::fromAndroidRect),
        stabilityThreshold = stabilityThreshold
    )

    fun commitBaseline(bitmap: Bitmap) {
        engine.commitBaseline(extractSample(bitmap))
    }

    fun commitBaseline(sample: GrayscaleSample) {
        engine.commitBaseline(sample)
    }

    fun clearPendingProbe() = engine.clearPendingProbe()

    /** 兼容旧调用的简化入口。 */
    fun hasSignificantChange(bitmap: Bitmap, threshold: Double = FrameDiffEngine.DEFAULT_CHANGE_THRESHOLD): Boolean {
        val full = Rect(0, 0, bitmap.width, bitmap.height)
        val (sample, result) = probeAgainstBaseline(bitmap, full, emptyList(), threshold)
        if (result.changed) engine.commitBaseline(sample)
        return result.changed
    }

    fun reset() = engine.reset()
}
