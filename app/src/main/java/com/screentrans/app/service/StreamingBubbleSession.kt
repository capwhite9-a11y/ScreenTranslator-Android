package com.screentrans.app.service

import com.screentrans.app.inpaint.PreparedInPlaceRegion
import com.screentrans.app.model.InPlaceRenderFrame
import com.screentrans.app.model.RegionStatus
import com.screentrans.app.model.TextRegion
import com.screentrans.app.translator.TranslationStreamObserver
import com.screentrans.app.translator.TranslatorRegistry
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** The capture ID belongs to the clean image, not the most recent change probe. */
internal data class BubbleVersion(val generation: Long, val geometryVersion: Long, val frameId: Long)

/**
 * One clean capture. Both producers may arrive first. Only the small joins hold the lock;
 * layout runs on a worker and the final epoch / version check runs beside the window update.
 * A retry keeps the image work but invalidates even a layout already in flight.
 */
internal class StreamingBubbleSession(
    private val version: BubbleVersion,
    regions: List<TextRegion>,
    private val currentVersion: () -> BubbleVersion?,
    private val layout: (TextRegion, PreparedInPlaceRegion) -> InPlaceRenderFrame,
    private val append: (InPlaceRenderFrame) -> Boolean,
    private val rollback: () -> Unit,
    private val main: CoroutineDispatcher = Dispatchers.Main.immediate
) : TranslationStreamObserver {
    private val sources = regions.associateBy { it.regionId }
    private val patches = mutableMapOf<String, PreparedInPlaceRegion>()
    private val texts = mutableMapOf<String, String>()
    private val lock = Any()
    private var attempt = 0
    private var visible = false // main thread only

    suspend fun onPrepared(patch: PreparedInPlaceRegion) {
        val source = sources[patch.regionId] ?: return
        if (patch.frameId != version.frameId || source.frameId != version.frameId ||
            source.status == RegionStatus.FILTERED_NON_BODY || patch.bubble == null ||
            patch.patchResult == null || patch.patchIssue != null || patch.deferred || patch.skipped ||
            patch.sourceBoundsInFrame != source.sourceBoundsInFrame ||
            patch.sourceLineBoxesInFrame != source.sourceLineBoxesInFrame ||
            patch.sourcePolygonInFrame != source.sourcePolygonInFrame
        ) return
        val (text, epoch) = synchronized(lock) {
            if (patch.regionId in patches) return
            patches[patch.regionId] = patch
            (texts[patch.regionId] ?: return) to attempt
        }
        render(source, text, patch, epoch)
    }

    override suspend fun onBubble(id: String, text: String) {
        val source = sources[id] ?: return
        if (text.isBlank()) return
        val (patch, epoch) = synchronized(lock) {
            if (id in texts) return
            texts[id] = text
            (patches[id] ?: return) to attempt
        }
        render(source, text, patch, epoch)
    }

    private suspend fun render(source: TextRegion, text: String, patch: PreparedInPlaceRegion, epoch: Int) {
        currentCoroutineContext().ensureActive()
        val frame = withContext(Dispatchers.Default) {
            layout(source.copy(
                translatedText = text.trim(),
                rawTranslatedText = text,
                translationEngineId = TranslatorRegistry.PROVIDER_ONLINE
            ), patch)
        }
        val item = frame.items.singleOrNull() ?: return
        if (frame.frameId != version.frameId || frame.meta.frameId != version.frameId ||
            item.region.frameId != version.frameId || item.region.regionId != source.regionId ||
            item.region.status != RegionStatus.TYPESET_READY || item.patchArgb == null ||
            item.lines.none { it.text.isNotBlank() }
        ) return
        withContext(main) {
            ensureActive()
            if (currentVersion() == version && synchronized(lock) { attempt == epoch } && append(frame)) {
                visible = true
            }
        }
    }

    override suspend fun onRollback() {
        withContext(NonCancellable + main) {
            synchronized(lock) {
                ++attempt
                texts.clear()
            }
            if (visible) rollback()
            visible = false
        }
    }
}
