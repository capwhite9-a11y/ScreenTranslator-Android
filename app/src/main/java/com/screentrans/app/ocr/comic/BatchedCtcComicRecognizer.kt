package com.screentrans.app.ocr.comic

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.DetectorLineHint
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.PixelBox
import com.screentrans.app.ocr.KoreanSfxPreprocessor
import com.screentrans.app.ocr.RecognitionWork
import com.screentrans.app.ocr.checkOcrFrame
import com.screentrans.app.ocr.model.ModelLease
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.roundToInt

// Sample at most 64 x 64 pixels. Return zero for rejected crops so the retry
// can reuse the vivid fraction to choose a variant without another pixel scan.
private fun stylizedSfxVividRatio(image: ArgbImage, box: PixelBox): Float {
    val area = box.intersect(PixelBox(0, 0, image.width, image.height)) ?: return 0f
    val dx = 1 + (area.width - 1) / 64
    val dy = 1 + (area.height - 1) / 64
    var samples = 0
    var vivid = 0
    var bright = 0
    for (y in area.top until area.bottom step dy) {
        val row = y * image.width
        for (x in area.left until area.right step dx) {
            val pixel = image.pixels[row + x]
            val r = (pixel ushr 16) and 255
            val g = (pixel ushr 8) and 255
            val b = pixel and 255
            val high = maxOf(r, g, b)
            val low = minOf(r, g, b)
            if (high >= 90 && high - low >= 35) vivid++
            if (low >= 208) bright++
            samples++
        }
    }
    val ratio = vivid.toFloat() / samples
    return if (ratio >= 0.03f || (ratio >= 0.02f && bright.toFloat() / samples >= 0.12f)) ratio else 0f
}

internal fun looksLikeStylizedKoreanSfx(image: ArgbImage, box: PixelBox): Boolean =
    stylizedSfxVividRatio(image, box) > 0f

internal fun isBetterKoreanSfxResult(current: CtcDecodeResult, candidate: CtcDecodeResult): Boolean {
    if (candidate.text.isBlank() || !KoreanSfxPreprocessor.containsHangul(candidate.text)) return false
    return !KoreanSfxPreprocessor.containsHangul(current.text) ||
        candidate.meanConfidence > current.meanConfidence + 0.04f ||
        (candidate.text.length > current.text.length && candidate.meanConfidence >= current.meanConfidence - 0.04f)
}

// The first-pass tensor has no bucket padding yet. Bright green at all four
// corners rules out ordinary dark panels without scanning or copying the ROI.
private fun RecognitionJobItem.hasLightCorners(): Boolean {
    val plane = inputData.size / 3
    return inputData[plane] > 0.5f && inputData[plane + normalizedWidthPx - 1] > 0.5f &&
        inputData[2 * plane - normalizedWidthPx] > 0.5f && inputData[2 * plane - 1] > 0.5f
}

private fun String.hasOcrArtifacts() = any { it in "\uFFFD□■◇◆↑↓|_#@" || it.isISOControl() }

private fun preferInvertedRead(old: CtcDecodeResult, next: CtcDecodeResult, script: OcrScript): Boolean {
    val text = next.text
    if (next.meanConfidence < 0.70f || text.hasOcrArtifacts() || text.none(Char::isLetter)) return false
    if (script == OcrScript.KOREAN && !KoreanSfxPreprocessor.containsHangul(text)) return false
    if (script == OcrScript.JAPANESE || script == OcrScript.CHINESE) {
        val cjk = text.count { it in '\u3041'..'\u30ff' || it in '\u3400'..'\u9fff' }
        if (cjk == 0 || cjk < text.count { it in 'a'..'z' || it in 'A'..'Z' }) return false
    }
    if (text.length >= 3 && text.all { it == text.first() }) return false
    if (old.text.isBlank()) return true
    // Inversion can restore an entire phrase from one spurious glyph. Normal
    // edge retries only allow one missing glyph at either end of a stable line.
    if (old.text.hasOcrArtifacts()) {
        return text.count(Char::isLetter) >= old.text.count(Char::isLetter) &&
            next.meanConfidence >= old.meanConfidence - 0.03f
    }
    if (old.glyphs.size > 1) return CtcPostProcessor.preferRetry(old, next)
    if (old.meanConfidence >= 0.70f && old.text !in text) return false
    return next.meanConfidence >= old.meanConfidence + 0.08f ||
        (old.meanConfidence < 0.70f && text.count(Char::isLetter) >= 2 && next.meanConfidence >= 0.75f)
}

// On white paper with dark strokes, lift mid-tone dots into the background.
// Only the bounded retry tensor is modified. Leave muted or dark panels alone.
internal fun reduceScreenTone(data: FloatArray): Boolean {
    val plane = data.size / 3
    var paper = 0
    var ink = 0
    for (i in 0 until plane) {
        val y = (data[i] + 2 * data[i + plane] + data[i + plane * 2]) * 0.25f
        if (y > 0.5f) paper++
        if (y < -0.35f) ink++
    }
    if (paper < plane * 0.6f || ink < plane * 0.005f) return false
    for (i in data.indices) data[i] = (data[i] * 2.5f + 1f).coerceIn(-1f, 1f)
    return true
}

/** The caller owns the returned buffer until it is released to [pool]. */
internal fun cropAndNormalizeLine(
    image: ArgbImage, box: PixelBox, targetHeight: Int, rotateVertical: Boolean, pool: FloatArrayPool
): Pair<Int, FloatArray> {
    require(targetHeight > 0 && box.intersect(PixelBox(0, 0, image.width, image.height)) == box)
    val vertical = rotateVertical && box.height > box.width * 1.45f
    val srcW = if (vertical) box.height else box.width
    val srcH = if (vertical) box.width else box.height
    val width = maxOf(8, (srcW.toDouble() * targetHeight / srcH).roundToInt())
    require(width.toLong() * targetHeight <= Int.MAX_VALUE / 3)
    val plane = width * targetHeight
    val xs = SamplingAxis(width)
    val ys = SamplingAxis(targetHeight)
    // In a CCW crop, increasing output x walks down the frame and increasing y walks left.
    xs.prepare(width, 0, srcW, if (vertical) image.width else 1, 0f, width.toFloat() / srcW)
    ys.prepare(targetHeight, 0, srcH, if (vertical) -1 else image.width, 0f, targetHeight.toFloat() / srcH)
    val origin = box.top * image.width + if (vertical) box.right - 1 else box.left
    val out = pool.acquire(3 * plane)
    try {
        for (y in 0 until targetHeight) {
            val top = origin + ys.low[y]
            val bottom = origin + ys.high[y]
            val wy = ys.weight[y]
            for (x in 0 until width) {
                val wx = xs.weight[x]
                val a = image.pixels[top + xs.low[x]]
                val b = image.pixels[top + xs.high[x]]
                val c = image.pixels[bottom + xs.low[x]]
                val d = image.pixels[bottom + xs.high[x]]
                var index = y * width + x
                for (shift in 16 downTo 0 step 8) {
                    val u = ((a ushr shift) and 255) * (1 - wx) + ((b ushr shift) and 255) * wx
                    val v = ((c ushr shift) and 255) * (1 - wx) + ((d ushr shift) and 255) * wx
                    out[index] = (u + (v - u) * wy - 127.5f) / 127.5f
                    index += plane
                }
            }
        }
        return width to out
    } catch (failure: Throwable) {
        pool.release(out)
        throw failure
    }
}

/** One sequential AUTO pipeline may split a frame across families and several batches.
 * A coroutine element follows dispatcher changes and never leaks into a later frame. */
internal class ComicRetryFrame(
    val bounds: PixelBox
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ComicRetryFrame>
    var neighbors: List<PixelBox> = emptyList()
    val joinedColumns = mutableSetOf<PixelBox>()
    var spent = 0
    var allowSmallPrint = false
    var smallPrint = emptyList<DetectorLineHint>()
    /** A request-local listener may clear itself between buckets. Values are deltas keyed
     * by the input line index, never by the sorted bucket position. */
    var onBucket: (suspend (List<DetectorLineHint>, OcrScript, Map<Int, String>) -> Unit)? = null
}

/** Trim the overlap created by DBNet's padding of adjacent wide rows.
 * The recognizer alone sees this crop. Grouping, masks and patches use the
 * original boxes, so this does not allow erasing the intervening pixels. */
internal fun denseRowCrop(box: PixelBox, others: List<PixelBox>): PixelBox {
    if (box.width < 4 * box.height || box.height < 12) return box
    var top = box.top
    var bottom = box.bottom
    for (row in others) {
        if (row.width < 4 * row.height || abs(box.left - row.left) > minOf(box.height, row.height) ||
            maxOf(box.height, row.height) > 1.48f * minOf(box.height, row.height)) continue
        val h = minOf(box.height, row.height)
        val distance = abs(box.centerY - row.centerY)
        if (distance < 0.55f * h || distance > 1.05f * h) continue
        if (row.centerY < box.centerY && row.bottom - box.top >= .12f * h) {
            top = maxOf(top, (row.bottom + box.top) / 2 - 1)
        }
        if (row.centerY > box.centerY && box.bottom - row.top >= .12f * h) {
            bottom = minOf(bottom, (row.top + box.bottom + 1) / 2 + 1)
        }
    }
    return if (bottom - top < .59f * box.height) box else PixelBox(box.left, top, box.right, bottom)
}

class BatchedCtcComicRecognizer(
    private val runner: RecognizerTensorRunner,
    private val configProvider: (ModelLease) -> ComicPackConfig,
    private val thermalProvider: ThermalTierProvider = ThermalTierProvider { ThermalTier.NORMAL },
    private val pool: FloatArrayPool = FloatArrayPool()
) : ComicRecognizerSession {
    @Volatile
    var lastTelemetry: B2BatchTelemetry? = null
        private set

    override suspend fun recognizeLine(
        image: ArgbImage, line: DetectorLineHint, script: OcrScript,
        lease: ModelLease, isStillValid: () -> Boolean
    ): String = recognizeBatch(image, listOf(line), script, lease, isStillValid).firstOrNull().orEmpty()

    override suspend fun recognizeBatch(
        image: ArgbImage, lines: List<DetectorLineHint>, script: OcrScript,
        lease: ModelLease, isStillValid: () -> Boolean
    ): List<String> {
        checkOcrFrame(isStillValid)
        val start = System.nanoTime()
        val tier = thermalProvider.currentTier()
        if (tier.threadCount == 0) throw ComicModelNotReadyException("thermal_critical")
        val config = configProvider(lease)
        val height = config.recognizerHeight
        val retryFrame = coroutineContext[ComicRetryFrame]
        val frame = retryFrame?.bounds ?: PixelBox(0, 0, image.width, image.height)
        val limit = (config.maxEdgeReOcrPerFrame - (retryFrame?.spent ?: 0)).coerceAtLeast(0)
        val boxes = lines.map { it.bounds }
        val items = ArrayList<RecognitionJobItem>(lines.size)

        var work = RecognitionWork()
        var reused = 0
        var retrying = false
        val aliases = HashMap<String, String>()
        suspend fun publishBucket(results: Map<String, CtcDecodeResult>) {
            val listener = retryFrame?.onBucket ?: return
            checkOcrFrame(isStillValid)
            val stable = linkedMapOf<Int, String>()
            fun include(index: Int, read: CtcDecodeResult) {
                val hint = lines[index]
                // Neither edge expansion, dark inversion nor Korean SFX recovery
                // can replace a clean, high-confidence multi-glyph line.
                if (read.needsEdgeReOcr || read.glyphs.size < 2 || !(read.meanConfidence >= 0.85f) ||
                    read.text.isBlank() || read.text.hasOcrArtifacts() || hint.supplementalGlow ||
                    hint.glowInput != null || hint.glowBounds != null || hint in retryFrame.smallPrint) return
                if (config.recognizerOutputIsProbabilities &&
                    ComicLineFilter.isNoise(hint, read, minOf(image.width, image.height))) return
                stable[index] = read.text
            }
            results.forEach { (id, read) -> include(id.toInt(), read) }
            aliases.forEach { (id, original) -> results[original]?.let { include(id.toInt(), it) } }
            listener(lines, script, stable)
        }
        suspend fun execute(batches: List<BucketBatch>) =
            B2RecognitionScheduler.executeBatched(batches, tier, isStillValid) { batch, threads ->
                val width = batch.bucketWidthPx
                val results = mutableMapOf<String, CtcDecodeResult>()
                var offset = 0
                var previousSteps = 0
                do {
                    checkOcrFrame(isStillValid)
                    val count = batch.items.size
                    require(3L * height * width * count <= Int.MAX_VALUE)
                    val tensor = pool.acquire(count * 3 * height * width)
                    try {
                        batch.packInto(tensor, height, offset)
                        checkOcrFrame(isStillValid)
                        val beforeRun = System.nanoTime()
                        val output = runner.run(tensor, count, height, width, threads, lease)
                        val beforeDecode = System.nanoTime()
                        val runNs = beforeDecode - beforeRun
                        checkOcrFrame(isStillValid)
                        val (logits, size, steps, vocab) = output
                        require(size == count && steps >= 0 && vocab > 0 &&
                            steps.toLong() * vocab == logits.size.toLong() / count && logits.size % count == 0)
                        val length = steps * vocab
                        batch.items.forEachIndexed { index, item ->
                            checkOcrFrame(isStillValid)
                            val decoded = CtcPostProcessor.decodeBatchItem(
                                logits, index * length, steps, vocab, config.alphabet, config.blankIndex,
                                insertKoreanBlankSpaces = script == OcrScript.KOREAN,
                                isProbabilities = config.recognizerOutputIsProbabilities
                            )
                            val previous = results[item.id]
                            results[item.id] = if (previous == null) decoded else {
                                mergeWindows(previous, decoded, previousSteps, steps, width)
                            }
                        }
                        work += RecognitionWork(
                            runs = 1, inputs = count, maxWidth = batch.items.maxOf { it.normalizedWidthPx },
                            windows = if (batch.slidingWindow) 1 else 0,
                            inferenceNs = runNs, decodeNs = System.nanoTime() - beforeDecode,
                            retryNs = if (retrying) runNs else 0, retryRuns = if (retrying) 1 else 0,
                            slowestRunNs = runNs
                        )
                        previousSteps = steps
                    } finally {
                        pool.release(tensor)
                    }
                    if (!batch.slidingWindow || offset + width >= batch.items.single().normalizedWidthPx) break
                    offset += width - WINDOW_OVERLAP
                } while (true)
                if (!retrying && retryFrame?.onBucket != null) publishBucket(results)
                results
            }

        fun crop(box: PixelBox) = cropAndNormalizeLine(image, box, height, config.rotateVerticalLines, pool)

        try {
            for ((index, box) in boxes.withIndex()) {
                checkOcrFrame(isStillValid)
                val visible = box.intersect(frame) ?: continue
                val line = lines[index]
                val (width, data) = if (line.supplementalGlow) {
                    if (script != OcrScript.KOREAN || tier != ThermalTier.NORMAL) continue
                    val prepared = line.glowInput ?: continue
                    cropAndNormalizeLine(prepared, PixelBox(0, 0, prepared.width, prepared.height), height, false, pool)
                } else if (script == OcrScript.JAPANESE && retryFrame?.joinedColumns?.contains(box) == true) {
                    crop(ComicLineFilter.trimPaper(image, visible))
                } else if (script == OcrScript.JAPANESE && config.detectorOutputMode == "dbnet" &&
                    lease.source == com.screentrans.app.ocr.model.ModelSource.BUNDLED &&
                    retryFrame?.allowSmallPrint == true && tier == ThermalTier.NORMAL) {
                    val neighbors = retryFrame.neighbors.ifEmpty { boxes }
                    val row = denseRowCrop(visible, neighbors)
                    // A compact vertical mark near the rotation boundary can be
                    // clipped after rounding. Keep its aspect and a narrow margin
                    // when another nearby vertical glyph corroborates the column.
                    val compact = row.height in 26..64 && row.height > row.width * 1.45f &&
                        row.height < row.width * 1.55f && neighbors.any {
                            it != box && it.height > 1.4f * it.width &&
                                abs(it.centerX - box.centerX) < 1.3f * box.width &&
                                abs(it.centerY - box.centerY) < 1.8f * box.height
                        }
                    val endPad = (row.width * .15f).roundToInt()
                    crop(if (compact) row.expand(0, endPad).intersect(frame) ?: row else row)
                } else crop(visible)
                items += RecognitionJobItem(index.toString(), width, data)
            }
            // Some detectors return duplicate bounds. Keep the per-line slots for
            // selection and layout. Never merge neighbors by text or approximate IoU.
            val byBox = HashMap<PixelBox, RecognitionJobItem>()
            val unique = items.filter { item ->
                val previous = byBox.putIfAbsent(boxes[item.id.toInt()], item)
                if (previous == null || !previous.inputData.contentEquals(item.inputData)) true
                else {
                    aliases[item.id] = previous.id
                    false
                }
            }
            val batches = B2RecognitionScheduler.planBuckets(unique)
            val savings = B2RecognitionScheduler.computePaddingSavingsRatio(unique, batches)
            val decoded = execute(batches).toMutableMap()
            aliases.forEach { (id, original) -> decoded[id] = decoded.getValue(original) }
            reused += aliases.size
            retrying = true
            var retries = 0
            fun spendRetry() {
                check(retries < limit)
                retries++
                if (retryFrame != null) retryFrame.spent++
            }
            // An unanchored input has already used its only pass. Never expand it into artwork.
            val recovered = items.filter { lines[it.id.toInt()].supplementalGlow }.mapTo(mutableSetOf()) { it.id }
            // A detail pass never spends the retries reserved for original lines.
            val detail = retryFrame?.smallPrint.orEmpty()
            if (detail.isNotEmpty()) {
                for (item in items) if (lines[item.id.toInt()] in detail) recovered.add(item.id)
            }
            if (script == OcrScript.KOREAN && tier == ThermalTier.NORMAL) {
                for (item in items) {
                    if (retries >= minOf(3, limit)) break
                    val line = lines[item.id.toInt()]
                    if (line.supplementalGlow) continue
                    val prepared = line.glowInput ?: continue
                    val old = decoded.getValue(item.id)
                    if (!old.needsEdgeReOcr && old.meanConfidence >= 0.85f) continue
                    val clean = old.text.all { it in '가'..'힣' || it in "!?…~ " }
                    if (clean && old.text.count { it in '가'..'힣' } >= 2 && old.meanConfidence >= 0.60f) continue
                    checkOcrFrame(isStillValid)
                    val (width, data) = cropAndNormalizeLine(prepared, PixelBox(0, 0, prepared.width, prepared.height),
                        height, false, pool)
                    try {
                        val job = RecognitionJobItem(item.id, width, data)
                        spendRetry()
                        val next = execute(B2RecognitionScheduler.planBuckets(listOf(job))).getValue(item.id)
                        if (next.meanConfidence >= 0.68f && next.text.length in 2..6 &&
                            next.text.count { it in '가'..'힣' } >= 2 &&
                            next.text.all { it in '가'..'힣' || it in "!?…~ " } &&
                            (!clean || old.text.count { it in '가'..'힣' } < 2 || isBetterKoreanSfxResult(old, next))) {
                            decoded[item.id] = next.copy(text = GlowLettering.restoreVowel(next.text.replace(" ?", "?").replace(" !", "!"), line.doubleVowelArm))
                            recovered.add(item.id)
                        }
                    } finally {
                        pool.release(data)
                    }
                }
            }
            val adaptive = config.recognizerOutputIsProbabilities
            val candidates = if (retries >= limit) emptyList() else items.mapNotNull { item ->
                if (item.id in recovered) return@mapNotNull null
                val old = decoded.getValue(item.id)
                val edgeRetry = old.glyphs.isNotEmpty() &&
                    (old.needsEdgeReOcr || adaptive && old.meanConfidence < 0.70f) &&
                    // A lone digit or Latin fragment on a CJK probe is often an
                    // icon. Reserve the frame budget for plausible text.
                    (!adaptive || old.glyphs.size > 1 || old.text.any { it.isLetter() && it.code > 127 })
                val line = lines[item.id.toInt()]
                val darkBox = if (adaptive && line.glowInput == null && line.glowBounds == null &&
                    !line.joinedFragments && !item.hasLightCorners() &&
                    (old.meanConfidence < 0.70f || old.glyphs.size <= 1 || old.text.isBlank() || old.text.hasOcrArtifacts())
                ) {
                    checkOcrFrame(isStillValid)
                    line.bounds.intersect(frame)?.takeIf { isDarkBackgroundLightTextCrop(image, it) }
                } else null
                if (!edgeRetry && darkBox == null) null else item to darkBox
            }.sortedBy { decoded.getValue(it.first.id).meanConfidence }.take(limit - retries)
            val neighbors = retryFrame?.neighbors?.takeIf { it.isNotEmpty() } ?: boxes
            // The candidates and their crops do not depend on each other's answers.
            // Reuse only identical tensors inside this pass and model lease. Bound the
            // queue even for external packs with a larger retry budget or long strips.
            val pending = ArrayList<RecognitionJobItem>(4)
            val pendingDecisions = ArrayList<Triple<String, String, Boolean>>(4)
            suspend fun flushRetries() {
                if (pending.isEmpty()) return
                val reads = execute(B2RecognitionScheduler.planBuckets(pending))
                for ((id, source, inverted) in pendingDecisions) {
                    checkOcrFrame(isStillValid)
                    val previous = decoded.getValue(id)
                    val next = reads.getValue(source)
                    val better = if (inverted) preferInvertedRead(previous, next, script)
                        else CtcPostProcessor.preferRetry(previous, next)
                    if (better) decoded[id] = next
                }
                pending.forEach { pool.release(it.inputData) }
                pending.clear()
                pendingDecisions.clear()
            }
            try {
                for ((item, darkBox) in candidates) {
                    checkOcrFrame(isStillValid)
                    val original = boxes[item.id.toInt()]
                    // Spend one shared retry on the original, inverted line OR an edge crop.
                    val expanded = darkBox ?: if (adaptive) {
                        CtcPostProcessor.retryCrop(original, neighbors, frame,
                            preserveVerticalEnds = script == OcrScript.JAPANESE && config.rotateVerticalLines)
                    } else CtcPostProcessor.computeSafeColumnCrop(original, neighbors, null, frame)
                    if (darkBox == null && (expanded.isEmpty || expanded.intersect(original) != original ||
                            expanded.intersect(frame) != expanded)) continue
                    val (width, data) = if (darkBox != null) {
                        val inverted = invertCropToLightBackground(image, darkBox)
                        cropAndNormalizeLine(inverted, PixelBox(0, 0, inverted.width, inverted.height),
                            height, config.rotateVerticalLines, pool)
                    } else crop(expanded)
                    var queued = false
                    try {
                        val old = decoded.getValue(item.id)
                        if (adaptive && darkBox == null) {
                            val mixedColumn = script == OcrScript.JAPANESE &&
                                CtcPostProcessor.weakMixedColumn(old, original)
                            if (!mixedColumn || !reduceScreenTone(data)) enhanceWeakLine(data)
                        }
                        if (data.contentEquals(item.inputData)) {
                            reused++
                            continue
                        }
                        val duplicate = pending.firstOrNull { it.inputData.contentEquals(data) }
                        if (duplicate == null) {
                            pending.add(RecognitionJobItem(item.id, width, data))
                            queued = true
                        } else reused++
                        // Budget counts decisions as before, even if one model call serves two.
                        spendRetry()
                        pendingDecisions.add(Triple(item.id, duplicate?.id ?: item.id, darkBox != null))
                    } finally {
                        if (!queued) pool.release(data)
                    }
                    if (pendingDecisions.size >= 4 || width > 768 || tier != ThermalTier.NORMAL) flushRetries()
                }
                flushRetries()
            } finally {
                pending.forEach { pool.release(it.inputData) }
            }
            val remainingSfxBudget = limit - retries
            if (script == OcrScript.KOREAN && remainingSfxBudget > 0) {
                // Each variant spends one retry, including the second view of the same line.
                val retryLimit = retries + minOf(remainingSfxBudget, 2)
                val sfxCandidates = items.filter { item ->
                    if (item.id in recovered) return@filter false
                    val old = decoded.getValue(item.id)
                    old.text.isBlank() ||
                        (old.meanConfidence < 0.85f && !KoreanSfxPreprocessor.containsHangul(old.text)) ||
                        (old.meanConfidence < 0.62f && old.text.length <= 4)
                }.sortedBy { decoded.getValue(it.id).meanConfidence }

                for (item in sfxCandidates) {
                    if (retries >= retryLimit) break
                    checkOcrFrame(isStillValid)
                    val box = boxes[item.id.toInt()].intersect(frame) ?: continue
                    val pad = (minOf(box.width, box.height) * 0.14f).roundToInt().coerceIn(4, 16)
                    val expanded = box.expand(pad, pad).intersect(frame) ?: continue
                    val vividRatio = stylizedSfxVividRatio(image, expanded)
                    if (vividRatio == 0f) continue
                    val cropped = image.crop(expanded)
                    var best = decoded.getValue(item.id)

                    suspend fun retry(variant: ArgbImage) {
                        checkOcrFrame(isStillValid)
                        val bounds = PixelBox(0, 0, variant.width, variant.height)
                        val (width, data) = cropAndNormalizeLine(variant, bounds, height, config.rotateVerticalLines, pool)
                        try {
                            val job = RecognitionJobItem(item.id, width, data)
                            spendRetry()
                            val next = execute(B2RecognitionScheduler.planBuckets(listOf(job))).getValue(item.id)
                            if (isBetterKoreanSfxResult(best, next)) best = next
                        } finally {
                            pool.release(data)
                        }
                    }

                    var angle = 0.0
                    if (vividRatio >= 0.04f) {
                        val chroma = KoreanSfxPreprocessor.separateChromaToDarkOnWhite(cropped)
                        angle = KoreanSfxPreprocessor.estimateSkewDegrees(chroma)
                        retry(if (abs(angle) >= 4.0) KoreanSfxPreprocessor.rotateBilinearWhiteBg(chroma, -angle) else chroma)
                    }
                    val tilted = abs(angle) >= 4.0
                    if (retries < retryLimit && (tilted || !KoreanSfxPreprocessor.containsHangul(best.text) ||
                            best.meanConfidence < 0.68f)
                    ) {
                        checkOcrFrame(isStillValid)
                        retry(KoreanSfxPreprocessor.rotateBilinearWhiteBg(cropped, if (tilted) -angle else -14.0))
                    }
                    decoded[item.id] = best
                }
            }
            checkOcrFrame(isStillValid)
            lastTelemetry = B2BatchTelemetry(
                batches.size, (savings * 100).roundToInt(), retries, tier, (System.nanoTime() - start) / 1_000_000,
                recognition = work.copy(reused = reused)
            )
            return lines.indices.map { index ->
                val result = decoded[index.toString()] ?: return@map ""
                if (lines[index] in detail && !SmallPrint.confident(result)) return@map ""
                if (adaptive && retryFrame != null &&
                    ComicLineFilter.isNoise(lines[index], result, minOf(image.width, image.height))) return@map ""
                if (!lines[index].supplementalGlow) result.text
                else result.text.takeIf { result.meanConfidence >= 0.80f && it.length in 2..5 &&
                    it.all { ch -> ch in '가'..'힣' } }.orEmpty()
            }
        } finally {
            items.forEach { pool.release(it.inputData) }
        }
    }

    // The pool clears reused buffers, including the right-hand padding.
    private fun BucketBatch.packInto(tensor: FloatArray, height: Int, offset: Int) {
        items.forEachIndexed { index, item ->
            val stride = item.normalizedWidthPx
            val length = minOf(bucketWidthPx, stride - offset)
            for (row in 0 until 3 * height) {
                val src = row * stride + offset
                val dest = (index * 3 * height + row) * bucketWidthPx
                item.inputData.copyInto(tensor, dest, src, src + length)
            }
        }
    }

    private fun mergeWindows(
        left: CtcDecodeResult, right: CtcDecodeResult, leftSteps: Int, rightSteps: Int, width: Int
    ): CtcDecodeResult {
        if (left.glyphs.isEmpty()) return right
        if (right.glyphs.isEmpty()) return left
        // Restrict suffix/prefix matching to the shared strip, allowing one step of CTC jitter.
        fun sharedSteps(steps: Int) = (steps.toLong() * WINDOW_OVERLAP + width - 1) / width
        val lastShared = sharedSteps(rightSteps)
        val firstShared = leftSteps - sharedSteps(leftSteps) - 1
        val prefix = right.glyphs.takeWhile { it.startStep <= lastShared }.size
        val suffix = left.glyphs.takeLastWhile { it.endStep >= firstShared }.size
        val overlap = (minOf(prefix, suffix) downTo 1).firstOrNull { n ->
            (0 until n).all { left.glyphs[left.glyphs.size - n + it].text == right.glyphs[it].text }
        } ?: 0
        val glyphs = left.glyphs + right.glyphs.drop(overlap)
        var skip = 0
        repeat(overlap) { i ->
            val token = right.glyphs[i].text
            if (!right.text.startsWith(token, skip)) skip++ // Korean blank-run space
            skip += token.length
        }
        fun uncertain(glyph: CtcGlyph) = glyph.confidence < 0.70f || glyph.top2Margin < 0.15f
        return CtcDecodeResult(
            left.text + right.text.drop(skip), glyphs,
            glyphs.sumOf { it.confidence.toDouble() }.toFloat() / glyphs.size,
            uncertain(glyphs.first()) || uncertain(glyphs.last())
        )
    }

    internal fun releaseBuffers() = pool.clear()

    override fun close() {
        releaseBuffers()
        runner.close()
    }

    private companion object {
        const val WINDOW_OVERLAP = 64
    }
}
