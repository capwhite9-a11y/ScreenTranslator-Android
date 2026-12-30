package com.screentrans.app.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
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
    private val onProbeError: () -> Unit
) {
    // 即使取消了请求，也要等上一帧的 ML Kit 释放位图。
    private val pipeline = Mutex()
    private var frame: Job? = null
    private var manual = false
    private var timer: Job? = null

    val hasFrame: Boolean get() = frame != null
    fun shouldMonitor(overlayVisible: Boolean): Boolean =
        !readerOpen() && (smartMode() || overlayVisible || hasFrame)

    fun schedule(intervalMillis: Long) {
        timer?.cancel()
        timer = scope.launchAutoTicks(smartMode(), intervalMillis) {
            // 尚待确认的候选可以重试。只有实际运行中的任务才占用这一帧。
            if (!readerOpen() && smartMode() && !hasFrame) {
                startFrame(isManual = false) {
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
        if (readerOpen()) return
        cancelFrame()
        startFrame(isManual = true) { coordinator.onManualTrigger() }
    }

    fun onPageChanged() {
        cancelFrame()
        if (readerOpen() || !smartMode()) {
            syncSampling()
            return
        }
        val version = coordinator.currentContentVersion()
        startFrame(isManual = false) { coordinator.onFastChangeSettleAndTranslate(version) }
    }

    fun leaveSmartMode() {
        timer?.cancel()
        if (!manual && (hasFrame || coordinator.isIdleCountdownPending())) {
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
        val old = frame
        frame = null
        manual = false
        old?.cancel()
    }

    private fun startFrame(isManual: Boolean, work: suspend () -> Unit): Job {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                pipeline.withLock {
                    if (!readerOpen() && (isManual || smartMode())) work()
                }
            } finally {
                if (frame === currentCoroutineContext()[Job]) {
                    frame = null
                    manual = false
                    syncSampling()
                }
            }
        }
        frame = job
        manual = isManual
        // LAZY 在 start 之前 isActive 为 false，必须按登记状态开启手动翻页监听。
        syncSampling()
        job.start()
        return job
    }
}
