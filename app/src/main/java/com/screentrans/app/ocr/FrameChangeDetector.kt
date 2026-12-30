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
    val reason: String,
    val maxTileMad: Double = 0.0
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

// Bitmap baselines and direct RGBA probes must sample exactly the same pixel centers.
internal inline fun sampleLumaGrid(width: Int, height: Int, readLuma: (Int, Int) -> Int): GrayscaleSample {
    val size = FrameDiffEngine.DEFAULT_GRID_SIZE
    val luma = IntArray(size * size)
    for (gy in 0 until size) {
        val y = ((2L * gy + 1) * height / (2 * size)).toInt()
        for (gx in 0 until size) {
            val x = ((2L * gx + 1) * width / (2 * size)).toInt()
            luma[gy * size + gx] = readLuma(x, y)
        }
    }
    return GrayscaleSample(width, height, size, luma)
}

/**
 * 纯 Kotlin 帧差引擎：
 * 1. 只在合法内容区域（排除状态栏、导航栏、异形屏切口）内计算像素差；
 * 2. 支持排除 App 自有覆盖层矩形（悬浮球、译文块、顶部提示条），避免自触发刷新；
 * 3. 区分「无侵入探测（不修改基准）」与「干净帧提交基准（commitBaseline）」，并支持翻页稳定判定。
 */
class FrameDiffEngine(private val gridSize: Int = DEFAULT_GRID_SIZE) {
    private var baseline: GrayscaleSample? = null
    private var pendingProbe: GrayscaleSample? = null
    private val changedCellCounts = IntArray(TILES_PER_AXIS * TILES_PER_AXIS)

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
        return probeAgainst(base, sample, contentBounds, excludedBoxes, changeThreshold)
    }

    internal fun probeAgainst(
        base: GrayscaleSample,
        sample: GrayscaleSample,
        contentBounds: PixelBox,
        excludedBoxes: List<PixelBox>,
        changeThreshold: Double
    ): FrameProbeResult {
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
                reason = "insufficient_unmasked_area",
                maxTileMad = diff.maxTileMad
            )
        }
        val global = diff.mad >= changeThreshold &&
            (diff.totalChangedCells >= MIN_GLOBAL_CHANGED_CELLS || diff.mad >= changeThreshold * GLOBAL_FLAT_SHIFT_FACTOR)
        val local = diff.hasLocalChange(changeThreshold)
        return FrameProbeResult(
            changed = global || local,
            mad = diff.mad,
            activePixelRatio = diff.activeRatio,
            reason = when {
                global -> "content_changed"
                local -> "local_content_changed"
                diff.mad >= changeThreshold -> "minor_global_noise"
                diff.totalChangedCells > 0 && diff.maxTileMad >= localMadThreshold(changeThreshold) ->
                    "minor_local_noise"
                else -> "below_threshold"
            },
            maxTileMad = diff.maxTileMad
        )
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
        if (prev == null || prev.width != sample.width || prev.height != sample.height ||
            prev.gridSize != sample.gridSize
        ) {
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
                reason = "insufficient_unmasked_area",
                maxTileMad = diff.maxTileMad
            )
        }
        val stable = diff.mad <= stabilityThreshold && !diff.hasLocalChange(stabilityThreshold)
        return FrameProbeResult(
            changed = stable,
            mad = diff.mad,
            activePixelRatio = diff.activeRatio,
            reason = if (stable) "page_stabilized" else "still_animating",
            maxTileMad = diff.maxTileMad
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

    private data class MaskedDiff(
        val mad: Double,
        val activeRatio: Double,
        val maxTileMad: Double = 0.0,
        val strongestQualifiedMad: Double = 0.0,
        val secondQualifiedMad: Double = 0.0,
        val totalChangedCells: Int = 0
    ) {
        fun hasLocalChange(threshold: Double): Boolean {
            val localThreshold = localMadThreshold(threshold)
            return strongestQualifiedMad >= localThreshold &&
                (secondQualifiedMad >= localThreshold || strongestQualifiedMad >= 0.11)
        }
    }

    @Synchronized
    private fun computeMaskedMad(
        a: GrayscaleSample,
        b: GrayscaleSample,
        contentBounds: PixelBox,
        excludedBoxes: List<PixelBox>
    ): MaskedDiff {
        val g = gridSize
        val safe = contentBounds.intersect(PixelBox(0, 0, a.width, a.height))
            ?: return MaskedDiff(0.0, 0.0)
        if (g <= 0 || a.gridSize != g || b.gridSize != g ||
            g.toLong() * g > minOf(a.luma.size, b.luma.size)
        ) {
            return MaskedDiff(0.0, 0.0)
        }

        // Only include cells entirely inside content, even for fractional system bar boundaries.
        val minGx = ceil(safe.left.toDouble() * g / a.width).toInt()
        val maxGx = floor(safe.right.toDouble() * g / a.width).toInt() - 1
        val minGy = ceil(safe.top.toDouble() * g / a.height).toInt()
        val maxGy = floor(safe.bottom.toDouble() * g / a.height).toInt() - 1

        // 保留一格的边缘余量，避免浮层边缘和坐标取整误差触发翻页。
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
        var changedCells = 0
        changedCellCounts.fill(0)
        var diffSum = 0L
        val tileCounts = IntArray(TILES_PER_AXIS * TILES_PER_AXIS)
        val tileSums = LongArray(tileCounts.size)
        for (gy in minGy..maxGy) {
            val rowOffset = gy * g
            val tileRow = (gy * TILES_PER_AXIS / g) * TILES_PER_AXIS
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
                val delta = abs(a.luma[idx] - b.luma[idx])
                diffSum += delta
                val tile = tileRow + gx * TILES_PER_AXIS / g
                tileCounts[tile]++
                tileSums[tile] += delta.toLong()
                if (delta >= PIXEL_CHANGE_DELTA) {
                    changedCellCounts[tile]++
                    changedCells++
                }
            }
        }
        if (contentCells == 0 || activeCells == 0) {
            return MaskedDiff(0.0, 0.0)
        }
        val mad = diffSum.toDouble() / (activeCells * 255.0)
        val ratio = activeCells.toDouble() / contentCells.toDouble()
        var largest = 0.0
        var strongestQualified = 0.0
        var secondQualified = 0.0
        for (tile in tileCounts.indices) {
            if (tileCounts[tile] < MIN_ACTIVE_CELLS_PER_TILE) continue
            val localMad = tileSums[tile] / (255.0 * tileCounts[tile])
            // 诊断保留最大差值。局部变化的两个证据必须各自满足面积和变化点数要求。
            largest = maxOf(largest, localMad)
            if (changedCellCounts[tile] < MIN_CHANGED_CELLS_IN_TILE) continue
            if (localMad >= strongestQualified) {
                secondQualified = strongestQualified
                strongestQualified = localMad
            } else if (localMad > secondQualified) {
                secondQualified = localMad
            }
        }
        return MaskedDiff(mad, ratio, largest, strongestQualified, secondQualified, changedCells)
    }

    companion object {
        private const val TILES_PER_AXIS = 4
        private const val MIN_ACTIVE_CELLS_PER_TILE = 12
        private const val PIXEL_CHANGE_DELTA = 18
        private const val MIN_CHANGED_CELLS_IN_TILE = 16
        private const val MIN_GLOBAL_CHANGED_CELLS = 16
        private const val GLOBAL_FLAT_SHIFT_FACTOR = 1.75
        private fun localMadThreshold(threshold: Double) = maxOf(threshold * 2.4, 0.085)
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
        return bitmap.withReadablePixels { readable ->
            sampleLumaGrid(bitmap.width, bitmap.height) { x, y ->
                val p = readable.getPixel(x, y)
                (77 * Color.red(p) + 150 * Color.green(p) + 29 * Color.blue(p) + 128) shr 8
            }
        }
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
