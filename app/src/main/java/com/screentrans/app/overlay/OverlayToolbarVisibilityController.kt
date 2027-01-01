package com.screentrans.app.overlay

/** 用户的显隐选择只属于当前帧，截图和阅读器暂时遮蔽窗口时保留选择。 */
internal class OverlayToolbarVisibilityController {
    var toolbarUserVisible = false
        private set
    var peekHidden = false
        private set
    private var lastFrameId = -1L

    fun onInPlaceFrameCommitted(frameId: Long) {
        // 切换显示模式或调试层会重新提交同一帧。
        if (frameId != lastFrameId) reset(frameId)
    }

    fun onLegacyContentCommitted() = reset(-1L)

    fun onCleared() = reset(-1L)

    private fun reset(frameId: Long) {
        toolbarUserVisible = false
        peekHidden = false
        lastFrameId = frameId
    }

    fun toggleToolbar(hasRenderableContent: Boolean, readerAttached: Boolean): Boolean? {
        if (!hasRenderableContent || readerAttached) return null
        toolbarUserVisible = !toolbarUserVisible
        // 收起「译文」按钮时一并退出原图预览，避免只剩原图且没有恢复入口。
        if (!toolbarUserVisible) peekHidden = false
        return toolbarUserVisible
    }

    fun togglePeekHidden(hasRenderableContent: Boolean): Boolean {
        if (hasRenderableContent) peekHidden = !peekHidden
        return peekHidden
    }

    fun shouldShowToolbar(
        visibleForCapture: Boolean,
        hasRenderableContent: Boolean,
        readerAttached: Boolean
    ): Boolean = visibleForCapture && hasRenderableContent && !readerAttached && toolbarUserVisible
}
