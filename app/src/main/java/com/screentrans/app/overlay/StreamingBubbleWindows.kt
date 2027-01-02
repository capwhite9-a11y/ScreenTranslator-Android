package com.screentrans.app.overlay

import com.screentrans.app.model.DebugPreviewStage
import com.screentrans.app.model.DisplayMode
import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.InPlaceRenderFrame
import com.screentrans.app.model.InPlaceRenderItem
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.RegionStatus
import kotlin.math.ceil

/** A full-text-only result can remain in the reader when no slice was visible.
 * Release that prior capture only when a new, validated first bubble is ready. */
internal fun InPlaceRenderFrame.canYieldInvisibleFrameTo(nextFrame: Long): Boolean =
    frameId != nextFrame && meta.frameId == frameId && !debugEnabled &&
        displayMode == DisplayMode.MANGA_INPLACE && debugPreviewStage == DebugPreviewStage.FINAL_TYPESET &&
        items.none { it.lines.isNotEmpty() || it.patchArgb != null || it.region.status.drawsTextIn(displayMode) }

/** 与正式帧共用窗口边界，给实际字形和描边留出余量。 */
internal fun InPlaceRenderItem.sliceBounds(patchBox: PixelBox?, screen: PixelBox): PixelBox? {
    val box = listOfNotNull(patchBox, screenTypesetBox).filterNot { it.isEmpty }
        .reduceOrNull(PixelBox::union) ?: return null
    val pad = ceil(textStrokeWidthPx).toInt().coerceAtLeast(0) + 1
    return box.expand(pad, pad).intersect(screen)
}

/**
 * 仅主线程持有。每个索引独占一个窗口，位图与排版同时安装成功后才可见。
 * 不把临时项写进整页状态，回滚时也不修改正式帧、工具栏或全文阅读器。
 */
internal class StreamingBubbleWindows<T : Any>(private val limit: Int) {
    private data class Entry<T>(val box: PixelBox, val resource: T)
    private val entries = linkedMapOf<String, Entry<T>>()
    private var meta: FrameCaptureMetadata? = null

    val active: Boolean get() = entries.isNotEmpty()
    fun occupiedBoxes(): List<PixelBox> = entries.values.map { it.box }

    fun append(
        frame: InPlaceRenderFrame,
        screen: PixelBox,
        install: (index: Int, item: InPlaceRenderItem, box: PixelBox) -> T?
    ): Boolean {
        if (entries.size >= limit || frame.debugEnabled || frame.displayMode != DisplayMode.MANGA_INPLACE ||
            frame.debugPreviewStage != DebugPreviewStage.FINAL_TYPESET || frame.meta.frameId != frame.frameId ||
            (meta != null && meta != frame.meta)
        ) return false
        val item = frame.items.singleOrNull() ?: return false
        val region = item.region
        if (region.frameId != frame.frameId || region.regionId.isBlank() || region.regionId in entries ||
            region.status != RegionStatus.TYPESET_READY || region.translatedText.isBlank() ||
            item.patchArgb == null || item.patchScreenBox == null || item.patchScreenBox.isEmpty ||
            item.screenTypesetBox?.intersect(screen) == null || item.patchScreenBox.intersect(screen) == null ||
            item.lines.none { it.text.isNotBlank() } || !item.fontSizePx.isFinite() || item.fontSizePx <= 0f
        ) return false
        val box = item.sliceBounds(item.patchScreenBox, screen) ?: return false
        val resource = install(entries.size, item, box) ?: return false
        meta = frame.meta
        entries[region.regionId] = Entry(box, resource)
        return true
    }

    fun clear(release: (T) -> Unit) {
        entries.values.forEach { release(it.resource) }
        entries.clear()
        meta = null
    }
}


/** A host is a drawing surface, never a cache of translated text or repair pixels. */
internal data class SliceIdentity(val frameId: Long, val regionId: String, val bounds: PixelBox)

/**
 * Keep unchanged previews at their existing window indices even when the final frame inserts
 * captions or uses a different reading order. Reserve every match first, then fill free slots
 * in original order. Only the WindowManager submission order changes, never frame.items.
 */
internal fun stableSliceOrder(previous: List<SliceIdentity?>, next: List<SliceIdentity?>): IntArray {
    val order = IntArray(next.size) { -1 }
    val used = BooleanArray(next.size)
    for (slot in 0 until minOf(previous.size, next.size)) {
        val key = previous[slot] ?: continue
        val index = next.indices.firstOrNull { !used[it] && next[it] == key } ?: continue
        order[slot] = index
        used[index] = true
    }
    var cursor = 0
    for (slot in order.indices) {
        if (order[slot] >= 0) continue
        while (used[cursor]) cursor++
        order[slot] = cursor++
    }
    return order
}
