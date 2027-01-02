package com.screentrans.app.inpaint

import com.screentrans.app.model.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class OrderedPreparationTest {
    private val box = PixelBox(100, 100, 230, 126)
    private val entries = List(6) { i ->
        TextRegion("r$i", 1, "source", "source", "result", sourceBoundsInFrame = box,
            sourceLineBoxesInFrame = listOf(box))
    }
    private fun patch(i: Int, pixels: Int = 1) = PreparedInPlaceRegion(
        "r$i", 1, box, listOf(box), emptyList(),
        patchResult = InpaintPatchResult(PixelBox(0, 0, pixels, 1), ArgbImage(pixels, 1, IntArray(pixels)), -1)
    )

    @Test fun firstPublishesAndThirdStartsWhileSecondIsBlocked() = runBlocking {
        val second = CompletableDeferred<Unit>()
        val third = CompletableDeferred<Unit>()
        val shown = mutableListOf<String>()
        val result = withTimeout(5000) {
            MangaInPlaceEngine.orderedPreparation(entries, 2, Long.MAX_VALUE, {
                shown += it.regionId
                if (shown.size == 1) third.await()
            }, { true }) { i ->
                when (i) {
                    0 -> second.await()
                    1 -> { second.complete(Unit); third.await() }
                    2 -> third.complete(Unit)
                }
                patch(i)
            }
        }
        assertEquals(entries.map { it.regionId }, result.keys.toList())
        assertEquals(result.keys.toList(), shown)
    }

    @Test fun budgetExactlySpentCancelsPendingAndNeverStartsThird() = runBlocking {
        val second = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val started = AtomicInteger()
        val shown = mutableListOf<String>()
        val result = withTimeout(5000) {
            MangaInPlaceEngine.orderedPreparation(entries, 2, 4, { shown += it.regionId }, { true }) { i ->
                started.incrementAndGet()
                when (i) {
                    0 -> { second.await(); patch(i) }
                    1 -> try { second.complete(Unit); awaitCancellation() } finally { stopped.complete(Unit) }
                    else -> error("Unexpected refill")
                }
            }
        }
        assertEquals(2, started.get())
        assertTrue(stopped.isCompleted)
        assertEquals(listOf("r0"), shown)
        assertTrue(result.values.drop(1).all { it.deferred && it.patchResult == null })
        assertEquals(4L, result.values.sumOf { it.retainedBytes() })
    }

    @Test fun oversizedFirstResultCannotBeOvertakenOrSpendRemainder() = runBlocking {
        val second = CompletableDeferred<Unit>()
        val result = withTimeout(5000) {
            MangaInPlaceEngine.orderedPreparation(entries, 2, 4, { fail("No admission") }, { true }) { i ->
                if (i == 0) { second.await(); patch(i, 2) } else { second.complete(Unit); patch(i) }
            }
        }
        assertTrue(result.values.all { it.deferred && it.retainedBytes() == 0L })
    }

    @Test fun zeroBudgetAndFilteredEntriesNeverReachWorkers() = runBlocking {
        val input = listOf(entries[0], entries[1].copy(status = RegionStatus.FILTERED_NON_BODY))
        val result = MangaInPlaceEngine.orderedPreparation(input, 2, 0, null, { true }) { error("No work") }
        assertTrue(result.getValue("r0").deferred)
        assertTrue(result.getValue("r1").skipped)
        assertFalse(result.getValue("r1").deferred)
    }

    @Test fun invalidationBeforeAdmissionStopsWorkersAndPreview() = runBlocking {
        var valid = true
        var stale = false
        try {
            MangaInPlaceEngine.orderedPreparation(entries, 1, 100, { fail("No preview") }, { valid }) { i ->
                valid = false
                patch(i)
            }
        } catch (_: CancellationException) { stale = true }
        assertTrue(stale)
    }

    @Test fun callbackFailureCancelsWorkersAndPreventsMorePreviews() = runBlocking {
        val held = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val shown = mutableListOf<String>()
        var failed = false
        try {
            withTimeout(5000) {
                MangaInPlaceEngine.orderedPreparation(entries, 2, 100, {
                    shown += it.regionId
                    error("reject")
                }, { true }) { i ->
                    if (i == 1) try { held.complete(Unit); awaitCancellation() } finally { stopped.complete(Unit) }
                    if (i == 0) held.await()
                    patch(i)
                }
            }
        } catch (e: IllegalStateException) { failed = e.message == "reject" }
        assertTrue(failed)
        assertEquals(listOf("r0"), shown)
        assertTrue(stopped.isCompleted)
    }

    @Test fun windowCapsConcurrentWorkersAtThreeAndPreservesOrder() = runBlocking {
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val gate = CompletableDeferred<Unit>()
        val shown = mutableListOf<String>()
        withTimeout(5000) {
            MangaInPlaceEngine.orderedPreparation(entries, 90, 100, { shown += it.regionId }, { true }) { i ->
                val n = active.incrementAndGet()
                peak.accumulateAndGet(n, ::maxOf)
                if (n == 3) gate.complete(Unit)
                gate.await()
                active.decrementAndGet()
                patch(i)
            }
        }
        assertEquals(3, peak.get())
        assertEquals(entries.map { it.regionId }, shown)
    }
}
