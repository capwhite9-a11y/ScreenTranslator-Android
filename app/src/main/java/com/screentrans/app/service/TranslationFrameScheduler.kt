package com.screentrans.app.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 在主线程调度。共享同一个任务槽，避免旧倒计时脱离触发模式继续执行。 */
internal class TranslationFrameScheduler(
    private val scope: CoroutineScope,
    private val coordinator: AutoTranslateCoordinator<*, *>,
    private val readerOpen: () -> Boolean,
    private val smartMode: () -> Boolean,
    private val syncSampling: () -> Unit,
    private val onProbeError: () -> Unit,
    private val cancelPreview: () -> Unit = {}
) {
    // 即使取消了请求，也要等上一帧的 ML Kit 释放位图。
    private val pipeline = Mutex()
    private var frame: Job? = null
    private var manual: AutoTranslateCoordinator.ManualRequest? = null
    private var timer: Job? = null

    val hasFrame: Boolean get() = frame != null
    fun shouldMonitor(overlayVisible: Boolean): Boolean =
        !readerOpen() && (smartMode() || overlayVisible || hasFrame)

    fun schedule(intervalMillis: Long) {
        timer?.cancel()
        timer = scope.launchAutoTicks(smartMode(), intervalMillis) {
            // 尚待确认的候选可以重试。只有实际运行中的任务才占用这一帧。
            if (!readerOpen() && smartMode() && !hasFrame) {
                startFrame {
                    try {
                        coordinator.onAutoTick()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: RuntimeException) {
                        onProbeError()
                    }
                }.join()
            }
        }
    }

    fun requestManual() {
        if (readerOpen() || !scope.isActive) return
        val request = coordinator.prepareManualTrigger()
        cancelFrame()
        startFrame(request) { coordinator.runManualTrigger(request) }
    }

    fun onPageChanged() {
        cancelFrame()
        if (readerOpen() || !smartMode()) {
            syncSampling()
            return
        }
        val version = coordinator.currentContentVersion()
        startFrame { coordinator.onFastChangeSettleAndTranslate(version) }
    }

    fun leaveSmartMode() {
        timer?.cancel()
        if (manual == null && (hasFrame || coordinator.isIdleCountdownPending())) {
            coordinator.invalidatePendingWork("smart_mode_disabled")
            cancelFrame()
        }
    }

    /** 保留原画面基准和关闭状态，换代使旧任务在阅读器退出后也无法提交。 */
    fun pauseForReader(): Long {
        val version = coordinator.invalidatePendingWork("reader_open")
        cancelFrame()
        return version
    }

    fun cancelFrame() {
        // Remove partial windows synchronously, without waiting for a blocked network read.
        cancelPreview()
        val old = frame
        if (manual?.generation == coordinator.currentContentVersion()) {
            coordinator.invalidatePendingWork("manual_cancelled")
        }
        clearFrame()
        old?.cancel()
    }

    private fun clearFrame() {
        frame = null
        // 包括尚未启动或仍在等待 pipeline 的点击。
        manual?.let(coordinator::finishManualTrigger)
        manual = null
    }

    private fun startFrame(
        request: AutoTranslateCoordinator.ManualRequest? = null,
        work: suspend () -> Unit
    ): Job {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                pipeline.withLock {
                    if (!readerOpen() && (request != null || smartMode())) work()
                }
            } finally {
                if (frame === currentCoroutineContext()[Job]) {
                    clearFrame()
                    syncSampling()
                }
            }
        }
        frame = job
        manual = request
        // LAZY 在 start 之前 isActive 为 false，必须按登记状态开启手动翻页监听。
        syncSampling()
        job.start()
        return job
    }
}
