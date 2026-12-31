package com.screentrans.app.ocr.comic

import kotlin.math.ceil

/** Shape-based decoder for comic-text-detector's block, segmentation and line heads. */
object ComicTextDetectorDecoder {
    private const val MAX_CANDIDATES = 512

    private data class Box(
        val left: Float, val top: Float, val right: Float, val bottom: Float,
        val score: Float, val classId: Int
    ) {
        val area get() = (right - left) * (bottom - top)
    }

    private class Mask(val data: FloatArray, val width: Int, val height: Int)

    fun decode(
        outputs: List<OrtFloatTensorResult>, inputSize: Int, config: ComicPackConfig
    ): DetectorTensorOutput {
        var blk: OrtFloatTensorResult? = null
        var seg: Mask? = null
        var det: Mask? = null
        for (tensor in outputs) {
            val (data, shape) = tensor
            if (shape.firstOrNull() != 1L || shape.any { it < 0 || it > Int.MAX_VALUE }) continue
            when (shape.size) {
                3 -> if (shape[2] >= 6 && shape[1] * shape[2] == data.size.toLong()) blk = tensor
                4 -> {
                    val h = shape[2].toInt()
                    val w = shape[3].toInt()
                    if (w == 0 || h == 0 || shape[1] !in 1L..2L ||
                        shape[1] * h * w != data.size.toLong()) continue
                    if (shape[1] == 1L) seg = Mask(data, w, h)
                    else det = Mask(data.copyOf(w * h), w, h) // Discard the threshold plane.
                }
            }
        }
        val mask = seg ?: det
        require(blk != null || mask != null) { "No valid comic-text-detector output" }

        val lines = mutableListOf<Box>()
        (det ?: seg)?.let { map ->
            val decoded = DbNetBoxDecoder.decode(
                map.data, map.width, map.height, binThreshold = config.dbNetThreshold,
                boxThreshold = config.scoreThreshold, unclipRatio = config.dbNetUnclipRatio
            )
            val sx = inputSize.toFloat() / map.width
            val sy = inputSize.toFloat() / map.height
            for (i in 0 until decoded.count) {
                lines.add(Box(decoded.lefts[i] * sx, decoded.tops[i] * sy,
                    decoded.rights[i] * sx, decoded.bottoms[i] * sy, decoded.scores[i], 0))
            }
        }

        val boxes = lines.toMutableList()
        blk?.let {
            // Only original lines contribute to coverage, never another rescued block.
            val byTop = lines.sortedBy { line -> line.top }
            val edges = FloatArray(lines.size * 2)
            for (block in decodeBlocks(it, inputSize, config)) {
                boxes.add(block)
                if (coveredRatio(block, byTop, edges) < 0.30f) {
                    val bounds = seg?.let { pixels -> tighten(block, pixels, inputSize) } ?: block
                    boxes.add(bounds.copy(score = block.score * 0.95f, classId = 0))
                }
            }
        }
        val n = boxes.size
        return DetectorTensorOutput(
            FloatArray(n) { boxes[it].left }, FloatArray(n) { boxes[it].top },
            FloatArray(n) { boxes[it].right }, FloatArray(n) { boxes[it].bottom },
            FloatArray(n) { boxes[it].score }, IntArray(n) { boxes[it].classId }, n,
            mask?.data, mask?.width ?: 0, mask?.height ?: 0
        )
    }

    private fun decodeBlocks(
        tensor: OrtFloatTensorResult, inputSize: Int, config: ComicPackConfig
    ): List<Box> {
        val (data, shape) = tensor
        val stride = shape[2].toInt()
        val capacity = minOf(MAX_CANDIDATES, shape[1].toInt())
        val lefts = FloatArray(capacity)
        val tops = FloatArray(capacity)
        val rights = FloatArray(capacity)
        val bottoms = FloatArray(capacity)
        val scores = FloatArray(capacity)
        val limit = inputSize.coerceAtLeast(0).toFloat()
        val threshold = config.ctdBlockScoreThreshold
        var count = 0
        var weakest = 0
        for (base in data.indices step stride) {
            val obj = data[base + 4]
            if (!obj.isFinite() || obj < threshold) continue
            var best = data[base + 5]
            for (j in base + 6 until base + stride) best = maxOf(best, data[j])
            val score = obj * best
            if (!score.isFinite() || score < threshold) continue
            if (count == capacity && score <= scores[weakest]) continue

            val cx = data[base]
            val cy = data[base + 1]
            val hw = data[base + 2] * 0.5f
            val hh = data[base + 3] * 0.5f
            if (!cx.isFinite() || !cy.isFinite() || !hw.isFinite() || !hh.isFinite()) continue
            val left = (cx - hw).coerceIn(0f, limit)
            val top = (cy - hh).coerceIn(0f, limit)
            val right = (cx + hw).coerceIn(0f, limit)
            val bottom = (cy + hh).coerceIn(0f, limit)
            if (right - left < 4f || bottom - top < 4f) continue

            // Once full, only a replacement needs another minimum search.
            val index = if (count < capacity) count++ else weakest
            lefts[index] = left
            tops[index] = top
            rights[index] = right
            bottoms[index] = bottom
            scores[index] = score
            if (count == capacity) {
                weakest = 0
                for (i in 1 until count) if (scores[i] < scores[weakest]) weakest = i
            }
        }
        val kept = nmsFlat(lefts, tops, rights, bottoms, scores, count, config.nmsIouThreshold)
        return kept.map { i -> Box(lefts[i], tops[i], rights[i], bottoms[i], scores[i], 1) }
    }

    // Sweep vertical strips and merge y intervals so overlapping unclipped lines count once.
    private fun coveredRatio(block: Box, byTop: List<Box>, edges: FloatArray): Float {
        var n = 0
        for (line in byTop) {
            if (line.top >= block.bottom) break
            if (line.bottom <= block.top || line.right <= block.left || line.left >= block.right) continue
            edges[n++] = maxOf(block.left, line.left)
            edges[n++] = minOf(block.right, line.right)
        }
        if (n == 0) return 0f
        edges.sort(0, n)
        var area = 0f
        for (i in 1 until n) {
            val x = edges[i - 1]
            val width = edges[i] - x
            if (width == 0f) continue
            var end = block.top
            for (line in byTop) {
                if (line.top >= block.bottom) break
                if (line.left > x || line.right <= x || line.bottom <= end) continue
                val bottom = minOf(line.bottom, block.bottom)
                area += width * (bottom - maxOf(line.top, end))
                end = bottom
                if (end == block.bottom) break
            }
        }
        return area / block.area
    }

    private fun tighten(block: Box, seg: Mask, size: Int): Box {
        val sx = size.toFloat() / seg.width
        val sy = size.toFloat() / seg.height
        val x0 = (block.left / sx).toInt()
        val y0 = (block.top / sy).toInt()
        val x1 = minOf(seg.width, ceil(block.right / sx).toInt())
        val y1 = minOf(seg.height, ceil(block.bottom / sy).toInt())
        var left = x1
        var top = y1
        var right = x0
        var bottom = y0
        for (y in y0 until y1) {
            val row = y * seg.width
            for (x in x0 until x1) {
                if (seg.data[row + x] >= 0.30f) {
                    left = minOf(left, x)
                    top = minOf(top, y)
                    right = maxOf(right, x + 1)
                    bottom = y + 1
                }
            }
        }
        if (left >= right) return block
        val w = minOf(block.right, right * sx) - maxOf(block.left, left * sx)
        val h = minOf(block.bottom, bottom * sy) - maxOf(block.top, top * sy)
        if (w * h / block.area < 0.15f) return block
        return block.copy(
            left = maxOf(block.left, left * sx - 4f), top = maxOf(block.top, top * sy - 4f),
            right = minOf(block.right, right * sx + 4f), bottom = minOf(block.bottom, bottom * sy + 4f)
        )
    }
}
