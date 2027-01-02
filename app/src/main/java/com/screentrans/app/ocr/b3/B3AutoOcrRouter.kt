package com.screentrans.app.ocr.b3

import com.screentrans.app.ocr.RecognitionWork
import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.ComicDetectorHints
import com.screentrans.app.model.DetectorLineHint
import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.LangCode
import com.screentrans.app.model.OcrBlockInfo
import com.screentrans.app.model.OcrLineInfo
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.TextRegion
import com.screentrans.app.ocr.B2FallbackReason
import com.screentrans.app.ocr.B2FrameTelemetry
import com.screentrans.app.ocr.OcrFrameStats
import com.screentrans.app.ocr.TextBlockMerger
import com.screentrans.app.ocr.comic.ComicLineFilter
import com.screentrans.app.ocr.comic.GlowLettering
import com.screentrans.app.ocr.comic.ReaderViewport
import com.screentrans.app.ocr.comic.ComicRetryFrame
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlin.coroutines.coroutineContext
import com.screentrans.app.ocr.checkOcrFrame
import kotlin.math.ln

data class B3RouterConfig(
    val sampleLineCount: Int = 4,
    val maxSecondaryReOcrLines: Int = 4,
    val lowMemoryMode: Boolean = false,
    val mixedScriptEnabled: Boolean = true,
    val smartSkipTargetEnabled: Boolean = true
)

data class B3DetectionOutput(
    val hints: ComicDetectorHints,
    val lines: List<DetectorLineHint>,
    val detectorMs: Long = 0L,
    val thermalLabel: String = "",
    val sharedDetector: Boolean = false
)

data class B3RecognitionOutput(
    val texts: List<String>,
    val recognizerMs: Long = 0L,
    val bucketCount: Int = 0,
    val paddingSavingsPercent: Int = 0,
    val edgeReOcrCount: Int = 0,
    val packId: String = "",
    val packVersion: String = "",
    val recognition: RecognitionWork = RecognitionWork()
)

interface B3ModelDriver {
    fun isB2Enabled(): Boolean
    fun availableFamilies(): Set<OcrModelFamily>
    fun sharesDetector(a: OcrModelFamily, b: OcrModelFamily): Boolean

    suspend fun detect(
        image: ArgbImage,
        bounds: PixelBox,
        family: OcrModelFamily,
        isStillValid: () -> Boolean
    ): B3DetectionOutput

    suspend fun recognizeLines(
        image: ArgbImage,
        lines: List<DetectorLineHint>,
        family: OcrModelFamily,
        isStillValid: () -> Boolean
    ): B3RecognitionOutput

    suspend fun recognizeWithBaseFallback(
        image: ArgbImage,
        meta: FrameCaptureMetadata,
        script: OcrScript,
        isStillValid: () -> Boolean
    ): List<TextRegion>
}

data class B3RouteResult(
    val regions: List<TextRegion>,
    val assessmentsByRegionId: Map<String, RegionLanguageAssessment>,
    val summary: B3PageRouteSummary,
    val frameStats: OcrFrameStats
)

private val STROKE_NOISE_CHARS: Set<Char> = setOf(
    '一', '二', '三', '口', '工', '丁', '川', '丨', '丿', '丶', '乙',
    'ロ', 'ニ', 'エ', 'ト'
)

private val NORMAL_PUNCT_CHARS: Set<Char> = setOf(
    '!', '?', '.', ',', '…', '—', '-', '~', '\'', '"', '(', ')', ':', ';',
    '「', '」', '『', '』', '。', '、', '！', '？', '：', '；', '・', '～',
    '·', '〜', 'ー', '♪', '♥', '♡', '（', '）', '【', '】', '《', '》', '“', '”', '‘', '’'
)

private val ASCII_VOWELS: Set<Char> = setOf('a', 'e', 'i', 'o', 'u', 'y', 'A', 'E', 'I', 'O', 'U', 'Y')

private data class TextCharProfile(
    val nonSpaceCount: Int,
    val uniqueNonSpaceCount: Int,
    val hiraganaCount: Int,
    val katakanaCount: Int,
    val cjkCount: Int,
    val strokeNoiseCount: Int,
    val hangulSyllableCount: Int,
    val hangulJamoCount: Int,
    val latinCount: Int,
    val latinVowelCount: Int,
    val digitCount: Int,
    val normalPunctCount: Int,
    val weirdSymbolCount: Int,
    val replacementOrControlCount: Int
) {
    val kanaCount: Int get() = hiraganaCount + katakanaCount
    val alphaNumericCount: Int
        get() = kanaCount + cjkCount + hangulSyllableCount + hangulJamoCount + latinCount + digitCount
    val hasOnlyStrokeNoiseCjkOrKana: Boolean
        get() = (cjkCount + kanaCount) > 0 &&
            hangulSyllableCount == 0 &&
            latinCount == 0 &&
            strokeNoiseCount == (cjkCount + kanaCount)
}

private fun analyzeTextProfile(trimmed: String): TextCharProfile {
    var nonSpace = 0
    val uniqueChars = HashSet<Int>()
    var hiragana = 0
    var katakana = 0
    var cjk = 0
    var strokeNoise = 0
    var hangulSyllable = 0
    var hangulJamo = 0
    var latin = 0
    var latinVowel = 0
    var digit = 0
    var normalPunct = 0
    var weirdSymbol = 0
    var replacementOrControl = 0

    var i = 0
    while (i < trimmed.length) {
        val cp = trimmed.codePointAt(i)
        val charCount = Character.charCount(cp)
        i += charCount
        if (Character.isWhitespace(cp)) continue
        nonSpace++
        uniqueChars.add(cp)

        when {
            cp == 0xFFFD || Character.isISOControl(cp) -> replacementOrControl++
            cp in 0x3040..0x309F -> hiragana++
            cp in 0x30A0..0x30FF || cp in 0xFF66..0xFF9F -> {
                if (cp == 0x30FC) {
                    normalPunct++
                } else {
                    katakana++
                    if (charCount == 1 && cp.toChar() in STROKE_NOISE_CHARS) strokeNoise++
                }
            }
            cp in 0x4E00..0x9FFF || cp in 0x3400..0x4DBF || cp in 0xF900..0xFAFF -> {
                cjk++
                if (charCount == 1 && cp.toChar() in STROKE_NOISE_CHARS) strokeNoise++
            }
            cp in 0xAC00..0xD7A3 -> hangulSyllable++
            cp in 0x1100..0x11FF || cp in 0x3130..0x318F || cp in 0xA960..0xA97F || cp in 0xD7B0..0xD7FF -> {
                hangulJamo++
            }
            (cp in 'A'.code..'Z'.code) || (cp in 'a'.code..'z'.code) || (cp in 0x00C0..0x024F) -> {
                latin++
                if (charCount == 1 && cp.toChar() in ASCII_VOWELS) latinVowel++
            }
            (cp in '0'.code..'9'.code) || (cp in 0xFF10..0xFF19) -> digit++
            charCount == 1 && cp.toChar() in NORMAL_PUNCT_CHARS -> normalPunct++
            else -> weirdSymbol++
        }
    }

    return TextCharProfile(
        nonSpaceCount = nonSpace,
        uniqueNonSpaceCount = uniqueChars.size,
        hiraganaCount = hiragana,
        katakanaCount = katakana,
        cjkCount = cjk,
        strokeNoiseCount = strokeNoise,
        hangulSyllableCount = hangulSyllable,
        hangulJamoCount = hangulJamo,
        latinCount = latin,
        latinVowelCount = latinVowel,
        digitCount = digit,
        normalPunctCount = normalPunct,
        weirdSymbolCount = weirdSymbol,
        replacementOrControlCount = replacementOrControl
    )
}

private fun isPureDigitsOrPunct(p: TextCharProfile): Boolean {
    if (p.nonSpaceCount == 0) return false
    val scriptChars = p.kanaCount + p.cjkCount + p.hangulSyllableCount + p.hangulJamoCount + p.latinCount
    return scriptChars == 0 && p.weirdSymbolCount == 0 && p.replacementOrControlCount == 0
}

private fun isExcessiveRepetition(p: TextCharProfile): Boolean {
    if (p.alphaNumericCount < 4) return false
    val ratio = p.uniqueNonSpaceCount.toFloat() / p.nonSpaceCount.toFloat()
    return (p.uniqueNonSpaceCount <= 1 && p.nonSpaceCount >= 3) ||
        (p.nonSpaceCount >= 5 && ratio <= 0.25f)
}

private fun isGarbledLatin(p: TextCharProfile): Boolean {
    if (p.latinCount == 0) return false
    if (p.weirdSymbolCount > 0 && (p.weirdSymbolCount.toFloat() / p.nonSpaceCount) >= 0.20f) return true
    if (p.digitCount > 0 && p.latinCount > 0 && p.nonSpaceCount <= 6 && p.latinVowelCount == 0) return true
    if (p.latinCount >= 5 && p.latinVowelCount == 0) return true
    return false
}

/**
 * 尺度无关的文本质量评分器（返回 `[0.0f, 1.0f]`）：
 * - 严禁比较不同模型的原始 logits；
 * - 严禁硬编码“竖排=日语 / 横排=韩语”；
 * - 对纯英文、纯数字、纯标点在 `JP_ZH_EN` 与 `KO_EN` 间完全中性等价，绝不因英文单独触发切模型。
 */
internal fun scoreCandidateText(text: String, family: OcrModelFamily): Float {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return 0f
    val p = analyzeTextProfile(trimmed)
    if (p.nonSpaceCount == 0) return 0f

    // 1. 纯数字 / 纯标点：全模型严格中性
    if (isPureDigitsOrPunct(p)) {
        return if (p.digitCount > 0) 0.28f else 0.12f
    }

    // 2. 纯拉丁/英文（无假名、无汉字、无韩文）：在所有模型家族上严格同分中性
    val hasCjkOrKana = p.kanaCount > 0 || p.cjkCount > 0
    val hasHangul = p.hangulSyllableCount > 0 || p.hangulJamoCount > 0
    if (p.latinCount > 0 && !hasCjkOrKana && !hasHangul) {
        var score = when {
            p.latinCount >= 4 -> 0.72f
            p.latinCount >= 2 -> 0.65f
            else -> 0.42f
        }
        if (p.latinCount >= 3 && p.latinVowelCount == 0) {
            score -= if (p.latinCount >= 5) 0.36f else 0.14f
        }
        if (p.digitCount > 0 && p.latinVowelCount == 0) score -= 0.22f
        score -= (p.weirdSymbolCount.toFloat() / p.nonSpaceCount) * 0.65f
        if (p.replacementOrControlCount > 0) score -= 0.50f
        if (isExcessiveRepetition(p)) score -= 0.30f
        return score.coerceIn(0f, 1f)
    }

    // 3. 含非拉丁文字，按所属模型家族的母语脚本自然度评分
    var score = when (family) {
        OcrModelFamily.JP_ZH_EN -> when {
            hasHangul -> 0.10f
            p.hasOnlyStrokeNoiseCjkOrKana -> if (p.nonSpaceCount == 1) 0.20f else 0.18f
            p.kanaCount > 0 -> {
                val lenBonus = when {
                    p.kanaCount + p.cjkCount >= 4 -> 0.12f
                    p.kanaCount + p.cjkCount >= 2 -> 0.08f
                    else -> 0.0f
                }
                0.82f + lenBonus
            }
            p.cjkCount > 0 -> {
                val nonNoiseCjk = p.cjkCount - p.strokeNoiseCount
                when {
                    nonNoiseCjk >= 3 -> 0.88f
                    nonNoiseCjk >= 2 -> 0.82f
                    nonNoiseCjk == 1 && p.cjkCount >= 2 -> 0.68f
                    nonNoiseCjk == 1 -> 0.56f
                    else -> 0.18f
                }
            }
            else -> 0.12f
        }

        OcrModelFamily.KO_EN -> when {
            hasCjkOrKana -> 0.10f
            p.hangulSyllableCount > 0 -> {
                val jamoRatio = p.hangulJamoCount.toFloat() / (p.hangulSyllableCount + p.hangulJamoCount).toFloat()
                val base = when {
                    p.hangulSyllableCount >= 4 -> 0.94f
                    p.hangulSyllableCount >= 2 -> 0.88f
                    else -> 0.52f
                }
                base - jamoRatio * 0.55f
            }
            p.hangulJamoCount > 0 -> 0.16f
            else -> 0.12f
        }

        OcrModelFamily.MLKIT_BASE -> when {
            p.kanaCount > 0 || p.hangulSyllableCount > 0 -> 0.86f
            p.cjkCount > 0 && !p.hasOnlyStrokeNoiseCjkOrKana -> 0.82f
            p.hangulJamoCount > 0 -> 0.18f
            else -> 0.20f
        }
    }

    if (p.weirdSymbolCount > 0) {
        score -= (p.weirdSymbolCount.toFloat() / p.nonSpaceCount) * 0.70f
    }
    if (p.replacementOrControlCount > 0) {
        score -= 0.55f
    }
    if (isExcessiveRepetition(p)) {
        score -= 0.38f
    }
    if (p.latinCount > 0 && p.weirdSymbolCount > 0) {
        score -= 0.15f
    }

    return score.coerceIn(0f, 1f)
}

/**
 * 判断某行在给定模型家族下的识别结果是否“可疑”（如空串、乱码、异语种字形幻觉、孤立笔画/孤立字母噪声），
 * 供热路径退化探针与混合语种局部复识使用。
 * 纯数字与正常英文不标记为可疑，避免在干净单语页触发无意义复识。
 */
internal fun looksSuspiciousForFamily(text: String, family: OcrModelFamily): Boolean {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return true
    val p = analyzeTextProfile(trimmed)
    if (p.nonSpaceCount == 0) return true
    if (p.replacementOrControlCount > 0) return true

    // 纯数字或正常漫画标点（如 "12", "..."）不作为跨语种局部复识目标
    if (isPureDigitsOrPunct(p)) return false

    if (p.weirdSymbolCount > 0 && (p.weirdSymbolCount.toFloat() / p.nonSpaceCount) >= 0.25f) return true
    if (isExcessiveRepetition(p)) return true

    val hasCjkOrKana = p.kanaCount > 0 || p.cjkCount > 0
    val hasHangul = p.hangulSyllableCount > 0 || p.hangulJamoCount > 0

    when (family) {
        OcrModelFamily.JP_ZH_EN -> {
            if (hasHangul) return true
            if (p.hasOnlyStrokeNoiseCjkOrKana) return true
        }
        OcrModelFamily.KO_EN -> {
            if (hasCjkOrKana) return true
            if (p.hangulJamoCount > 0 && p.hangulJamoCount >= p.hangulSyllableCount) return true
        }
        OcrModelFamily.MLKIT_BASE -> {
            if (p.hangulJamoCount > 0 && p.hangulJamoCount >= p.hangulSyllableCount) return true
        }
    }

    if (p.latinCount > 0 && !hasCjkOrKana && !hasHangul) {
        return isGarbledLatin(p)
    }

    return scoreCandidateText(trimmed, family) < 0.45f
}

internal fun looksSuspiciousForLine(
    text: String,
    family: OcrModelFamily,
    bounds: PixelBox?
): Boolean {
    if (looksSuspiciousForFamily(text, family)) return true
    if (bounds == null || bounds.isEmpty) return false
    val trimmed = text.trim()
    val p = analyzeTextProfile(trimmed)
    // 跨语种模型（如 KO_EN 读日/中文句）常会吞掉所有异语种字符，只残留末尾单个 "!" / "?" 标点；
    // 若检测框纵横比明显可容纳多字符，却仅输出 1~2 个纯标点（无数字），判定为可疑跨语种截断。
    if (isPureDigitsOrPunct(p) && p.digitCount == 0 && p.normalPunctCount > 0 && p.nonSpaceCount <= 2) {
        val shortSide = minOf(bounds.width, bounds.height).coerceAtLeast(1)
        val longSide = maxOf(bounds.width, bounds.height)
        val aspect = longSide.toFloat() / shortSide.toFloat()
        if ((p.nonSpaceCount == 1 && aspect >= 1.8f) || (p.nonSpaceCount == 2 && aspect >= 2.8f)) {
            return true
        }
    }
    return false
}

private fun hasNativeScriptHit(text: String, family: OcrModelFamily): Boolean {
    val trimmed = text.trim()
    if (trimmed.isEmpty() || looksSuspiciousForFamily(trimmed, family)) return false
    val p = analyzeTextProfile(trimmed)
    return when (family) {
        OcrModelFamily.JP_ZH_EN -> p.kanaCount > 0 || (p.cjkCount > 0 && !p.hasOnlyStrokeNoiseCjkOrKana)
        OcrModelFamily.KO_EN -> p.hangulSyllableCount >= 2 ||
            (p.hangulSyllableCount == 1 && p.normalPunctCount > 0 && p.hangulJamoCount == 0)
        OcrModelFamily.MLKIT_BASE -> p.kanaCount > 0 || p.hangulSyllableCount > 0 ||
            (p.cjkCount > 0 && !p.hasOnlyStrokeNoiseCjkOrKana) || p.latinCount >= 2
    }
}

/**
 * B3 自动语种路由与混合语种局部复识引擎：
 * - 手动模式严格锁定用户所选文字体系，绝不自动切换；
 * - 停用 B2 时严禁偷偷调用任何 B2 检测/识别接口；
 * - Lite/Standard/Full 仅调用本地实际可用模型，不崩溃；
 * - Full 双模型就绪时支持共享检测器单次检测、冷启动少量抽样并复用结果、热路径零次副模型调用、
 *   高置信错误模型锁死当页即时逃逸与同页跨语种切换、以及混合语种逐行局部复识（保留精确几何框与字形遮罩）；
 * - 所有写入 `sessionMemory` 的路径均先调用 `checkOcrFrame(isStillValid)` 防止过期帧污染状态。
 */
class B3AutoOcrRouter(
    private val driver: B3ModelDriver,
    val sessionMemory: B3SessionMemory = B3SessionMemory()
) {
    suspend fun routeFrame(
        image: ArgbImage,
        meta: FrameCaptureMetadata,
        choice: SourceScriptChoice,
        targetLang: LangCode,
        config: B3RouterConfig = B3RouterConfig(),
        isStillValid: () -> Boolean = { true }
    ): B3RouteResult {
        checkOcrFrame(isStillValid)

        if (choice != SourceScriptChoice.AUTO) {
            return routeManualFrame(image, meta, choice, targetLang, config, isStillValid)
        }

        if (!driver.isB2Enabled()) {
            return routeBaseFallbackFrame(
                image = image,
                meta = meta,
                choice = choice,
                targetLang = targetLang,
                config = config,
                fallbackReason = B2FallbackReason.DISABLED_BY_USER,
                isStillValid = isStillValid
            )
        }

        val b2Families = driver.availableFamilies()
            .filterTo(LinkedHashSet()) { it == OcrModelFamily.JP_ZH_EN || it == OcrModelFamily.KO_EN }

        if (b2Families.isEmpty()) {
            return routeBaseFallbackFrame(
                image = image,
                meta = meta,
                choice = choice,
                targetLang = targetLang,
                config = config,
                fallbackReason = B2FallbackReason.MODEL_NOT_READY,
                isStillValid = isStillValid
            )
        }

        val bounds = ReaderViewport.autoBounds(image, meta)
            ?: return emptyB2Result(choice, b2Families.first(), sharedDetectorUsed = false)
        val autoMeta = if (bounds == meta.contentBoundsInFrame) meta else meta.copy(contentBoundsInFrame = bounds)
        // Samples, probes and remaining lines share a single retry cap, even when
        // a page switch dispatches another model. Never carry the budget across frames.
        val retries = ComicRetryFrame(bounds).apply { allowSmallPrint = !config.lowMemoryMode }
        return withContext(retries) {
            if (b2Families.size == 1) {
                routeSingleB2Family(image, autoMeta, choice, b2Families.single(), targetLang, config, isStillValid, retries)
            } else {
                routeDualB2Auto(image, autoMeta, choice, targetLang, config, isStillValid, retries)
            }
        }
    }

    private suspend fun routeManualFrame(
        image: ArgbImage,
        meta: FrameCaptureMetadata,
        choice: SourceScriptChoice,
        targetLang: LangCode,
        config: B3RouterConfig,
        isStillValid: () -> Boolean
    ): B3RouteResult {
        val manualScript = choice.toManualOcrScript() ?: OcrScript.JAPANESE
        val manualSessionHint = choiceToDominantHint(choice)

        val requiredFamily = when (manualScript) {
            OcrScript.LATIN -> OcrModelFamily.MLKIT_BASE
            OcrScript.KOREAN -> OcrModelFamily.KO_EN
            OcrScript.JAPANESE, OcrScript.CHINESE -> OcrModelFamily.JP_ZH_EN
        }

        val canUseB2 = driver.isB2Enabled() &&
            requiredFamily != OcrModelFamily.MLKIT_BASE &&
            requiredFamily in driver.availableFamilies()

        if (!canUseB2) {
            val reason = when {
                !driver.isB2Enabled() -> B2FallbackReason.DISABLED_BY_USER
                manualScript == OcrScript.LATIN -> B2FallbackReason.LATIN_SCRIPT
                else -> B2FallbackReason.MODEL_NOT_READY
            }
            val regions = driver.recognizeWithBaseFallback(image, meta, manualScript, isStillValid)
            checkOcrFrame(isStillValid)
            val (dominant, assessments) = B3LanguageClassifier.classifyPage(
                regions.map { it.mergedSourceText },
                targetLang,
                config.smartSkipTargetEnabled,
                manualSessionHint
            )
            checkOcrFrame(isStillValid)
            val isMixed = computeIsMixedPage(dominant, assessments, adoptedSecondaryLines = 0)
            val summary = B3PageRouteSummary(
                choice,
                OcrModelFamily.MLKIT_BASE,
                dominant,
                isMixed,
                0,
                0,
                false,
                false,
                buildStatusText(choice, dominant, isMixed)
            )
            val stats = OcrFrameStats(
                rawBlockCount = regions.size,
                rawLineCount = regions.sumOf { it.sourceLineBoxesInFrame.size.coerceAtLeast(1) },
                backendName = "mlkit",
                telemetry = B2FrameTelemetry(backendName = "mlkit", fallbackReason = reason)
            )
            return B3RouteResult(regions, mapAssessments(regions, assessments), summary, stats)
        }

        val bounds = meta.contentBoundsInFrame.intersect(PixelBox(0, 0, image.width, image.height))
        if (bounds == null) {
            return emptyB2Result(choice, requiredFamily, sharedDetectorUsed = false)
        }
        val detection = driver.detect(image, bounds, requiredFamily, isStillValid)
        checkOcrFrame(isStillValid)
        val lines = clipDetectedLines(detection.lines, bounds)
        val recOut = if (lines.isEmpty()) {
            B3RecognitionOutput(emptyList())
        } else {
            driver.recognizeLines(image, lines, requiredFamily, isStillValid).also {
                checkOcrFrame(isStillValid)
                check(it.texts.size == lines.size) { "B3 OCR batch length mismatch" }
            }
        }
        val regions = buildRegions(image, meta, lines, recOut.texts, manualScript, detection.hints, isStillValid)
        val (dominant, assessments) = B3LanguageClassifier.classifyPage(
            regions.map { it.mergedSourceText },
            targetLang,
            config.smartSkipTargetEnabled,
            manualSessionHint
        )
        checkOcrFrame(isStillValid)
        val isMixed = computeIsMixedPage(dominant, assessments, adoptedSecondaryLines = 0)
        val summary = B3PageRouteSummary(
            choice,
            requiredFamily,
            dominant,
            isMixed,
            0,
            0,
            detection.sharedDetector,
            false,
            buildStatusText(choice, dominant, isMixed)
        )
        val stats = buildComicFrameStats(
            rawBlockCount = detection.hints.lines.size.coerceAtLeast(lines.size),
            rawLineCount = recOut.texts.size,
            detectorMs = detection.detectorMs,
            recognizerMs = recOut.recognizerMs,
            bucketCount = recOut.bucketCount,
            paddingSavingsPercent = recOut.paddingSavingsPercent,
            edgeReOcrCount = recOut.edgeReOcrCount,
            recognition = recOut.recognition,
            thermalLabel = detection.thermalLabel
        )
        return B3RouteResult(regions, mapAssessments(regions, assessments), summary, stats)
    }

    private suspend fun routeBaseFallbackFrame(
        image: ArgbImage,
        meta: FrameCaptureMetadata,
        choice: SourceScriptChoice,
        targetLang: LangCode,
        config: B3RouterConfig,
        fallbackReason: B2FallbackReason,
        isStillValid: () -> Boolean
    ): B3RouteResult {
        val prior = sessionMemory.snapshot()
        val fallbackScript = when (prior.dominantLanguage) {
            DetectedRegionLanguage.KO -> OcrScript.KOREAN
            DetectedRegionLanguage.ZH -> OcrScript.CHINESE
            DetectedRegionLanguage.EN -> OcrScript.LATIN
            else -> OcrScript.JAPANESE
        }
        val regions = driver.recognizeWithBaseFallback(image, meta, fallbackScript, isStillValid)
        checkOcrFrame(isStillValid)
        val (dominant, assessments) = B3LanguageClassifier.classifyPage(
            regions.map { it.mergedSourceText },
            targetLang,
            config.smartSkipTargetEnabled,
            prior.dominantLanguage
        )
        checkOcrFrame(isStillValid)
        maybeUpdateSessionMemory(OcrModelFamily.MLKIT_BASE, dominant, assessments, isStillValid)

        val isMixed = computeIsMixedPage(dominant, assessments, adoptedSecondaryLines = 0)
        val summary = B3PageRouteSummary(
            choice,
            OcrModelFamily.MLKIT_BASE,
            dominant,
            isMixed,
            0,
            0,
            false,
            false,
            buildStatusText(choice, dominant, isMixed)
        )
        val stats = OcrFrameStats(
            rawBlockCount = regions.size,
            rawLineCount = regions.sumOf { it.sourceLineBoxesInFrame.size.coerceAtLeast(1) },
            backendName = "mlkit",
            telemetry = B2FrameTelemetry(backendName = "mlkit", fallbackReason = fallbackReason)
        )
        return B3RouteResult(regions, mapAssessments(regions, assessments), summary, stats)
    }

    private suspend fun routeSingleB2Family(
        image: ArgbImage,
        meta: FrameCaptureMetadata,
        choice: SourceScriptChoice,
        family: OcrModelFamily,
        targetLang: LangCode,
        config: B3RouterConfig,
        isStillValid: () -> Boolean,
        retries: ComicRetryFrame
    ): B3RouteResult {
        val prior = sessionMemory.snapshot()
        val bounds = meta.contentBoundsInFrame.intersect(PixelBox(0, 0, image.width, image.height))
            ?: return emptyB2Result(choice, family, sharedDetectorUsed = false)

        val detection = driver.detect(image, bounds, family, isStillValid)
        checkOcrFrame(isStillValid)
        val lines = ComicLineFilter.joinColumns(clipDetectedLines(detection.lines, bounds), retries)
        if (lines.isEmpty()) {
            return emptyB2Result(choice, family, sharedDetectorUsed = detection.sharedDetector, detection = detection)
        }

        retries.neighbors = lines.map { it.bounds }
        val preview = PrimaryPreview()
        val recOut = recognizePrimary(image, meta, lines, family, detection.hints, targetLang,
            config, prior.dominantLanguage, isStillValid, retries, preview)
        checkOcrFrame(isStillValid)
        check(recOut.texts.size == lines.size) { "B3 OCR batch length mismatch" }

        val telemetry = RecognitionTelemetryAccumulator().apply { add(recOut) }
        val allLines = lines.toMutableList()
        val allTexts = recOut.texts.toMutableList()
        if (retries.smallPrint.isNotEmpty() && family == OcrModelFamily.JP_ZH_EN) preview.tryOnce(allTexts)
        readSmallPrint(image, family, retries, allLines, allTexts, telemetry, isStillValid)
        val regions = buildRegions(image, meta, allLines, allTexts, family.primaryOcrScript(), detection.hints, isStillValid)
        val (dominant, assessments, votes) = B3LanguageClassifier.assessPage(
            regions.map { it.mergedSourceText },
            targetLang,
            config.smartSkipTargetEnabled,
            prior.dominantLanguage,
            topBarRegionIndices(regions, topBarLineBoxes(lines, bounds))
        )
        checkOcrFrame(isStillValid)
        maybeUpdateSessionMemory(family, dominant, votes, isStillValid)

        val isMixed = computeIsMixedPage(dominant, votes, adoptedSecondaryLines = 0)
        val summary = B3PageRouteSummary(
            choice,
            family,
            dominant,
            isMixed,
            0,
            0,
            detection.sharedDetector,
            false,
            buildStatusText(choice, dominant, isMixed)
        )
        val stats = buildComicFrameStats(
            rawBlockCount = detection.hints.lines.size.coerceAtLeast(allLines.size),
            rawLineCount = allTexts.size,
            detectorMs = detection.detectorMs,
            recognizerMs = telemetry.recognizerMs,
            bucketCount = telemetry.bucketCount,
            paddingSavingsPercent = telemetry.averagePaddingSavings(),
            edgeReOcrCount = telemetry.edgeReOcrCount,
            recognition = telemetry.recognition,
            thermalLabel = detection.thermalLabel
        )
        return B3RouteResult(regions, mapAssessments(regions, assessments), summary, stats)
    }

    private suspend fun routeDualB2Auto(
        image: ArgbImage,
        meta: FrameCaptureMetadata,
        choice: SourceScriptChoice,
        targetLang: LangCode,
        config: B3RouterConfig,
        isStillValid: () -> Boolean,
        retries: ComicRetryFrame
    ): B3RouteResult {
        val prior = sessionMemory.snapshot()
        val hotPrimary = prior.primaryFamily?.takeIf {
            (it == OcrModelFamily.JP_ZH_EN || it == OcrModelFamily.KO_EN) && prior.hasActivePrior
        }
        val bounds = meta.contentBoundsInFrame.intersect(PixelBox(0, 0, image.width, image.height))
            ?: return emptyB2Result(choice, hotPrimary ?: OcrModelFamily.JP_ZH_EN, sharedDetectorUsed = false)

        val initialDetectFamily = hotPrimary ?: OcrModelFamily.JP_ZH_EN
        val otherDetectFamily = oppositeB2Family(initialDetectFamily)
        val canShareDetector = driver.sharesDetector(initialDetectFamily, otherDetectFamily)

        var detection = driver.detect(image, bounds, initialDetectFamily, isStillValid)
        checkOcrFrame(isStillValid)
        var lines = ComicLineFilter.joinColumns(clipDetectedLines(detection.lines, bounds), retries)
        var totalDetectorMs = detection.detectorMs
        val sharedDetectorUsed = detection.sharedDetector || canShareDetector

        if (lines.isEmpty() && !canShareDetector) {
            val altDetection = driver.detect(image, bounds, otherDetectFamily, isStillValid)
            checkOcrFrame(isStillValid)
            totalDetectorMs += altDetection.detectorMs
            val altLines = ComicLineFilter.joinColumns(clipDetectedLines(altDetection.lines, bounds), retries)
            if (altLines.isNotEmpty()) {
                detection = altDetection
                lines = altLines
            }
        }

        if (lines.isEmpty()) {
            return emptyB2Result(choice, initialDetectFamily, sharedDetectorUsed, detection, totalDetectorMs)
        }

        retries.neighbors = lines.map { it.bounds }
        val telemetryAcc = RecognitionTelemetryAccumulator()
        var primaryFamily: OcrModelFamily
        var sampledLineCount = 0
        var secondaryReOcrCount = 0
        val adoptedSecondary = mutableSetOf<PixelBox>()
        var switchedThisPage = false
        var finalTexts: MutableList<String>

        // Refine before selecting cold samples so even a small prepared fragment
        // stays eligible. Supplemental crops have no matching JP detector index.
        val koreanLines = if (hotPrimary == null && canShareDetector &&
            !config.lowMemoryMode && detection.thermalLabel == "NORMAL") {
            GlowLettering.refine(image, bounds, lines, isStillValid)
        } else lines
        val topBar = topBarLineBoxes(koreanLines, bounds)
        val routingIndices = lines.indices.filter { lines[it].bounds !in topBar }

        if (hotPrimary == null) {
            // 冷启动：双模型抽样少量清晰且多样的文本行，绝不重复识别已抽样行
            // Original indices remain stable. A supplemental Korean crop is appended
            // and scored against an empty JP result, never against a different line.
            // Prepared joined fragments require a retry to become readable. Include
            // them in the same fixed-size sample before weaker fragments spend the cap.
            val diverse = selectDiverseSampleIndices(lines, routingIndices, config.sampleLineCount)
            val joined = routingIndices.filter { koreanLines[it].joinedFragments }
            val sampleIndices = if (joined.isEmpty()) diverse else (joined + diverse).distinct().take(diverse.size).sorted()
            sampledLineCount = sampleIndices.size
            val sampledLines = sampleIndices.map { lines[it] }

            val outJp = driver.recognizeLines(image, sampledLines, OcrModelFamily.JP_ZH_EN, isStillValid)
            checkOcrFrame(isStillValid)
            check(outJp.texts.size == sampledLines.size) { "B3 JP_ZH_EN sample length mismatch" }
            telemetryAcc.add(outJp)

            if (koreanLines.size != lines.size) retries.neighbors = koreanLines.map { it.bounds }
            val extraIndices = (lines.size until koreanLines.size).toList()
            val koIndices = sampleIndices + extraIndices
            val koSample = koIndices.map { koreanLines[it] }
            val outKo = driver.recognizeLines(image, koSample, OcrModelFamily.KO_EN, isStillValid)
            checkOcrFrame(isStillValid)
            check(outKo.texts.size == koIndices.size) { "B3 KO_EN sample length mismatch" }
            telemetryAcc.add(outKo)

            val extraHits = outKo.texts.drop(sampleIndices.size).filter { it.isNotBlank() }
            primaryFamily = chooseColdStartPrimary(outJp.texts + List(extraHits.size) { "" },
                outKo.texts.take(sampleIndices.size) + extraHits)
            val secondaryFamily = oppositeB2Family(primaryFamily)

            if (primaryFamily == OcrModelFamily.KO_EN) lines = koreanLines
            if (!canShareDetector && primaryFamily != initialDetectFamily) {
                val redetect = driver.detect(image, bounds, primaryFamily, isStillValid)
                checkOcrFrame(isStillValid)
                totalDetectorMs += redetect.detectorMs
                val redetectedLines = ComicLineFilter.joinColumns(clipDetectedLines(redetect.lines, bounds), retries)
                if (redetectedLines.isNotEmpty()) {
                    detection = redetect
                    lines = redetectedLines
                    retries.neighbors = lines.map { it.bounds }
                    val fullOut = driver.recognizeLines(image, lines, primaryFamily, isStillValid)
                    checkOcrFrame(isStillValid)
                    check(fullOut.texts.size == lines.size) { "B3 full recognition length mismatch" }
                    telemetryAcc.add(fullOut)
                    finalTexts = fullOut.texts.toMutableList()
                } else {
                    finalTexts = MutableList(lines.size) { "" }
                }
            } else {
                val primarySampleTexts = if (primaryFamily == OcrModelFamily.JP_ZH_EN) outJp.texts else outKo.texts
                val secondarySampleTexts = if (primaryFamily == OcrModelFamily.JP_ZH_EN) outKo.texts else outJp.texts
                finalTexts = MutableList(lines.size) { "" }
                val sampledSecondaryMap = HashMap<Int, String>(sampleIndices.size)
                sampleIndices.forEachIndexed { pos, lineIdx ->
                    finalTexts[lineIdx] = primarySampleTexts[pos]
                    sampledSecondaryMap[lineIdx] = secondarySampleTexts[pos]
                }

                val sampleSet = sampleIndices.toHashSet()
                if (primaryFamily == OcrModelFamily.KO_EN) {
                    extraIndices.forEachIndexed { pos, lineIdx ->
                        finalTexts[lineIdx] = outKo.texts[sampleIndices.size + pos]
                        sampleSet.add(lineIdx)
                    }
                }
                val remainingIndices = lines.indices.filter { it !in sampleSet }
                if (remainingIndices.isNotEmpty()) {
                    val remOut = driver.recognizeLines(
                        image,
                        remainingIndices.map { lines[it] },
                        primaryFamily,
                        isStillValid
                    )
                    checkOcrFrame(isStillValid)
                    check(remOut.texts.size == remainingIndices.size) { "B3 remaining batch length mismatch" }
                    telemetryAcc.add(remOut)
                    remainingIndices.forEachIndexed { pos, lineIdx ->
                        finalTexts[lineIdx] = remOut.texts[pos]
                    }
                }

                // 混合语种局部采纳与补识（低内存或关闭混合语种时跳过）
                if (config.mixedScriptEnabled && !config.lowMemoryMode) {
                    val maxBudget = config.maxSecondaryReOcrLines.coerceAtLeast(0)
                    for (lineIdx in sampleIndices) {
                        if (secondaryReOcrCount >= maxBudget) break
                        val secText = sampledSecondaryMap[lineIdx].orEmpty()
                        if ((looksSuspiciousForLine(finalTexts[lineIdx], primaryFamily, lines[lineIdx].bounds) ||
                                scoreCandidateText(finalTexts[lineIdx], primaryFamily) < 0.35f) &&
                            shouldAdoptSecondaryLine(finalTexts[lineIdx], secText, primaryFamily, secondaryFamily)
                        ) {
                            finalTexts[lineIdx] = secText
                            secondaryReOcrCount++
                            adoptedSecondary += lines[lineIdx].bounds
                        }
                    }

                    val remainingBudget = (maxBudget - secondaryReOcrCount).coerceAtLeast(0)
                    if (remainingBudget > 0) {
                        val suspiciousRemaining = remainingIndices
                            .filter { looksSuspiciousForLine(finalTexts[it], primaryFamily, lines[it].bounds) }
                            .sortedBy { lines[it].bounds in topBar }
                            .take(remainingBudget)
                        if (suspiciousRemaining.isNotEmpty()) {
                            val secOut = driver.recognizeLines(
                                image,
                                suspiciousRemaining.map { lines[it] },
                                secondaryFamily,
                                isStillValid
                            )
                            checkOcrFrame(isStillValid)
                            check(secOut.texts.size == suspiciousRemaining.size) { "B3 secondary batch length mismatch" }
                            telemetryAcc.add(secOut)
                            secondaryReOcrCount += suspiciousRemaining.size
                            suspiciousRemaining.forEachIndexed { pos, lineIdx ->
                                val secText = secOut.texts[pos]
                                if (shouldAdoptSecondaryLine(finalTexts[lineIdx], secText, primaryFamily, secondaryFamily)) {
                                    finalTexts[lineIdx] = secText
                                    adoptedSecondary += lines[lineIdx].bounds
                                }
                            }
                        }
                    }
                }
            }
        } else {
            // 热路径：优先仅跑主模型，干净同语种连续页零次调用副模型
            primaryFamily = hotPrimary
            var secondaryFamily = oppositeB2Family(primaryFamily)

            val preview = PrimaryPreview()
            val priOut = recognizePrimary(image, meta, lines, primaryFamily, detection.hints,
                targetLang, config, prior.dominantLanguage, isStillValid, retries, preview)
            checkOcrFrame(isStillValid)
            check(priOut.texts.size == lines.size) { "B3 primary batch length mismatch" }
            telemetryAcc.add(priOut)
            finalTexts = priOut.texts.toMutableList()

            val primaryScores = routingIndices.map { scoreCandidateText(finalTexts[it], primaryFamily) }
            val avgPrimaryScore = primaryScores.average().toFloat()
            // Local recovery can still read controls, after actual dialogue. They
            // cannot trigger or suppress a page switch, or veto one after probing.
            val suspiciousIndices = finalTexts.indices.filter {
                looksSuspiciousForLine(finalTexts[it], primaryFamily, lines[it].bounds)
            }.sortedBy { lines[it].bounds in topBar }
            val suspiciousBody = suspiciousIndices.count { lines[it].bounds !in topBar }
            val suspiciousRatio = suspiciousBody.toFloat() / routingIndices.size
            val nativeHits = routingIndices.count { hasNativeScriptHit(finalTexts[it], primaryFamily) }

            val needsSanityProbe = avgPrimaryScore < SANITY_PROBE_MIN_AVG_SCORE ||
                (suspiciousBody >= 2 && suspiciousRatio >= SANITY_PROBE_SUSPICIOUS_RATIO) ||
                (routingIndices.size == 1 && suspiciousBody > 0) ||
                nativeHits == 0

            if (needsSanityProbe) {
                val probeLines = if (canShareDetector && secondaryFamily == OcrModelFamily.KO_EN &&
                    !config.lowMemoryMode && detection.thermalLabel == "NORMAL") {
                    GlowLettering.refine(image, bounds, lines, isStillValid)
                } else lines
                // A Korean probe may discover an additional, isolated line. Keep
                // the two-line ceiling and compare that line with an empty peer,
                // never with an unrelated JP line. Reuse it on a successful switch.
                if (probeLines.size != lines.size) retries.neighbors = probeLines.map { it.bounds }
                val extraIndex = lines.size.takeIf { probeLines.size > lines.size && nativeHits == 0 }
                // A JP detector's small corner fragment may now have a prepared
                // Korean crop. Reconsider it before spending the two probe slots.
                val probeCandidates = if (topBar.isEmpty() || probeLines === lines) routingIndices else {
                    val probeBar = topBarLineBoxes(probeLines, bounds)
                    lines.indices.filter { lines[it].bounds !in probeBar }
                }
                val probeLimit = if (extraIndex == null) SANITY_PROBE_LINE_LIMIT else SANITY_PROBE_LINE_LIMIT - 1
                val probeIndices = selectProbeLineIndices(
                    lines, probeCandidates, finalTexts, primaryFamily, probeLimit
                ) + listOfNotNull(extraIndex)
                sampledLineCount = probeIndices.size
                val probeOut = driver.recognizeLines(
                    image,
                    probeIndices.map { probeLines[it] },
                    secondaryFamily,
                    isStillValid
                )
                checkOcrFrame(isStillValid)
                check(probeOut.texts.size == probeIndices.size) { "B3 probe batch length mismatch" }
                telemetryAcc.add(probeOut)

                val shouldSwitch = shouldSwitchPrimaryAfterProbe(
                    lines = probeLines,
                    routingIndices = probeCandidates,
                    probeIndices = probeIndices,
                    primaryTexts = if (extraIndex == null) finalTexts else finalTexts + "",
                    secondaryProbeTexts = probeOut.texts,
                    primaryFamily = primaryFamily,
                    secondaryFamily = secondaryFamily
                )

                if (shouldSwitch) {
                    val oldPrimaryTexts = finalTexts.toList()
                    val oldPrimaryFamily = primaryFamily
                    primaryFamily = secondaryFamily
                    secondaryFamily = oldPrimaryFamily
                    switchedThisPage = true

                    if (!canShareDetector) {
                        val redetect = driver.detect(image, bounds, primaryFamily, isStillValid)
                        checkOcrFrame(isStillValid)
                        totalDetectorMs += redetect.detectorMs
                        val redetectedLines = ComicLineFilter.joinColumns(clipDetectedLines(redetect.lines, bounds), retries)
                        if (redetectedLines.isNotEmpty()) {
                            detection = redetect
                            lines = redetectedLines
                            retries.neighbors = lines.map { it.bounds }
                            val fullOut = driver.recognizeLines(image, lines, primaryFamily, isStillValid)
                            checkOcrFrame(isStillValid)
                            check(fullOut.texts.size == lines.size) { "B3 switched full batch length mismatch" }
                            telemetryAcc.add(fullOut)
                            finalTexts = fullOut.texts.toMutableList()
                        }
                    } else {
                        lines = probeLines
                        val switchedTexts = MutableList(lines.size) { "" }
                        probeIndices.forEachIndexed { pos, lineIdx ->
                            switchedTexts[lineIdx] = probeOut.texts[pos]
                        }
                        val probeSet = probeIndices.toHashSet()
                        val remainingIndices = lines.indices.filter { it !in probeSet }
                        if (remainingIndices.isNotEmpty()) {
                            val remOut = driver.recognizeLines(
                                image,
                                remainingIndices.map { lines[it] },
                                primaryFamily,
                                isStillValid
                            )
                            checkOcrFrame(isStillValid)
                            check(remOut.texts.size == remainingIndices.size) { "B3 switched remaining mismatch" }
                            telemetryAcc.add(remOut)
                            remainingIndices.forEachIndexed { pos, lineIdx ->
                                switchedTexts[lineIdx] = remOut.texts[pos]
                            }
                        }
                        // 免费复用已跑过的旧主模型结果挽救极少数原语种气泡
                        if (config.mixedScriptEnabled && !config.lowMemoryMode) {
                            val maxBudget = config.maxSecondaryReOcrLines.coerceAtLeast(0)
                            for (lineIdx in oldPrimaryTexts.indices.sortedBy { lines[it].bounds in topBar }) {
                                if (secondaryReOcrCount >= maxBudget) break
                                if ((looksSuspiciousForLine(switchedTexts[lineIdx], primaryFamily, lines[lineIdx].bounds) ||
                                        scoreCandidateText(switchedTexts[lineIdx], primaryFamily) < 0.35f) &&
                                    shouldAdoptSecondaryLine(
                                        switchedTexts[lineIdx],
                                        oldPrimaryTexts[lineIdx],
                                        primaryFamily,
                                        secondaryFamily
                                    )
                                ) {
                                    switchedTexts[lineIdx] = oldPrimaryTexts[lineIdx]
                                    secondaryReOcrCount++
                                    adoptedSecondary += lines[lineIdx].bounds
                                }
                            }
                        }
                        finalTexts = switchedTexts
                    }
                } else if (config.mixedScriptEnabled && !config.lowMemoryMode) {
                    val maxBudget = config.maxSecondaryReOcrLines.coerceAtLeast(0)
                    val probeSet = probeIndices.toHashSet()
                    probeIndices.forEachIndexed { pos, lineIdx ->
                        if (lineIdx in finalTexts.indices && secondaryReOcrCount < maxBudget) {
                            val secText = probeOut.texts[pos]
                            if ((looksSuspiciousForLine(finalTexts[lineIdx], primaryFamily, lines[lineIdx].bounds) ||
                                    scoreCandidateText(finalTexts[lineIdx], primaryFamily) < 0.35f) &&
                                shouldAdoptSecondaryLine(finalTexts[lineIdx], secText, primaryFamily, secondaryFamily)
                            ) {
                                finalTexts[lineIdx] = secText
                                secondaryReOcrCount++
                                adoptedSecondary += lines[lineIdx].bounds
                            }
                        }
                    }

                    val remainingBudget = (maxBudget - secondaryReOcrCount).coerceAtLeast(0)
                    val extraSuspicious = suspiciousIndices
                        .filter { it !in probeSet }
                        .take(remainingBudget)
                    if (extraSuspicious.isNotEmpty()) {
                        preview.tryOnce(finalTexts)
                        val secOut = driver.recognizeLines(
                            image,
                            extraSuspicious.map { lines[it] },
                            secondaryFamily,
                            isStillValid
                        )
                        checkOcrFrame(isStillValid)
                        check(secOut.texts.size == extraSuspicious.size) { "B3 extra secondary batch mismatch" }
                        telemetryAcc.add(secOut)
                        secondaryReOcrCount += extraSuspicious.size
                        extraSuspicious.forEachIndexed { pos, lineIdx ->
                            val secText = secOut.texts[pos]
                            if (shouldAdoptSecondaryLine(finalTexts[lineIdx], secText, primaryFamily, secondaryFamily)) {
                                finalTexts[lineIdx] = secText
                                adoptedSecondary += lines[lineIdx].bounds
                            }
                        }
                    }
                }
            } else if (config.mixedScriptEnabled && !config.lowMemoryMode && suspiciousIndices.isNotEmpty()) {
                val toReOcr = suspiciousIndices.take(config.maxSecondaryReOcrLines.coerceAtLeast(0))
                if (toReOcr.isNotEmpty()) {
                    preview.tryOnce(finalTexts)
                    val secOut = driver.recognizeLines(
                        image,
                        toReOcr.map { lines[it] },
                        secondaryFamily,
                        isStillValid
                    )
                    checkOcrFrame(isStillValid)
                    check(secOut.texts.size == toReOcr.size) { "B3 mixed re-OCR batch mismatch" }
                    telemetryAcc.add(secOut)
                    secondaryReOcrCount += toReOcr.size
                    toReOcr.forEachIndexed { pos, lineIdx ->
                        val secText = secOut.texts[pos]
                        if (shouldAdoptSecondaryLine(finalTexts[lineIdx], secText, primaryFamily, secondaryFamily)) {
                            finalTexts[lineIdx] = secText
                            adoptedSecondary += lines[lineIdx].bounds
                        }
                    }
                }
            }
            if (!switchedThisPage && retries.smallPrint.isNotEmpty() && primaryFamily == OcrModelFamily.JP_ZH_EN) {
                preview.tryOnce(finalTexts)
            }
        }

        if (retries.smallPrint.isNotEmpty() && primaryFamily == OcrModelFamily.JP_ZH_EN) {
            val expanded = lines.toMutableList()
            readSmallPrint(image, primaryFamily, retries, expanded, finalTexts, telemetryAcc, isStillValid)
            lines = expanded
        }
        val regions = buildRegions(
            image = image,
            meta = meta,
            lines = lines,
            readings = finalTexts,
            script = primaryFamily.primaryOcrScript(),
            hints = detection.hints,
            isStillValid = isStillValid
        )

        val classifierSessionHint = if (switchedThisPage) {
            DetectedRegionLanguage.UNKNOWN
        } else {
            prior.dominantLanguage
        }
        // A non-shared detector may have replaced all boxes on a model switch.
        val finalTopBar = if (lines === koreanLines) topBar else topBarLineBoxes(lines, bounds)
        val (dominant, assessments, votes) = B3LanguageClassifier.assessPage(
            regions.map { it.mergedSourceText },
            targetLang,
            config.smartSkipTargetEnabled,
            classifierSessionHint,
            topBarRegionIndices(regions, finalTopBar)
        )
        checkOcrFrame(isStillValid)

        // 严禁过期帧写入会话记忆
        maybeUpdateSessionMemory(primaryFamily, dominant, votes, isStillValid)

        val isMixed = computeIsMixedPage(dominant, votes, adoptedSecondary.count { it !in finalTopBar })
        val summary = B3PageRouteSummary(
            choice,
            primaryFamily,
            dominant,
            isMixed,
            sampledLineCount,
            secondaryReOcrCount,
            sharedDetectorUsed,
            switchedThisPage,
            buildStatusText(choice, dominant, isMixed)
        )
        val stats = buildComicFrameStats(
            rawBlockCount = detection.hints.lines.size.coerceAtLeast(lines.size),
            rawLineCount = finalTexts.size,
            detectorMs = totalDetectorMs,
            recognizerMs = telemetryAcc.recognizerMs,
            bucketCount = telemetryAcc.bucketCount,
            paddingSavingsPercent = telemetryAcc.averagePaddingSavings(),
            edgeReOcrCount = telemetryAcc.edgeReOcrCount,
            recognition = telemetryAcc.recognition,
            thermalLabel = detection.thermalLabel
        )
        return B3RouteResult(regions, mapAssessments(regions, assessments), summary, stats)
    }

    // Only append validated supplemental reads after the language decision.
    private suspend fun readSmallPrint(
        image: ArgbImage,
        family: OcrModelFamily,
        retries: ComicRetryFrame,
        lines: MutableList<DetectorLineHint>,
        texts: MutableList<String>,
        telemetry: RecognitionTelemetryAccumulator,
        isStillValid: () -> Boolean
    ) {
        val detail = retries.smallPrint
        if (detail.isEmpty() || family != OcrModelFamily.JP_ZH_EN) return
        checkOcrFrame(isStillValid)
        val out = driver.recognizeLines(image, detail, family, isStillValid)
        checkOcrFrame(isStillValid)
        check(out.texts.size == detail.size) { "B3 OCR detail batch length mismatch" }
        telemetry.add(out)
        for (i in detail.indices) if (out.texts[i].isNotBlank()) {
            lines += detail[i]
            texts += out.texts[i]
        }
    }

    /** A single page-local retry, invoked only before confirmed extra OCR work. A
     * language probe must finish first and a family switch invalidates this preview. */
    private class PrimaryPreview {
        var offer: (suspend (List<String>) -> Unit)? = null

        suspend fun tryOnce(texts: List<String>) {
            val action = offer ?: return
            offer = null
            action(texts)
        }
    }

    /** Only observe the primary pass. A cold language probe, re-read or supplemental crop
     * is never a separate outbound page. The callback cannot change recognition decisions. */
    private suspend fun recognizePrimary(
        image: ArgbImage, meta: FrameCaptureMetadata, lines: List<DetectorLineHint>,
        family: OcrModelFamily, hints: ComicDetectorHints, target: LangCode, config: B3RouterConfig,
        prior: DetectedRegionLanguage, isStillValid: () -> Boolean, frame: ComicRetryFrame,
        preview: PrimaryPreview
    ): B3RecognitionOutput {
        val listener = coroutineContext[EarlyOcrRead]
        if (listener == null || lines.size < 3 || config.lowMemoryMode) {
            return driver.recognizeLines(image, lines, family, isStillValid)
        }
        val readings = MutableList(lines.size) { "" }
        val nonBody = topBarLineBoxes(lines, meta.contentBoundsInFrame)
        val detail = frame.smallPrint.map { it.bounds }
        suspend fun propose(texts: List<String>, pending: List<PixelBox>, trusted: Set<PixelBox>? = null) {
            checkOcrFrame(isStillValid)
            val regions = buildRegions(image, meta, lines, texts, family.primaryOcrScript(), hints, isStillValid)
                .filter { region ->
                    if (!EarlyOcrRead.separated(region, pending) || !EarlyOcrRead.separated(region, detail)) {
                        return@filter false
                    }
                    val boxes = region.sourceLineBoxesInFrame
                    if (trusted != null) {
                        boxes.isNotEmpty() && boxes.all { it in trusted }
                    } else {
                        // A lone line overlapping another column can still join that column
                        // as later buckets change grouping. Wait for the complete primary pass.
                        val lone = boxes.singleOrNull()
                        lone == null || lines.none { it.bounds != lone && it.bounds.intersect(lone) != null }
                    }
                }
            if (regions.isEmpty()) return
            val (_, assessments, _) = B3LanguageClassifier.assessPage(
                regions.map { it.mergedSourceText }, target, config.smartSkipTargetEnabled,
                prior, topBarRegionIndices(regions, nonBody)
            )
            checkOcrFrame(isStillValid)
            if (listener.offer(regions, mapAssessments(regions, assessments), family)) frame.onBucket = null
        }
        frame.onBucket = bucket@{ hintsForBatch, script, delta ->
            if (delta.isEmpty() || hintsForBatch != lines || script != family.primaryOcrScript()) return@bucket
            checkOcrFrame(isStillValid)
            try {
                var changed = false
                for ((index, text) in delta) {
                    if (index !in lines.indices || lines[index].bounds in nonBody ||
                        looksSuspiciousForLine(text, family, lines[index].bounds) ||
                        !hasNativeScriptHit(text, family)) continue
                    readings[index] = text
                    changed = true
                }
                if (!changed) return@bucket
                propose(readings, lines.indices.filter { readings[it].isBlank() }.map { lines[it].bounds })
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // This optional shortcut must not quarantine a working model.
                frame.onBucket = null
            }
        }
        return try {
            val output = driver.recognizeLines(image, lines, family, isStillValid)
            if (frame.onBucket != null && readings.any { it.isNotBlank() }) {
                preview.offer = { texts ->
                    try {
                        // Full readings guide grouping only. Never promote an untrusted line,
                        // an ambiguous duplicate box or a line changed by secondary recognition.
                        val trusted = mutableSetOf<PixelBox>()
                        val excluded = mutableSetOf<PixelBox>()
                        for (i in lines.indices) {
                            val box = lines[i].bounds
                            if (readings[i].isNotBlank() && readings[i] == texts[i]) trusted += box
                            else excluded += box
                        }
                        trusted.removeAll(excluded)
                        if (trusted.isNotEmpty()) propose(texts, emptyList(), trusted)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Leave all processing to the final plan.
                    }
                }
            }
            output
        } finally {
            frame.onBucket = null
        }
    }

    private suspend fun buildRegions(
        image: ArgbImage,
        meta: FrameCaptureMetadata,
        lines: List<DetectorLineHint>,
        readings: List<String>,
        script: OcrScript,
        hints: ComicDetectorHints,
        isStillValid: () -> Boolean
    ): List<TextRegion> {
        checkOcrFrame(isStillValid)
        val resolved = GlowLettering.resolvedLines(lines, readings)
        val texts = ComicLineFilter.deduplicate(resolved, readings)
        val blocks = resolved.mapIndexedNotNull { id, line ->
            checkOcrFrame(isStillValid)
            val text = texts.getOrElse(id) { "" }.trim()
            if (text.isBlank()) return@mapIndexedNotNull null
            val info = OcrLineInfo(text, line.bounds, confidence = line.confidence)
            OcrBlockInfo(id, text, line.bounds, lines = listOf(info), confidence = line.confidence)
        }
        checkOcrFrame(isStillValid)
        val regions = TextBlockMerger.groupStructuredBlocks(
            blocks = blocks,
            frameId = meta.frameId,
            screenWidth = image.width,
            screenHeight = image.height,
            script = script,
            image = image,
            rawRecognizerLineCount = texts.size,
            detectorHints = hints.copy(lines = resolved)
        )
        checkOcrFrame(isStillValid)
        return regions
    }

    private suspend fun maybeUpdateSessionMemory(
        family: OcrModelFamily,
        dominant: DetectedRegionLanguage,
        assessments: List<RegionLanguageAssessment>,
        isStillValid: () -> Boolean
    ) {
        checkOcrFrame(isStillValid)
        if (assessments.isEmpty()) return
        if (dominant == DetectedRegionLanguage.UNKNOWN || dominant == DetectedRegionLanguage.EN) {
            return
        }

        val substantive = assessments.filter { it.language != DetectedRegionLanguage.UNKNOWN }
        if (substantive.isEmpty()) return

        when (dominant) {
            DetectedRegionLanguage.JA, DetectedRegionLanguage.ZH -> {
                if (family == OcrModelFamily.KO_EN) return
                val matching = substantive.filter {
                    it.language == DetectedRegionLanguage.JA || it.language == DetectedRegionLanguage.ZH
                }
                if (matching.isEmpty()) return
                val evidence = computeEvidence(matching, substantive.size)
                sessionMemory.recordValidPage(family, dominant, evidence)
            }
            DetectedRegionLanguage.KO -> {
                if (family == OcrModelFamily.JP_ZH_EN) return
                val matching = substantive.filter { it.language == DetectedRegionLanguage.KO }
                if (matching.isEmpty()) return
                val evidence = computeEvidence(matching, substantive.size)
                sessionMemory.recordValidPage(family, DetectedRegionLanguage.KO, evidence)
            }
            DetectedRegionLanguage.MIXED -> {
                val jpZh = substantive.filter {
                    it.language == DetectedRegionLanguage.JA || it.language == DetectedRegionLanguage.ZH
                }
                val ko = substantive.filter { it.language == DetectedRegionLanguage.KO }
                val totalCjkKo = jpZh.size + ko.size
                if (totalCjkKo == 0) return
                if (family == OcrModelFamily.JP_ZH_EN && jpZh.size > ko.size) {
                    val ratio = jpZh.size.toFloat() / totalCjkKo.toFloat()
                    if (ratio >= 0.60f) {
                        val jaCount = jpZh.count { it.language == DetectedRegionLanguage.JA }
                        val zhCount = jpZh.count { it.language == DetectedRegionLanguage.ZH }
                        val majorLang = if (jaCount >= zhCount) DetectedRegionLanguage.JA else DetectedRegionLanguage.ZH
                        sessionMemory.recordValidPage(family, majorLang, (ratio * 0.85f).coerceIn(0f, 1f))
                    }
                } else if (family == OcrModelFamily.KO_EN && ko.size > jpZh.size) {
                    val ratio = ko.size.toFloat() / totalCjkKo.toFloat()
                    if (ratio >= 0.60f) {
                        sessionMemory.recordValidPage(family, DetectedRegionLanguage.KO, (ratio * 0.85f).coerceIn(0f, 1f))
                    }
                }
            }
            DetectedRegionLanguage.EN, DetectedRegionLanguage.UNKNOWN -> Unit
        }
    }

    private fun computeEvidence(matching: List<RegionLanguageAssessment>, totalSubstantive: Int): Float {
        if (matching.isEmpty() || totalSubstantive <= 0) return 0f
        val avgConf = matching.map { it.confidence.coerceIn(0f, 1f) }.average().toFloat()
        val coverage = matching.size.toFloat() / totalSubstantive.toFloat()
        return (avgConf * (0.45f + 0.55f * coverage)).coerceIn(0f, 1f)
    }

    private fun chooseColdStartPrimary(jpTexts: List<String>, koTexts: List<String>): OcrModelFamily {
        var sumJp = 0f
        var sumKo = 0f
        var winsJp = 0
        var winsKo = 0
        var nativeJp = 0
        var nativeKo = 0

        for (i in jpTexts.indices) {
            val tJp = jpTexts[i]
            val tKo = koTexts[i]
            val sJp = scoreCandidateText(tJp, OcrModelFamily.JP_ZH_EN)
            val sKo = scoreCandidateText(tKo, OcrModelFamily.KO_EN)
            sumJp += sJp
            sumKo += sKo
            if (sJp >= sKo + 0.08f) winsJp++
            if (sKo >= sJp + 0.08f) winsKo++
            if (hasNativeScriptHit(tJp, OcrModelFamily.JP_ZH_EN)) nativeJp++
            if (hasNativeScriptHit(tKo, OcrModelFamily.KO_EN)) nativeKo++
        }

        val consistencyJp = if (winsJp >= 2) 0.12f * winsJp else 0f
        val consistencyKo = if (winsKo >= 2) 0.12f * winsKo else 0f
        val totalJp = sumJp + consistencyJp + 0.15f * nativeJp
        val totalKo = sumKo + consistencyKo + 0.15f * nativeKo

        return if (totalKo > totalJp + 0.05f) OcrModelFamily.KO_EN else OcrModelFamily.JP_ZH_EN
    }

    private fun shouldSwitchPrimaryAfterProbe(
        lines: List<DetectorLineHint>,
        routingIndices: List<Int>,
        probeIndices: List<Int>,
        primaryTexts: List<String>,
        secondaryProbeTexts: List<String>,
        primaryFamily: OcrModelFamily,
        secondaryFamily: OcrModelFamily
    ): Boolean {
        if (probeIndices.isEmpty()) return false
        var priSum = 0f
        var secSum = 0f
        var secWins = 0
        var secNativeHits = 0

        probeIndices.forEachIndexed { pos, lineIdx ->
            val pText = primaryTexts[lineIdx]
            val sText = secondaryProbeTexts[pos]
            val pScore = scoreCandidateText(pText, primaryFamily)
            val sScore = scoreCandidateText(sText, secondaryFamily)
            priSum += pScore
            secSum += sScore
            if (sScore >= pScore + 0.12f && sScore >= 0.55f) secWins++
            if (hasNativeScriptHit(sText, secondaryFamily)) secNativeHits++
        }

        val priAvg = priSum / probeIndices.size
        val secAvg = secSum / probeIndices.size
        if (!(secAvg >= priAvg + SWITCH_MARGIN && secWins > 0 && secNativeHits > 0)) {
            return false
        }

        // 防止选择偏差导致的翻页抖动：
        // probeIndices 专门挑出了主模型最可疑的 1~2 行（例如混合页的 1 个异语种气泡 + 1 个图标噪声），
        // 若探针之外主模型本身已在整页稳定命中多处母语正文（且胜过探针中的副模型命中），
        // 说明主模型仍是页面主体，应留在本模型并通过混合语种局部采纳吸收少数异语种行，而非整页倒戈。
        val probeSet = probeIndices.toHashSet()
        // Two independent, legible Hangul lines outweigh tiny symbols and
        // digit-heavy CJK fragments. Keep the original veto for weaker probes.
        val clearKorean = secondaryFamily == OcrModelFamily.KO_EN && secNativeHits >= 2 &&
            secondaryProbeTexts.all {
                analyzeTextProfile(it).hangulSyllableCount >= 3 && scoreCandidateText(it, secondaryFamily) >= 0.85f
            }
        fun area(i: Int) = lines[i].bounds.run { width.toLong() * height }
        val referenceArea = if (clearKorean) probeIndices.minOf { area(it) } else 0L
        val primaryNativeHitsOutsideProbe = routingIndices.count { idx ->
            if (idx in probeSet || !hasNativeScriptHit(primaryTexts[idx], primaryFamily)) return@count false
            if (!clearKorean) return@count true
            val p = analyzeTextProfile(primaryTexts[idx])
            area(idx) * 8 >= referenceArea && (p.kanaCount > 0 ||
                (p.cjkCount >= 2 && p.cjkCount > 2 * (p.digitCount + p.latinCount)))
        }
        val primaryNonSuspiciousCount = routingIndices.count { idx ->
            !looksSuspiciousForLine(primaryTexts[idx], primaryFamily, lines[idx].bounds)
        }
        if (primaryNativeHitsOutsideProbe >= 2 && primaryNativeHitsOutsideProbe >= secNativeHits) {
            return false
        }
        if (primaryNativeHitsOutsideProbe > secNativeHits && primaryNonSuspiciousCount * 2 >= routingIndices.size) {
            return false
        }
        return true
    }

    private fun shouldAdoptSecondaryLine(
        primaryText: String,
        secondaryText: String,
        primaryFamily: OcrModelFamily,
        secondaryFamily: OcrModelFamily
    ): Boolean {
        val secTrimmed = secondaryText.trim()
        if (secTrimmed.isEmpty()) return false
        if (looksSuspiciousForFamily(secTrimmed, secondaryFamily)) return false
        if (!hasNativeScriptHit(secTrimmed, secondaryFamily)) return false
        val priScore = scoreCandidateText(primaryText, primaryFamily)
        val secScore = scoreCandidateText(secTrimmed, secondaryFamily)
        return secScore >= 0.60f && secScore >= priScore + ADOPT_MARGIN
    }

    // ReaderViewport already removed bars with a visible seam. On an overlay
    // without a seam, look for short horizontal controls in the outer corners
    // or on a common row. Never crop pixels or remove a line from recognition.
    private fun topBarLineBoxes(lines: List<DetectorLineHint>, bounds: PixelBox): Set<PixelBox> {
        val band = minOf(bounds.height * 0.12f, bounds.width / 5f)
        val edge = bounds.top + band
        // An all-top crop or an isolated speck below a title is not body evidence.
        val bodySpan = lines.asSequence()
            .filter { !it.supplementalGlow && it.bounds.centerY > edge }
            .maxOfOrNull { maxOf(it.bounds.width, it.bounds.height) } ?: return emptySet()
        val candidates = lines.mapNotNull { line ->
            val b = line.bounds
            if (line.bubbleId != null || line.glowInput != null || line.glowBounds != null ||
                line.joinedFragments || line.supplementalGlow || b.centerY > edge ||
                b.height * 2 > band || b.height * 2 > bodySpan ||
                b.width <= b.height || b.width > bounds.width / 3) null else b
        }
        return candidates.filterTo(mutableSetOf()) { b ->
            minOf(b.left - bounds.left, bounds.right - b.right) <= 2 * b.height ||
                candidates.any { other ->
                    (other.left >= b.right || other.right <= b.left) &&
                        kotlin.math.abs(other.centerY - b.centerY) <= minOf(other.height, b.height) / 2
                }
        }
    }

    private fun topBarRegionIndices(regions: List<TextRegion>, topBar: Set<PixelBox>): Set<Int> {
        if (topBar.isEmpty()) return emptySet()
        return regions.indices.filterTo(mutableSetOf()) { i ->
            val boxes = regions[i].sourceLineBoxesInFrame
            boxes.isNotEmpty() && boxes.all { it in topBar }
        }
    }

    private fun selectDiverseSampleIndices(
        lines: List<DetectorLineHint>, candidates: List<Int>, requestedCount: Int
    ): List<Int> {
        val limit = requestedCount.coerceAtLeast(1).coerceAtMost(candidates.size)
        if (candidates.size <= limit) return candidates

        val scored = candidates.map { idx ->
            val line = lines[idx]
            val area = (line.bounds.width.toLong() * line.bounds.height.toLong()).coerceAtLeast(1L)
            val clarity = line.confidence.coerceIn(0.05f, 1f) * ln(1.0 + area.toDouble()).toFloat()
            IndexedClarity(idx, line.bubbleId, line.bounds.centerY, clarity)
        }

        val selected = LinkedHashSet<Int>(limit)

        // 第一轮：优先从不同气泡中各选最清晰的一行，提升跨区域一致性
        val byBubble = scored.filter { it.bubbleId != null }.groupBy { it.bubbleId }
        val bubbleBest = byBubble.values
            .mapNotNull { group -> group.maxByOrNull { it.clarity } }
            .sortedByDescending { it.clarity }
        for (item in bubbleBest) {
            if (selected.size >= limit) break
            selected.add(item.index)
        }

        // 若无 bubbleId 或未满额，按垂直空间分层挑清晰代表行
        if (selected.size < limit) {
            val remaining = scored.filter { it.index !in selected }.sortedBy { it.centerY }
            val need = limit - selected.size
            if (remaining.size <= need) {
                remaining.forEach { selected.add(it.index) }
            } else {
                for (bucket in 0 until need) {
                    val start = (bucket * remaining.size) / need
                    val end = (((bucket + 1) * remaining.size) / need).coerceAtLeast(start + 1)
                    val best = remaining.subList(start, end.coerceAtMost(remaining.size))
                        .maxByOrNull { it.clarity }
                    if (best != null) selected.add(best.index)
                }
            }
        }

        // 兜底补齐
        if (selected.size < limit) {
            for (item in scored.sortedByDescending { it.clarity }) {
                if (selected.size >= limit) break
                selected.add(item.index)
            }
        }

        return selected.sorted()
    }

    private fun selectProbeLineIndices(
        lines: List<DetectorLineHint>,
        candidates: List<Int>,
        primaryTexts: List<String>,
        primaryFamily: OcrModelFamily,
        limit: Int
    ): List<Int> {
        val count = limit.coerceAtLeast(1).coerceAtMost(candidates.size)
        if (candidates.size <= count) return candidates

        fun area(i: Int) = lines[i].bounds.run { width.toLong() * height }
        val largest = candidates.maxOf { area(it) }
        return candidates.sortedWith(
            // A tiny blank or icon is weak evidence even if its decode is suspicious.
            compareByDescending<Int> { area(it) * 8 >= largest }
                .thenByDescending { looksSuspiciousForLine(primaryTexts[it], primaryFamily, lines[it].bounds) }
                .thenBy { scoreCandidateText(primaryTexts[it], primaryFamily) }
                .thenByDescending { lines[it].bounds.width.toLong() * lines[it].bounds.height.toLong() }
                .thenBy { it }
        ).take(count).sorted()
    }

    private fun clipDetectedLines(lines: List<DetectorLineHint>, bounds: PixelBox): List<DetectorLineHint> =
        lines.mapNotNull { line ->
            bounds.intersect(line.bounds)?.let { line.copy(bounds = it) }
        }

    private fun computeIsMixedPage(
        dominant: DetectedRegionLanguage,
        assessments: List<RegionLanguageAssessment>,
        adoptedSecondaryLines: Int
    ): Boolean {
        if (dominant == DetectedRegionLanguage.MIXED) return true
        if (adoptedSecondaryLines > 0) return true
        val substantive = assessments.filter { it.language != DetectedRegionLanguage.UNKNOWN }
        if (substantive.size < 2) return false
        val distinct = substantive.map { it.language }.toSet()
        if (DetectedRegionLanguage.MIXED in distinct) return true
        val cjkAndKo = distinct.filter {
            it == DetectedRegionLanguage.JA || it == DetectedRegionLanguage.KO || it == DetectedRegionLanguage.ZH
        }
        if (cjkAndKo.size >= 2) return true
        if (distinct.size >= 2) {
            val counts = substantive.groupingBy { it.language }.eachCount().values.sortedDescending()
            val secondCount = counts.getOrElse(1) { 0 }
            if (secondCount >= 2 && secondCount.toFloat() / substantive.size >= 0.30f) return true
        }
        return false
    }

    private fun buildStatusText(
        choice: SourceScriptChoice,
        dominant: DetectedRegionLanguage,
        isMixedPage: Boolean
    ): String {
        if (choice != SourceScriptChoice.AUTO) {
            return when (choice) {
                SourceScriptChoice.JAPANESE -> "手动模式 · 日语"
                SourceScriptChoice.KOREAN -> "手动模式 · 韩语"
                SourceScriptChoice.CHINESE -> "手动模式 · 中文"
                SourceScriptChoice.LATIN -> "手动模式 · 英语/拉丁"
                SourceScriptChoice.AUTO -> "自动识别 · 暂未判定"
            }
        }
        if (isMixedPage) return "自动识别 · 混合语种"
        return when (dominant) {
            DetectedRegionLanguage.JA -> "自动识别 · 本页日语为主"
            DetectedRegionLanguage.KO -> "自动识别 · 本页韩语为主"
            DetectedRegionLanguage.ZH -> "自动识别 · 本页中文为主"
            DetectedRegionLanguage.EN -> "自动识别 · 本页英文为主"
            DetectedRegionLanguage.MIXED -> "自动识别 · 混合语种"
            DetectedRegionLanguage.UNKNOWN -> "自动识别 · 暂未判定"
        }
    }

    private fun emptyB2Result(
        choice: SourceScriptChoice,
        family: OcrModelFamily,
        sharedDetectorUsed: Boolean,
        detection: B3DetectionOutput? = null,
        detectorMsOverride: Long? = null
    ): B3RouteResult {
        val summary = B3PageRouteSummary(
            choice,
            family,
            DetectedRegionLanguage.UNKNOWN,
            false,
            0,
            0,
            sharedDetectorUsed,
            false,
            buildStatusText(choice, DetectedRegionLanguage.UNKNOWN, isMixedPage = false)
        )
        val stats = buildComicFrameStats(
            rawBlockCount = detection?.hints?.lines?.size ?: 0,
            rawLineCount = 0,
            detectorMs = detectorMsOverride ?: detection?.detectorMs ?: 0L,
            recognizerMs = 0L,
            bucketCount = 0,
            paddingSavingsPercent = 0,
            edgeReOcrCount = 0,
            thermalLabel = detection?.thermalLabel.orEmpty()
        )
        return B3RouteResult(emptyList(), emptyMap(), summary, stats)
    }

    private fun buildComicFrameStats(
        rawBlockCount: Int,
        rawLineCount: Int,
        detectorMs: Long,
        recognizerMs: Long,
        bucketCount: Int,
        paddingSavingsPercent: Int,
        edgeReOcrCount: Int,
        thermalLabel: String,
        recognition: RecognitionWork = RecognitionWork()
    ): OcrFrameStats = OcrFrameStats(
        rawBlockCount = rawBlockCount,
        rawLineCount = rawLineCount,
        backendName = "comic",
        telemetry = B2FrameTelemetry(
            backendName = "comic",
            fallbackReason = B2FallbackReason.NONE,
            detectorMs = detectorMs,
            recognizerMs = recognizerMs,
            bucketCount = bucketCount,
            paddingSavingsPercent = paddingSavingsPercent,
            edgeReOcrCount = edgeReOcrCount,
            recognition = recognition,
            thermalLabel = thermalLabel
        )
    )

    private fun mapAssessments(
        regions: List<TextRegion>,
        assessments: List<RegionLanguageAssessment>
    ): Map<String, RegionLanguageAssessment> {
        val out = LinkedHashMap<String, RegionLanguageAssessment>(regions.size)
        regions.forEachIndexed { index, region ->
            assessments.getOrNull(index)?.let { out[region.regionId] = it }
        }
        return out
    }

    private fun choiceToDominantHint(choice: SourceScriptChoice): DetectedRegionLanguage = when (choice) {
        SourceScriptChoice.JAPANESE -> DetectedRegionLanguage.JA
        SourceScriptChoice.KOREAN -> DetectedRegionLanguage.KO
        SourceScriptChoice.CHINESE -> DetectedRegionLanguage.ZH
        SourceScriptChoice.LATIN -> DetectedRegionLanguage.EN
        SourceScriptChoice.AUTO -> DetectedRegionLanguage.UNKNOWN
    }

    private fun oppositeB2Family(family: OcrModelFamily): OcrModelFamily =
        if (family == OcrModelFamily.JP_ZH_EN) OcrModelFamily.KO_EN else OcrModelFamily.JP_ZH_EN

    private data class IndexedClarity(
        val index: Int,
        val bubbleId: Int?,
        val centerY: Int,
        val clarity: Float
    )

    private class RecognitionTelemetryAccumulator {
        var recognition = RecognitionWork()
        var recognizerMs: Long = 0L
        var bucketCount: Int = 0
        var edgeReOcrCount: Int = 0
        private var savingsSum: Int = 0
        private var savingsCount: Int = 0

        fun add(output: B3RecognitionOutput) {
            recognition += output.recognition
            recognizerMs += output.recognizerMs
            bucketCount += output.bucketCount
            edgeReOcrCount += output.edgeReOcrCount
            if (output.paddingSavingsPercent > 0) {
                savingsSum += output.paddingSavingsPercent
                savingsCount++
            }
        }

        fun averagePaddingSavings(): Int = if (savingsCount == 0) 0 else savingsSum / savingsCount
    }

    companion object {
        private const val SANITY_PROBE_LINE_LIMIT = 2
        private const val SANITY_PROBE_MIN_AVG_SCORE = 0.58f
        private const val SANITY_PROBE_SUSPICIOUS_RATIO = 0.40f
        private const val SWITCH_MARGIN = 0.15f
        private const val ADOPT_MARGIN = 0.18f
    }
}
