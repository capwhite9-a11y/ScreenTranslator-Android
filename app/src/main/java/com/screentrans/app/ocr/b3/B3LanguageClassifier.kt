package com.screentrans.app.ocr.b3

import com.screentrans.app.model.LangCode
import java.lang.Character.UnicodeScript

/**
 * 纯 Kotlin、零外部依赖的 B3 区域与页面级语种分类器。
 *
 * 核心原则：
 * 1. 全 Unicode 码点扫描（含半角片假名、韩文音节/字母与 CJK 扩展区汉字）；
 * 2. 严格区分「仅简体中文特有字」与「中日共享汉字」，避免误把日漫纯汉字气泡判为中文跳过；
 * 3. Smart Skip 严格目标语种无关，且仅在 `confidence >= 0.85f` 时生效；
 * 4. `effectiveSourceLang` 永远输出合法的 [LangCode]（绝不透传 unknown/mixed 给翻译 API）；
 * 5. 年份/金额/单位对白（如 `2026年`、`1000円`、`50%`、`$20`）永不误跳，仅纯页码与纯标点返回不可翻译。
 */
object B3LanguageClassifier {
    const val SMART_SKIP_CONFIDENCE_THRESHOLD = 0.85f

    /**
     * 严格简体中文特有字集合：
     * - 均具有独立的繁体字形（因此目标为 `zh-TW` 时仍需繁简转换，不得直接跳过）；
     * - 全部排除日本常用汉字及日本现代新字体，杜绝与日语汉字误撞。
     */
    private const val STRICT_SIMPLIFIED_ONLY_RAW =
        "这说们为个吗过还从对让给别么样觉欢谢请听边开关进俩总该应经现际问题话语译备处动发广汉" +
            "极纪价坚间简见讲节结仅举决绝军课蓝离历丽联脸练两邻临领录陆论妈马买卖满门梦灭难脑拟鸟" +
            "宁农盘赔喷骗飘频评扑铺齐启弃迁签钱枪墙抢桥亲轻倾庆穷驱趋权劝确认荣锐赛伞丧扫杀纱筛删" +
            "闪伤赏烧绍设摄审肾渗绳圣胜师狮诗时实识驶势视试饰适兽书输赎术树竖帅谁顺硕丝饲耸讼诵颂" +
            "苏诉肃虽岁损缩锁长头东车电读块员气风飞饭饮爱乐兴张业务产华报导异孙层帮带并库归彻怀态" +
            "惊惯愿戏战护换击无晓构标检汇测济热环众种积稳竞笔红约级纯线组细终统继续维综绿编网罗罚" +
            "习职腾范药获补观计订讨议讯记许访证词诚详误诸诺调谈谅谨贝负贡财责贤败货质贪贫购贯贱贴" +
            "贵贷贸费贺贼资赋赌赖赚赞赠赶赵跃轨轩转轮软轰载较辅辆辈辉达迈运远违连迟迹选逊递逻遗邓" +
            "郑酿释鉴针钉钟钢钥钦钻铁铃银铜铭销锅锋错锡锦键镜镇闭闯闲闷闹闻阅阔队阳阴阵阶陈险隐雾" +
            "页顶项须顽顾顿颁预颇颈颗颜额颠饥饱饼饿馆驭驰驳驴驻驾骂骄验骑骚骤鱼鲁鲜鸡鸣鸭鹅鹤鹰齿" +
            "龄龙龟单严卫厂厅压厌县叹吓吴响哑圆图团围场坏坛坝垫坠复够夹夺奖妇宽寻岛币账帧庙废弹"

    /**
     * 简繁共用、但非日本常用汉字的中文高频代词与语气词（用于识别繁体中文且无须繁简转换时可安全跳过 `zh-TW`）。
     */
    private const val CHINESE_SHARED_NON_JP_RAW = "你妳您咱哪啥怎呢啊吧嗎們麽囉喔啦嘛哦嗯"

    private val strictSimplifiedOnlyCodePoints: Set<Int> = buildCodePointSet(STRICT_SIMPLIFIED_ONLY_RAW)
    private val chineseSharedNonJpCodePoints: Set<Int> = buildCodePointSet(CHINESE_SHARED_NON_JP_RAW)

    private val numericUnitCodePoints: Set<Int> = setOf(
        '%'.code,
        '％'.code,
        '‰'.code,
        '℃'.code,
        '℉'.code,
        '°'.code
    )

    private val currencySymbolCodePoints: Set<Int> = setOf(
        '$'.code,
        '€'.code,
        '£'.code,
        '¥'.code,
        '￥'.code,
        '₩'.code,
        '¢'.code,
        '₹'.code,
        '₽'.code,
        '฿'.code
    )

    private data class ScriptStats(
        val hiraganaCount: Int,
        val katakanaCount: Int,
        val hangulCount: Int,
        val hanCount: Int,
        val simplifiedOnlyHanCount: Int,
        val chineseSharedNonJpCount: Int,
        val latinCount: Int,
        val digitCount: Int,
        val currencyOrUnitCount: Int,
        val otherLetterCount: Int
    ) {
        val kanaCount: Int get() = hiraganaCount + katakanaCount
        val letterCount: Int get() = kanaCount + hangulCount + hanCount + latinCount + otherLetterCount
    }

    internal fun isSimplifiedChineseOnlyChar(cp: Int): Boolean = cp in strictSimplifiedOnlyCodePoints

    fun buildPageContext(
        texts: List<String>,
        sessionDominant: DetectedRegionLanguage = DetectedRegionLanguage.UNKNOWN
    ): PageScriptContext {
        var pageHasKana = false
        var pageHasHangul = false
        var pageHasSimplifiedChineseOnly = false

        for (text in texts) {
            if (text.isBlank()) continue
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                i += Character.charCount(cp)
                if (!pageHasKana && isKanaCodePoint(cp)) {
                    pageHasKana = true
                }
                if (!pageHasHangul && isHangulCodePoint(cp)) {
                    pageHasHangul = true
                }
                if (!pageHasSimplifiedChineseOnly && cp in strictSimplifiedOnlyCodePoints) {
                    pageHasSimplifiedChineseOnly = true
                }
                if (pageHasKana && pageHasHangul && pageHasSimplifiedChineseOnly) {
                    break
                }
            }
            if (pageHasKana && pageHasHangul && pageHasSimplifiedChineseOnly) {
                break
            }
        }

        return PageScriptContext(
            pageHasKana = pageHasKana,
            pageHasHangul = pageHasHangul,
            pageHasSimplifiedChineseOnly = pageHasSimplifiedChineseOnly,
            sessionDominantLanguage = sessionDominant
        )
    }

    fun classifyRegion(
        text: String,
        pageContext: PageScriptContext,
        targetLang: LangCode,
        smartSkipTarget: Boolean = true
    ): RegionLanguageAssessment {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            return RegionLanguageAssessment(
                language = DetectedRegionLanguage.UNKNOWN,
                confidence = 0f,
                decision = RegionTranslationDecision.SKIP_NON_TRANSLATABLE,
                effectiveSourceLang = LangCode.AUTO,
                reason = "empty_text"
            )
        }

        val stats = scanScriptStats(trimmed)

        // 无任何文字字符：区分「带单位/货币的数值对白」与「纯页码/纯标点」
        if (stats.letterCount == 0) {
            if (stats.digitCount > 0 && stats.currencyOrUnitCount > 0) {
                return RegionLanguageAssessment(
                    language = DetectedRegionLanguage.UNKNOWN,
                    confidence = 0.35f,
                    decision = RegionTranslationDecision.TRANSLATE,
                    effectiveSourceLang = LangCode.AUTO,
                    reason = "numeric_with_unit_or_currency"
                )
            }
            val reason = if (stats.digitCount > 0) "pure_digits_or_page_number" else "punctuation_or_symbols_only"
            return RegionLanguageAssessment(
                language = DetectedRegionLanguage.UNKNOWN,
                confidence = 0f,
                decision = RegionTranslationDecision.SKIP_NON_TRANSLATABLE,
                effectiveSourceLang = LangCode.AUTO,
                reason = reason
            )
        }

        // 1) 同区域同时出现假名与韩文 -> 混合
        if (stats.kanaCount > 0 && stats.hangulCount > 0) {
            return buildAssessment(
                language = DetectedRegionLanguage.MIXED,
                confidence = 0.80f,
                effectiveSourceLang = LangCode.AUTO,
                simplifiedOnlyHanCount = stats.simplifiedOnlyHanCount,
                targetLang = targetLang,
                smartSkipTarget = smartSkipTarget,
                reason = "mixed_kana_and_hangul"
            )
        }

        // 2) 含假名（平假名 / 全角片假名 / 半角片假名）
        if (stats.kanaCount > 0) {
            val cjkCount = stats.kanaCount + stats.hanCount
            if (isBalancedLatinMix(cjkCount = cjkCount, latinCount = stats.latinCount)) {
                return buildAssessment(
                    language = DetectedRegionLanguage.MIXED,
                    confidence = 0.78f,
                    effectiveSourceLang = LangCode.AUTO,
                    simplifiedOnlyHanCount = stats.simplifiedOnlyHanCount,
                    targetLang = targetLang,
                    smartSkipTarget = smartSkipTarget,
                    reason = "mixed_ja_and_latin"
                )
            }
            val conf = if (stats.kanaCount >= 2 || stats.hanCount >= 1) 0.96f else 0.88f
            return buildAssessment(
                language = DetectedRegionLanguage.JA,
                confidence = conf,
                effectiveSourceLang = LangCode.JA,
                simplifiedOnlyHanCount = stats.simplifiedOnlyHanCount,
                targetLang = targetLang,
                smartSkipTarget = smartSkipTarget,
                reason = "explicit_kana"
            )
        }

        // 3) 含韩文（音节 / Jamo）
        if (stats.hangulCount > 0) {
            val koCount = stats.hangulCount + stats.hanCount
            if (isBalancedLatinMix(cjkCount = koCount, latinCount = stats.latinCount)) {
                return buildAssessment(
                    language = DetectedRegionLanguage.MIXED,
                    confidence = 0.78f,
                    effectiveSourceLang = LangCode.AUTO,
                    simplifiedOnlyHanCount = stats.simplifiedOnlyHanCount,
                    targetLang = targetLang,
                    smartSkipTarget = smartSkipTarget,
                    reason = "mixed_ko_and_latin"
                )
            }
            val conf = if (stats.hangulCount >= 2) 0.96f else 0.88f
            return buildAssessment(
                language = DetectedRegionLanguage.KO,
                confidence = conf,
                effectiveSourceLang = LangCode.KO,
                simplifiedOnlyHanCount = stats.simplifiedOnlyHanCount,
                targetLang = targetLang,
                smartSkipTarget = smartSkipTarget,
                reason = "explicit_hangul"
            )
        }

        // 4) 含汉字（无假名、无韩文）
        if (stats.hanCount > 0) {
            // A few isolated CJK glyphs mixed with at least as many Latin
            // letters and digits are weak evidence of an already translated
            // region. Keep ordinary Chinese labels and counters eligible to skip.
            val mixedFragment = pageContext.pageHasKana && stats.hanCount in 1..4 &&
                stats.latinCount >= 2 && stats.digitCount >= 1 &&
                stats.latinCount + stats.digitCount >= stats.hanCount
            if (mixedFragment || isBalancedLatinMix(cjkCount = stats.hanCount, latinCount = stats.latinCount)) {
                return buildAssessment(
                    language = DetectedRegionLanguage.MIXED,
                    confidence = 0.78f,
                    effectiveSourceLang = LangCode.AUTO,
                    simplifiedOnlyHanCount = stats.simplifiedOnlyHanCount,
                    targetLang = targetLang,
                    smartSkipTarget = smartSkipTarget,
                    reason = "mixed_han_and_latin"
                )
            }

            // 4a) 区域自身包含严格简体中文特有字
            if (stats.simplifiedOnlyHanCount > 0) {
                val conf = when {
                    !pageContext.pageHasKana && stats.simplifiedOnlyHanCount >= 2 -> 0.96f
                    !pageContext.pageHasKana -> 0.90f
                    stats.simplifiedOnlyHanCount >= 2 -> 0.92f
                    stats.hanCount >= 2 -> 0.88f
                    else -> 0.70f // 日语页上单字孤立命中，保持低置信度防止误跳过
                }
                return buildAssessment(
                    language = DetectedRegionLanguage.ZH,
                    confidence = conf,
                    effectiveSourceLang = LangCode.ZH_CN,
                    simplifiedOnlyHanCount = stats.simplifiedOnlyHanCount,
                    targetLang = targetLang,
                    smartSkipTarget = smartSkipTarget,
                    reason = if (pageContext.pageHasKana) {
                        "strict_simplified_han_on_mixed_page"
                    } else {
                        "strict_simplified_han"
                    }
                )
            }

            // 4b) 区域自身包含中文专有非日语常用字（如 你/們/嗎/咱/哪/怎/呢/吧）
            if (stats.chineseSharedNonJpCount > 0) {
                val conf = when {
                    stats.chineseSharedNonJpCount >= 2 -> 0.94f
                    !pageContext.pageHasKana -> 0.90f
                    stats.hanCount >= 2 -> 0.86f
                    else -> 0.70f
                }
                return buildAssessment(
                    language = DetectedRegionLanguage.ZH,
                    confidence = conf,
                    effectiveSourceLang = LangCode.ZH_CN,
                    simplifiedOnlyHanCount = 0,
                    targetLang = targetLang,
                    smartSkipTarget = smartSkipTarget,
                    reason = "chinese_shared_non_jp_han"
                )
            }

            // 4c) 纯中日共享汉字（如 世界、学校、先生、東京、大丈夫、2026年、1000円）
            if (pageContext.pageHasKana || pageContext.sessionDominantLanguage == DetectedRegionLanguage.JA) {
                return buildAssessment(
                    language = DetectedRegionLanguage.JA,
                    confidence = 0.72f,
                    effectiveSourceLang = LangCode.JA,
                    simplifiedOnlyHanCount = 0,
                    targetLang = targetLang,
                    smartSkipTarget = smartSkipTarget,
                    reason = "pure_han_with_japanese_context"
                )
            }

            // 带数字的短量词/年份/金额（如 2026年、1000円）即使在中文页也不因页上下文跳过
            val isShortNumericUnitPhrase = stats.digitCount > 0 && stats.hanCount <= 2
            if (!isShortNumericUnitPhrase &&
                pageContext.pageHasSimplifiedChineseOnly &&
                !pageContext.pageHasKana &&
                pageContext.sessionDominantLanguage != DetectedRegionLanguage.JA
            ) {
                return buildAssessment(
                    language = DetectedRegionLanguage.ZH,
                    confidence = 0.86f,
                    effectiveSourceLang = LangCode.ZH_CN,
                    simplifiedOnlyHanCount = 0,
                    targetLang = targetLang,
                    smartSkipTarget = smartSkipTarget,
                    reason = "pure_han_with_simplified_chinese_page_context"
                )
            }

            // 无明确中文或日语上下文：保守判为 UNKNOWN 且不跳过
            return buildAssessment(
                language = DetectedRegionLanguage.UNKNOWN,
                confidence = 0.45f,
                effectiveSourceLang = LangCode.AUTO,
                simplifiedOnlyHanCount = 0,
                targetLang = targetLang,
                smartSkipTarget = smartSkipTarget,
                reason = "pure_han_ambiguous_no_context"
            )
        }

        // 5) 纯拉丁文字（英语等）
        if (stats.latinCount > 0 && stats.otherLetterCount == 0) {
            val isNumericWithShortUnit = stats.digitCount > 0 && stats.latinCount <= 2
            val conf = when {
                isNumericWithShortUnit -> 0.60f
                stats.latinCount >= 4 -> 0.94f
                stats.latinCount == 3 -> 0.90f
                stats.latinCount == 2 -> 0.68f
                else -> 0.55f
            }
            return buildAssessment(
                language = DetectedRegionLanguage.EN,
                confidence = conf,
                effectiveSourceLang = LangCode.EN,
                simplifiedOnlyHanCount = 0,
                targetLang = targetLang,
                smartSkipTarget = smartSkipTarget,
                reason = if (isNumericWithShortUnit) "numeric_with_latin_unit" else "latin_script"
            )
        }

        // 6) 其他文字体系（西里尔/希腊/阿拉伯等）保守走 AUTO
        return buildAssessment(
            language = DetectedRegionLanguage.UNKNOWN,
            confidence = 0.40f,
            effectiveSourceLang = LangCode.AUTO,
            simplifiedOnlyHanCount = 0,
            targetLang = targetLang,
            smartSkipTarget = smartSkipTarget,
            reason = "other_script_fallback_auto"
        )
    }

    fun classifyPage(
        texts: List<String>,
        targetLang: LangCode,
        smartSkipTarget: Boolean = true,
        sessionDominant: DetectedRegionLanguage = DetectedRegionLanguage.UNKNOWN
    ): Pair<DetectedRegionLanguage, List<RegionLanguageAssessment>> {
        val page = assessPage(texts, targetLang, smartSkipTarget, sessionDominant, emptySet())
        return page.dominant to page.assessments
    }

    internal data class PageAssessment(
        val dominant: DetectedRegionLanguage,
        val assessments: List<RegionLanguageAssessment>,
        val votes: List<RegionLanguageAssessment>
    )

    // Keep every region in input order for translation. A toolbar must not supply
    // simplified-Chinese context for ambiguous body text such as 「先生」 either.
    internal fun assessPage(
        texts: List<String>,
        targetLang: LangCode,
        smartSkipTarget: Boolean,
        sessionDominant: DetectedRegionLanguage,
        excludedFromPage: Set<Int>
    ): PageAssessment {
        fun <T> votesOf(items: List<T>) = if (excludedFromPage.isEmpty()) items
            else items.filterIndexed { index, _ -> index !in excludedFromPage }
        val pageContext = buildPageContext(votesOf(texts), sessionDominant)
        val assessments = texts.map { text ->
            classifyRegion(
                text = text,
                pageContext = pageContext,
                targetLang = targetLang,
                smartSkipTarget = smartSkipTarget
            )
        }
        val votes = votesOf(assessments)
        return PageAssessment(resolvePageDominantLanguage(votes), assessments, votes)
    }

    private fun resolvePageDominantLanguage(
        assessments: List<RegionLanguageAssessment>
    ): DetectedRegionLanguage {
        val concreteWeights = LinkedHashMap<DetectedRegionLanguage, Float>()
        var mixedWeight = 0f

        for (assessment in assessments) {
            if (assessment.decision == RegionTranslationDecision.SKIP_NON_TRANSLATABLE) continue
            when (assessment.language) {
                DetectedRegionLanguage.JA,
                DetectedRegionLanguage.KO,
                DetectedRegionLanguage.ZH,
                DetectedRegionLanguage.EN -> {
                    concreteWeights[assessment.language] =
                        (concreteWeights[assessment.language] ?: 0f) + assessment.confidence
                }
                DetectedRegionLanguage.MIXED -> {
                    mixedWeight += assessment.confidence
                }
                DetectedRegionLanguage.UNKNOWN -> Unit
            }
        }

        if (concreteWeights.isEmpty()) {
            return if (mixedWeight > 0f) {
                DetectedRegionLanguage.MIXED
            } else {
                DetectedRegionLanguage.UNKNOWN
            }
        }

        if (concreteWeights.size == 1) {
            val (onlyLang, onlyWeight) = concreteWeights.entries.first()
            return if (mixedWeight >= onlyWeight) {
                DetectedRegionLanguage.MIXED
            } else {
                onlyLang
            }
        }

        val sorted = concreteWeights.entries.sortedByDescending { it.value }
        val top = sorted[0]
        val second = sorted[1]
        val totalWeight = concreteWeights.values.sum() + mixedWeight

        return if (totalWeight > 0f && top.value / totalWeight >= 0.70f && top.value >= second.value * 2.0f) {
            top.key
        } else {
            DetectedRegionLanguage.MIXED
        }
    }

    private fun buildAssessment(
        language: DetectedRegionLanguage,
        confidence: Float,
        effectiveSourceLang: LangCode,
        simplifiedOnlyHanCount: Int,
        targetLang: LangCode,
        smartSkipTarget: Boolean,
        reason: String
    ): RegionLanguageAssessment {
        val shouldSkip = smartSkipTarget &&
            confidence >= SMART_SKIP_CONFIDENCE_THRESHOLD &&
            when (targetLang) {
                LangCode.ZH_CN -> language == DetectedRegionLanguage.ZH
                LangCode.ZH_TW -> language == DetectedRegionLanguage.ZH && simplifiedOnlyHanCount == 0
                LangCode.EN -> language == DetectedRegionLanguage.EN
                LangCode.JA -> language == DetectedRegionLanguage.JA
                LangCode.KO -> language == DetectedRegionLanguage.KO
                LangCode.AUTO -> false
            }

        val finalReason = when {
            shouldSkip -> "${reason}_skip_target_${targetLang.code}"
            smartSkipTarget &&
                targetLang == LangCode.ZH_TW &&
                language == DetectedRegionLanguage.ZH &&
                simplifiedOnlyHanCount > 0 -> "${reason}_zh_simplified_convert_to_zh_tw"
            else -> reason
        }

        return RegionLanguageAssessment(
            language = language,
            confidence = confidence,
            decision = if (shouldSkip) {
                RegionTranslationDecision.SKIP_ALREADY_TARGET
            } else {
                RegionTranslationDecision.TRANSLATE
            },
            effectiveSourceLang = effectiveSourceLang,
            reason = finalReason
        )
    }

    private fun scanScriptStats(text: String): ScriptStats {
        var hiragana = 0
        var katakana = 0
        var hangul = 0
        var han = 0
        var simplifiedOnlyHan = 0
        var chineseSharedNonJp = 0
        var latin = 0
        var digits = 0
        var currencyOrUnit = 0
        var otherLetters = 0

        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)

            when {
                isHiraganaCodePoint(cp) -> hiragana++
                isKatakanaCodePoint(cp) -> katakana++
                isHangulCodePoint(cp) -> hangul++
                isHanCodePoint(cp) -> {
                    han++
                    if (cp in strictSimplifiedOnlyCodePoints) {
                        simplifiedOnlyHan++
                    } else if (cp in chineseSharedNonJpCodePoints) {
                        chineseSharedNonJp++
                    }
                }
                isLatinCodePoint(cp) -> latin++
                Character.isDigit(cp) -> digits++
                isCurrencyOrUnitCodePoint(cp) -> currencyOrUnit++
                Character.isLetter(cp) -> otherLetters++
            }
        }

        return ScriptStats(
            hiraganaCount = hiragana,
            katakanaCount = katakana,
            hangulCount = hangul,
            hanCount = han,
            simplifiedOnlyHanCount = simplifiedOnlyHan,
            chineseSharedNonJpCount = chineseSharedNonJp,
            latinCount = latin,
            digitCount = digits,
            currencyOrUnitCount = currencyOrUnit,
            otherLetterCount = otherLetters
        )
    }

    private fun isBalancedLatinMix(cjkCount: Int, latinCount: Int): Boolean {
        if (cjkCount < 2 || latinCount < 4) return false
        val total = cjkCount + latinCount
        val latinRatio = latinCount.toFloat() / total.toFloat()
        return latinRatio in 0.35f..0.75f
    }

    private fun isHiraganaCodePoint(cp: Int): Boolean =
        UnicodeScript.of(cp) == UnicodeScript.HIRAGANA

    private fun isKatakanaCodePoint(cp: Int): Boolean =
        UnicodeScript.of(cp) == UnicodeScript.KATAKANA ||
            (cp in 0xFF66..0xFF9F && cp != 0xFF70 && cp != 0xFF9E && cp != 0xFF9F)

    private fun isKanaCodePoint(cp: Int): Boolean =
        isHiraganaCodePoint(cp) || isKatakanaCodePoint(cp)

    private fun isHangulCodePoint(cp: Int): Boolean =
        UnicodeScript.of(cp) == UnicodeScript.HANGUL ||
            cp in 0xAC00..0xD7A3 ||
            cp in 0x1100..0x11FF ||
            cp in 0x3131..0x318E

    private fun isHanCodePoint(cp: Int): Boolean =
        UnicodeScript.of(cp) == UnicodeScript.HAN

    private fun isLatinCodePoint(cp: Int): Boolean =
        UnicodeScript.of(cp) == UnicodeScript.LATIN

    private fun isCurrencyOrUnitCodePoint(cp: Int): Boolean =
        cp in numericUnitCodePoints ||
            cp in currencySymbolCodePoints ||
            Character.getType(cp) == Character.CURRENCY_SYMBOL.toInt()

    private fun buildCodePointSet(raw: String): Set<Int> {
        val set = HashSet<Int>(raw.length)
        var i = 0
        while (i < raw.length) {
            val cp = raw.codePointAt(i)
            set.add(cp)
            i += Character.charCount(cp)
        }
        return set
    }
}
