package com.screentrans.app.ocr.b3

/**
 * 线程安全的 B3 会话级语种/模型先验快照。
 * 严格仅保存最小统计状态：不存储任何截图、像素、OCR 原文或译文内容。
 */
data class SessionSnapshot(
    val primaryFamily: OcrModelFamily? = null,
    val dominantLanguage: DetectedRegionLanguage = DetectedRegionLanguage.UNKNOWN,
    val evidenceStrength: Float = 0f,
    val consecutiveValidPages: Int = 0,
    val lastUpdatedMs: Long = 0L
) {
    val hasActivePrior: Boolean
        get() = primaryFamily != null &&
            dominantLanguage != DetectedRegionLanguage.UNKNOWN &&
            evidenceStrength >= B3SessionMemory.MIN_VALID_EVIDENCE
}

/**
 * B3 跨页会话语种先验记忆：
 * - 线程安全，支持空闲超时自动清空（默认 15 分钟）；
 * - 严格忽略空白页、未判定页与弱证据页（`dominant == UNKNOWN || evidence < 0.35f`），
 *   避免纯数字、拟声碎片或空白页错误强化或冲刷已建立的稳定记忆；
 * - 仅保存枚举与数值统计，绝不保存任何图像或文本数据。
 */
class B3SessionMemory(
    private val idleExpiryMs: Long = DEFAULT_IDLE_EXPIRY_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val lock = Any()
    private var state: SessionSnapshot = SessionSnapshot()

    fun snapshot(): SessionSnapshot = synchronized(lock) {
        val now = clockMs()
        if (isExpiredLocked(now)) {
            state = SessionSnapshot()
        }
        state
    }

    fun recordValidPage(
        family: OcrModelFamily,
        dominant: DetectedRegionLanguage,
        evidence: Float
    ) {
        val sanitizedEvidence = evidence.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: return
        if (dominant == DetectedRegionLanguage.UNKNOWN || sanitizedEvidence < MIN_VALID_EVIDENCE) {
            return
        }
        synchronized(lock) {
            val now = clockMs()
            if (isExpiredLocked(now)) {
                state = SessionSnapshot()
            }
            val current = state
            state = if (current.primaryFamily == family) {
                val blendedEvidence = (current.evidenceStrength * 0.4f + sanitizedEvidence * 0.6f)
                    .coerceIn(sanitizedEvidence.coerceAtMost(1f), 1f)
                SessionSnapshot(
                    primaryFamily = family,
                    dominantLanguage = dominant,
                    evidenceStrength = blendedEvidence,
                    consecutiveValidPages = current.consecutiveValidPages + 1,
                    lastUpdatedMs = now
                )
            } else {
                SessionSnapshot(
                    primaryFamily = family,
                    dominantLanguage = dominant,
                    evidenceStrength = sanitizedEvidence,
                    consecutiveValidPages = 1,
                    lastUpdatedMs = now
                )
            }
        }
    }

    fun clear(reason: String = "") {
        @Suppress("UNUSED_VARIABLE")
        val ignored = reason
        synchronized(lock) {
            state = SessionSnapshot()
        }
    }

    private fun isExpiredLocked(nowMs: Long): Boolean {
        if (state.primaryFamily == null || state.lastUpdatedMs <= 0L) return false
        if (idleExpiryMs <= 0L) return true
        val elapsed = nowMs - state.lastUpdatedMs
        return elapsed > idleExpiryMs
    }

    companion object {
        const val DEFAULT_IDLE_EXPIRY_MS: Long = 15L * 60L * 1000L
        const val MIN_VALID_EVIDENCE: Float = 0.35f
    }
}
