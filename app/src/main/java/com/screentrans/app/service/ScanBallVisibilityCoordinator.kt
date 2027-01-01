package com.screentrans.app.service

import com.screentrans.app.model.PixelBox

/** 主线程使用。手动取消可能先释放忙态，再执行纯净抓屏的 finally。 */
internal class ScanBallVisibilityCoordinator {
    var scanBusy = false
        private set
    var cleanCaptureInProgress = false
        private set
    var lastBallVisibilityChangeNanos = 0L
        private set

    val shouldHideBallForScan: Boolean get() = scanBusy
    val isBallEffectivelyHidden: Boolean get() = scanBusy || cleanCaptureInProgress

    fun onBusyChanged(busy: Boolean, nowNanos: Long): Boolean {
        if (scanBusy == busy) return false
        scanBusy = busy
        lastBallVisibilityChangeNanos = nowNanos
        return true
    }

    fun onCleanCaptureChanged(inProgress: Boolean, nowNanos: Long) {
        val wasHidden = isBallEffectivelyHidden
        cleanCaptureInProgress = inProgress
        if (wasHidden != isBallEffectivelyHidden) lastBallVisibilityChangeNanos = nowNanos
    }

    fun reset(nowNanos: Long) {
        onBusyChanged(false, nowNanos)
        onCleanCaptureChanged(false, nowNanos)
    }

    // 快速探测可能读到切换前的合成帧，保留球位以免把显隐误判为翻页。
    fun resolveProbeExcludedBallBox(
        currentBallBox: PixelBox,
        lastKnownBallBox: PixelBox,
        nowNanos: Long,
        graceNanos: Long = 350_000_000L
    ): PixelBox? {
        if (!currentBallBox.isEmpty) return currentBallBox
        if (lastKnownBallBox.isEmpty) return null
        val inGrace = nowNanos - lastBallVisibilityChangeNanos in 0L..graceNanos
        return lastKnownBallBox.takeIf { isBallEffectivelyHidden || inGrace }
    }

    // 纯净帧中旧球位已经露出正文，不能沿用探测掩码。
    fun resolveOcrChromeFilterBallBox(currentBallBox: PixelBox): PixelBox? =
        currentBallBox.takeUnless { isBallEffectivelyHidden || it.isEmpty }
}
