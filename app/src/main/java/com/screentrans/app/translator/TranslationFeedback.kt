package com.screentrans.app.translator

/** 协调器与 Toast 之间只传递固定文案，第三方异常的 message、cause 都不能拼入提示。 */
internal object TranslationFeedback {
    const val MODEL_CHECK_TIMEOUT = "离线语言包检查超时，请重试"
    const val MODEL_DOWNLOAD_TIMEOUT = "离线语言包下载超时，请在主界面预下载"
    const val MODEL_UNAVAILABLE = "离线语言包未就绪，请在主界面下载"
    const val OFFLINE_TIMEOUT = "离线翻译超时，请重试"
    const val OFFLINE_FAILED = "离线翻译失败，请检查语言包"
    const val NETWORK_FAILED = "翻译请求失败，请检查网络和接口设置"
    const val ONLINE_TIMEOUT = "在线 API 请求超时，请检查网络或增大超时时间"

    enum class TimeoutStage(val label: String) {
        GATEWAY("网关超时 504"), REQUEST("请求超时 408"),
        READ("接收响应时超时"), WAIT("等待响应头时超时"),
        WRITE("发送请求时超时"), CONNECT("发送前超时")
    }

    private enum class OnlineFailure(val label: String) {
        TIMEOUT("在线翻译超时"),
        NETWORK("在线翻译网络连接失败"),
        PARSE("在线译文解析失败"),
        AUTH("在线接口认证失败"),
        CONFIG("在线接口配置不完整"),
        SERVICE("在线接口暂时不可用"),
        TOO_LONG("在线请求内容过长"),
        REFUSED("在线接口拒绝了请求"),
        LIMIT("在线接口已限流"),
        OTHER("在线翻译失败")
    }

    private val offlineMessages = setOf(
        MODEL_CHECK_TIMEOUT, MODEL_DOWNLOAD_TIMEOUT, MODEL_UNAVAILABLE, OFFLINE_TIMEOUT, OFFLINE_FAILED
    )
    private val allowed = buildSet {
        add(NETWORK_FAILED)
        add(ONLINE_TIMEOUT)
        addAll(offlineMessages)
        for (stage in TimeoutStage.entries) add(timeoutMessage(stage))
        for (failure in OnlineFailure.entries) {
            add("${failure.label}，已保留原文，请重试")
            for (offline in offlineMessages) add("${failure.label}，$offline")
        }
    }

    private fun timeoutMessage(stage: TimeoutStage) =
        "在线翻译超时（${stage.label}），已保留原文，请重试"

    fun withTimeoutDetail(message: String?, stage: TimeoutStage?): String {
        if (message == null || !isSafe(message)) return NETWORK_FAILED
        return if (stage != null && message == "${OnlineFailure.TIMEOUT.label}，已保留原文，请重试")
            timeoutMessage(stage) else message
    }

    fun isSafe(message: String): Boolean = message in allowed

    private fun classify(online: Throwable?): OnlineFailure =
        when (online) {
            is TranslationException.NotConfigured -> OnlineFailure.CONFIG
            is TranslationException.ParseError -> if (online.refused) OnlineFailure.REFUSED else OnlineFailure.PARSE
            null -> OnlineFailure.PARSE // 包括条数不匹配
            is TranslationException.NetworkError ->
                if (online.message == ONLINE_TIMEOUT) OnlineFailure.TIMEOUT else OnlineFailure.NETWORK
            is TranslationException.ApiError -> if (online.inputTooLong) OnlineFailure.TOO_LONG else when (online.httpCode) {
                401, 403 -> OnlineFailure.AUTH
                429 -> OnlineFailure.LIMIT
                408, 504 -> OnlineFailure.TIMEOUT
                500, 502, 503 -> OnlineFailure.SERVICE
                else -> OnlineFailure.OTHER
            }
            else -> OnlineFailure.OTHER
        }

    fun failureLabel(online: Throwable?): String = classify(online).label

    fun failureCode(online: Throwable?): String = classify(online).name

    fun onlineOnlyFailure(online: Throwable?): TranslationException.NetworkError =
        TranslationException.NetworkError("${classify(online).label}，已保留原文，请重试")

    fun fallbackFailure(online: Throwable?, offline: Throwable): TranslationException.NetworkError {
        val failure = classify(online)
        val reason = offline.message?.takeIf { it in offlineMessages } ?: OFFLINE_FAILED
        return TranslationException.NetworkError("${failure.label}，$reason")
    }
}
