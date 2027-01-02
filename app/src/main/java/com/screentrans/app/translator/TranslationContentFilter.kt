package com.screentrans.app.translator

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.BackgroundKind
import com.screentrans.app.model.FrameCaptureMetadata
import com.screentrans.app.model.PixelBox
import com.screentrans.app.model.RegionDiagnostics
import com.screentrans.app.model.RegionRole
import com.screentrans.app.model.RegionStatus
import com.screentrans.app.model.TextRegion
import com.screentrans.app.model.TranslationItem
import com.screentrans.app.model.TranslationRequest
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 在线/离线翻译请求前的内容过滤分类（零 Android 依赖，纯 Kotlin 供真机与 JVM 单测复用）。
 *
 * 严格遵循原则：
 * - 不得全局按数字、颜色或短文本过滤；对白「去 02 号房」、正文数字与短外文照常保留。
 * - 不确定是否属于 UI 地址/网址时，保守拦截，绝不自动发送到远端在线 API。
 * - 过滤结果仅保留在本地调试元数据中说明原因，不擦除原画、不计入翻译成功数、不写入普通日志。
 */
enum class ContentFilterCategory(val code: String, val displayName: String) {
    KEEP("keep", "保留送译"),
    ADDRESS_BAR_OR_BROWSER_CHROME("address_bar_or_browser_chrome", "浏览器地址栏或控件"),
    SYSTEM_BAR_OR_NAV_CONTROL("system_bar_or_nav_control", "系统状态栏或导航控件"),
    APP_OWN_UI("app_own_ui", "本应用自有界面或浮层"),
    UI_URL_OR_DOMAIN("ui_url_or_domain", "明确属于 UI 的网址/域名"),
    UNCERTAIN_UI_ADDRESS("uncertain_ui_address", "疑似 UI 地址（保守拦截）"),
    STANDALONE_DOORPLATE_OR_SIGN_NUMBER("standalone_doorplate_or_sign_number", "独立背景门牌/编号"),
    READER_PAGE_NUMBER("reader_page_number", "阅读器页码/进度"),
    WATERMARK_OR_CHROME_NOISE("watermark_or_chrome_noise", "水印或界面噪声"),
    SITE_WATERMARK_OR_PROMO("site_watermark_or_promo", "漫站水印或推广"),
    EDGE_CLIPPED_INCOMPLETE("edge_clipped_incomplete", "视口边缘未显示完整");

    val isFiltered: Boolean get() = this != KEEP

    val requiresVisionExclusion: Boolean get() = when (this) {
        ADDRESS_BAR_OR_BROWSER_CHROME, SYSTEM_BAR_OR_NAV_CONTROL,
        UI_URL_OR_DOMAIN, UNCERTAIN_UI_ADDRESS -> true
        KEEP, APP_OWN_UI, STANDALONE_DOORPLATE_OR_SIGN_NUMBER, READER_PAGE_NUMBER,
        WATERMARK_OR_CHROME_NOISE, SITE_WATERMARK_OR_PROMO, EDGE_CLIPPED_INCOMPLETE -> false
    }
}

/**
 * 单个候选区域的过滤判定结果（reason 仅供本地诊断 UI 展示，禁止写入普通 Logcat）。
 */
data class ContentFilterDecision(
    val category: ContentFilterCategory,
    val reason: String
) {
    val keepForTranslation: Boolean get() = category == ContentFilterCategory.KEEP
    val isUncertainRemoteBlock: Boolean get() = category == ContentFilterCategory.UNCERTAIN_UI_ADDRESS
}

/**
 * 被过滤区域的本地调试记录。
 */
data class FilteredRegionEntry(
    val region: TextRegion,
    val category: ContentFilterCategory,
    val reason: String
)

/**
 * 整帧区域过滤结果：拆分「送译区域」与「过滤未送译区域」。
 */
data class ContentFilterResult(
    val translatableRegions: List<TextRegion>,
    val filteredEntries: List<FilteredRegionEntry>,
    val effectiveReadingBoundsInFrame: PixelBox,
    val allRegionsForDisplay: List<TextRegion>,
    /** 只有这个边界可供视觉请求使用。无法隔离地址或系统栏时只发文字。 */
    val visionReadingBoundsInFrame: PixelBox? = null
) {
    val translatableIds: Set<String> get() = translatableRegions.mapTo(LinkedHashSet()) { it.regionId }
    val filteredIds: Set<String> get() = filteredEntries.mapTo(LinkedHashSet()) { it.region.regionId }
    val translatableCount: Int get() = translatableRegions.size
    val filteredCount: Int get() = filteredEntries.size

    fun translationItems(): List<TranslationItem> = translatableRegions.mapNotNull { region ->
        val text = region.mergedSourceText.ifBlank { region.rawOcrText }.trim()
        if (text.isEmpty()) return@mapNotNull null
        val counter = TranslationContentFilter.classifyTextOnly(text).category == ContentFilterCategory.READER_PAGE_NUMBER
        TranslationItem(region.regionId, text, bubbleCounterText = text.takeIf { counter })
    }

    /** Mask detected wordmarks on the optional vision copy, never on the display bitmap. */
    fun visionWatermarkBoxes(): List<PixelBox> = filteredEntries.mapNotNull { entry ->
        val r = entry.region
        if (entry.category == ContentFilterCategory.SITE_WATERMARK_OR_PROMO ||
            (entry.category == ContentFilterCategory.WATERMARK_OR_CHROME_NOISE &&
                TranslationContentFilter.isStandaloneComicMark(r.mergedSourceText.ifBlank { r.rawOcrText }))
        ) r.sourceBoundsInFrame else null
    }

    fun summaryStats(): TranslationFilterStats {
        val counts = LinkedHashMap<ContentFilterCategory, Int>()
        for (entry in filteredEntries) {
            counts[entry.category] = (counts[entry.category] ?: 0) + 1
        }
        return TranslationFilterStats(
            totalCandidates = allRegionsForDisplay.size,
            translatableCount = translatableRegions.size,
            filteredCount = filteredEntries.size,
            countByCategory = counts
        )
    }
}

data class TranslationFilterStats(
    val totalCandidates: Int,
    val translatableCount: Int,
    val filteredCount: Int,
    val countByCategory: Map<ContentFilterCategory, Int>
)

data class BlockedOutboundItem(
    val index: Int,
    val item: TranslationItem,
    val decision: ContentFilterDecision
)

data class OutboundItemFilterResult(
    val allowedItems: List<TranslationItem>,
    val blockedItems: List<BlockedOutboundItem>
)

/**
 * 纵深防御：在请求序列化前清洗 `TranslationRequest` 的结果。
 */
data class SanitizedTranslationRequest(
    val request: TranslationRequest,
    val keptIndices: List<Int>,
    val blockedByIndex: Map<Int, ContentFilterDecision>
)

object TranslationContentFilter {
    // 几何比例阈值（相对于有效内容高度，不硬编码分辨率或帧 ID）
    private const val TOP_SYSTEM_STRIP_RATIO = 0.055f
    private const val TOP_BROWSER_CHROME_RATIO = 0.145f
    private const val BOTTOM_CHROME_RATIO = 0.125f
    private const val SIDE_MARGIN_RATIO = 0.12f
    private const val WATERMARK_EDGE_RATIO = 0.15f
    private const val WATERMARK_MAX_HEIGHT_RATIO = 0.015f
    private const val CHROME_MAX_LINE_HEIGHT_RATIO = 0.075f
    private const val OVERLAY_OVERLAP_RATIO = 0.35f
    private const val OUTSIDE_SAFE_BOUNDS_RATIO = 0.55f
    private const val DOORPLATE_MAX_HEIGHT_RATIO = 0.065f
    private const val DOORPLATE_MAX_WIDTH_RATIO = 0.14f
    private const val TIGHT_EDGE_GAP_PX = 3

    // 常见真实顶级域名（小写匹配）
    private val KNOWN_TLDS = hashSetOf(
        "com", "net", "org", "edu", "gov", "mil", "int", "info", "biz", "name", "pro", "aero", "coop",
        "io", "co", "cc", "tv", "me", "ai", "app", "dev", "xyz", "top", "vip", "club", "site", "online",
        "shop", "store", "blog", "live", "life", "fun", "ink", "art", "moe", "one", "icu", "pw", "la",
        "mobi", "wiki", "tech", "cloud", "space", "world", "today", "news", "press", "media", "video",
        "games", "game", "comic", "manga", "read", "book", "books", "page", "link", "click", "run",
        "work", "team", "chat", "zone", "plus", "guru", "lol", "red", "blue", "pink", "gold", "city",
        "asia", "tel", "cat", "jobs", "post", "arpa", "onion", "local",
        // 常见国家/地区顶级域名（注意部分与英文短词同形，仅在无句子大写/有路径/有浏览器区域条件时使用）
        "cn", "jp", "kr", "tw", "hk", "mo", "sg", "my", "vn", "th", "ph", "id", "uk", "us", "ca", "au",
        "nz", "de", "fr", "es", "pt", "nl", "be", "ch", "se", "no", "fi", "dk", "pl", "cz", "ru", "ua",
        "br", "mx", "ar", "cl", "in", "it", "is", "to", "at", "so", "am", "pm", "do", "go", "ly",
        "gl", "gg", "sh", "ws", "fm", "bz", "ag", "vc", "nu", "cx", "tk", "ml", "ga", "cf", "gq", "eu",
        "su", "kz", "tr", "ir", "sa", "ae", "za", "eg", "il", "gr", "hu", "ro", "sk", "bg", "hr", "si"
    )

    // 明确的非英文短词 gTLD / 国别域，单条文本中出现极低误伤
    private val HIGH_CONFIDENCE_TLDS = hashSetOf(
        "com", "net", "org", "edu", "gov", "mil", "info", "biz", "xyz", "top", "vip", "club", "site",
        "online", "shop", "store", "blog", "wiki", "tech", "cloud", "space", "mobi", "icu", "moe",
        "cn", "jp", "kr", "tw", "hk", "sg", "uk", "de", "fr", "ru", "eu", "cc", "tv", "io", "dev",
        "app", "pw", "la", "ly", "gg", "tk", "ml", "ga", "cf", "gq", "onion", "local", "asia", "pro",
        "ink", "art", "fun", "live", "life", "read", "manga", "comic", "link", "click", "zone", "plus"
    )

    // 与常见英文短词同形的顶级域：仅在无路径/无端口/不在浏览器地址栏带时避免误伤对白
    private val COMMON_WORD_TLDS = hashSetOf(
        "to", "in", "it", "is", "at", "so", "am", "pm", "do", "go", "be", "me", "we", "he",
        "my", "no", "of", "on", "or", "up", "by", "as", "an", "us", "id", "ai"
    )

    // 常见英文称谓/缩写，避免把 "Mr.Tanaka"、"Vol.2"、"Ch.12" 误判为域名
    private val NON_DOMAIN_PREFIXES = hashSetOf(
        "mr", "mrs", "ms", "dr", "prof", "st", "sr", "jr", "vs", "etc", "eg", "ie",
        "vol", "ch", "chap", "no", "num", "ep", "pg", "p", "pp", "fig", "sec", "pt",
        "ver", "v", "inc", "ltd", "corp", "est", "approx", "jan", "feb", "mar", "apr",
        "jun", "jul", "aug", "sep", "sept", "oct", "nov", "dec"
    )

    private val APP_OWN_PHRASES = listOf(
        "已提交原位嵌字",
        "兼容悬浮卡片",
        "漫画原位嵌字",
        "智能停留翻译",
        "返回原位覆盖",
        "保留原文（气泡边界不可靠）",
        "保留原文（复杂背景/线稿保护）",
        "保留原文（气泡空间不足，见全文）",
        "已过滤非正文（未送译）"
    )

    private val CHROME_HINT_PHRASES = listOf(
        "搜索或输入网址",
        "输入网址或搜索",
        "search or type url",
        "search or enter address",
        "search or type web address",
        "open in app",
        "download app",
        "打开应用",
        "打开app",
        "下载app",
        "下滑翻页",
        "点击翻页",
        "左右滑动翻页",
        "swipe to turn page",
        "scroll to read"
    )

    private val CARRIER_LABELS = hashSetOf(
        "中国移动", "中国联通", "中国电信", "中国广电", "cmcc", "cucc", "ctcc", "cbn", "no service", "无服务"
    )

    private val EXPLICIT_SCHEME_REGEX = Regex(
        """(?i)(?:https?|ftp|file|content|chrome|edge|brave|opera|about|javascript|mailto):(?://|[a-z0-9])"""
    )
    private val WWW_DOMAIN_REGEX = Regex(
        """(?i)\bwww\.\s*[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\s*\.\s*[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+(?::\d{2,5})?(?:/\S*|\?\S*)?"""
    )
    private val IPV4_HOST_REGEX = Regex(
        """(?i)\b(?:\d{1,3}\.){3}\d{1,3}(?::\d{2,5})?(?:/\S*)?"""
    )
    private val LOCALHOST_REGEX = Regex(
        """(?i)\blocalhost(?::\d{2,5})(?:/\S*)?|\blocalhost/\S+"""
    )
    private val DOMAIN_CANDIDATE_REGEX = Regex(
        """(?<![@\p{L}\p{N}_])([A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\s*\.\s*[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+)(?::(\d{2,5}))?((?:[/\?#][^\s]*)?)"""
    )
    private val SLASH_PATH_ONLY_REGEX = Regex(
        """(?i)^[a-z0-9][a-z0-9._-]*(?:/[a-z0-9._~%-]+){2,}(?:\?[^\s]*)?$"""
    )
    private val CLOCK_REGEX = Regex("""^\d{1,2}:\d{2}(?:\s?[APap][Mm])?$""")
    private val BATTERY_REGEX = Regex("""^\d{1,3}\s?%$""")
    private val SIGNAL_TOKEN_REGEX = Regex(
        """(?i)^(?:5g\+?|4g\+?|3g|2g|lte|nr|wi-?fi|volte|vonr|hd|vpn|nfc|\d+(?:\.\d+)?\s?(?:b|kb|mb|gb)/s)$"""
    )
    private val SHORT_DATE_REGEX = Regex("""^\d{1,2}/\d{1,2}$|^\d{1,2}月\d{1,2}日$""")
    private val COMPOSITE_STATUS_BAR_REGEX = Regex(
        """(?i)^(?=.*\b\d{1,2}:\d{2}\b)(?=.*(?:\b\d{1,3}%|\b(?:5g|4g|lte|wi-?fi|volte|hd|vpn)\b))[\p{L}\p{N}\s:.%+/|•·-]{3,40}$"""
    )
    private val STANDALONE_DIGITS_REGEX = Regex("""^\d{1,3}$""")
    // 限定整框为一个易由笔画误识的字和点状标点，避免泛化到感叹、疑问或拟声词。
    private val STROKE_FRAGMENT = Regex("""[一二三四五六七八九十〇口0-9]\s*[、､，,。.｡・·]+""")
    private val RATIO_PAGE_COUNTER_REGEX = Regex("""^(\d{1,4})\s*/\s*(\d{1,4})$""")
    private val EXPLICIT_PAGE_LABEL_REGEX = Regex(
        """(?i)^(?:(?:p|pg|page)\.?\s*\d{1,4}(?:\s*/\s*\d{1,4})?|第\s*\d{1,4}\s*[页頁](?:\s*/\s*\d{1,4})?|\d{1,4}\s*[页頁](?:\s*/\s*\d{1,4})?)$"""
    )
    private val SHORT_P_SUFFIX_REGEX = Regex("""(?i)^\d{1,4}\s*p$""")
    private val DASHED_PAGE_NUMBER_REGEX = Regex("""^[-–—]\s*\d{1,4}\s*[-–—]$""")
    private val WATERMARK_COPYRIGHT_REGEX = Regex(
        """(?i)^(?:©|copyright\s+\d{4}|all\s+rights\s+reserved|版权所有|仅供学习交流|严禁商用|严禁转载).*"""
    )
    // 只匹配整条站标或已确认的 OCR 误识，不匹配对白中提及的站名。
    private val COMIC_WATERMARK = Regex("""(?i)(?:copymanga|manhuagui|irnc\s*参\s*mic)""")
    // OCR can split the logo into letters or read C as E, M as N/RN and I as 1.
    // Only the complete, distinctive wordmark is safe to reject without geometry.
    private val COMIC_LOGO = Regex("""(?i)(?:j(?:m|n|rn)|18)[ce][o0?]m[i1l][ced]""")
    private val LOGO_SEPARATORS = Regex("""[\s·•._‐–—\-\u200B]+""")
    private val LOGO_PART = Regex("""(?:mcmi|[?]mic|[mn][ce][o0]m[i1l][ced]|j(?:m|n|rn)[ce][o0]?|[ce]?[o0@]?m[i1l][ced]?|nic)""")
    private fun isComicWatermark(text: String): Boolean =
        COMIC_WATERMARK.matches(text) ||
            (text.length in 6..32 && COMIC_LOGO.matches(text.replace(LOGO_SEPARATORS, "")))

    internal fun isStandaloneComicMark(raw: String): Boolean = isComicWatermark(normalizeForMatch(raw.trim()))
    // 只匹配整框已知残片，不用英文词典反推噪声，保留语气词、游戏数值标签 HP/MP/LV 等。
    private val LATIN_FRAGMENTS = setOf("nc", "mc", "ic", "jm", "co", "cm", "cc", "jp", "cn")
    private val SITE_FRAGMENTS = setOf("nc", "mc", "ic", "jm", "co", "omic", "comic")
    private val ENGLISH_WORD = Regex("""\b[A-Za-z]{2,}\b""")
    // j/i、m/rn、i/l/1 混淆时仍要求保留站标两端的特征，不能泛化为任意拉丁字母夹汉字。
    private val COMIC_WATERMARK_FRAGMENT = Regex("""(?i)(?:[ji](?:m|rn)c|18c)\s*[\u3400-\u9fff]\s*m[il1]c""")
    private val CHROME_ICON_ONLY_REGEX = Regex(
        """^[\s×✕✖✗↻↺⟳⋮⋯≡☰←→↑↓‹›«»⌂🔒🔓ⓘℹ⊕⊞□▢▣◉◎•·|/\\+]+$"""
    )
    private val LEADING_CHROME_GLYPHS = Regex("""^[\s🔒🔓ⓘℹ★☆↻↺⟳⋮⋯≡☰←→↑↓‹›«»⌂×✕•·◉◎+|\\]+""")
    private val TRAILING_CHROME_GLYPHS = Regex("""[\s★☆↻↺⟳⋮⋯≡☰←→↑↓‹›«»⌂×✕•·◉◎+|\\]+$""")
    private val TRAILING_TAB_BADGE_REGEX = Regex("""\s+\d{1,2}$""")
    private val MULTI_DOT_OCR_SPACE_REGEX = Regex("""\s*\.\s*""")
    private val SLASH_OCR_SPACE_REGEX = Regex("""\s*/\s*""")

    /**
     * 计算当前帧的有效阅读区（将 `safeScreenBounds` 映射到帧像素坐标并与 `contentBoundsInFrame` 求交）。
     */
    fun computeEffectiveReadingBounds(meta: FrameCaptureMetadata): PixelBox {
        val frameBounds = PixelBox(0, 0, meta.captureWidth.coerceAtLeast(0), meta.captureHeight.coerceAtLeast(0))
        val content = if (!frameBounds.isEmpty) {
            meta.contentBoundsInFrame.intersect(frameBounds) ?: frameBounds
        } else {
            meta.contentBoundsInFrame
        }
        if (meta.screenWidth <= 0 || meta.screenHeight <= 0 || meta.safeScreenBounds.isEmpty) {
            return content
        }
        val sx = content.width.toDouble() / meta.screenWidth.toDouble()
        val sy = content.height.toDouble() / meta.screenHeight.toDouble()
        val safeInFrame = PixelBox(
            left = (content.left + meta.safeScreenBounds.left * sx).roundToInt(),
            top = (content.top + meta.safeScreenBounds.top * sy).roundToInt(),
            right = (content.left + meta.safeScreenBounds.right * sx).roundToInt(),
            bottom = (content.top + meta.safeScreenBounds.bottom * sy).roundToInt()
        )
        return content.intersect(safeInFrame) ?: content
    }

    /**
     * 在组装任何翻译请求（批量、单条、重试、缓存查询/写入）之前过滤整帧候选区域。
     */
    fun filterRegionsForTranslation(
        regions: List<TextRegion>,
        meta: FrameCaptureMetadata,
        excludedOverlayBoxes: List<PixelBox> = emptyList(),
        isOnlineTarget: Boolean = true,
        image: ArgbImage? = null
    ): ContentFilterResult {
        val readingBounds = computeEffectiveReadingBounds(meta)
        val translatable = ArrayList<TextRegion>(regions.size)
        val filtered = ArrayList<FilteredRegionEntry>()
        val displayList = ArrayList<TextRegion>(regions.size)

        val decisions = regions.map { region ->
            val spatialDecision = classifyRegion(
                region = region,
                meta = meta,
                excludedOverlayBoxes = excludedOverlayBoxes,
                isOnlineTarget = isOnlineTarget,
                image = image,
                allRegions = regions
            )
            // 保证文字与视觉边界使用同一组非正文判定。只有页码可以由气泡证据推翻。
            if (spatialDecision.keepForTranslation && isOnlineTarget) {
                val text = region.mergedSourceText.ifBlank { region.rawOcrText }
                val fallback = classifyTextOnly(text)
                if (fallback.category == ContentFilterCategory.READER_PAGE_NUMBER) spatialDecision else fallback
            } else spatialDecision
        }

        // 仅正文参与整页保护。若全页都贴边，仅拦截有明确断笔的框，不能靠一片白底清空整页。
        val edges = regions.mapIndexed { index, region ->
            if (decisions[index].keepForTranslation) edgeEvidence(region, readingBounds, image) else null
        }
        val hasCompleteBody = EdgeEvidence.CLEAR in edges
        for ((index, region) in regions.withIndex()) {
            val edge = edges[index]
            val decision = if (edge == EdgeEvidence.CUT_INK || (edge == EdgeEvidence.POSSIBLE && hasCompleteBody)) {
                ContentFilterDecision(ContentFilterCategory.EDGE_CLIPPED_INCOMPLETE, "视口边缘未显示完整，暂不翻译")
            } else decisions[index]
            if (decision.keepForTranslation) {
                translatable.add(region)
                displayList.add(region)
            } else {
                val existingDiag = region.diagnostics ?: RegionDiagnostics()
                val updatedDiag = existingDiag.copy(
                    filterCategory = decision.category.code,
                    protectionReason = "pre_filter:${decision.category.code}",
                    outcomeDetail = "已过滤未送译（${decision.category.displayName}：${decision.reason}）",
                    tracePipelineSummary = "过滤未送译:${decision.category.code}"
                )
                // 不擦除原画、不发往翻译引擎、不计入翻译成功数；原文仅留在本地调试对象中。
                val marked = region.copy(
                    translatedText = "",
                    sentToTranslatorText = "",
                    rawTranslatedText = "",
                    translationFromCache = false,
                    translationEngineId = null,
                    bubbleBoundsInFrame = null,
                    bubbleMask = null,
                    glyphMask = null,
                    typesetBoundsInFrame = null,
                    status = RegionStatus.FILTERED_NON_BODY,
                    fallbackReason = if (decision.category == ContentFilterCategory.EDGE_CLIPPED_INCOMPLETE) {
                        decision.reason
                    } else "${decision.category.displayName}（${decision.reason}）",
                    diagnostics = updatedDiag
                )
                filtered.add(FilteredRegionEntry(marked, decision.category, decision.reason))
                displayList.add(marked)
            }
        }

        return ContentFilterResult(
            translatableRegions = translatable,
            filteredEntries = filtered,
            effectiveReadingBoundsInFrame = readingBounds,
            allRegionsForDisplay = displayList,
            visionReadingBoundsInFrame = if (isOnlineTarget) {
                visionBounds(meta, translatable, filtered)
            } else null
        )
    }

    private enum class EdgeEvidence { CLEAR, POSSIBLE, CUT_INK }

    private fun edgeEvidence(region: TextRegion, viewport: PixelBox, image: ArgbImage?): EdgeEvidence {
        val box = region.sourceBoundsInFrame.intersect(viewport) ?: return EdgeEvidence.CLEAR
        val topGap = box.top - viewport.top
        val bottomGap = viewport.bottom - box.bottom
        if (min(topGap, bottomGap) > 24) return EdgeEvidence.CLEAR
        // 缺少有效像素时，极窄间隙仅作弱证据，仍需同页存在其他完整正文。
        if (image == null || viewport.intersect(PixelBox(0, 0, image.width, image.height)) != viewport) {
            return if (min(topGap, bottomGap) <= TIGHT_EDGE_GAP_PX) EdgeEvidence.POSSIBLE else EdgeEvidence.CLEAR
        }

        // 竖排列框优先，sourceLineBoxesInFrame 默认可能只有合并后的大框。
        val thicknesses = region.columnBoxesInOrder.ifEmpty { region.sourceLineBoxesInFrame }
            .filterNot { it.isEmpty }.map { min(it.width, it.height) }.sorted()
        val lineThickness = thicknesses.getOrNull(thicknesses.size / 2) ?: min(box.width, box.height)
        val edgeTol = max(6, (lineThickness * 0.35f).roundToInt()).coerceAtMost(24)
        val top = if (topGap <= edgeTol) {
            probeEdge(image, viewport, box, viewport.top, 1, topGap)
        } else EdgeEvidence.CLEAR
        val bottom = if (bottomGap <= edgeTol) {
            probeEdge(image, viewport, box, viewport.bottom - 1, -1, bottomGap)
        } else EdgeEvidence.CLEAR
        return maxOf(top, bottom)
    }

    /** 从视口边缘向内扫描。gap 是字框外的像素行数，底边坐标已转为闭区间。 */
    private fun probeEdge(
        image: ArgbImage,
        viewport: PixelBox,
        box: PixelBox,
        edgeY: Int,
        inward: Int,
        gap: Int
    ): EdgeEvidence {
        fun brightness(x: Int, y: Int): Int {
            val p = image.getPixel(x, y)
            return ((p ushr 16 and 255) * 77 + (p ushr 8 and 255) * 150 + (p and 255) * 29) ushr 8
        }

        // 字框内部稀疏采样取中位数，避免把框外分镜或气泡边线当成文字底色。
        val samples = IntArray(9 * 5) { i ->
            val x = box.left + (2 * (i % 9) + 1) * box.width / 18
            val y = box.top + (2 * (i / 9) + 1) * box.height / 10
            brightness(x, y)
        }
        samples.sort()
        val background = samples[samples.size / 2]
        val rimRows = min(TIGHT_EDGE_GAP_PX, if (gap > 0) gap else box.height)
        // A resampled viewport can darken its outer rows across unrelated panels and bubbles.
        // Compare four distant spans to an inner row so a local bubble outline still counts.
        val shadedRim = BooleanArray(rimRows) { offset ->
            viewport.height > offset + 3 && (0 until 4).all { span ->
                (span * 16 until (span + 1) * 16).count { i ->
                    val x = viewport.left + ((2L * i + 1) * viewport.width / 128).toInt()
                    val y = edgeY + inward * offset
                    brightness(x, y + inward * 3) - brightness(x, y) >= 16
                } >= 10
            }
        }
        fun usable(offset: Int) = !shadedRim.getOrElse(offset) { false }
        fun contrast(x: Int, offset: Int) = abs(brightness(x, edgeY + inward * offset) - background)
        fun crossesOutline(x: Int) = (0 until gap).any { usable(it) && contrast(x, it) >= 90 }

        fun hasOutlineSupport(from: Int, to: Int): Boolean {
            if (gap > TIGHT_EDGE_GAP_PX) return true
            val supportingColumns = (from until to).count { x ->
                val line = (0 until gap).firstOrNull { usable(it) && contrast(x, it) >= 90 }
                line != null && (0 until line).any { usable(it) && contrast(x, it) <= 32 }
            }
            if (supportingColumns * 2 >= to - from) return true
            // A local outline on the last visible row can have no outside pixels. Look
            // for both a lighter/darker inner margin and continuation past the OCR box.
            val step = max(1, min(3, box.width / 12))
            val left = box.left - step
            val right = box.right - 1 + step
            if (left < viewport.left || right >= viewport.right || !crossesOutline(left) || !crossesOutline(right)) {
                return false
            }
            return (from until to).count { x ->
                contrast(x, gap) <= 32 || (box.height >= 2 && contrast(x, gap + 1) <= 32)
            } * 2 >= to - from
        }

        // 只剩 1–3 行时，单字的一横就能占满中央半幅，需跨过大部分字框才算闭合边。
        val inset = if (gap <= TIGHT_EDGE_GAP_PX) 0 else box.width / 4
        val bandWidth = box.width - 2 * inset
        var uniformColumns = 0
        var borderRun = 0
        for (x in box.left + inset until box.right - inset) {
            var maxContrast = 0
            for (offset in 0 until max(1, gap)) {
                if (usable(offset)) maxContrast = max(maxContrast, contrast(x, offset))
            }
            // 连续多列都穿过边线即可，允许弧形轮廓落在不同的行。闭合优先于边缘墨迹。
            borderRun = if (maxContrast >= 90) borderRun + 1 else 0
            if (gap > 0 && borderRun >= bandWidth * 0.8f && hasOutlineSupport(x + 1 - borderRun, x + 1)) {
                return EdgeEvidence.CLEAR
            }
            if (maxContrast <= 32) uniformColumns++
        }

        // 只在最外侧 1–3 行找断笔，排除孤立坏点和留有空隙时字框内的正常笔画。
        for (offset in 0 until rimRows) {
            if (!usable(offset)) continue
            var previousInk = false
            for (x in box.left until box.right) {
                val ink = contrast(x, offset) >= 90
                if (ink && (previousInk || (offset > 0 && usable(offset - 1) && contrast(x, offset - 1) >= 90))) {
                    return EdgeEvidence.CUT_INK
                }
                previousInk = ink
            }
        }
        if (gap <= TIGHT_EDGE_GAP_PX && background >= 205 && shadedRim.any { it }) {
            // In a shaded rim absolute contrast measures the resampling border itself.
            // Use the local row's bright background and require the same ink to cross
            // from the inside of the OCR box to the actual viewport edge.
            val rowBackgrounds = IntArray(gap + 1) { offset ->
                IntArray(box.width) { x -> brightness(box.left + x, edgeY + inward * offset) }
                    .apply { sort() }[box.width * 3 / 4]
            }
            var run = 0
            for (x in box.left until box.right) {
                val continuousInk = rowBackgrounds.indices.all { offset ->
                    rowBackgrounds[offset] - brightness(x, edgeY + inward * offset) >= 48
                }
                run = if (continuousInk) run + 1 else 0
                if (run >= 2) return EdgeEvidence.CUT_INK
            }
        }
        if (gap <= TIGHT_EDGE_GAP_PX) return EdgeEvidence.POSSIBLE
        return if ((background >= 205 || background <= 45) && uniformColumns >= bandWidth * 0.85f) {
            EdgeEvidence.POSSIBLE
        } else EdgeEvidence.CLEAR
    }

    private fun visionBounds(
        meta: FrameCaptureMetadata,
        body: List<TextRegion>,
        filtered: List<FilteredRegionEntry>
    ): PixelBox? {
        val content = meta.contentBoundsInFrame
        val safe = meta.safeScreenBounds
        val frame = PixelBox(0, 0, meta.captureWidth, meta.captureHeight)
        val screen = PixelBox(0, 0, meta.screenWidth, meta.screenHeight)
        if (body.isEmpty() || frame.intersect(content) != content || screen.intersect(safe) != safe) return null

        // 向内取整，避免把一个缩放后的系统栏边缘像素带入 JPEG。
        val sx = content.width.toDouble() / screen.width
        val sy = content.height.toDouble() / screen.height
        val bounds = PixelBox(
            content.left + kotlin.math.ceil(safe.left * sx).toInt(),
            content.top + kotlin.math.ceil(safe.top * sy).toInt(),
            content.left + kotlin.math.floor(safe.right * sx).toInt(),
            content.top + kotlin.math.floor(safe.bottom * sy).toInt()
        )
        if (bounds.isEmpty) return null
        val boxes = body.map { it.sourceBoundsInFrame }
        if (boxes.any { it.intersect(bounds) != it }) return null
        val first = boxes.minOf { it.top }
        val last = boxes.maxOf { it.bottom }
        // 保留正文附近的画面，避免 OCR 漏读工具栏时无条件发送整屏。
        val margin = (bounds.height * 0.04f).roundToInt()
        var top = max(bounds.top, first - margin)
        var bottom = min(bounds.bottom, last + margin)
        for (entry in filtered) {
            if (!entry.category.requiresVisionExclusion) continue
            val box = entry.region.sourceBoundsInFrame
            if (box.isEmpty) return null
            if (box.intersect(bounds) == null) continue
            // OCR 给出的是字框，额外留出上下内边距。中间有遮挡无法用单个矩形排除。
            val pad = max(1, box.height / 2)
            when {
                box.bottom <= first -> top = max(top, box.bottom + pad)
                box.top >= last -> bottom = min(bottom, box.top - pad)
                else -> return null
            }
        }
        if (top > first || bottom < last) return null
        return bounds.copy(top = top, bottom = bottom)
    }

    /**
     * 对单个 [TextRegion] 执行几何 + 文本 + 局部气泡上下文联合分类。
     */
    fun classifyRegion(
        region: TextRegion,
        meta: FrameCaptureMetadata,
        excludedOverlayBoxes: List<PixelBox> = emptyList(),
        isOnlineTarget: Boolean = true,
        image: ArgbImage? = null,
        allRegions: List<TextRegion> = listOf(region)
    ): ContentFilterDecision {
        val rawText = region.mergedSourceText.ifBlank { region.rawOcrText }.trim()
        if (rawText.isEmpty()) {
            return ContentFilterDecision(ContentFilterCategory.WATERMARK_OR_CHROME_NOISE, "空白文本")
        }
        val text = normalizeForMatch(rawText)
        val box = region.sourceBoundsInFrame
        val contentBounds = computeContentBounds(meta)
        val readingBounds = computeEffectiveReadingBounds(meta)

        // 1. 自有浮层/悬浮球重叠区域排除
        if (overlapsExcludedOverlay(box, excludedOverlayBoxes)) {
            return ContentFilterDecision(
                ContentFilterCategory.APP_OWN_UI,
                "与本应用悬浮球或控制条几何重叠"
            )
        }
        if (isAppOwnPhrase(text)) {
            return ContentFilterDecision(
                ContentFilterCategory.APP_OWN_UI,
                "匹配本应用自有界面文案"
            )
        }

        // 2. 系统状态栏 / 导航栏 / 刘海安全区外区域
        val hasReducedSafeBounds = !readingBounds.isEmpty &&
            (readingBounds.top > contentBounds.top ||
                readingBounds.bottom < contentBounds.bottom ||
                readingBounds.left > contentBounds.left ||
                readingBounds.right < contentBounds.right)
        if (hasReducedSafeBounds && isOutsideReadingBounds(box, readingBounds)) {
            return ContentFilterDecision(
                ContentFilterCategory.SYSTEM_BAR_OR_NAV_CONTROL,
                "位于系统安全显示区外（状态栏/导航栏/刘海区）"
            )
        }

        val frameH = readingBounds.height.coerceAtLeast(contentBounds.height).coerceAtLeast(1)
        val frameW = readingBounds.width.coerceAtLeast(contentBounds.width).coerceAtLeast(1)
        val topRef = readingBounds.top
        val bottomRef = readingBounds.bottom

        val inTopSystemStrip = box.centerY <= topRef + frameH * TOP_SYSTEM_STRIP_RATIO &&
            box.height <= frameH * CHROME_MAX_LINE_HEIGHT_RATIO
        val inTopBrowserChrome = box.centerY <= topRef + frameH * TOP_BROWSER_CHROME_RATIO &&
            box.height <= frameH * CHROME_MAX_LINE_HEIGHT_RATIO
        val inBottomChrome = box.centerY >= bottomRef - frameH * BOTTOM_CHROME_RATIO &&
            box.height <= frameH * CHROME_MAX_LINE_HEIGHT_RATIO
        val inAnyEdgeBand = inTopBrowserChrome || inBottomChrome
        val inCornerOrSideEdge = inAnyEdgeBand ||
            box.right <= readingBounds.left + frameW * SIDE_MARGIN_RATIO ||
            box.left >= readingBounds.right - frameW * SIDE_MARGIN_RATIO

        // 3. 顶部/底部系统状态栏特征（适配全面屏截图里状态栏被画进 contentBounds 的情况；短日期仅限顶部状态栏，避免误伤底部阅读器页码 12/36）
        if (isSystemStatusBarText(text, inTopSystemStrip || inBottomChrome, allowShortDate = inTopSystemStrip)) {
            return ContentFilterDecision(
                ContentFilterCategory.SYSTEM_BAR_OR_NAV_CONTROL,
                "匹配系统状态栏时间/电量/信号/运营商特征"
            )
        }

        // 4. 阅读器页码 / 进度指示（优先于网址/疑似截断域名检测，避免 "P.12" 在边缘带被误归为截断网址）
        val pageDecision = classifyPageCounter(text, inAnyEdgeBand, inCornerOrSideEdge)
        if (pageDecision != null && !hasBubbleContext(region, image)) {
            return pageDecision
        }

        if (isComicWatermark(text)) {
            return ContentFilterDecision(ContentFilterCategory.WATERMARK_OR_CHROME_NOISE, "独立漫站水印")
        }
        if (isFaintLogoPart(text, region, readingBounds, image, allRegions)) {
            return ContentFilterDecision(ContentFilterCategory.SITE_WATERMARK_OR_PROMO, "侧边半透明站标或拆分残片")
        }
        if (text.length in 1..5 && text.all { it in 'A'..'Z' || it in 'a'..'z' }) {
            val token = text.lowercase()
            val atSide = box.centerX <= readingBounds.left + readingBounds.width * WATERMARK_EDGE_RATIO ||
                box.centerX >= readingBounds.right - readingBounds.width * WATERMARK_EDGE_RATIO
            if (atSide && token in SITE_FRAGMENTS && !box.isEmpty &&
                box.height <= frameH * WATERMARK_MAX_HEIGHT_RATIO && box.width >= box.height * 1.4f &&
                (token.length == 2 || !hasBubbleContext(region, image))
            ) {
                return ContentFilterDecision(ContentFilterCategory.SITE_WATERMARK_OR_PROMO, "侧边低矮漫站水印残片")
            }
            if (token in LATIN_FRAGMENTS) return latinNoise()
            if (token.length == 1) {
                val inSpeech = (token == "i" || token == "a") && hasBubbleContext(region, image)
                if (!inSpeech && (atSide || inAnyEdgeBand || !hasNearbyEnglish(region, allRegions))) {
                    return latinNoise()
                }
            }
        }
        if (COMIC_WATERMARK_FRAGMENT.matches(text) && !box.isEmpty &&
            box.width >= box.height && box.width <= frameW * 0.36f && box.height <= frameH * 0.055f &&
            (inAnyEdgeBand || box.left <= readingBounds.left + frameW * SIDE_MARGIN_RATIO ||
                box.right >= readingBounds.right - frameW * SIDE_MARGIN_RATIO || nearPanelBorder(image, box)) &&
            !hasBubbleContext(region, image)
        ) {
            return ContentFilterDecision(ContentFilterCategory.WATERMARK_OR_CHROME_NOISE, "分镜边缘的漫站水印误识")
        }

        // 5. 网址、域名、浏览器地址栏与保守的疑似地址判定
        val urlDecision = classifyUrlOrAddress(
            text = text,
            inChromeBand = inAnyEdgeBand,
            isOnlineTarget = isOnlineTarget
        )
        if (urlDecision != null) {
            return urlDecision
        }

        // 6. 浏览器/阅读器顶部或底部工具栏提示词与纯图标噪声
        if (inAnyEdgeBand && isChromeHintPhrase(text)) {
            return ContentFilterDecision(
                ContentFilterCategory.ADDRESS_BAR_OR_BROWSER_CHROME,
                "位于阅读器顶部/底部控件带且匹配 UI 提示文案"
            )
        }
        if (inAnyEdgeBand && CHROME_ICON_ONLY_REGEX.matches(text)) {
            return ContentFilterDecision(
                ContentFilterCategory.WATERMARK_OR_CHROME_NOISE,
                "位于顶部/底部控件带的纯 UI 图标符号噪声"
            )
        }

        // 7. 边缘版权/水印文案
        if ((inAnyEdgeBand || inCornerOrSideEdge) && WATERMARK_COPYRIGHT_REGEX.matches(text)) {
            return ContentFilterDecision(
                ContentFilterCategory.WATERMARK_OR_CHROME_NOISE,
                "位于边缘区域的版权或水印声明"
            )
        }

        // 8. 拟声词旁独立成框的笔画碎片。无图时只处理极小框，不对纯文本请求应用此规则。
        if (STROKE_FRAGMENT.matches(text) && !box.isEmpty &&
            region.sourceLineBoxesInFrame.size <= 1 && region.columnBoxesInOrder.size <= 1 &&
            (image != null || (box.width <= frameW * 0.03f && box.height <= frameH * 0.02f)) &&
            !hasBubbleContext(region, image)
        ) {
            return ContentFilterDecision(ContentFilterCategory.WATERMARK_OR_CHROME_NOISE, "气泡外孤立笔画误识")
        }

        // 9. 独立背景门牌 / 房间编号（绝不全局按数字过滤！）
        if (isStandaloneDoorplateCandidate(region, text, box, frameW, frameH, image, allRegions)) {
            return ContentFilterDecision(
                ContentFilterCategory.STANDALONE_DOORPLATE_OR_SIGN_NUMBER,
                "孤立 1–3 位数字且缺乏闭合对白气泡上下文（疑似背景门牌/编号）"
            )
        }

        return ContentFilterDecision(ContentFilterCategory.KEEP, "保留为正文候选")
    }

    /**
     * 无几何元数据时的保守文本级兜底判定（供 `ConfigurableApiTranslator` / `TranslatorRegistry` 纵深防御）。
     *
     * 注意：无几何上下文时绝不全局拦截纯数字（如 `"42"`）或短外文（如 `"No!"`、`"はい"`），
     * 拉丁残片仅拦截已知双字母组合，单字母与 comic 等依赖位置和上下文的判定只在区域阶段执行。
     */
    fun classifyTextOnly(
        text: String,
        isOnlineTarget: Boolean = true
    ): ContentFilterDecision {
        val raw = text.trim()
        if (raw.isEmpty()) {
            return ContentFilterDecision(ContentFilterCategory.WATERMARK_OR_CHROME_NOISE, "空白文本")
        }
        val normalized = normalizeForMatch(raw)
        if (isAppOwnPhrase(normalized)) {
            return ContentFilterDecision(ContentFilterCategory.APP_OWN_UI, "匹配本应用自有界面文案")
        }
        if (COMPOSITE_STATUS_BAR_REGEX.matches(normalized)) {
            return ContentFilterDecision(ContentFilterCategory.SYSTEM_BAR_OR_NAV_CONTROL, "复合系统状态栏文本")
        }
        if (isComicWatermark(normalized)) {
            return ContentFilterDecision(ContentFilterCategory.WATERMARK_OR_CHROME_NOISE, "独立漫站水印")
        }
        if (normalized.length == 2 && normalized.lowercase() in LATIN_FRAGMENTS) return latinNoise()
        val urlDecision = classifyUrlOrAddress(
            text = normalized,
            inChromeBand = false,
            isOnlineTarget = isOnlineTarget
        )
        if (urlDecision != null) return urlDecision
        val pageDecision = classifyPageCounter(
            text = normalized,
            inAnyEdgeBand = false,
            inCornerOrSideEdge = false
        )
        if (pageDecision != null) return pageDecision
        if (WATERMARK_COPYRIGHT_REGEX.matches(normalized)) {
            return ContentFilterDecision(ContentFilterCategory.WATERMARK_OR_CHROME_NOISE, "版权或水印声明")
        }
        return ContentFilterDecision(ContentFilterCategory.KEEP, "保留为正文候选")
    }

    /**
     * 纵深防御：在缓存查询/存储及远程/离线批处理前过滤 `List<TranslationItem>`。
     */
    fun filterOutboundItems(
        items: List<TranslationItem>,
        meta: FrameCaptureMetadata? = null,
        excludedOverlayBoxes: List<PixelBox> = emptyList(),
        isOnlineTarget: Boolean = true,
        regionById: Map<String, TextRegion> = emptyMap(),
        image: ArgbImage? = null
    ): OutboundItemFilterResult {
        val allowed = ArrayList<TranslationItem>(items.size)
        val blocked = ArrayList<BlockedOutboundItem>()
        val allRegions = if (regionById.isNotEmpty()) regionById.values.toList() else emptyList()

        items.forEachIndexed { index, item ->
            val region = regionById[item.regionId]?.takeIf {
                it.mergedSourceText.ifBlank { it.rawOcrText }.trim() == item.text
            }
            val decision = if (region != null && meta != null) {
                classifyRegion(
                    region = region,
                    meta = meta,
                    excludedOverlayBoxes = excludedOverlayBoxes,
                    isOnlineTarget = isOnlineTarget,
                    image = image,
                    allRegions = allRegions
                )
            } else {
                classifyOutboundText(item.text, item, isOnlineTarget)
            }
            if (decision.keepForTranslation) {
                allowed.add(if (region != null && meta != null) item.withBubbleEvidence() else item)
            } else {
                blocked.add(BlockedOutboundItem(index, item, decision))
            }
        }
        return OutboundItemFilterResult(allowed, blocked)
    }

    /**
     * 纵深防御：在 `ConfigurableApiTranslator.translateBatch` 发送 HTTP 请求前清洗 `TranslationRequest`。
     * 同时覆盖批量、单条与任何上游重试路径。
     */
    fun sanitizeRequestForOnline(
        request: TranslationRequest,
        meta: FrameCaptureMetadata? = null,
        excludedOverlayBoxes: List<PixelBox> = emptyList(),
        regionById: Map<String, TextRegion> = emptyMap(),
        image: ArgbImage? = null
    ): SanitizedTranslationRequest {
        val keptTexts = ArrayList<String>(request.texts.size)
        val alignedItems = request.items.takeIf { items ->
            items.size == request.texts.size && items.indices.all { items[it].text == request.texts[it] }
        }
        val keptItems = if (alignedItems != null) ArrayList<TranslationItem>(alignedItems.size) else null
        val keptIndices = ArrayList<Int>(request.texts.size)
        val blockedByIndex = LinkedHashMap<Int, ContentFilterDecision>()
        val allRegions = if (regionById.isNotEmpty()) regionById.values.toList() else emptyList()

        request.texts.forEachIndexed { index, text ->
            val item = alignedItems?.get(index)
            val region = item?.takeIf { it.text == text }?.let { regionById[it.regionId] }?.takeIf {
                it.mergedSourceText.ifBlank { it.rawOcrText }.trim() == text
            }
            val decision = if (region != null && meta != null) {
                classifyRegion(
                    region = region,
                    meta = meta,
                    excludedOverlayBoxes = excludedOverlayBoxes,
                    isOnlineTarget = true,
                    image = image,
                    allRegions = allRegions
                )
            } else {
                classifyOutboundText(text, item, isOnlineTarget = true)
            }
            if (decision.keepForTranslation) {
                keptTexts.add(text)
                if (item != null && keptItems != null) {
                    keptItems.add(if (region != null && meta != null) item.withBubbleEvidence() else item)
                }
                keptIndices.add(index)
            } else {
                blockedByIndex[index] = decision
            }
        }

        val sanitized = request.copy(
            texts = keptTexts,
            items = keptItems.orEmpty(),
            // A history page is one paired user/assistant turn. Dropping the pair
            // avoids reintroducing filtered text or misaligning its response IDs.
            historyTurns = request.historyTurns.filter { turn ->
                turn.items.all { classifyOutboundText(it.text, it, true).keepForTranslation } &&
                    turn.translations.none { isStandaloneComicMark(it.text) }
            },
            visionImageDataUrl = request.visionImageDataUrl?.takeIf { blockedByIndex.isEmpty() }
        )
        return SanitizedTranslationRequest(
            request = sanitized,
            keptIndices = keptIndices,
            blockedByIndex = blockedByIndex
        )
    }

    private fun TranslationItem.withBubbleEvidence(): TranslationItem =
        if (classifyTextOnly(text).category == ContentFilterCategory.READER_PAGE_NUMBER)
            copy(bubbleCounterText = text) else this

    private fun classifyOutboundText(
        text: String,
        item: TranslationItem?,
        isOnlineTarget: Boolean
    ): ContentFilterDecision {
        val decision = classifyTextOnly(text, isOnlineTarget)
        if (decision.category == ContentFilterCategory.READER_PAGE_NUMBER &&
            item?.bubbleCounterText == text && item.text == text
        ) return ContentFilterDecision(ContentFilterCategory.KEEP, "气泡中已确认的正文")
        return decision
    }

    /**
     * 过滤项严禁计入有效翻译成功数。
     */
    fun isCountableTranslatedSuccess(region: TextRegion): Boolean =
        region.status != RegionStatus.FILTERED_NON_BODY &&
            region.status != RegionStatus.FALLBACK_TRANSLATION_FAILED &&
            region.translatedText.isNotBlank()

    /**
     * 统计有效翻译成功数（排除已过滤非正文项与翻译失败项）。
     */
    fun countTranslatedSuccess(regions: List<TextRegion>): Int =
        regions.count(::isCountableTranslatedSuccess)

    /**
     * 过滤项严禁触发原画擦除。
     */
    fun shouldEraseRegion(region: TextRegion): Boolean =
        region.status != RegionStatus.FILTERED_NON_BODY

    private fun computeContentBounds(meta: FrameCaptureMetadata): PixelBox {
        val full = PixelBox(0, 0, meta.captureWidth.coerceAtLeast(0), meta.captureHeight.coerceAtLeast(0))
        return if (!full.isEmpty) meta.contentBoundsInFrame.intersect(full) ?: full else meta.contentBoundsInFrame
    }

    private fun overlapsExcludedOverlay(box: PixelBox, excludedBoxes: List<PixelBox>): Boolean {
        if (box.isEmpty || excludedBoxes.isEmpty()) return false
        val boxArea = box.width.toLong() * box.height.toLong()
        if (boxArea <= 0L) return false
        for (excluded in excludedBoxes) {
            if (excluded.isEmpty) continue
            val inter = box.intersect(excluded) ?: continue
            val interArea = inter.width.toLong() * inter.height.toLong()
            if (interArea.toFloat() / boxArea.toFloat() >= OVERLAY_OVERLAP_RATIO) return true
            if (box.centerX in excluded.left..excluded.right &&
                box.centerY in excluded.top..excluded.bottom
            ) {
                return true
            }
        }
        return false
    }

    private fun isOutsideReadingBounds(box: PixelBox, readingBounds: PixelBox): Boolean {
        if (box.isEmpty || readingBounds.isEmpty) return false
        if (box.centerY < readingBounds.top || box.centerY > readingBounds.bottom ||
            box.centerX < readingBounds.left || box.centerX > readingBounds.right
        ) {
            return true
        }
        val inter = box.intersect(readingBounds) ?: return true
        val totalArea = box.width.toLong() * box.height.toLong()
        if (totalArea <= 0L) return false
        val insideArea = inter.width.toLong() * inter.height.toLong()
        val outsideRatio = 1f - (insideArea.toFloat() / totalArea.toFloat())
        return outsideRatio >= OUTSIDE_SAFE_BOUNDS_RATIO
    }

    private fun isAppOwnPhrase(text: String): Boolean {
        if (text.length < 4) return false
        return APP_OWN_PHRASES.any { text.contains(it, ignoreCase = true) }
    }

    private fun isChromeHintPhrase(text: String): Boolean {
        val lower = text.lowercase()
        return CHROME_HINT_PHRASES.any { lower == it || (lower.length <= 28 && lower.contains(it)) }
    }

    private fun isSystemStatusBarText(
        text: String,
        inStatusEdge: Boolean,
        allowShortDate: Boolean = false
    ): Boolean {
        if (COMPOSITE_STATUS_BAR_REGEX.matches(text)) return true
        if (!inStatusEdge) return false
        if (CLOCK_REGEX.matches(text)) return true
        if (BATTERY_REGEX.matches(text)) return true
        if (SIGNAL_TOKEN_REGEX.matches(text)) return true
        if (allowShortDate && SHORT_DATE_REGEX.matches(text)) return true
        if (text.lowercase() in CARRIER_LABELS) return true
        // 状态栏被 OCR 拼成多段短 token（如 "10:55  98%"、"5G 100%"、"10:55 4G"）
        val tokens = text.split(Regex("""[\s|·•]+""")).filter { it.isNotEmpty() }
        if (tokens.size in 2..6) {
            val statusTokenCount = tokens.count { tok ->
                CLOCK_REGEX.matches(tok) ||
                    BATTERY_REGEX.matches(tok) ||
                    SIGNAL_TOKEN_REGEX.matches(tok) ||
                    (allowShortDate && SHORT_DATE_REGEX.matches(tok)) ||
                    tok.lowercase() in CARRIER_LABELS
            }
            if (statusTokenCount >= 2 && statusTokenCount == tokens.size) return true
        }
        return false
    }

    // OCR often inserts spaces around the separators in a printed contact line.
    // Keep the whole contact local even when a translated heading precedes it.
    private val contactEmail = Regex(
        """(?i)[a-z0-9_+%-]\s*@\s*[a-z0-9-]{1,63}(?:\s*[.。]\s*[a-z0-9-]{1,63})*\s*[.。]\s*[a-z]{2,24}(?![a-z])"""
    )

    private fun classifyUrlOrAddress(
        text: String,
        inChromeBand: Boolean,
        isOnlineTarget: Boolean
    ): ContentFilterDecision? {
        val stripped = stripChromeWrappers(text)
        if (stripped.isEmpty()) return null

        val compactForUrl = compactOcrUrlWhitespace(stripped)
        val chromeCategory = if (inChromeBand) {
            ContentFilterCategory.ADDRESS_BAR_OR_BROWSER_CHROME
        } else {
            ContentFilterCategory.UI_URL_OR_DOMAIN
        }

        // 1. 明确协议头、www.、IPv4 地址、localhost
        if (contactEmail.containsMatchIn(stripped) ||
            EXPLICIT_SCHEME_REGEX.containsMatchIn(compactForUrl) ||
            WWW_DOMAIN_REGEX.containsMatchIn(stripped) ||
            IPV4_HOST_REGEX.containsMatchIn(compactForUrl) ||
            LOCALHOST_REGEX.containsMatchIn(compactForUrl)
        ) {
            return ContentFilterDecision(
                chromeCategory,
                if (inChromeBand) "顶部/底部地址栏包含明确 URL/IP" else "包含明确 URL 协议头/www/IP/邮箱"
            )
        }

        // 2. 纯路径形式（如 example/chapter/12），要求至少两级斜杠且无自然语言空格
        if (!compactForUrl.contains(' ') && SLASH_PATH_ONLY_REGEX.matches(compactForUrl)) {
            if (inChromeBand) {
                return ContentFilterDecision(
                    ContentFilterCategory.ADDRESS_BAR_OR_BROWSER_CHROME,
                    "浏览器地址栏带包含路径型字符串"
                )
            }
            if (isOnlineTarget) {
                return ContentFilterDecision(
                    ContentFilterCategory.UNCERTAIN_UI_ADDRESS,
                    "疑似无协议头的路径型 UI 地址（在线保守拦截）"
                )
            }
        }

        // 3. 域名结构检测（兼容 OCR 在点号/斜杠周围误插空格）
        val matches = DOMAIN_CANDIDATE_REGEX.findAll(stripped).toList()
        for (match in matches) {
            val rawHost = match.groupValues[1]
            val port = match.groupValues[2]
            val pathOrQuery = match.groupValues[3]
            val host = MULTI_DOT_OCR_SPACE_REGEX.replace(rawHost, ".")
            val labels = host.split('.')
            if (labels.size < 2) continue

            // 排除省略号及类似 "sweating..9"
            if (labels.any { it.isEmpty() }) continue

            val firstLabelLower = labels.first().lowercase()
            val tldRaw = labels.last()
            val tldLower = tldRaw.lowercase()
            val prevLabelLower = labels[labels.size - 2].lowercase()

            // 排除纯数字版本号如 "1.2.3" 或 "02.30"
            if (labels.all { it.all(Char::isDigit) }) continue
            if (tldRaw.any(Char::isDigit)) continue
            if (tldLower.length !in 2..15) continue

            // 排除常见称谓/章节缩写（如 "Mr.Tanaka", "Vol.2", "Ch.12"），除非带明确 path/port
            if (pathOrQuery.isEmpty() && port.isEmpty() &&
                labels.size == 2 && firstLabelLower in NON_DOMAIN_PREFIXES
            ) {
                continue
            }

            // 排除英文句号漏空格（如 "Wait.No" / "Hello.World" / "Stop.Please"）：
            // 无 path/port 且非浏览器边缘带且首字母大写且末段首字母也大写的两段式直接跳过
            val looksLikeMissingSpaceSentence = pathOrQuery.isEmpty() && port.isEmpty() &&
                !inChromeBand &&
                labels.size == 2 &&
                tldRaw.first().isUpperCase() &&
                labels[0].first().isUpperCase()
            if (looksLikeMissingSpaceSentence) continue

            val hasPathOrPort = pathOrQuery.isNotEmpty() || port.isNotEmpty() ||
                looksLikeTrailingOcrPath(stripped, match.range.last + 1)
            val isKnownTld = tldLower in KNOWN_TLDS
            val isHighConfidenceTld = tldLower in HIGH_CONFIDENCE_TLDS
            val isMultiSubdomain = labels.size >= 3
            val isWordCountSentence = countNaturalWords(stripped) >= 4 && !inChromeBand

            // 常规对白句子里偶然出现无路径且同形短词的 "Go.in" / "Wait.to" 必须保留
            val ambiguousShortWordTld = tldLower in COMMON_WORD_TLDS &&
                labels.size == 2 &&
                !hasPathOrPort &&
                !inChromeBand

            // 3a. 明确域名（已知高置信 TLD，或带 path/port 的合法域名，或处于浏览器地址栏带）
            if (!isWordCountSentence && (
                    (isKnownTld && hasPathOrPort) ||
                        (isHighConfidenceTld && !ambiguousShortWordTld && (inChromeBand || isMultiSubdomain || !hasSentenceCapitalization(host))) ||
                        (inChromeBand && isKnownTld)
                    )
            ) {
                // 二次防误杀：若 "sweating.me" 之类位于正文多词句中且无 path/port/chrome，则保留
                if (inChromeBand) {
                    return ContentFilterDecision(
                        ContentFilterCategory.ADDRESS_BAR_OR_BROWSER_CHROME,
                        "顶部/底部地址栏包含域名或网址"
                    )
                }
                if (hasPathOrPort || isHighConfidenceTld || isMultiSubdomain) {
                    return ContentFilterDecision(
                        ContentFilterCategory.UI_URL_OR_DOMAIN,
                        "包含明确域名/路径特征"
                    )
                }
            }

            // 3b. 保守原则：不确定是否为 UI 地址时（例如边缘带疑似站点名、或孤立无空格域名样字符串），不自动外发到远端
            val isIsolatedDomainLike = !compactForUrl.contains(' ') ||
                compactForUrl.length <= rawHost.length + pathOrQuery.length + port.length + 4
            if (isOnlineTarget && isIsolatedDomainLike) {
                val unknownTldInChrome = inChromeBand &&
                    tldRaw.all(Char::isLetter) &&
                    tldLower.length in 2..15 &&
                    prevLabelLower !in NON_DOMAIN_PREFIXES
                val uncertainIsolatedHost = !ambiguousShortWordTld &&
                    (isMultiSubdomain || hasPathOrPort || (inChromeBand && isKnownTld) ||
                        (tldRaw.all(Char::isLowerCase) && labels.first().all { it.isLowerCase() || it.isDigit() || it == '-' } &&
                            labels.first().length >= 3 && tldLower.length in 2..15 && firstLabelLower !in NON_DOMAIN_PREFIXES))
                if (unknownTldInChrome || uncertainIsolatedHost) {
                    return ContentFilterDecision(
                        if (inChromeBand) ContentFilterCategory.ADDRESS_BAR_OR_BROWSER_CHROME else ContentFilterCategory.UNCERTAIN_UI_ADDRESS,
                        if (inChromeBand) "浏览器地址栏带包含疑似地址字符串" else "疑似域名/主机地址，按保守策略不自动外发"
                    )
                }
            }
        }

        // 4. 浏览器顶部/底部地址栏带内出现极短残缺域碎片（例如 "m.xxx" / "xxx.c" 被截断）
        if (inChromeBand && isOnlineTarget && !stripped.contains(' ')) {
            val truncatedUrlFragment = Regex("""(?i)^(?:https?[:/]*|www\.|[a-z0-9-]+\.[a-z0-9-]+\.?[a-z0-9/]*)$""")
            if (stripped.contains('.') && truncatedUrlFragment.matches(stripped) &&
                !stripped.contains("..") && !stripped.all { it.isDigit() || it == '.' }
            ) {
                return ContentFilterDecision(
                    ContentFilterCategory.UNCERTAIN_UI_ADDRESS,
                    "浏览器地址栏带疑似截断网址"
                )
            }
        }

        return null
    }

    private fun classifyPageCounter(
        text: String,
        inAnyEdgeBand: Boolean,
        inCornerOrSideEdge: Boolean
    ): ContentFilterDecision? {
        if (EXPLICIT_PAGE_LABEL_REGEX.matches(text)) {
            return ContentFilterDecision(ContentFilterCategory.READER_PAGE_NUMBER, "匹配明确阅读器页码标签")
        }
        val ratioMatch = RATIO_PAGE_COUNTER_REGEX.matchEntire(text)
        if (ratioMatch != null) {
            val current = ratioMatch.groupValues[1].toIntOrNull()
            val total = ratioMatch.groupValues[2].toIntOrNull()
            if (current != null && total != null && current in 1..total && total >= 2) {
                if (inAnyEdgeBand || inCornerOrSideEdge) {
                    return ContentFilterDecision(
                        ContentFilterCategory.READER_PAGE_NUMBER,
                        "位于边缘区域的阅读器页码计数"
                    )
                }
                // 无边缘几何信息时仅拦截分母 >= 13 的典型页码（避开 5/12 等日期或 1/3 小比例）
                if (total >= 13 || current > 12) {
                    return ContentFilterDecision(
                        ContentFilterCategory.READER_PAGE_NUMBER,
                        "匹配典型页码比例格式"
                    )
                }
            }
        }
        if (inAnyEdgeBand && (SHORT_P_SUFFIX_REGEX.matches(text) || DASHED_PAGE_NUMBER_REGEX.matches(text))) {
            return ContentFilterDecision(ContentFilterCategory.READER_PAGE_NUMBER, "位于边缘带的简短页码标记")
        }
        return null
    }

    private fun isStandaloneDoorplateCandidate(
        region: TextRegion,
        normalizedText: String,
        box: PixelBox,
        frameW: Int,
        frameH: Int,
        image: ArgbImage?,
        allRegions: List<TextRegion>
    ): Boolean {
        // 严格要求是孤立纯 1–3 位数字（含补零如 01/02/04）；任何带字母/汉字/假名/句号/感叹号/问号的对白均放行
        if (!STANDALONE_DIGITS_REGEX.matches(normalizedText)) return false

        // 多行组合文本不按门牌过滤
        if (region.sourceLineBoxesInFrame.size > 1 || region.columnBoxesInOrder.size > 1) return false

        // 明确处于已确认的对白气泡内（bubbleMask + bubbleBoundsInFrame），保留正文数字
        if (region.bubbleMask != null && region.bubbleBoundsInFrame != null &&
            region.backgroundKind != BackgroundKind.COMPLEX_OR_UNSAFE
        ) {
            return false
        }

        // 旁白框中的独立数字不随意当门牌丢弃
        if (region.role == RegionRole.NARRATION) return false

        // 若提供了原帧像素，则轻量检查该数字是否被封闭的均匀对白气泡包围
        if (image != null && isInsideEnclosedSpeechBubble(image, box)) {
            return false
        }

        // 巨大数字（如占画面高度 > 6.5% 的特写大号正文或标题）不当作背景小门牌
        val isCompactBadge = box.height <= frameH * DOORPLATE_MAX_HEIGHT_RATIO &&
            box.width <= frameW * DOORPLATE_MAX_WIDTH_RATIO
        if (!isCompactBadge && !normalizedText.startsWith("0")) {
            return false
        }

        // 若与相邻其他多字对白区域高度贴近且可能属于同一气泡，保守保留
        if (isCloseToDialogueRegion(region, box, allRegions)) {
            return false
        }

        return true
    }

    // 内部分镜的右/下框线：在一行字高内，沿线多数采样点应同时出现黑白跃变。
    private fun nearPanelBorder(image: ArgbImage?, box: PixelBox): Boolean {
        if (image == null || box.intersect(PixelBox(0, 0, image.width, image.height)) != box) return false
        fun gray(x: Int, y: Int): Int {
            val p = image.getPixel(x, y)
            return ((p ushr 16 and 255) + (p ushr 8 and 255) + (p and 255)) / 3
        }
        for (offset in 0 until box.height) {
            val x = box.right + offset
            val y = box.bottom + offset
            var horizontal = 0
            var vertical = 0
            for (i in 0 until 12) {
                val sx = box.left + i * box.width / 12
                val sy = box.top + i * box.height / 12
                if (y + 1 < image.height && abs(gray(sx, y) - gray(sx, y + 1)) >= 150) horizontal++
                if (x + 1 < image.width && abs(gray(x, sy) - gray(x + 1, sy)) >= 150) vertical++
            }
            if (horizontal >= 10 || vertical >= 10) return true
        }
        return false
    }

    /**
     * A clipped logo can be a real name or a short word. Require a small, flat edge
     * box outside a speech bubble plus pixel or adjoining-logo evidence. Scrolling
     * can put a page seam anywhere vertically. Never apply this to bare API text.
     */
    private fun isFaintLogoPart(
        text: String, region: TextRegion, bounds: PixelBox, image: ArgbImage?, regions: List<TextRegion>
    ): Boolean {
        val box = region.sourceBoundsInFrame
        if (text.length !in 2..12 || box.isEmpty || bounds.isEmpty || box.width < 1.4f * box.height ||
            box.width > bounds.width * .22f || box.height > min(bounds.height * .034f, bounds.width * .055f) ||
            min(box.left - bounds.left, bounds.right - box.right) > bounds.width * .115f
        ) return false
        val part = text.lowercase().replace(LOGO_SEPARATORS, "")
        if (part != "om" && !LOGO_PART.matches(part)) return false
        if (hasBubbleContext(region, image)) return false

        val split = regions.any { other ->
            val b = other.sourceBoundsInFrame
            if (other === region || b.isEmpty || b.height !in (box.height / 2)..(2 * box.height) ||
                abs(b.centerY - box.centerY) > max(b.height, box.height) * .4f ||
                max(b.left - box.right, box.left - b.right) !in 0..max(b.height, box.height)
            ) return@any false
            val neighbor = normalizeForMatch(other.mergedSourceText.ifBlank { other.rawOcrText }).lowercase()
            val pair = if (b.left < box.left) neighbor + part else part + neighbor
            isComicWatermark(pair) || pair == "mcom" || pair == "jmconic"
        }
        if (split) return true
        if (image == null || box.intersect(PixelBox(0, 0, image.width, image.height)) != box) return false
        // Robust luminance span distinguishes translucent strokes on light and dark
        // paper from opaque lettering, blank areas and high-contrast panel art.
        val bins = IntArray(256)
        var count = 0
        for (y in box.top until box.bottom step max(1, box.height / 32)) {
            for (x in box.left until box.right step max(1, box.width / 96)) {
                val p = image.getPixel(x, y)
                bins[(77 * (p ushr 16 and 255) + 150 * (p ushr 8 and 255) + 29 * (p and 255)) ushr 8]++
                count++
            }
        }
        if (count < 40) return false
        fun percentile(rank: Int): Int {
            var remaining = count * rank / 100
            for (i in bins.indices) {
                remaining -= bins[i]
                if (remaining < 0) return i
            }
            return 255
        }
        val low = percentile(5)
        val high = percentile(95)
        return high - low in 28..105 && (high >= 225 || low <= 30)
    }

    private fun hasBubbleContext(region: TextRegion, image: ArgbImage?): Boolean {
        if (region.bubbleMask != null && region.bubbleBoundsInFrame != null &&
            region.backgroundKind != BackgroundKind.COMPLEX_OR_UNSAFE
        ) {
            return true
        }
        return image != null && isInsideEnclosedSpeechBubble(image, region.sourceBoundsInFrame)
    }

    /**
     * 轻量像素探测：判断独立数字框是否位于足够宽敞、背景均匀的封闭对白气泡内。
     * 用于避免把对白气泡里的正文数字（如 `"42"`、`"02"`）误当背景门牌过滤。
     */
    private fun isInsideEnclosedSpeechBubble(image: ArgbImage, box: PixelBox): Boolean {
        if (box.isEmpty || image.width < 24 || image.height < 24) return false
        val imageBounds = PixelBox(0, 0, image.width, image.height)
        val clipped = box.intersect(imageBounds) ?: return false

        val minMargin = max(10, min(clipped.width, clipped.height) / 2)
        val ringPad = max(6, min(clipped.width, clipped.height) / 3)
        val outerRing = clipped.expand(ringPad, ringPad).intersect(imageBounds) ?: return false

        // 采样 text box 外围紧贴的一圈像素（排除文字内部笔划）
        val rSamples = ArrayList<Int>(64)
        val gSamples = ArrayList<Int>(64)
        val bSamples = ArrayList<Int>(64)
        val step = max(1, (outerRing.width + outerRing.height) / 48)
        for (y in outerRing.top until outerRing.bottom step step) {
            for (x in outerRing.left until outerRing.right step step) {
                val insideText = x in clipped.left until clipped.right && y in clipped.top until clipped.bottom
                if (insideText) continue
                val p = image.getPixel(x, y)
                rSamples.add((p ushr 16) and 0xFF)
                gSamples.add((p ushr 8) and 0xFF)
                bSamples.add(p and 0xFF)
            }
        }
        if (rSamples.size < 12) return false
        // 分别计算中位数，保留采样点的 RGB 对应关系用于后续色差判断。
        val mid = rSamples.size / 2
        val bgR = rSamples.sorted()[mid]
        val bgG = gSamples.sorted()[mid]
        val bgB = bSamples.sorted()[mid]
        val lum = (0.299f * bgR + 0.587f * bgG + 0.114f * bgB)
        val sat = max(bgR, max(bgG, bgB)) - min(bgR, min(bgG, bgB))

        var matchCount = 0
        for (i in rSamples.indices) {
            if (colorDist(rSamples[i], gSamples[i], bSamples[i], bgR, bgG, bgB) <= 32) {
                matchCount++
            }
        }
        val dominantRatio = matchCount.toFloat() / rSamples.size.toFloat()
        if (dominantRatio < 0.78f) return false

        val isBrightBubbleBg = lum >= 205f && sat <= 30
        val isDarkBubbleBg = lum <= 45f && sat <= 30
        if (!isBrightBubbleBg && !isDarkBubbleBg) return false

        // 沿上下左右四个方向探测均匀背景是否延伸到足够气泡内区，并统计是否存在封闭轮廓跃变
        val maxRay = max(clipped.width, clipped.height) * 3
        val dirs = arrayOf(
            intArrayOf(-1, 0),
            intArrayOf(1, 0),
            intArrayOf(0, -1),
            intArrayOf(0, 1)
        )
        var uniformDirs = 0
        var borderDirs = 0
        for (d in dirs) {
            val startX = when {
                d[0] < 0 -> clipped.left - 2
                d[0] > 0 -> clipped.right + 1
                else -> clipped.centerX
            }
            val startY = when {
                d[1] < 0 -> clipped.top - 2
                d[1] > 0 -> clipped.bottom + 1
                else -> clipped.centerY
            }
            var run = 0
            var hitContrastTransition = false
            for (stepIdx in 0 until maxRay) {
                val px = startX + d[0] * stepIdx
                val py = startY + d[1] * stepIdx
                if (px !in 0 until image.width || py !in 0 until image.height) break
                val p = image.getPixel(px, py)
                val pr = (p ushr 16) and 0xFF
                val pg = (p ushr 8) and 0xFF
                val pb = p and 0xFF
                if (colorDist(pr, pg, pb, bgR, bgG, bgB) <= 32) {
                    run++
                } else {
                    hitContrastTransition = true
                    break
                }
            }
            if (run >= minMargin) uniformDirs++
            if (hitContrastTransition && run >= minMargin) borderDirs++
        }
        return if (isBrightBubbleBg) {
            uniformDirs >= 3 && borderDirs >= 2
        } else {
            uniformDirs >= 3 && borderDirs >= 3
        }
    }

    private fun latinNoise() =
        ContentFilterDecision(ContentFilterCategory.WATERMARK_OR_CHROME_NOISE, "孤立拉丁字母或已知水印残片")

    private fun hasNearbyEnglish(region: TextRegion, allRegions: List<TextRegion>): Boolean {
        val box = region.sourceBoundsInFrame
        val nearby = box.expand(box.height, box.height)
        return allRegions.any { other ->
            if (other.regionId == region.regionId || nearby.intersect(other.sourceBoundsInFrame) == null) {
                return@any false
            }
            val text = normalizeForMatch(other.mergedSourceText.ifBlank { other.rawOcrText })
            !isComicWatermark(text) && text.lowercase() !in SITE_FRAGMENTS &&
                ENGLISH_WORD.findAll(text).any { it.value.lowercase() !in LATIN_FRAGMENTS }
        }
    }

    private fun isCloseToDialogueRegion(
        target: TextRegion,
        box: PixelBox,
        allRegions: List<TextRegion>
    ): Boolean {
        val gapLimitX = max(12, (box.width * 0.7f).roundToInt())
        val gapLimitY = max(12, (box.height * 0.7f).roundToInt())
        val expanded = box.expand(gapLimitX, gapLimitY)
        for (other in allRegions) {
            if (other.regionId == target.regionId) continue
            val otherText = other.mergedSourceText.ifBlank { other.rawOcrText }.trim()
            if (STANDALONE_DIGITS_REGEX.matches(normalizeForMatch(otherText))) continue
            if (otherText.count { !it.isWhitespace() } < 2) continue
            if (expanded.intersect(other.sourceBoundsInFrame) != null) return true
        }
        return false
    }

    private fun stripChromeWrappers(text: String): String {
        var cleaned = text.trim()
        cleaned = LEADING_CHROME_GLYPHS.replace(cleaned, "")
        cleaned = TRAILING_CHROME_GLYPHS.replace(cleaned, "")
        cleaned = TRAILING_TAB_BADGE_REGEX.replace(cleaned, "")
        return cleaned.trim()
    }

    private fun compactOcrUrlWhitespace(text: String): String {
        var s = MULTI_DOT_OCR_SPACE_REGEX.replace(text, ".")
        s = SLASH_OCR_SPACE_REGEX.replace(s, "/")
        s = s.replace(Regex("""\s*:\s*"""), ":")
        return s.trim()
    }

    private fun hasSentenceCapitalization(host: String): Boolean {
        val parts = host.split('.')
        return parts.size == 2 && parts[0].isNotEmpty() && parts[1].isNotEmpty() &&
            parts[0].first().isUpperCase() && parts[1].first().isUpperCase()
    }

    private fun looksLikeTrailingOcrPath(text: String, startIndex: Int): Boolean {
        if (startIndex >= text.length) return false
        var idx = startIndex
        while (idx < text.length && text[idx].isWhitespace()) idx++
        return idx < text.length && (text[idx] == '/' || text[idx] == '?')
    }

    private fun countNaturalWords(text: String): Int =
        text.split(Regex("""\s+"""))
            .count { token -> token.length >= 2 && token.all(Char::isLetter) && !token.contains('.') }

    private fun colorDist(r1: Int, g1: Int, b1: Int, r2: Int, g2: Int, b2: Int): Int =
        abs(r1 - r2) + abs(g1 - g2) + abs(b1 - b2)

    private fun normalizeForMatch(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            val mapped = when (ch) {
                in '０'..'９' -> ('0'.code + (ch.code - '０'.code)).toChar()
                in 'ａ'..'ｚ' -> ('a'.code + (ch.code - 'ａ'.code)).toChar()
                in 'Ａ'..'Ｚ' -> ('A'.code + (ch.code - 'Ａ'.code)).toChar()
                '．' -> '.'
                '＠' -> '@'
                '。' -> if (raw.contains("://") || raw.contains("www", ignoreCase = true)) '.' else ch
                '：' -> ':'
                '／' -> '/'
                '？' -> '?'
                '\u00A0', '\u3000', '\n', '\r', '\t' -> ' '
                else -> ch
            }
            sb.append(mapped)
        }
        return sb.toString().replace(Regex(""" {2,}"""), " ").trim()
    }
}
