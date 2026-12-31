package com.screentrans.app.ocr.model

import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Collections
import java.util.IdentityHashMap
import javax.net.ssl.SSLException

enum class ModelSource(val code: String, val label: String) {
    BUNDLED("bundled", "内置"),
    EXTERNAL("external", "已下载"),
    IMPORTED("imported", "本地导入");

    companion object {
        fun fromCode(code: String?): ModelSource =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: EXTERNAL
    }
}

enum class ModelInstallState(val label: String) {
    BUNDLED("已内置"),
    INITIALIZING("初始化中"),
    INSTALLED("已安装"),
    UPDATE_AVAILABLE("可更新"),
    DOWNLOADING("下载中"),
    VERIFYING("校验中"),
    UPDATE_FAILED("更新失败"),
    CORRUPTED("模型损坏"),
    INCOMPATIBLE("版本不兼容"),
    NOT_INSTALLED("未安装"),
    ROLLED_BACK("已回退")
}

object ModelVersionPolicy {
    const val CURRENT_ENGINE_VERSION = 1

    private val formatReleaseTags = setOf("ort", "onnx")

    private data class ParsedVersion(
        val isNumeric: Boolean,
        val numbers: List<Long>,
        val rawCore: String,
        val prerelease: List<String>?
    )

    private fun parseVersion(raw: String): ParsedVersion {
        val trimmed = raw.trim()
        val stripped = if (trimmed.length >= 2 && (trimmed[0] == 'v' || trimmed[0] == 'V') && trimmed[1].isDigit()) {
            trimmed.substring(1)
        } else {
            trimmed
        }
        val withoutBuild = stripped.substringBefore('+')
        val dashIdx = withoutBuild.indexOf('-')
        val core = if (dashIdx >= 0) withoutBuild.substring(0, dashIdx) else withoutBuild
        val suffix = if (dashIdx >= 0) withoutBuild.substring(dashIdx + 1) else null

        val parts = core.split('.')
        val parsedNumbers = if (core.isNotEmpty() && parts.all { it.isNotEmpty() && it.all(Char::isDigit) }) {
            parts.map { it.toLongOrNull() }
        } else {
            null
        }

        if (parsedNumbers != null && parsedNumbers.all { it != null }) {
            val nums = parsedNumbers.map { it!! }.toMutableList()
            while (nums.size > 1 && nums.last() == 0L) {
                nums.removeAt(nums.lastIndex)
            }
            val prerelease = when {
                suffix.isNullOrBlank() -> null
                suffix.lowercase() in formatReleaseTags -> null
                else -> suffix.split('.')
            }
            return ParsedVersion(
                isNumeric = true,
                numbers = nums,
                rawCore = core,
                prerelease = prerelease
            )
        }

        return ParsedVersion(
            isNumeric = false,
            numbers = emptyList(),
            rawCore = withoutBuild,
            prerelease = null
        )
    }

    fun compareSemVer(a: String, b: String): Int {
        val pa = parseVersion(a)
        val pb = parseVersion(b)
        if (pa.isNumeric != pb.isNumeric) {
            return if (pa.isNumeric) 1 else -1
        }
        if (!pa.isNumeric) {
            return pa.rawCore.compareTo(pb.rawCore)
        }
        val maxLen = maxOf(pa.numbers.size, pb.numbers.size)
        for (i in 0 until maxLen) {
            val na = pa.numbers.getOrElse(i) { 0L }
            val nb = pb.numbers.getOrElse(i) { 0L }
            val cmp = na.compareTo(nb)
            if (cmp != 0) return cmp
        }
        val preA = pa.prerelease
        val preB = pb.prerelease
        if (preA == null && preB == null) return 0
        if (preA == null) return 1
        if (preB == null) return -1
        val minPre = minOf(preA.size, preB.size)
        for (i in 0 until minPre) {
            val idA = preA[i]
            val idB = preB[i]
            val numA = if (idA.isNotEmpty() && idA.all(Char::isDigit)) idA.toLongOrNull() else null
            val numB = if (idB.isNotEmpty() && idB.all(Char::isDigit)) idB.toLongOrNull() else null
            val cmp = when {
                numA != null && numB != null -> numA.compareTo(numB)
                numA != null -> -1
                numB != null -> 1
                else -> idA.compareTo(idB)
            }
            if (cmp != 0) return cmp
        }
        return preA.size.compareTo(preB.size)
    }

    fun isCompatible(
        minEngineVersion: Int,
        modelFormat: String,
        engineVersion: Int = CURRENT_ENGINE_VERSION
    ): Boolean {
        if (minEngineVersion < 1 || minEngineVersion > engineVersion) return false
        return modelFormat.trim().equals("ort", ignoreCase = true)
    }
}

data class ModelDownloadError(
    val kind: Kind,
    val userMessage: String,
    val httpCode: Int? = null
) {
    enum class Kind {
        HTTP_404,
        HTTP_403,
        HTTP_OTHER,
        DNS_ERROR,
        TIMEOUT,
        CONNECTION_ERROR,
        DISK_FULL,
        CHECKSUM_MISMATCH,
        INCOMPATIBLE_FORMAT,
        UNKNOWN
    }
}

private val httpStatusRegex = Regex("""\bHTTP\s+(\d{3})\b""", RegexOption.IGNORE_CASE)

fun classifyDownloadError(error: Throwable, httpCode: Int? = null): ModelDownloadError {
    val chain = mutableListOf<Throwable>()
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    var current: Throwable? = error
    while (current != null && seen.add(current)) {
        chain.add(current)
        current = current.cause
    }
    val allMessages = chain.mapNotNull { it.message }.joinToString(" | ")
    val lower = allMessages.lowercase()
    val resolvedHttp = httpCode ?: httpStatusRegex.find(allMessages)?.groupValues?.getOrNull(1)?.toIntOrNull()

    return when {
        resolvedHttp == 404 -> ModelDownloadError(
            kind = ModelDownloadError.Kind.HTTP_404,
            userMessage = "模型资源不存在或发布地址配置异常（HTTP 404）",
            httpCode = 404
        )
        resolvedHttp == 403 -> ModelDownloadError(
            kind = ModelDownloadError.Kind.HTTP_403,
            userMessage = "无权访问模型资源或下载链接已失效（HTTP 403）",
            httpCode = 403
        )
        resolvedHttp != null -> ModelDownloadError(
            kind = ModelDownloadError.Kind.HTTP_OTHER,
            userMessage = "模型服务器返回异常状态（HTTP $resolvedHttp）",
            httpCode = resolvedHttp
        )
        chain.any { it is UnknownHostException } -> ModelDownloadError(
            kind = ModelDownloadError.Kind.DNS_ERROR,
            userMessage = "无法解析服务器域名，请检查网络连接或 DNS 设置"
        )
        chain.any {
            it is SocketTimeoutException ||
                (it is InterruptedIOException && it.message?.contains("timeout", ignoreCase = true) == true)
        } -> ModelDownloadError(
            kind = ModelDownloadError.Kind.TIMEOUT,
            userMessage = "下载连接超时，请检查网络后重试"
        )
        chain.any {
            it is ConnectException || it is SSLException || it is NoRouteToHostException || it is SocketException
        } -> ModelDownloadError(
            kind = ModelDownloadError.Kind.CONNECTION_ERROR,
            userMessage = "网络连接异常，无法连接到模型服务器"
        )
        lower.contains("enospc") ||
            lower.contains("no space left") ||
            lower.contains("not enough space") ||
            lower.contains("disk full") ||
            allMessages.contains("空间不足") -> ModelDownloadError(
            kind = ModelDownloadError.Kind.DISK_FULL,
            userMessage = "设备存储空间不足，请清理空间后重试"
        )
        (lower.contains("sha-256") || lower.contains("sha256") || lower.contains("checksum") || lower.contains("digest")) &&
            (lower.contains("mismatch") || lower.contains("invalid") || lower.contains("failed") ||
                allMessages.contains("不一致") || allMessages.contains("失败")) -> ModelDownloadError(
            kind = ModelDownloadError.Kind.CHECKSUM_MISMATCH,
            userMessage = "模型文件校验失败（SHA-256 不一致），请重新下载"
        )
        lower.contains("incompatible") ||
            lower.contains("minengineversion") ||
            lower.contains("modelformat") ||
            lower.contains("unsupported format") ||
            allMessages.contains("不兼容") -> ModelDownloadError(
            kind = ModelDownloadError.Kind.INCOMPATIBLE_FORMAT,
            userMessage = "模型版本或格式与当前引擎不兼容，请更新应用后重试"
        )
        else -> ModelDownloadError(
            kind = ModelDownloadError.Kind.UNKNOWN,
            userMessage = "模型下载或安装失败：${error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName}"
        )
    }
}

object ModelHealthTracker {
    const val QUARANTINE_THRESHOLD = 2

    private val lock = Any()
    private val consecutiveFailures = mutableMapOf<Pair<String, String>, Int>()
    private val quarantined = mutableSetOf<Pair<String, String>>()

    fun recordSuccess(packId: String, version: String) = synchronized(lock) {
        val key = packId to version
        consecutiveFailures.remove(key)
        quarantined.remove(key)
    }

    fun recordRuntimeFailure(packId: String, version: String): Boolean = synchronized(lock) {
        val key = packId to version
        val count = (consecutiveFailures[key] ?: 0) + 1
        consecutiveFailures[key] = count
        if (count >= QUARANTINE_THRESHOLD) {
            quarantined.add(key)
            true
        } else {
            false
        }
    }

    fun isQuarantined(packId: String, version: String): Boolean = synchronized(lock) {
        (packId to version) in quarantined
    }

    fun clearQuarantine(packId: String) = synchronized(lock) {
        consecutiveFailures.keys.removeAll { it.first == packId }
        quarantined.removeAll { it.first == packId }
    }

    fun resetAll() = synchronized(lock) {
        consecutiveFailures.clear()
        quarantined.clear()
    }
}

data class ModelStorageStats(
    val bundledExtractedBytes: Long,
    val externalInstalledBytes: Long,
    val tempCacheBytes: Long
) {
    val totalBytes: Long
        get() = bundledExtractedBytes + externalInstalledBytes + tempCacheBytes
}
