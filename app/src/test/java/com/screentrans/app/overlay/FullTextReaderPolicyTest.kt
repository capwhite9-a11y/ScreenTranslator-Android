package com.screentrans.app.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FullTextReaderPolicyTest {

    private fun sampleSnapshot(
        contentVersion: Long = 10L,
        geometryVersion: Long = 2L,
        frameId: Long = 42L
    ) = FullTextReaderSnapshot(
        contentVersion = contentVersion,
        geometryVersion = geometryVersion,
        frameId = frameId,
        engineLabel = "offline",
        pageStatsHeader = "检测 1 · 识别 1 · 翻译 1",
        cards = listOf(
            FullTextReaderCard(
                badgeText = "r1 · 已提交原位嵌字",
                badgeBgColor = 0xFF064E3B.toInt(),
                badgeTextColor = 0xFFA7F3D0.toInt(),
                rawOcrText = "Hello",
                mergedSourceText = "Hello",
                translatedText = "你好",
                engineLabel = "offline"
            )
        )
    )

    private class RecordingCallback(
        var allowReturnReuse: Boolean = true
    ) : FullTextReaderCallback {
        var returnCalls = 0
        var dismissCalls = 0
        var leftAppCalls = 0
        var lastReturnedVersions: Pair<Long, Long>? = null
        var lastDismissedVersion: Long? = null
        var lastLeftReason: String? = null

        override fun onReturnToOverlay(
            sessionId: Long,
            expectedContentVersion: Long,
            expectedGeometryVersion: Long
        ): Boolean {
            returnCalls++
            lastReturnedVersions = expectedContentVersion to expectedGeometryVersion
            return allowReturnReuse
        }

        override fun onDismissOverlay(sessionId: Long, expectedContentVersion: Long) {
            dismissCalls++
            lastDismissedVersion = expectedContentVersion
        }

        override fun onReaderLeftApp(sessionId: Long, reason: String) {
            leftAppCalls++
            lastLeftReason = reason
        }
    }

    @Test
    fun keyPolicy_enterNumpadEnterAndMenuCloseReaderAndConsumeUp_unlessEditingText() {
        val closeKeys = listOf(
            FullTextReaderKeyPolicy.KEYCODE_ENTER,
            FullTextReaderKeyPolicy.KEYCODE_NUMPAD_ENTER,
            FullTextReaderKeyPolicy.KEYCODE_MENU
        )
        for (key in closeKeys) {
            // 焦点在顶部按钮上且不在编辑输入时：ACTION_DOWN 触发关闭，repeat/ACTION_UP 被吞掉避免激活聚焦按钮
            assertEquals(
                FullTextReaderKeyAction.CLOSE_READER,
                FullTextReaderKeyPolicy.resolveKeyEvent(key, FullTextReaderKeyPolicy.ACTION_DOWN, isEditingTextInput = false, repeatCount = 0)
            )
            assertEquals(
                FullTextReaderKeyAction.CONSUME,
                FullTextReaderKeyPolicy.resolveKeyEvent(key, FullTextReaderKeyPolicy.ACTION_DOWN, isEditingTextInput = false, repeatCount = 1)
            )
            assertEquals(
                FullTextReaderKeyAction.CONSUME,
                FullTextReaderKeyPolicy.resolveKeyEvent(key, FullTextReaderKeyPolicy.ACTION_UP, isEditingTextInput = false, repeatCount = 0)
            )
            // 编辑框内输入时放行给 EditText 正常处理
            assertEquals(
                FullTextReaderKeyAction.IGNORE,
                FullTextReaderKeyPolicy.resolveKeyEvent(key, FullTextReaderKeyPolicy.ACTION_DOWN, isEditingTextInput = true, repeatCount = 0)
            )
            assertEquals(
                FullTextReaderKeyAction.IGNORE,
                FullTextReaderKeyPolicy.resolveKeyEvent(key, FullTextReaderKeyPolicy.ACTION_UP, isEditingTextInput = true, repeatCount = 0)
            )
        }
        // 非关闭键正常放行
        assertEquals(
            FullTextReaderKeyAction.IGNORE,
            FullTextReaderKeyPolicy.resolveKeyEvent(29 /* KEYCODE_A */, FullTextReaderKeyPolicy.ACTION_DOWN, isEditingTextInput = false)
        )
    }

    @Test
    fun backAndShortcutKeys_closeOnlyReaderPanelAndRevealUnchangedOverlay() {
        val controller = FullTextReaderController()
        val cb = RecordingCallback(allowReturnReuse = true)
        var finished = 0
        val sid = controller.openSession(sampleSnapshot(contentVersion = 7L, geometryVersion = 3L), cb)
        controller.attachActivityFinish(sid) { finished++ }

        val backResult = controller.requestCloseByBackOrKey(sid, FullTextReaderCloseAction.SYSTEM_BACK)
        assertTrue(backResult.handled)
        assertEquals(FullTextReaderCloseAction.SYSTEM_BACK, backResult.action)
        assertTrue(backResult.reusedOverlay)
        assertEquals(1, cb.returnCalls)
        assertEquals(7L to 3L, cb.lastReturnedVersions)
        assertEquals(0, cb.dismissCalls)
        assertEquals(0, cb.leftAppCalls)
        assertEquals(1, finished)
        assertFalse(controller.isReaderOpen)

        val sid2 = controller.openSession(sampleSnapshot(contentVersion = 8L, geometryVersion = 3L), cb)
        val keyResult = controller.requestCloseByBackOrKey(sid2, FullTextReaderCloseAction.KEY_CLOSE)
        assertTrue(keyResult.handled)
        assertEquals(FullTextReaderCloseAction.KEY_CLOSE, keyResult.action)
        assertTrue(keyResult.reusedOverlay)
        assertEquals(2, cb.returnCalls)
        assertEquals(8L to 3L, cb.lastReturnedVersions)
        assertEquals(0, cb.dismissCalls)
    }

    @Test
    fun returnToOverlay_unchangedReuses_pageChangedOrStaleNeverReusesOldOverlay() {
        val controller = FullTextReaderController()
        val cb = RecordingCallback(allowReturnReuse = true)
        val sid1 = controller.openSession(sampleSnapshot(contentVersion = 10L, geometryVersion = 1L), cb)
        val unchanged = controller.requestReturnToOverlay(sid1)
        assertTrue(unchanged.handled)
        assertTrue(unchanged.reusedOverlay)
        assertEquals(1, cb.returnCalls)

        // 页面在全文打开期间变化并标记 stale：不得复用旧图层，也不回调恢复
        val sid2 = controller.openSession(sampleSnapshot(contentVersion = 11L, geometryVersion = 1L), cb)
        controller.markStale("page_changed_while_reader_open", shouldCloseActivity = false)
        assertTrue(controller.isCurrentSessionStale())
        val staleResult = controller.requestReturnToOverlay(sid2)
        assertTrue(staleResult.handled)
        assertFalse("页面变化后返回原位覆盖不得复用旧图层", staleResult.reusedOverlay)
        assertEquals(1, cb.returnCalls)

        // 即使未提前 markStale，宿主校验版本/几何不匹配返回 false 也必须如实反映未复用
        cb.allowReturnReuse = false
        val sid3 = controller.openSession(sampleSnapshot(contentVersion = 12L, geometryVersion = 2L), cb)
        val mismatchResult = controller.requestReturnToOverlay(sid3)
        assertTrue(mismatchResult.handled)
        assertFalse(mismatchResult.reusedOverlay)
        assertEquals(2, cb.returnCalls)
        assertEquals(12L to 2L, cb.lastReturnedVersions)
    }

    @Test
    fun dismissOverlay_hasDistinctSemanticsAndLocksContentVersion() {
        val controller = FullTextReaderController()
        val cb = RecordingCallback()
        var finished = 0
        val sid = controller.openSession(sampleSnapshot(contentVersion = 15L, geometryVersion = 4L), cb)
        controller.attachActivityFinish(sid) { finished++ }

        val result = controller.requestDismissOverlay(sid)
        assertTrue(result.handled)
        assertEquals(FullTextReaderCloseAction.DISMISS_OVERLAY, result.action)
        assertFalse(result.reusedOverlay)
        assertEquals(1, cb.dismissCalls)
        assertEquals(15L, cb.lastDismissedVersion)
        assertEquals(0, cb.returnCalls)
        assertEquals(0, cb.leftAppCalls)
        assertEquals(1, finished)
        assertNull(controller.currentSnapshot(sid))
    }

    @Test
    fun homeRecentsAndAppSwitch_finishWithoutAutoRestoreOnReturn() {
        val controller = FullTextReaderController()
        assertFalse(controller.shouldAutoRestoreOnReturn())

        // onUserLeaveHint 触发后紧跟 onStop：只处理一次离开事件
        assertTrue(controller.shouldTreatStopAsLeavingApp(isChangingConfigurations = false, isFinishing = false, explicitCloseHandled = false))
        assertFalse(controller.shouldTreatStopAsLeavingApp(isChangingConfigurations = true, isFinishing = false, explicitCloseHandled = false))
        assertFalse(controller.shouldTreatStopAsLeavingApp(isChangingConfigurations = false, isFinishing = true, explicitCloseHandled = false))
        assertFalse(controller.shouldTreatStopAsLeavingApp(isChangingConfigurations = false, isFinishing = false, explicitCloseHandled = true))

        val cb = RecordingCallback()
        var finished = 0
        val sid = controller.openSession(sampleSnapshot(), cb)
        controller.attachActivityFinish(sid) { finished++ }

        val leave1 = controller.notifyLeftApp(sid, "user_leave_hint")
        val leave2 = controller.notifyLeftApp(sid, "activity_stopped")
        val leave3 = controller.notifyLeftApp(sid, "activity_destroyed")
        assertTrue(leave1.handled)
        assertEquals(FullTextReaderCloseAction.LEFT_APP, leave1.action)
        assertFalse(leave2.handled)
        assertFalse(leave3.handled)
        assertEquals(1, cb.leftAppCalls)
        assertEquals("user_leave_hint", cb.lastLeftReason)
        assertEquals(1, finished)
        assertFalse(controller.isReaderOpen)
        assertFalse(controller.shouldAutoRestoreOnReturn())
    }

    @Test
    fun duplicateCloseAndExternalCloseRace_areCompletelyIdempotent() {
        val controller = FullTextReaderController()
        val cb = RecordingCallback()
        var finished = 0
        val sid = controller.openSession(sampleSnapshot(contentVersion = 20L), cb)
        controller.attachActivityFinish(sid) { finished++ }

        val first = controller.requestReturnToOverlay(sid)
        val second = controller.requestReturnToOverlay(sid)
        val third = controller.requestDismissOverlay(sid)
        val fourth = controller.notifyLeftApp(sid, "race_stop")
        assertTrue(first.handled)
        assertFalse(second.handled)
        assertFalse(third.handled)
        assertFalse(fourth.handled)
        assertEquals(1, cb.returnCalls)
        assertEquals(0, cb.dismissCalls)
        assertEquals(0, cb.leftAppCalls)
        assertEquals(1, finished)

        // 新会话打开后，旧会话迟到的 finish/detach/leftApp 不影响新会话
        val cb2 = RecordingCallback()
        val sid2 = controller.openSession(sampleSnapshot(contentVersion = 21L), cb2)
        controller.detachActivityFinish(sid)
        assertFalse(controller.notifyLeftApp(sid, "late_destroy").handled)
        assertTrue(controller.isSessionActive(sid2))
        assertNotNull(controller.currentSnapshot(sid2))
        assertEquals(0, cb2.leftAppCalls)

        controller.closeExternally()
        assertFalse(controller.isReaderOpen)
        assertEquals(0, cb2.leftAppCalls)
    }
}
