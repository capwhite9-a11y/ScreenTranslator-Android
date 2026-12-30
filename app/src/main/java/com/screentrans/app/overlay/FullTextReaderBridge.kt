package com.screentrans.app.overlay

import java.util.concurrent.atomic.AtomicLong

/**
 * 横排全文面板关闭原因（区分「返回原位覆盖」「关闭译文」「系统返回」「快捷键关闭」「离开阅读器」）。
 */
enum class FullTextReaderCloseAction {
    RETURN_TO_OVERLAY,
    DISMISS_OVERLAY,
    SYSTEM_BACK,
    KEY_CLOSE,
    LEFT_APP
}

/**
 * 按键策略决策结果：
 * - [CLOSE_READER]：消费按键并仅关闭全文面板（不触发聚焦顶部按钮）
 * - [CONSUME]：仅吞掉按键（如 repeat 或 ACTION_UP），避免聚焦按钮误触发
 * - [IGNORE]：交回系统/控件正常处理（如编辑框内输入 Enter）
 */
enum class FullTextReaderKeyAction {
    IGNORE,
    CONSUME,
    CLOSE_READER
}

/**
 * 纯 Kotlin 按键策略（便于 JVM 单元测试覆盖物理键与编辑态）。
 *
 * 说明：
 * - Back（实体键或手势）由 Activity 的 OnBackPressedDispatcher 统一处理，支持预测性返回手势，不在此处拦截。
 * - 当全文面板持有焦点且用户未在编辑输入框（EditText）中输入时，Enter / 数字键盘 Enter / MENU 均关闭面板并消费 UP 事件，
 *   防止按键误触当前聚焦的顶部操作按钮。
 * - 若设备上的「菜单键」实际触发最近任务而非派发 KEYCODE_MENU，会走 Activity 的 onUserLeaveHint/onStop 按离开阅读器处理。
 */
object FullTextReaderKeyPolicy {
    const val KEYCODE_ENTER = 66
    const val KEYCODE_NUMPAD_ENTER = 160
    const val KEYCODE_MENU = 82
    const val ACTION_DOWN = 0
    const val ACTION_UP = 1

    private val CLOSE_KEY_CODES = setOf(KEYCODE_ENTER, KEYCODE_NUMPAD_ENTER, KEYCODE_MENU)

    fun resolveKeyEvent(
        keyCode: Int,
        action: Int,
        isEditingTextInput: Boolean,
        repeatCount: Int = 0
    ): FullTextReaderKeyAction {
        if (isEditingTextInput || keyCode !in CLOSE_KEY_CODES) {
            return FullTextReaderKeyAction.IGNORE
        }
        return if (action == ACTION_DOWN && repeatCount == 0) {
            FullTextReaderKeyAction.CLOSE_READER
        } else {
            FullTextReaderKeyAction.CONSUME
        }
    }

    /**
     * 判定 Activity.onStop() 是否应按「离开阅读器（Home/最近任务/切换 App）」处理：
     * - 旋转/配置变更（isChangingConfigurations=true）由服务几何变更流程处理；
     * - 已由页内操作（「返回原位覆盖」「关闭译文」「Back」「快捷键」或已执行过 onUserLeaveHint）关闭时不再重复触发。
     */
    fun shouldTreatStopAsLeavingApp(
        isChangingConfigurations: Boolean,
        isFinishing: Boolean,
        explicitCloseHandled: Boolean
    ): Boolean = !isChangingConfigurations && !isFinishing && !explicitCloseHandled
}

enum class ReaderTranslationSource(val label: String) {
    FILTERED("已过滤"),
    CACHE("命中缓存"),
    ONLINE("在线翻译"),
    OFFLINE("离线翻译"),
    REUSED("同页复用"),
    UNKNOWN("来源未记录")
}

/**
 * 单张对照卡片的纯数据快照（零 Context / Bitmap 引用，不通过 Intent 传递正文）。
 */
data class FullTextReaderCard(
    val badgeText: String,
    val badgeBgColor: Int,
    val badgeTextColor: Int,
    val rawOcrText: String,
    val mergedSourceText: String,
    val translatedText: String,
    val engineLabel: String,
    val fallbackReason: String? = null,
    val diagnosticsDetail: String? = null,
    val columns: List<String> = emptyList(),
    val sentToTranslatorText: String = "",
    val rawTranslatedText: String = "",
    val source: ReaderTranslationSource = ReaderTranslationSource.UNKNOWN
)

/**
 * 横排全文面板打开时绑定的内容/几何快照。
 */
data class FullTextReaderSnapshot(
    val sessionId: Long = 0L,
    val contentVersion: Long,
    val geometryVersion: Long,
    val frameId: Long,
    val engineLabel: String,
    val pageStatsHeader: String,
    val timingSummary: String = "",
    val cards: List<FullTextReaderCard>
)

/**
 * 横排全文 Activity 向服务/覆盖层宿主回传生命周期语义的回调。
 */
interface FullTextReaderCallback {
    /**
     * 用户选择「返回原位覆盖」（或通过 Back / Enter / Menu 退出面板）。
     * 实现方必须核对 [expectedContentVersion] 与 [expectedGeometryVersion] 是否仍匹配当前页面；
     * 若页面已变，不得复用旧图层并应返回 false。
     */
    fun onReturnToOverlay(
        sessionId: Long,
        expectedContentVersion: Long,
        expectedGeometryVersion: Long
    ): Boolean

    /**
     * 用户点击「关闭译文」：关闭全文并锁定当前内容版本，防止智能停留重新弹出。
     */
    fun onDismissOverlay(sessionId: Long, expectedContentVersion: Long)

    /**
     * 用户按 Home / 最近任务 / 切换 App 离开阅读器：立即撤下全文、旧中文与补丁，取消在途任务，
     * 且返回阅读器时不自动恢复全文面板。
     */
    fun onReaderLeftApp(sessionId: Long, reason: String)

    /** 过期快照不能恢复，但服务仍需重新开启触发模式对应的监听。 */
    fun onStaleReaderClosed(sessionId: Long) {}
}

data class FullTextReaderCloseResult(
    val handled: Boolean,
    val action: FullTextReaderCloseAction,
    val reusedOverlay: Boolean
)

/**
 * 可独立实例化的全文面板状态控制器（幂等清理、防重复回调、防旧图层复用）。
 */
open class FullTextReaderController {
    private val sessionSeq = AtomicLong(0L)
    private val lock = Any()

    private var activeSnapshot: FullTextReaderSnapshot? = null
    private var activeCallback: FullTextReaderCallback? = null
    private var activeFinisher: (() -> Unit)? = null
    private var activeSessionId = 0L
    private var staleByExternalChange = false
    private val closedSessionIds = HashSet<Long>()

    val isReaderOpen: Boolean
        get() = synchronized(lock) { activeSnapshot != null }

    fun activeSessionId(): Long = synchronized(lock) {
        if (activeSnapshot != null) activeSessionId else 0L
    }

    /** 严格约定：离开阅读器再返回时，绝不自动恢复全文面板。 */
    fun shouldAutoRestoreOnReturn(): Boolean = false

    fun openSession(snapshot: FullTextReaderSnapshot, callback: FullTextReaderCallback): Long {
        val previousFinisher: (() -> Unit)?
        val id: Long
        synchronized(lock) {
            previousFinisher = activeFinisher
            id = sessionSeq.incrementAndGet()
            activeSessionId = id
            activeSnapshot = snapshot.copy(sessionId = id)
            activeCallback = callback
            activeFinisher = null
            staleByExternalChange = false
        }
        previousFinisher?.invoke()
        return id
    }

    fun currentSnapshot(sessionId: Long): FullTextReaderSnapshot? = synchronized(lock) {
        if (activeSessionId == sessionId) activeSnapshot else null
    }

    fun isSessionActive(sessionId: Long): Boolean = synchronized(lock) {
        sessionId > 0L && activeSessionId == sessionId && activeSnapshot != null && sessionId !in closedSessionIds
    }

    fun isCurrentSessionStale(): Boolean = synchronized(lock) { staleByExternalChange }

    fun attachActivityFinish(sessionId: Long, finisher: () -> Unit) {
        val shouldFinishImmediately = synchronized(lock) {
            if (activeSessionId != sessionId || activeSnapshot == null || sessionId in closedSessionIds) {
                true
            } else {
                activeFinisher = finisher
                false
            }
        }
        if (shouldFinishImmediately) {
            finisher()
        }
    }

    fun detachActivityFinish(sessionId: Long) {
        synchronized(lock) {
            if (activeSessionId == sessionId) {
                activeFinisher = null
            }
        }
    }

    /**
     * 当外部（翻页、旋转、配置变更、用户关闭等）使当前页面失效时调用。
     * 即使全文面板保持打开，后续点击「返回原位覆盖」也绝不会复用旧图层。
     */
    fun markStale(reason: String, shouldCloseActivity: Boolean = false) {
        val finisher: (() -> Unit)?
        synchronized(lock) {
            if (activeSnapshot == null) return
            staleByExternalChange = true
            finisher = if (shouldCloseActivity) {
                val id = activeSessionId
                closedSessionIds.add(id)
                activeSnapshot = null
                activeCallback = null
                val f = activeFinisher
                activeFinisher = null
                f
            } else {
                null
            }
        }
        finisher?.invoke()
    }

    /**
     * 更新当前会话的时间统计/头部信息（仅在会话仍有效且未过期时生效）。
     */
    fun updateTimingSummary(sessionId: Long, timingSummary: String) {
        synchronized(lock) {
            val current = activeSnapshot ?: return
            if (activeSessionId != sessionId || staleByExternalChange) return
            activeSnapshot = current.copy(timingSummary = timingSummary)
        }
    }

    /**
     * 「返回原位覆盖」：若页面/几何未变且未标记 stale，则恢复覆盖层；否则绝不复用旧图层。
     */
    fun requestReturnToOverlay(sessionId: Long): FullTextReaderCloseResult =
        closeWithReturnSemantics(sessionId, FullTextReaderCloseAction.RETURN_TO_OVERLAY)

    /**
     * Back（实体键/手势）或 Enter / Numpad Enter / MENU：仅退出全文面板，按「返回原位覆盖」语义校验新鲜度。
     */
    fun requestCloseByBackOrKey(
        sessionId: Long,
        action: FullTextReaderCloseAction
    ): FullTextReaderCloseResult {
        val normalized = when (action) {
            FullTextReaderCloseAction.SYSTEM_BACK,
            FullTextReaderCloseAction.KEY_CLOSE -> action
            else -> FullTextReaderCloseAction.RETURN_TO_OVERLAY
        }
        return closeWithReturnSemantics(sessionId, normalized)
    }

    private fun closeWithReturnSemantics(
        sessionId: Long,
        action: FullTextReaderCloseAction
    ): FullTextReaderCloseResult {
        val snapshot: FullTextReaderSnapshot
        val callback: FullTextReaderCallback?
        val stale: Boolean
        val finisher: (() -> Unit)?
        synchronized(lock) {
            if (sessionId <= 0L || sessionId in closedSessionIds || activeSessionId != sessionId) {
                return FullTextReaderCloseResult(handled = false, action = action, reusedOverlay = false)
            }
            val current = activeSnapshot
                ?: return FullTextReaderCloseResult(handled = false, action = action, reusedOverlay = false)
            closedSessionIds.add(sessionId)
            trimClosedHistoryLocked()
            snapshot = current
            callback = activeCallback
            stale = staleByExternalChange
            finisher = activeFinisher
            activeSnapshot = null
            activeCallback = null
            activeFinisher = null
            staleByExternalChange = false
        }
        val reusedOverlay = if (stale || callback == null) {
            callback?.onStaleReaderClosed(sessionId)
            false
        } else {
            callback.onReturnToOverlay(sessionId, snapshot.contentVersion, snapshot.geometryVersion)
        }
        finisher?.invoke()
        return FullTextReaderCloseResult(handled = true, action = action, reusedOverlay = reusedOverlay)
    }

    /**
     * 「关闭译文」：关闭全文并显式锁定当前内容版本。
     */
    fun requestDismissOverlay(sessionId: Long): FullTextReaderCloseResult {
        val snapshot: FullTextReaderSnapshot
        val callback: FullTextReaderCallback?
        val finisher: (() -> Unit)?
        synchronized(lock) {
            if (sessionId <= 0L || sessionId in closedSessionIds || activeSessionId != sessionId) {
                return FullTextReaderCloseResult(
                    handled = false,
                    action = FullTextReaderCloseAction.DISMISS_OVERLAY,
                    reusedOverlay = false
                )
            }
            val current = activeSnapshot
                ?: return FullTextReaderCloseResult(
                    handled = false,
                    action = FullTextReaderCloseAction.DISMISS_OVERLAY,
                    reusedOverlay = false
                )
            closedSessionIds.add(sessionId)
            trimClosedHistoryLocked()
            snapshot = current
            callback = activeCallback
            finisher = activeFinisher
            activeSnapshot = null
            activeCallback = null
            activeFinisher = null
            staleByExternalChange = false
        }
        callback?.onDismissOverlay(sessionId, snapshot.contentVersion)
        finisher?.invoke()
        return FullTextReaderCloseResult(
            handled = true,
            action = FullTextReaderCloseAction.DISMISS_OVERLAY,
            reusedOverlay = false
        )
    }

    /**
     * Home / 最近任务 / 切换 App 离开阅读器时调用（完全幂等，重复调用安全）。
     */
    fun notifyLeftApp(sessionId: Long, reason: String): FullTextReaderCloseResult {
        val callback: FullTextReaderCallback?
        val finisher: (() -> Unit)?
        synchronized(lock) {
            if (sessionId <= 0L || sessionId in closedSessionIds || activeSessionId != sessionId) {
                return FullTextReaderCloseResult(
                    handled = false,
                    action = FullTextReaderCloseAction.LEFT_APP,
                    reusedOverlay = false
                )
            }
            if (activeSnapshot == null) {
                return FullTextReaderCloseResult(
                    handled = false,
                    action = FullTextReaderCloseAction.LEFT_APP,
                    reusedOverlay = false
                )
            }
            closedSessionIds.add(sessionId)
            trimClosedHistoryLocked()
            callback = activeCallback
            finisher = activeFinisher
            activeSnapshot = null
            activeCallback = null
            activeFinisher = null
            staleByExternalChange = false
        }
        callback?.onReaderLeftApp(sessionId, reason)
        finisher?.invoke()
        return FullTextReaderCloseResult(
            handled = true,
            action = FullTextReaderCloseAction.LEFT_APP,
            reusedOverlay = false
        )
    }

    /**
     * 供服务停止/销毁时强制收尾（幂等，不再回调 onReaderLeftApp）。
     */
    fun closeExternally() {
        val finisher: (() -> Unit)?
        synchronized(lock) {
            if (activeSessionId > 0L) {
                closedSessionIds.add(activeSessionId)
                trimClosedHistoryLocked()
            }
            activeSnapshot = null
            activeCallback = null
            finisher = activeFinisher
            activeFinisher = null
            staleByExternalChange = false
        }
        finisher?.invoke()
    }

    fun shouldTreatStopAsLeavingApp(
        isChangingConfigurations: Boolean,
        isFinishing: Boolean,
        explicitCloseHandled: Boolean
    ): Boolean = FullTextReaderKeyPolicy.shouldTreatStopAsLeavingApp(
        isChangingConfigurations = isChangingConfigurations,
        isFinishing = isFinishing,
        explicitCloseHandled = explicitCloseHandled
    )

    private fun trimClosedHistoryLocked() {
        if (closedSessionIds.size > MAX_CLOSED_HISTORY) {
            val cutoff = activeSessionId - MAX_CLOSED_HISTORY / 2
            closedSessionIds.removeAll { it < cutoff }
        }
    }

    private companion object {
        const val MAX_CLOSED_HISTORY = 128
    }
}

/**
 * 生产环境全局桥接单例（Activity ↔ TranslationOverlayView / TranslatorForegroundService）。
 */
object FullTextReaderBridge : FullTextReaderController()
