package com.screentrans.app.ocr.b3

import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.TextRegion
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Frame-local. Installed only for local OCR with opt-in text translation. */
internal class EarlyOcrRead(
    val offer: suspend (
        regions: List<TextRegion>,
        assessments: Map<String, RegionLanguageAssessment>,
        family: OcrModelFamily
    ) -> Boolean
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<EarlyOcrRead> {
        /** Don't cut one bubble in half simply because a nearby line is in a later batch. */
        fun separated(region: TextRegion, pending: List<PixelBox>): Boolean {
            val box = region.sourceBoundsInFrame
            val thickness = region.sourceLineBoxesInFrame.map { minOf(it.width, it.height) }
                .minOrNull()?.coerceIn(6, 48) ?: 16
            val nearby = box.expand(thickness, thickness)
            return pending.none { it.intersect(nearby) != null }
        }
    }
}
