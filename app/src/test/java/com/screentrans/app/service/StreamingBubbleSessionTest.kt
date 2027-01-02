package com.screentrans.app.service

import com.screentrans.app.inpaint.MangaInPlaceEngine
import com.screentrans.app.inpaint.PreparedInPlaceRegion
import com.screentrans.app.model.*
import com.screentrans.app.overlay.StreamingBubbleWindows
import com.screentrans.app.translator.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class StreamingBubbleSessionTest {
    private val version = BubbleVersion(3, 5, 7)
    private var live: BubbleVersion? = version
    private val screen = PixelBox(0, 0, 360, 260)
    private val meta = FrameCaptureMetadata(7, 0, 360, 260, screen)
    private val box = PixelBox(100, 100, 230, 126)
    private val image = ArgbImage(360, 260, IntArray(360 * 260) { -1 }).also { img ->
        for (left in 104..214 step 20) for (y in 104..121) for (x in left until left + 14) {
            if (x - left in 0..2 || x - left in 6..8 || y < 107 || y >= 119 || y in 112..114) {
                img.setPixel(x, y, 0xff141418.toInt())
            }
        }
    }
    private val regions = (1..18).map {
        TextRegion("r$it", 7, "また明日だよ$it", "また明日だよ$it", sourceBoundsInFrame = box)
    }
    private val first = regions.first()
    private val patch by lazy {
        MangaInPlaceEngine.prepareRegion(image, meta, first, emptyList(), false, 1f)
    }
    private val windows = StreamingBubbleWindows<String>(32)
    private val commits = mutableListOf<String>()
    private val ready = CompletableDeferred<Unit>()
    private val memory = TranslationMemoryCache()
    private val history = SlidingTranslationHistory()
    private var layoutHook: () -> Unit = {}
    private val stream = StreamingBubbleSession(version, regions, { live }, { region, prepared ->
        layoutHook()
        MangaInPlaceEngine.finalizeRenderFrameFromPrepared(
            image, meta, listOf(region), mapOf(region.regionId to prepared),
            "test", DisplayMode.MANGA_INPLACE, false, 1f, { t, s -> t.length * s }, { it * 1.25f }
        )
    }, { frame ->
        windows.append(frame, screen) { _, item, _ ->
            assertSame(patch.patchResult?.patchImage, item.patchArgb)
            val label = item.region.regionId + "=" + item.region.translatedText
            commits.add(label)
            label
        }.also { if (it) ready.complete(Unit) }
    }, {
        windows.clear {}
        commits.add("rollback")
    }, Dispatchers.Unconfined)

    @Test fun arrivalInEitherOrderAndDuplicateNotificationsAreSafe() = runBlocking {
        stream.onBubble("r1", "你好")
        assertTrue(commits.isEmpty())
        stream.onPrepared(patch)
        stream.onPrepared(patch.copy(regionId = "r2"))
        assertEquals(listOf("r1=你好"), commits)
        stream.onBubble("r2", "再见")
        stream.onBubble("r2", "重复")
        stream.onPrepared(patch)
        assertEquals(listOf("r1=你好", "r2=再见"), commits)
        stream.onRollback()
        stream.onRollback()
        assertFalse(windows.active)
        stream.onBubble("r1", "重试")
        assertEquals(listOf("r1=你好", "r2=再见", "rollback", "r1=重试"), commits)
        assertEquals(1, windows.occupiedBoxes().size)
    }

    @Test fun eachVersionIsRecheckedAfterLayoutBeforeAppend() = runBlocking {
        for (stale in listOf(version.copy(generation = 4), version.copy(geometryVersion = 6),
            version.copy(frameId = 8), null)) {
            live = version
            layoutHook = { live = stale }
            stream.onPrepared(patch)
            stream.onBubble("r1", "你好")
            stream.onRollback()
        }
        assertTrue(commits.isEmpty())
    }

    @Test fun wrongFrameBoundsDeferredOrIncompletePreparationDoesNotErase() = runBlocking {
        stream.onBubble("r1", "你好")
        stream.onPrepared(patch.copy(frameId = 123))
        stream.onPrepared(patch.copy(sourceBoundsInFrame = screen))
        stream.onPrepared(patch.copy(sourceLineBoxesInFrame = emptyList()))
        stream.onPrepared(patch.copy(sourcePolygonInFrame = emptyList()))
        stream.onPrepared(patch.copy(deferred = true))
        stream.onPrepared(patch.copy(patchResult = null))
        assertTrue(commits.isEmpty())
        stream.onPrepared(patch)
        assertEquals(listOf("r1=你好"), commits)
    }

    @Test fun rollbackWhilePreparationIsTypesettingCannotResurrectPriorAttempt() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val unblock = CountDownLatch(1)
        layoutHook = {
            entered.complete(Unit)
            check(unblock.await(5, TimeUnit.SECONDS))
        }
        stream.onBubble("r1", "上次")
        val worker = launch { stream.onPrepared(patch) }
        try {
            withTimeout(3000) { entered.await() }
            stream.onRollback()
        } finally {
            unblock.countDown()
        }
        worker.join()
        assertTrue(commits.isEmpty())
        stream.onBubble("r1", "这次")
        assertEquals(listOf("r1=这次"), commits)
    }

    @Test fun overBudgetPreparationNeverPublishesUnretainedPatches() = runBlocking {
        val seen = mutableListOf<PreparedInPlaceRegion>()
        val result = MangaInPlaceEngine.prepareRegionsParallel(
            image, meta, listOf(first), false, 1f, maxPreparedBytes = 1, onPrepared = { seen.add(it) }
        )
        assertTrue(result.getValue("r1").deferred)
        assertTrue(seen.isEmpty())
        MangaInPlaceEngine.prepareRegionsParallel(
            image, meta, listOf(first), false, 1f, onPrepared = { seen.add(it) }
        )
        assertNotNull(seen.single().patchResult)
    }

    private val offline = object : TranslationEngine {
        override val id = TranslatorRegistry.PROVIDER_OFFLINE
        override val displayName = "local"
        override val description = "fixture"
        override suspend fun translateBatch(request: TranslationRequest, config: TranslatorConfig): Result<List<String>> {
            assertFalse(windows.active)
            assertEquals(0, memory.size())
            assertEquals(0, history.size())
            return Result.success(request.texts.map { "离线" })
        }
    }

    private suspend fun translate(url: String, page: List<TextRegion>, retries: Int = 0): RegionTranslationOutcome =
        TranslatorRegistry.translateRegionsWithCache(
            page.map { TranslationItem(it.regionId, it.mergedSourceText) }, LangCode.JA, LangCode.ZH_CN,
            TranslatorConfig(enabled = true, endpointUrl = url, modelOrAppId = "local",
                historyContextEnabled = true, historyMaxPages = 2),
            offline, ConfigurableApiTranslator(retries), cache = memory, history = history, streamObserver = stream,
            isStillValid = { live == version }
        ).getOrThrow()

    private fun event(piece: String) =
        "data: {\"choices\":[{\"delta\":{\"content\":" + JSONObject.quote(piece) + "}}]}\n\n"

    private val done = "data: [DONE]\n\n"

    @Test fun firstOfEighteenReachesWindowBeforeServerReleasesOtherSeventeen() = runBlocking {
        val tail = (2..18).joinToString("") { event(",\"r$it\":\"明天见\"" + if (it == 18) "}" else "") }
        GatedEventServer(event("{\"r1\":\"你好\""), tail + done).use { server ->
            regions.forEach { stream.onPrepared(patch.copy(regionId = it.regionId)) }
            val result = async { translate(server.url, regions) }
            withTimeout(4000) { ready.await() }
            assertEquals(listOf("r1=你好"), commits)
            assertTrue(windows.active)
            assertFalse(result.isCompleted)
            assertEquals(0, history.size())
            assertEquals(0, memory.size())
            server.release.countDown()
            assertFalse(result.await().usedOfflineFallback)
            assertEquals(18, commits.size)
            assertEquals(18, windows.occupiedBoxes().size)
            assertEquals(18, memory.size())
            assertEquals(1, history.size())
        }
    }

    @Test fun failedStreamRollsBackBeforeOfflineFallbackAndDoesNotPolluteHistory() = runBlocking {
        stream.onPrepared(patch)
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(event("{\"r1\":\"明天见\"")))
            val result = translate(server.url("/v1").toString(), regions.take(2))
            assertTrue(result.usedOfflineFallback)
            assertEquals(listOf("r1=明天见", "rollback"), commits)
            assertEquals(listOf("离线", "离线"), result.translationsById.values.toList())
            assertEquals(0, history.size())
        }
    }

    @Test fun duplicateTextFansOutToSeparateIdsButBlockedInputNeverReachesPreview() = runBlocking {
        regions.take(3).forEach { stream.onPrepared(patch.copy(regionId = it.regionId)) }
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(event("{\"r1\":\"你好\"}") + done))
            val result = translate(server.url("/v1").toString(), listOf(
                first, first.copy(regionId = "r2"), regions[2].copy(mergedSourceText = "https://example.com")
            ))
            assertEquals(listOf("r1=你好", "r2=你好"), commits)
            assertEquals(setOf("r3"), result.blockedRegionIds)
            assertEquals(setOf("r1"), result.requestedInputsById.keys)
            assertEquals(1, memory.size())
        }
    }

    @Test fun retryReusesPatchWithoutCarryingFirstAttemptTextOrMemory() = runBlocking {
        stream.onPrepared(patch)
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(event("{\"r1\":\"旧译文\"")))
            server.enqueue(MockResponse().setBody(event("{\"r1\":\"新译文\"}") + done))
            val result = translate(server.url("/v1").toString(), listOf(first), retries = 1)
            assertEquals(listOf("r1=旧译文", "rollback", "r1=新译文"), commits)
            assertEquals("新译文", result.translationsById["r1"])
            assertEquals(1, memory.size())
            assertEquals(1, history.size())
            assertEquals(1, windows.occupiedBoxes().size)
        }
    }

    @Test fun partialCacheIsRolledBackEvenIfRetryPrecedesFirstNetworkBubble() = runBlocking {
        MockWebServer().use { server ->
            val url = server.url("/v1").toString()
            server.enqueue(MockResponse().setBody(event("{\"r1\":\"cached\"}") + done))
            translate(url, listOf(first))
            stream.onRollback()
            stream.onPrepared(patch)
            stream.onPrepared(patch.copy(regionId = "r2"))
            server.enqueue(MockResponse().setBody(event("{\"r2\":\"unterminated")))
            server.enqueue(MockResponse().setBody(event("{\"r2\":\"fresh\"}") + done))
            val result = translate(url, regions.take(2), retries = 1)
            assertFalse(result.usedOfflineFallback)
            assertEquals(listOf("r1=cached", "rollback", "r1=cached", "r2=fresh"), commits)
            assertEquals(3, server.requestCount)
            assertEquals(2, memory.size())
        }
    }

    @Test fun invalidatedTaskDropsCacheHistoryAndWindows() = runBlocking {
        stream.onPrepared(patch)
        GatedEventServer(event("{\"r1\":\"你好\""), event("}") + done).use { server ->
            val task = async { translate(server.url, listOf(first)) }
            withTimeout(4000) { ready.await() }
            live = version.copy(generation = 8)
            server.release.countDown()
            assertTrue(runCatching { task.await() }.exceptionOrNull() is CancellationException)
            assertFalse(windows.active)
            assertEquals(0, memory.size())
            assertEquals(0, history.size())
        }
    }
}
