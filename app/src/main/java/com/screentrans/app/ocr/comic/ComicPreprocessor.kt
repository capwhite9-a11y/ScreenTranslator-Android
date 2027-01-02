package com.screentrans.app.ocr.comic

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.PixelBox
import kotlin.math.roundToInt

data class DetectionWindow(
    val cropBox: PixelBox, val inputSize: Int, val scale: Float, val padX: Float, val padY: Float,
    val inputWidth: Int = inputSize, val inputHeight: Int = inputSize
) {
    /** Remove only whole DBNet strides of empty padding. Keep the sampling grid,
     * scale and an edge margin, including on the far side of a top-left image. */
    internal fun compact(): DetectionWindow {
        fun trim(pad: Float) = ((pad - 16f).toInt().coerceAtLeast(0) / 32) * 32
        val left = trim(padX)
        val top = trim(padY)
        val right = trim(inputWidth - padX - cropBox.width * scale)
        val bottom = trim(inputHeight - padY - cropBox.height * scale)
        return copy(padX = padX - left, padY = padY - top, inputWidth = inputWidth - left - right,
            inputHeight = inputHeight - top - bottom)
    }
}

@JvmOverloads
fun planDetectionWindows(
    contentBounds: PixelBox,
    targetInputSize: Int? = null,
    topLeftPad: Boolean = false
): List<DetectionWindow> {
    if (targetInputSize != null) require(targetInputSize > 0)
    val b = contentBounds
    if (b.isEmpty) return emptyList()
    fun window(box: PixelBox, size: Int): DetectionWindow {
        val scale = size.toFloat() / maxOf(box.width, box.height)
        val padX = if (topLeftPad) 0f else (size - box.width * scale) / 2
        val padY = if (topLeftPad) 0f else (size - box.height * scale) / 2
        return DetectionWindow(box, size, scale, padX, padY)
    }
    val tallRatio = if (targetInputSize == null) 1.8 else 2.2
    val wideRatio = if (targetInputSize == null) 1.5 else 1.8
    // Each crop spans 5/9 of the long axis, sharing 1/5 of its length with the other crop.
    return when {
        b.height >= b.width * tallRatio -> {
            val size = targetInputSize ?: 768
            val span = (b.height * 5.0 / 9).roundToInt()
            listOf(window(b.copy(bottom = b.top + span), size), window(b.copy(top = b.bottom - span), size))
        }
        b.width >= b.height * wideRatio -> {
            val size = targetInputSize ?: 640
            val span = (b.width * 5.0 / 9).roundToInt()
            listOf(window(b.copy(right = b.left + span), size), window(b.copy(left = b.right - span), size))
        }
        else -> listOf(window(b, targetInputSize ?: 640))
    }
}

internal class SamplingAxis(size: Int) {
    val low = IntArray(size)
    val high = IntArray(size)
    val weight = FloatArray(size)

    fun prepare(n: Int, start: Int, length: Int, stride: Int, pad: Float, scale: Float) {
        for (i in 0 until n) {
            val position = (i + 0.5f - pad) / scale
            if (position < 0f || position >= length) {
                low[i] = -1
                continue
            }
            val pixel = (position - 0.5f).coerceIn(0f, length - 1f)
            val base = pixel.toInt()
            low[i] = (start + base) * stride
            high[i] = (start + minOf(base + 1, length - 1)) * stride
            weight[i] = pixel - base
        }
    }
}

/** Confine to one inference worker. Returned tensors are borrowed until the next fill. */
class DetectorWorkspace(maxInputSize: Int = 768) {
    internal val x = SamplingAxis(maxInputSize)
    internal val y = SamplingAxis(maxInputSize)
    // Windows within one detection use the same size. Bound idle retention to one
    // tensor across model/size changes. Trimming drops a reference, never mutates a live input.
    private var buffer: FloatArray? = null

    @Synchronized
    internal fun tensor(width: Int, height: Int = width): FloatArray {
        require(width in 1..x.low.size && height in 1..y.low.size)
        val length = 3 * width * height
        return buffer?.takeIf { it.size == length } ?: FloatArray(length).also { buffer = it }
    }

    @Synchronized
    internal fun clear() {
        buffer = null
    }
}

private val IMAGENET_MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
private val IMAGENET_INV_STD = floatArrayOf(1f / (255f * 0.229f), 1f / (255f * 0.224f), 1f / (255f * 0.225f))
private val IMAGENET_OFFSET = floatArrayOf(0.485f / 0.229f, 0.456f / 0.224f, 0.406f / 0.225f)

fun fillLetterboxNchw(
    image: ArgbImage,
    window: DetectionWindow,
    workspace: DetectorWorkspace,
    useImageNetNorm: Boolean = false
): FloatArray = fillLetterboxNchw(
    image, window, workspace, if (useImageNetNorm) "imagenet" else "symmetric"
)

fun fillLetterboxNchw(
    image: ArgbImage,
    window: DetectionWindow,
    workspace: DetectorWorkspace,
    normalizationMode: String,
    channelOrder: String = "rgb"
): FloatArray {
    val (box, _, scale, padX, padY, width, height) = window
    require(scale > 0 && !box.isEmpty && box.left >= 0 && box.top >= 0 &&
        box.right <= image.width && box.bottom <= image.height)
    val out = workspace.tensor(width, height)
    val x = workspace.x
    val y = workspace.y
    x.prepare(width, box.left, box.width, 1, padX, scale)
    y.prepare(height, box.top, box.height, image.width, padY, scale)
    val pixels = image.pixels
    val plane = width * height
    val useImageNetNorm = normalizationMode == "imagenet"
    val useUnitNorm = normalizationMode == "unit"
    val bgr = channelOrder == "bgr"
    out.fill(0f) // Black for unit normalization, neutral for symmetric and ImageNet.
    for (row in 0 until height) {
        val top = y.low[row]
        if (top < 0) continue
        val bottom = y.high[row]
        val wy = y.weight[row]
        for (col in 0 until width) {
            val left = x.low[col]
            if (left < 0) continue
            val right = x.high[col]
            val wx = x.weight[col]
            val a = pixels[top + left]
            val b = pixels[top + right]
            val c = pixels[bottom + left]
            val d = pixels[bottom + right]
            var index = row * width + col
            for (outputChannel in 0..2) {
                val channel = if (bgr) 2 - outputChannel else outputChannel
                val shift = 16 - channel * 8
                val v0 = ((a ushr shift) and 255) * (1f - wx) + ((b ushr shift) and 255) * wx
                val v1 = ((c ushr shift) and 255) * (1f - wx) + ((d ushr shift) and 255) * wx
                val value = v0 + (v1 - v0) * wy
                out[index] = when {
                    useImageNetNorm -> value * IMAGENET_INV_STD[channel] - IMAGENET_OFFSET[channel]
                    useUnitNorm -> value / 255f
                    else -> (value - 127.5f) / 127.5f
                }
                index += plane
            }
        }
    }
    return out
}

fun mapInputBoxToFrame(
    left: Float, top: Float, right: Float, bottom: Float, window: DetectionWindow, clampTo: PixelBox
): PixelBox? {
    val (box, _, scale, px, py) = window
    if (scale <= 0 || !(left < right && top < bottom)) return null
    fun x(v: Float) = (box.left + (v - px) / scale).roundToInt()
    fun y(v: Float) = (box.top + (v - py) / scale).roundToInt()
    return PixelBox(x(left), y(top), x(right), y(bottom)).intersect(box)?.intersect(clampTo)
}

fun nmsFlat(
    lefts: FloatArray, tops: FloatArray, rights: FloatArray, bottoms: FloatArray,
    scores: FloatArray, count: Int, iouThreshold: Float
): IntArray {
    require(count >= 0 && count <= lefts.size && count <= tops.size && count <= rights.size &&
        count <= bottoms.size && count <= scores.size && iouThreshold in 0f..1f)
    val areas = FloatArray(count)
    val kept = IntArray(count)
    var size = 0
    for (i in 0 until count) {
        if (rights[i] > lefts[i] && bottoms[i] > tops[i] && scores[i].isFinite()) {
            areas[i] = (rights[i] - lefts[i]) * (bottoms[i] - tops[i])
        }
    }
    // Select the best remaining score directly. Equal scores retain input order.
    while (true) {
        var best = -1
        for (i in 0 until count) {
            if (areas[i] > 0 && (best < 0 || scores[i] > scores[best])) best = i
        }
        if (best < 0) break
        kept[size++] = best
        val area = areas[best]
        areas[best] = 0f
        for (i in 0 until count) {
            if (areas[i] <= 0f) continue
            val w = minOf(rights[i], rights[best]) - maxOf(lefts[i], lefts[best])
            if (w <= 0f) continue
            val h = minOf(bottoms[i], bottoms[best]) - maxOf(tops[i], tops[best])
            if (h <= 0f) continue
            val overlap = w * h
            if (overlap > iouThreshold * (area + areas[i] - overlap)) areas[i] = 0f
        }
    }
    return kept.copyOf(size)
}

private fun luminance(pixel: Int): Int =
    (77 * ((pixel ushr 16) and 255) + 150 * ((pixel ushr 8) and 255) + 29 * (pixel and 255)) ushr 8

/** Inspect a line in the shared frame without allocating a crop for light paper. */
internal fun isDarkBackgroundLightTextCrop(
    crop: ArgbImage, bounds: PixelBox = PixelBox(0, 0, crop.width, crop.height)
): Boolean {
    if (bounds.width < 3 || bounds.height < 3) return false
    val pixels = crop.pixels
    val stride = crop.width
    val top = bounds.top * stride
    val bottom = (bounds.bottom - 1) * stride
    var dark = 0
    var samples = 0
    // Sample the outer ring first. Keep the cost bounded even on long columns.
    for (x in bounds.left until bounds.right step (1 + (bounds.width - 1) / 32)) {
        if (luminance(pixels[top + x]) < 85) dark++
        if (luminance(pixels[bottom + x]) < 85) dark++
        samples += 2
    }
    for (y in bounds.top + 1 until bounds.bottom - 1 step (1 + (bounds.height - 3) / 32)) {
        if (luminance(pixels[y * stride + bounds.left]) < 85) dark++
        if (luminance(pixels[y * stride + bounds.right - 1]) < 85) dark++
        samples += 2
    }
    if (dark * 3 < samples * 2) return false

    var bright = 0
    var sharpEdge = false
    for (y in bounds.top + 1 until bounds.bottom - 1) {
        val row = y * stride
        for (x in bounds.left + 1 until bounds.right - 1) {
            val i = row + x
            val value = luminance(pixels[i])
            if (value < 175) continue
            bright++
            // A smooth highlight can have the right coverage without a stroke edge.
            if (!sharpEdge) {
                sharpEdge = value - luminance(pixels[i - 1]) >= 60 || value - luminance(pixels[i + 1]) >= 60 ||
                    value - luminance(pixels[i - stride]) >= 60 || value - luminance(pixels[i + stride]) >= 60
            }
        }
    }
    val interior = (bounds.width - 2) * (bounds.height - 2)
    return sharpEdge && bright.toFloat() / interior in 0.02f..0.55f
}

internal fun invertCropToLightBackground(
    crop: ArgbImage, bounds: PixelBox = PixelBox(0, 0, crop.width, crop.height)
): ArgbImage {
    val pixels = IntArray(bounds.width * bounds.height)
    var dst = 0
    for (y in bounds.top until bounds.bottom) {
        val row = y * crop.width
        for (x in bounds.left until bounds.right) {
            pixels[dst++] = crop.pixels[row + x].inv() or 0xff000000.toInt()
        }
    }
    return ArgbImage(bounds.width, bounds.height, pixels)
}

/** Stretch a weak, non-flat luminance range on a borrowed retry crop before bucket padding.
 * Do not amplify paper noise, flatten colour or allocate a second image/tensor. */
internal fun enhanceWeakLine(input: FloatArray) {
    val plane = input.size / 3
    var low = 1f
    var high = -1f
    for (i in 0 until plane) {
        val luma = (input[i] + 2 * input[i + plane] + input[i + 2 * plane]) * 0.25f
        low = minOf(low, luma)
        high = maxOf(high, luma)
    }
    val range = high - low
    if (range !in 0.08f..1.15f) return
    val gain = minOf(1.55f, 1.4f / range)
    val center = (high + low) * 0.5f
    for (i in input.indices) input[i] = ((input[i] - center) * gain + center).coerceIn(-1f, 1f)
}
