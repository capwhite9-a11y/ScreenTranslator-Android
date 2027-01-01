package com.screentrans.app.service

internal enum class ScanProgressStage(val label: String) {
    HIDDEN(""),
    RECOGNIZING("正在识别…"),
    TRANSLATING("正在翻译…"),
    TYPESETTING("正在排版…")
}

/** 所有事件与延迟回调在同一线程执行。schedule 返回取消本次延迟的函数。 */
internal class ScanProgressStageController(
    private val schedule: (Long, () -> Unit) -> (() -> Unit),
    private val render: (ScanProgressStage) -> Unit
) {
    companion object {
        const val SHOW_DELAY_MS = 380L
    }

    private var cleanCaptureInProgress = false
    private var requested = ScanProgressStage.HIDDEN
    private var visible = ScanProgressStage.HIDDEN
    private var cancelShow: (() -> Unit)? = null
    private var generation = 0L

    fun onCleanCaptureStarted() {
        cleanCaptureInProgress = true
        onFinished()
    }

    fun onCleanCaptureCompleted() {
        cleanCaptureInProgress = false
    }

    fun onStage(stage: ScanProgressStage) {
        if (stage == ScanProgressStage.HIDDEN) return onFinished()
        if (cleanCaptureInProgress || stage == requested) return
        // 只有识别入口可以开始一轮，取消后迟到的翻译/排版事件不能重新唤起浮层。
        if (requested == ScanProgressStage.HIDDEN && stage != ScanProgressStage.RECOGNIZING) return
        requested = stage
        if (visible != ScanProgressStage.HIDDEN) {
            display(stage)
        } else if (cancelShow == null) {
            val ticket = generation
            cancelShow = schedule(SHOW_DELAY_MS) {
                if (ticket == generation && !cleanCaptureInProgress) {
                    cancelShow = null
                    display(requested)
                }
            }
        }
    }

    fun onFinished() {
        generation++
        cancelShow?.invoke()
        cancelShow = null
        requested = ScanProgressStage.HIDDEN
        display(ScanProgressStage.HIDDEN)
    }

    private fun display(stage: ScanProgressStage) {
        if (visible == stage) return
        visible = stage
        render(stage)
    }
}
