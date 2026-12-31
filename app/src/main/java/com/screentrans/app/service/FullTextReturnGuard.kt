package com.screentrans.app.service

import com.screentrans.app.model.PixelBox
import com.screentrans.app.ocr.FrameDiffEngine
import com.screentrans.app.ocr.GrayscaleSample
import kotlin.math.abs
import kotlin.math.roundToInt

enum class ReturnChangeDecision { IGNORE_TRANSIENT_CHROME, CLEAR_IMMEDIATELY }

/** Main-thread policy. All times come from the same monotonic clock supplied by the caller. */
class FullTextReturnGuard {
    companion object {
        const val DEFAULT_RETURN_GRACE_MS = 1_500L
        /** Short window while FullTextReaderActivity finishes detaching from the VirtualDisplay surface. */
        const val DEFAULT_ACTIVITY_SETTLE_MS = 650L
    }

    var graceUntilMs = 0L
        private set
    var settleUntilMs = 0L
        private set
    var expectedContentVersion = 0L
        private set
    var expectedGeometryVersion = 0L
        private set
    var active = false
        private set

    fun armOnOverlayRestored(
        nowMs: Long,
        contentVersion: Long,
        geometryVersion: Long,
        graceMs: Long = DEFAULT_RETURN_GRACE_MS,
        activitySettleMs: Long = 0L
    ) {
        val duration = graceMs.coerceAtLeast(0L)
        val settleDuration = activitySettleMs.coerceIn(0L, duration)
        graceUntilMs = if (nowMs > Long.MAX_VALUE - duration) Long.MAX_VALUE else nowMs + duration
        settleUntilMs = if (nowMs > Long.MAX_VALUE - settleDuration) Long.MAX_VALUE else nowMs + settleDuration
        expectedContentVersion = contentVersion
        expectedGeometryVersion = geometryVersion
        active = duration > 0L
    }

    @Suppress("UNUSED_PARAMETER")
    fun disarm(reason: String = "") {
        active = false
        settleUntilMs = 0L
    }

    fun isInGraceWindow(nowMs: Long, currentContentVersion: Long, currentGeometryVersion: Long): Boolean {
        if (nowMs > graceUntilMs || currentContentVersion != expectedContentVersion ||
            currentGeometryVersion != expectedGeometryVersion
        ) disarm("expired_or_stale")
        return active
    }

    fun evaluateChange(
        nowMs: Long,
        currentContentVersion: Long,
        currentGeometryVersion: Long,
        coreRegionDiff: Float,
        fullRegionDiff: Float,
        coreChangeThreshold: Float,
        chromeOnlyDiffMax: Float = 0.22f
    ): ReturnChangeDecision {
        if (isInGraceWindow(nowMs, currentContentVersion, currentGeometryVersion) &&
            coreRegionDiff >= 0f && coreRegionDiff < coreChangeThreshold &&
            fullRegionDiff >= 0f && fullRegionDiff <= chromeOnlyDiffMax
        ) return ReturnChangeDecision.IGNORE_TRANSIENT_CHROME

        disarm("content_changed")
        return ReturnChangeDecision.CLEAR_IMMEDIATELY
    }

    /**
     * Evaluate a probe frame after returning from FullTextReaderActivity:
     * 1. During [settleUntilMs], ignore closing-Activity transition frames without disarming or mutating baseline.
     * 2. Once settled, if only edge chrome (e.g. Gallery top/bottom toolbar) changed while the central reading
     *    canvas is intact, re-anchor the diff baseline to [sample] so a persistent toolbar does not clear the
     *    overlay after [graceUntilMs] expires.
     * 3. Any real change inside the central reading canvas immediately disarms and falls through to P0 clear.
     */
    internal fun shouldIgnoreProbe(
        nowMs: Long,
        contentVersion: Long,
        geometryVersion: Long,
        engine: FrameDiffEngine,
        sample: GrayscaleSample,
        bounds: PixelBox,
        excluded: List<PixelBox>
    ): Boolean {
        if (!isInGraceWindow(nowMs, contentVersion, geometryVersion)) return false
        val full = engine.probeAgainstBaseline(sample, bounds, excluded)
        if (!full.changed) {
            if (nowMs < settleUntilMs) settleUntilMs = nowMs
            return false
        }

        val coreBounds = computeCoreReadingBounds(sample.width, sample.height, bounds)
        val core = engine.probeAgainstBaseline(sample, coreBounds, excluded)
        // A local tile can signal a real page edit even when the mean over the canvas is low.
        // Never infer unchanged content from a mostly occluded canvas either.
        if (core.changed || core.activePixelRatio < FrameDiffEngine.MIN_ACTIVE_PIXEL_RATIO) {
            // While FullTextReaderActivity is still detaching from VirtualDisplay, ignore its
            // closing frames without disarming or polluting the clean baseline.
            if (nowMs < settleUntilMs) return true
            disarm("core_changed_or_unobservable")
            return false
        }
        // Central reading canvas matches the original page -> Activity has finished closing!
        if (nowMs < settleUntilMs) settleUntilMs = nowMs
        val decision = evaluateChange(
            nowMs, contentVersion, geometryVersion, core.mad.toFloat(), full.mad.toFloat(),
            FrameDiffEngine.DEFAULT_CHANGE_THRESHOLD.toFloat()
        )
        if (decision != ReturnChangeDecision.IGNORE_TRANSIENT_CHROME) return false
        // Re-anchor baseline to the confirmed same-page + chrome frame so persistent Gallery toolbars
        // cannot trigger a delayed wipe once graceUntilMs expires, while any real page turn clears immediately.
        engine.commitBaseline(sample)
        return true
    }
}

fun computeCoreReadingBounds(frameWidth: Int, frameHeight: Int, contentBounds: PixelBox): PixelBox {
    val safe = contentBounds.intersect(PixelBox(0, 0, frameWidth, frameHeight)) ?: return contentBounds
    if (safe.width < 8 || safe.height < 8) return safe
    val inset = (safe.height * 0.15).roundToInt()
    return safe.copy(top = safe.top + inset, bottom = safe.bottom - inset)
}

/** ARGB equivalent for callers without a luma grid. Invalid comparisons must not imply a match. */
fun computeSampledGrayMad(
    prevArgb: IntArray,
    currArgb: IntArray,
    width: Int,
    height: Int,
    region: PixelBox,
    sampleStep: Int = 8
): Float {
    if (width <= 0 || height <= 0 || width.toLong() * height > minOf(prevArgb.size, currArgb.size)) return 1f
    val safe = region.intersect(PixelBox(0, 0, width, height)) ?: return 1f
    val stride = sampleStep.coerceAtLeast(1)
    fun luma(argb: Int): Int = (77 * ((argb ushr 16) and 255) + 150 * ((argb ushr 8) and 255) +
        29 * (argb and 255) + 128) shr 8

    var sum = 0L
    var count = 0
    for (y in safe.top until safe.bottom step stride) {
        for (x in safe.left until safe.right step stride) {
            val index = y * width + x
            sum += abs(luma(prevArgb[index]) - luma(currArgb[index]))
            count++
        }
    }
    return (sum / (255.0 * count)).toFloat()
}
