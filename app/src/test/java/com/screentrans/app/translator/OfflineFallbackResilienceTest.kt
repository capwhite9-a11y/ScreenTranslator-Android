package com.screentrans.app.translator

import com.screentrans.app.model.LangCode
import com.screentrans.app.model.TranslationItem
import com.screentrans.app.model.TranslationRequest
import com.screentrans.app.model.TranslatorConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OfflineFallbackResilienceTest {
    @Test fun downloadedModelsSkipNetworkAndParentTimeoutStillCancels() = runTest {
        prepareOfflineModels({ true }) { error("Unexpected download") }
        assertEquals(0L, currentTime)
        val result = withTimeoutOrNull(100L) {
            prepareOfflineModels({ false }) { awaitCancellation() }
        }
        assertNull(result)
        assertEquals(100L, currentTime)
    }

    @Test fun onlineFailureChecksOnlyInstalledModelsAndNeverStartsADownload() = runTest {
        var downloads = 0
        prepareOfflineModels({ true }, installedModelsOnly = true) { downloads++ }
        for (brokenCheck in listOf(false, true)) {
            val failure = runCatching {
                prepareOfflineModels({
                    if (brokenCheck) error("model query failed")
                    false
                }, installedModelsOnly = true) { downloads++ }
            }.exceptionOrNull()
            assertTrue(failure is TranslationException.NetworkError)
            assertEquals(TranslationFeedback.MODEL_UNAVAILABLE, failure?.message)
        }
        assertEquals(0, downloads)
        assertEquals(0L, currentTime)
        prepareOfflineModels({ false }) { downloads++ }
        assertEquals(1, downloads)
    }

    @Test fun onlineFailureHasOneShortBudgetAndOuterCancellationWins() = runTest {
        val ready = withOfflineFallbackBudget { Result.success(listOf("译文")) }
        assertEquals(listOf("译文"), ready.getOrThrow())
        val timeout = withOfflineFallbackBudget { awaitCancellation() }.exceptionOrNull()
        assertEquals(TranslationFeedback.OFFLINE_TIMEOUT, timeout?.message)
        assertEquals(2_000L, currentTime)
        val cancelled = withTimeoutOrNull(50L) {
            withOfflineFallbackBudget { awaitCancellation() }
        }
        assertNull(cancelled)
        assertEquals(2_050L, currentTime)
    }

    @Test fun localCheckAndDownloadTimeoutReturnNetworkErrorsWithinBudget() = runTest {
        val check = runCatching {
            prepareOfflineModels({ awaitCancellation() }) { error("Unexpected download") }
        }.exceptionOrNull()
        assertTrue(check is TranslationException.NetworkError)
        assertEquals(TranslationFeedback.MODEL_CHECK_TIMEOUT, check?.message)
        assertEquals(2_000L, currentTime)

        val download = runCatching {
            prepareOfflineModels({ false }) { awaitCancellation() }
        }.exceptionOrNull()
        assertTrue(download is TranslationException.NetworkError)
        assertEquals(TranslationFeedback.MODEL_DOWNLOAD_TIMEOUT, download?.message)
        assertEquals(10_000L, currentTime)
    }

    private class FailureEngine(
        override val id: String,
        private val failure: Throwable
    ) : TranslationEngine {
        override val displayName = "test"
        override val description = "test"
        override suspend fun translateBatch(
            request: TranslationRequest, config: TranslatorConfig
        ): Result<List<String>> = Result.failure(failure)
    }

    private suspend fun failBoth(online: Throwable, offline: Throwable) =
        TranslatorRegistry.translateRegionsWithCache(
            items = listOf(TranslationItem("r1", "Good morning!")),
            sourceLang = LangCode.EN, targetLang = LangCode.ZH_CN,
            onlineConfig = TranslatorConfig(enabled = true),
            online = FailureEngine(TranslatorRegistry.PROVIDER_ONLINE, online),
            offline = FailureEngine(TranslatorRegistry.PROVIDER_OFFLINE, offline),
            history = SlidingTranslationHistory()
        ).exceptionOrNull()

    @Test fun bothFailuresKeepActionableReasonsWithoutRawMessagesOrCauses() = runTest {
        val privateMessage = "https://example.invalid/path?key=synthetic-secret"
        val timeout = failBoth(
            TranslationException.NetworkError(TranslationFeedback.ONLINE_TIMEOUT),
            TranslationException.NetworkError(TranslationFeedback.MODEL_UNAVAILABLE, Exception(privateMessage))
        )
        assertTrue(timeout is TranslationException.NetworkError)
        assertEquals("在线翻译超时，离线语言包未就绪，请在主界面下载", timeout?.message)
        assertTrue(TranslationFeedback.isSafe(timeout?.message.orEmpty()))
        assertNull(timeout?.cause)

        val parse = failBoth(
            TranslationException.ParseError(privateMessage),
            TranslationException.NetworkError(TranslationFeedback.MODEL_DOWNLOAD_TIMEOUT + privateMessage)
        )
        assertEquals("在线译文解析失败，离线翻译失败，请检查语言包", parse?.message)
        assertTrue(TranslationFeedback.isSafe(parse?.message.orEmpty()))
        assertFalse(TranslationFeedback.isSafe(TranslationFeedback.MODEL_DOWNLOAD_TIMEOUT + privateMessage))
        assertNull(parse?.cause)
    }

    @Test fun fallbackCancellationIsNeverReportedAsNetworkFailure() = runTest {
        val cancelled = CancellationException("page changed")
        val thrown = runCatching {
            failBoth(TranslationException.ParseError("invalid"), cancelled)
        }.exceptionOrNull()
        assertSame(cancelled, thrown)
    }
}
