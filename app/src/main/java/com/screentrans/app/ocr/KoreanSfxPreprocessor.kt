package com.screentrans.app.ocr

import com.screentrans.app.model.ArgbImage
import com.screentrans.app.model.PixelBox
import java.lang.Character.UnicodeScript
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 纯 Kotlin 彩色描边/倾斜韩文效果字候选检测、色度分离、放大与倾斜校正预处理工具。
 * 零 Android 依赖，供真机 [MlKitOcrEngine] 与 JVM 回归单测共用。
 *
 * 设计约束：
 * - 只提取少量（最多 [MAX_CANDIDATES] 个）未覆盖的高饱和度 + 亮白描边文字簇候选；
 * - 绝不触发整页重复 OCR；
 * - 排除系统栏/地址栏边距、大面积纯色块/按钮、平淡背景与微小门牌噪声。
 */
object KoreanSfxPreprocessor {
    const val MAX_CANDIDATES = 4
    const val MAX_VARIANTS_PER_CANDIDATE = 3
    private const val MAX_SCALED_SIDE_PX = 1280
    private const val UI_TOP_MARGIN_RATIO = 0.06f
    private const val UI_BOTTOM_MARGIN_RATIO = 0.93f
    private const val MIN_HALO_CONTACT_RATIO = 0.22f
    private const val MIN_CANDIDATE_WIDTH_PX = 28
    private const val MIN_CANDIDATE_HEIGHT_PX = 18
    private const val MAX_CANDIDATE_AREA_RATIO = 0.35f
    private const val MIN_FOREGROUND_DENSITY = 0.04f
    private const val MAX_FOREGROUND_DENSITY = 0.72f
    private const val MAX_DESKEW_DEGREES = 35.0
    private const val MIN_APPLY_DESKEW_DEGREES = 4.0
    private const val HUE_BINS = 36

    data class SfxCandidate(
        val box: PixelBox,
        val vividPixelCount: Int,
        val whiteHaloContactRatio: Float,
        val foregroundDensity: Float,
        val dominantHueDeg: Float,
        val score: Float,
        val additionalHues: List<Float> = emptyList()
    )

    data class SfxVariant(
        val label: String,
        val angleDeg: Double,
        val image: ArgbImage,
        val cropBox: PixelBox,
        val scaleX: Float,
        val scaleY: Float
    )

    enum class RegionScriptTag(val code: String) {
        KOREAN("ko"),
        MIXED_KO_EN("ko+en"),
        JAPANESE("ja"),
        CHINESE("zh"),
        MIXED_CJK_EN("cjk+en"),
        LATIN("en"),
        UNKNOWN_SHORT("unknown_short")
    }

    data class ScriptClassification(
        val tag: RegionScriptTag,
        val hangulCount: Int,
        val kanaCount: Int,
        val hanCount: Int,
        val latinCount: Int,
        val uncertain: Boolean,
        val note: String
    )

    /**
     * 在原图上快速定位少量「高饱和彩色前景 + 亮白描边光晕」且尚未被现有 OCR 框覆盖的疑似效果字区域。
     */
    fun detectCandidates(
        image: ArgbImage,
        existingBoxes: List<PixelBox>,
        maxCandidates: Int = MAX_CANDIDATES,
        excludeUiMargins: Boolean = true
    ): List<SfxCandidate> {
        if (maxCandidates <= 0 || image.width < MIN_CANDIDATE_WIDTH_PX || image.height < MIN_CANDIDATE_HEIGHT_PX) {
            return emptyList()
        }
        val step = (minOf(image.width, image.height) / 360).coerceIn(1, 4)
        val gw = (image.width + step - 1) / step
        val gh = (image.height + step - 1) / step
        val total = gw * gh

        val isVivid = BooleanArray(total)
        val isWhiteHalo = BooleanArray(total)
        val hasHaloNeighbor = BooleanArray(total)

        for (gy in 0 until gh) {
            val y = (gy * step).coerceAtMost(image.height - 1)
            val rowOff = gy * gw
            for (gx in 0 until gw) {
                val x = (gx * step).coerceAtMost(image.width - 1)
                val argb = image.getPixel(x, y)
                val r = (argb ushr 16) and 0xFF
                val g = (argb ushr 8) and 0xFF
                val b = argb and 0xFF
                val maxC = maxOf(r, g, b)
                val minC = minOf(r, g, b)
                val chroma = maxC - minC
                val sat = if (maxC == 0) 0f else chroma.toFloat() / maxC.toFloat()
                val luma = (2126 * r + 7152 * g + 722 * b) / 10000

                val idx = rowOff + gx
                if (maxC >= 80 && chroma >= 75 && sat >= 0.42f) {
                    isVivid[idx] = true
                }
                if (luma >= 208 && sat <= 0.22f) {
                    isWhiteHalo[idx] = true
                }
            }
        }

        val haloRadius = (10 / step).coerceIn(2, 4)
        var anyHaloNeighbor = false
        for (gy in 0 until gh) {
            val y0 = (gy - haloRadius).coerceAtLeast(0)
            val y1 = (gy + haloRadius).coerceAtMost(gh - 1)
            val rowOff = gy * gw
            for (gx in 0 until gw) {
                val idx = rowOff + gx
                if (!isVivid[idx]) continue
                val x0 = (gx - haloRadius).coerceAtLeast(0)
                val x1 = (gx + haloRadius).coerceAtMost(gw - 1)
                var found = false
                outer@ for (ny in y0..y1) {
                    val nOff = ny * gw
                    for (nx in x0..x1) {
                        if (isWhiteHalo[nOff + nx]) {
                            found = true
                            break@outer
                        }
                    }
                }
                if (found) {
                    hasHaloNeighbor[idx] = true
                    anyHaloNeighbor = true
                }
            }
        }
        if (!anyHaloNeighbor) return emptyList()

        // 仅对带白描边邻域的高饱和笔画做连通域聚类（桥接半径覆盖韩文字母/音节间窄缝）
        val visited = BooleanArray(total)
        val bridgeRadius = (12 / step).coerceIn(2, 5)
        val queue = IntArray(total)
        val frameArea = image.width.toLong() * image.height.toLong()
        val uiTopPx = if (excludeUiMargins) (image.height * UI_TOP_MARGIN_RATIO).toInt() else 0
        val uiBottomPx = if (excludeUiMargins) (image.height * UI_BOTTOM_MARGIN_RATIO).toInt() else image.height

        val candidates = mutableListOf<SfxCandidate>()
        val hueWeights = DoubleArray(HUE_BINS)

        for (startIdx in 0 until total) {
            if (!hasHaloNeighbor[startIdx] || visited[startIdx]) continue
            var head = 0
            var tail = 0
            queue[tail++] = startIdx
            visited[startIdx] = true

            var minGx = Int.MAX_VALUE
            var maxGx = Int.MIN_VALUE
            var minGy = Int.MAX_VALUE
            var maxGy = Int.MIN_VALUE
            var haloSupportedCount = 0
            var vividCount = 0
            hueWeights.fill(0.0)
            var whiteTransitionCount = 0

            while (head < tail) {
                val cur = queue[head++]
                val cx = cur % gw
                val cy = cur / gw
                if (cx < minGx) minGx = cx
                if (cx > maxGx) maxGx = cx
                if (cy < minGy) minGy = cy
                if (cy > maxGy) maxGy = cy

                if (isVivid[cur]) vividCount++
                if (hasHaloNeighbor[cur]) haloSupportedCount++

                val px = image.getPixel((cx * step).coerceAtMost(image.width - 1), (cy * step).coerceAtMost(image.height - 1))
                recordHue(hueWeights, px)

                if (cx > 0 && isWhiteHalo[cur - 1]) whiteTransitionCount++
                if (cx + 1 < gw && isWhiteHalo[cur + 1]) whiteTransitionCount++
                if (cy > 0 && isWhiteHalo[cur - gw]) whiteTransitionCount++
                if (cy + 1 < gh && isWhiteHalo[cur + gw]) whiteTransitionCount++

                val y0 = (cy - bridgeRadius).coerceAtLeast(0)
                val y1 = (cy + bridgeRadius).coerceAtMost(gh - 1)
                val x0 = (cx - bridgeRadius).coerceAtLeast(0)
                val x1 = (cx + bridgeRadius).coerceAtMost(gw - 1)
                for (ny in y0..y1) {
                    val nOff = ny * gw
                    for (nx in x0..x1) {
                        val nIdx = nOff + nx
                        if (!visited[nIdx] && hasHaloNeighbor[nIdx]) {
                            visited[nIdx] = true
                            queue[tail++] = nIdx
                        }
                    }
                }
            }

            if (vividCount < 6) continue

            val left = (minGx * step).coerceIn(0, image.width - 1)
            val top = (minGy * step).coerceIn(0, image.height - 1)
            val right = ((maxGx + 1) * step).coerceIn(left + 1, image.width)
            val bottom = ((maxGy + 1) * step).coerceIn(top + 1, image.height)
            val box = PixelBox(left, top, right, bottom)

            if (box.width < MIN_CANDIDATE_WIDTH_PX || box.height < MIN_CANDIDATE_HEIGHT_PX) continue
            val area = box.width.toLong() * box.height.toLong()
            if (area > (frameArea * MAX_CANDIDATE_AREA_RATIO).toLong()) continue

            // 排除顶部地址栏/系统栏与底部导航栏
            if (excludeUiMargins && (box.centerY < uiTopPx || box.centerY > uiBottomPx)) continue

            // 排除已被现有 OCR 覆盖的区域（英文对白/普通韩文不重复送复识）
            if (isCoveredByExisting(box, existingBoxes)) continue

            val gridBoxArea = ((maxGx - minGx + 1) * (maxGy - minGy + 1)).coerceAtLeast(1)
            val totalVividInBox = countVividInGridBox(isVivid, gw, minGx, minGy, maxGx, maxGy)
            val haloContactRatio = haloSupportedCount.toFloat() / totalVividInBox.coerceAtLeast(1).toFloat()
            val density = totalVividInBox.toFloat() / gridBoxArea.toFloat()
            val edgeComplexity = whiteTransitionCount.toFloat() / vividCount.coerceAtLeast(1).toFloat()

            // 拒绝无白描边支撑的纯色插画/背景，以及大面积实心矩形按钮
            if (haloContactRatio < MIN_HALO_CONTACT_RATIO) continue
            if (density < MIN_FOREGROUND_DENSITY || density > MAX_FOREGROUND_DENSITY) continue
            if (density > 0.58f && edgeComplexity < 0.25f) continue

            // 校验白描边是否真实紧贴于笔画四周（区分「红字白描边」与「白底上孤立的实心色块」）
            if (whiteTransitionCount < maxOf(4, vividCount / 5)) continue

            val hues = foregroundHues(hueWeights)
            val score = vividCount * (0.4f + haloContactRatio) * (0.5f + edgeComplexity.coerceAtMost(2.5f))

            candidates.add(
                SfxCandidate(
                    box = box,
                    vividPixelCount = vividCount * step * step,
                    whiteHaloContactRatio = haloContactRatio,
                    foregroundDensity = density,
                    dominantHueDeg = hues.first(),
                    score = score,
                    additionalHues = hues.drop(1)
                )
            )
        }

        return candidates.sortedByDescending { it.score }.take(maxCandidates)
    }

    /**
     * 为单个高难候选生成受控数量的预处理变体：
     * 1) 安全留白裁剪 + 2× 双线性放大 + 色度分离（黑字白底，抑制白色描边光晕与背景干扰）；
     * 2) 若检测到明显倾斜角（>= 4°），追加旋转校正后的变体；
     * 3) 若未检出明显主轴倾角且允许探测倾斜兜底，追加 ±12° 轻量校正变体（最多 [MAX_VARIANTS_PER_CANDIDATE] 个）。
     */
    fun buildPreprocessedVariants(
        image: ArgbImage,
        candidate: SfxCandidate,
        includeFallbackTilts: Boolean = true
    ): List<SfxVariant> {
        val b = candidate.box
        val padPx = (minOf(b.width, b.height) * 0.22).toInt().coerceIn(10, 28)
        val cropBox = PixelBox(
            left = (b.left - padPx).coerceAtLeast(0),
            top = (b.top - padPx).coerceAtLeast(0),
            right = (b.right + padPx).coerceAtMost(image.width),
            bottom = (b.bottom + padPx).coerceAtMost(image.height)
        )
        if (cropBox.width < 8 || cropBox.height < 8) return emptyList()

        val cropped = image.crop(cropBox)
        val maxOrigSide = maxOf(cropped.width, cropped.height)
        val baseScale = if (maxOrigSide * 2 <= MAX_SCALED_SIDE_PX) {
            2f
        } else {
            (MAX_SCALED_SIDE_PX.toFloat() / maxOrigSide.toFloat()).coerceAtLeast(1f)
        }
        val targetW = (cropped.width * baseScale).roundToInt().coerceAtLeast(cropped.width)
        val targetH = (cropped.height * baseScale).roundToInt().coerceAtLeast(cropped.height)
        val scaleX = targetW.toFloat() / cropped.width.toFloat()
        val scaleY = targetH.toFloat() / cropped.height.toFloat()

        val upscaled = if (targetW == cropped.width && targetH == cropped.height) {
            cropped
        } else {
            resizeBilinear(cropped, targetW, targetH)
        }

        val coreBoxInUpscaled = PixelBox(
            left = ((b.left - cropBox.left) * scaleX).toInt().coerceIn(0, upscaled.width),
            top = ((b.top - cropBox.top) * scaleY).toInt().coerceIn(0, upscaled.height),
            right = ((b.right - cropBox.left) * scaleX).roundToInt().coerceIn(0, upscaled.width),
            bottom = ((b.bottom - cropBox.top) * scaleY).roundToInt().coerceIn(0, upscaled.height)
        ).takeUnless { it.isEmpty }
        val separated = separateChroma(
            image = upscaled,
            hues = listOf(candidate.dominantHueDeg) + candidate.additionalHues,
            coreBox = coreBoxInUpscaled
        )

        val variants = mutableListOf(
            SfxVariant(
                label = "chroma_2x",
                angleDeg = 0.0,
                image = separated,
                cropBox = cropBox,
                scaleX = scaleX,
                scaleY = scaleY
            )
        )

        val estAngle = estimateSkewDegrees(separated)
        if (abs(estAngle) >= MIN_APPLY_DESKEW_DEGREES) {
            variants.add(
                SfxVariant(
                    label = "chroma_2x_deskew_${formatDeg(-estAngle)}",
                    angleDeg = -estAngle,
                    image = rotateBilinearWhiteBg(separated, -estAngle),
                    cropBox = cropBox,
                    scaleX = scaleX,
                    scaleY = scaleY
                )
            )
        } else if (includeFallbackTilts && variants.size < MAX_VARIANTS_PER_CANDIDATE) {
            variants.add(
                SfxVariant(
                    label = "chroma_2x_tilt_m12",
                    angleDeg = -12.0,
                    image = rotateBilinearWhiteBg(separated, -12.0),
                    cropBox = cropBox,
                    scaleX = scaleX,
                    scaleY = scaleY
                )
            )
            if (variants.size < MAX_VARIANTS_PER_CANDIDATE) {
                variants.add(
                    SfxVariant(
                        label = "chroma_2x_tilt_p12",
                        angleDeg = 12.0,
                        image = rotateBilinearWhiteBg(separated, 12.0),
                        cropBox = cropBox,
                        scaleX = scaleX,
                        scaleY = scaleY
                    )
                )
            }
        }
        return variants.take(MAX_VARIANTS_PER_CANDIDATE)
    }

    /**
     * 色度分离 + 对比度增强：
     * 提取目标主色相的高饱和笔画为清晰黑字，将白色描边光晕与背景像素统一压制为纯白，
     * 保留抗锯齿灰度过渡避免破坏韩文字母细笔划。
     */
    fun separateChromaToDarkOnWhite(
        image: ArgbImage,
        dominantHueDeg: Float? = null
    ): ArgbImage {
        val hues = if (dominantHueDeg != null) listOf(dominantHueDeg) else {
            val weights = DoubleArray(HUE_BINS)
            for (pixel in image.pixels) {
                if (rgbChromaWeight(pixel) >= 60.0 / 255.0) recordHue(weights, pixel)
            }
            foregroundHues(weights)
        }
        return separateChroma(image, hues)
    }

    private fun separateChroma(
        image: ArgbImage,
        hues: List<Float>,
        coreBox: PixelBox? = null
    ): ArgbImage {
        val out = IntArray(image.pixels.size)
        val scores = FloatArray(image.pixels.size)
        var maxScore = 0f
        var vividCount = 0
        var retainedCount = 0
        val w = image.width

        for (i in image.pixels.indices) {
            val argb = image.pixels[i]
            val r = (argb ushr 16) and 0xFF
            val g = (argb ushr 8) and 0xFF
            val b = argb and 0xFF
            val maxC = maxOf(r, g, b)
            val minC = minOf(r, g, b)
            val chroma = (maxC - minC) / 255f
            val sat = if (maxC == 0) 0f else (maxC - minC).toFloat() / maxC.toFloat()

            val hue = rgbToHueDeg(argb)
            var hueDiff = 180f
            for (index in hues.indices) hueDiff = minOf(hueDiff, circularHueDiffDeg(hue, hues[index]))
            // 离最近的前景色相超过 22° 时衰减，48° 以外忽略。
            val hueFactor = when {
                hueDiff <= 22f -> 1f
                hueDiff <= 48f -> 1f - (hueDiff - 22f) / 26f
                else -> 0f
            }
            val score = (chroma * 0.65f + sat * 0.35f) * hueFactor
            val inCore = if (coreBox == null) {
                true
            } else {
                val x = i % w
                val y = i / w
                x in coreBox.left until coreBox.right && y in coreBox.top until coreBox.bottom
            }
            if (inCore && maxC >= 80 && maxC - minC >= 75 && sat >= 0.42f) {
                vividCount++
                if (score >= 0.30f) retainedCount++
            }
            scores[i] = score
            if (score > maxScore) maxScore = score
        }

        // 仅在候选核心区内采样色相与放大图严重偏离时，恢复核心区高饱和像素（防止外圈彩色背景误触发兜底将背景全涂黑）。
        if (vividCount > 0 && retainedCount * 10 < vividCount) {
            for (i in scores.indices) {
                if (coreBox != null) {
                    val x = i % w
                    val y = i / w
                    if (x !in coreBox.left until coreBox.right || y !in coreBox.top until coreBox.bottom) continue
                }
                val pixel = image.pixels[i]
                val peak = maxOf((pixel ushr 16) and 255, (pixel ushr 8) and 255, pixel and 255)
                val chroma = rgbChromaWeight(pixel).toFloat()
                if (peak >= 80 && chroma >= 75f / 255f && chroma * 255f >= peak * 0.42f) {
                    scores[i] = chroma
                    maxScore = maxOf(maxScore, chroma)
                }
            }
        }
        val effectiveMax = maxScore.coerceAtLeast(0.45f)
        val lowCut = (effectiveMax * 0.30f).coerceAtLeast(0.16f)
        val highCut = (effectiveMax * 0.68f).coerceAtLeast(lowCut + 0.14f)

        for (i in out.indices) {
            val s = scores[i]
            val gray = when {
                s <= lowCut -> 255
                s >= highCut -> 16
                else -> {
                    val t = (s - lowCut) / (highCut - lowCut)
                    (255f - t * 239f).roundToInt().coerceIn(16, 255)
                }
            }
            out[i] = (0xFF shl 24) or (gray shl 16) or (gray shl 8) or gray
        }
        return ArgbImage(image.width, image.height, out)
    }

    /**
     * 基于分离后深色前景像素的二阶中心矩估计主轴倾斜角度（度），范围 [-35, +35]。
     * 近似圆形/正方形或前景像素过少时返回 0.0。
     */
    fun estimateSkewDegrees(darkOnWhiteImage: ArgbImage): Double {
        var count = 0.0
        var sumX = 0.0
        var sumY = 0.0
        val w = darkOnWhiteImage.width
        val h = darkOnWhiteImage.height

        for (y in 0 until h) {
            val off = y * w
            for (x in 0 until w) {
                val gray = darkOnWhiteImage.pixels[off + x] and 0xFF
                if (gray < 160) {
                    val wt = (255 - gray) / 255.0
                    count += wt
                    sumX += x * wt
                    sumY += y * wt
                }
            }
        }
        if (count < 24.0) return 0.0

        val meanX = sumX / count
        val meanY = sumY / count
        var mu20 = 0.0
        var mu02 = 0.0
        var mu11 = 0.0

        for (y in 0 until h) {
            val dy = y - meanY
            val off = y * w
            for (x in 0 until w) {
                val gray = darkOnWhiteImage.pixels[off + x] and 0xFF
                if (gray < 160) {
                    val wt = (255 - gray) / 255.0
                    val dx = x - meanX
                    mu20 += wt * dx * dx
                    mu02 += wt * dy * dy
                    mu11 += wt * dx * dy
                }
            }
        }

        val diff = mu20 - mu02
        val term = sqrt(diff * diff + 4.0 * mu11 * mu11)
        val lambda1 = 0.5 * (mu20 + mu02 + term)
        val lambda2 = (0.5 * (mu20 + mu02 - term)).coerceAtLeast(1e-6)
        // 各向异性不足（如近似方框/单个正方形韩文字）时避免乱转
        if (lambda1 / lambda2 < 1.8) return 0.0

        val angleRad = 0.5 * atan2(2.0 * mu11, diff)
        var angleDeg = Math.toDegrees(angleRad)
        // 若接近 ±90°（竖直排布），折叠到相对竖轴的偏差角
        if (angleDeg > 45.0) angleDeg -= 90.0
        if (angleDeg < -45.0) angleDeg += 90.0
        return angleDeg.coerceIn(-MAX_DESKEW_DEGREES, MAX_DESKEW_DEGREES)
    }

    /**
     * 区域级语种/文字体系检测，支撑英韩混排页面按区域准确标注与送译路由。
     * 短文本（<= 2 字母）明确标记 uncertain=true 与原因，避免静默误分类。
     */
    fun classifyRegionScript(text: String): ScriptClassification {
        var hangul = 0
        var kana = 0
        var han = 0
        var latin = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            when (UnicodeScript.of(cp)) {
                UnicodeScript.HANGUL -> hangul++
                UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA -> kana++
                UnicodeScript.HAN -> han++
                UnicodeScript.LATIN -> latin++
                else -> Unit
            }
        }
        val total = hangul + kana + han + latin
        if (total == 0) {
            return ScriptClassification(
                tag = RegionScriptTag.UNKNOWN_SHORT,
                hangulCount = 0,
                kanaCount = 0,
                hanCount = 0,
                latinCount = 0,
                uncertain = true,
                note = "short_text_no_script_letters"
            )
        }
        val tag = when {
            hangul > 0 && latin > 0 -> RegionScriptTag.MIXED_KO_EN
            hangul > 0 -> RegionScriptTag.KOREAN
            (kana > 0 || han > 0) && latin > 0 -> RegionScriptTag.MIXED_CJK_EN
            kana > 0 -> RegionScriptTag.JAPANESE
            han > 0 -> RegionScriptTag.CHINESE
            else -> RegionScriptTag.LATIN
        }
        val uncertain = total <= 2
        val note = if (uncertain) "short_text_script_uncertain(len=$total,tag=${tag.code})" else "script=${tag.code}"
        return ScriptClassification(tag, hangul, kana, han, latin, uncertain, note)
    }

    fun containsHangul(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (UnicodeScript.of(cp) == UnicodeScript.HANGUL) return true
            i += Character.charCount(cp)
        }
        return false
    }

    fun rotateBilinearWhiteBg(src: ArgbImage, angleDeg: Double): ArgbImage {
        if (abs(angleDeg) < 0.1) return ArgbImage(src.width, src.height, src.pixels.copyOf())
        val rad = Math.toRadians(angleDeg)
        val cosA = cos(rad)
        val sinA = sin(rad)
        val w = src.width
        val h = src.height
        val newW = (abs(w * cosA) + abs(h * sinA)).roundToInt().coerceAtLeast(w)
        val newH = (abs(w * sinA) + abs(h * cosA)).roundToInt().coerceAtLeast(h)
        val dst = IntArray(newW * newH) { 0xFFFFFFFF.toInt() }

        val srcCx = (w - 1) * 0.5
        val srcCy = (h - 1) * 0.5
        val dstCx = (newW - 1) * 0.5
        val dstCy = (newH - 1) * 0.5

        for (dy in 0 until newH) {
            val ry = dy - dstCy
            val rowOff = dy * newW
            for (dx in 0 until newW) {
                val rx = dx - dstCx
                val sx = rx * cosA + ry * sinA + srcCx
                val sy = -rx * sinA + ry * cosA + srcCy
                if (sx >= 0.0 && sx <= w - 1 && sy >= 0.0 && sy <= h - 1) {
                    dst[rowOff + dx] = sampleBilinear(src, sx, sy)
                }
            }
        }
        return ArgbImage(newW, newH, dst)
    }

    fun resizeBilinear(src: ArgbImage, dstW: Int, dstH: Int): ArgbImage {
        val dst = IntArray(dstW * dstH)
        val xScale = if (dstW > 1) (src.width - 1).toDouble() / (dstW - 1) else 0.0
        val yScale = if (dstH > 1) (src.height - 1).toDouble() / (dstH - 1) else 0.0
        for (dy in 0 until dstH) {
            val sy = dy * yScale
            val rowOff = dy * dstW
            for (dx in 0 until dstW) {
                dst[rowOff + dx] = sampleBilinear(src, dx * xScale, sy)
            }
        }
        return ArgbImage(dstW, dstH, dst)
    }

    private fun sampleBilinear(src: ArgbImage, sx: Double, sy: Double): Int {
        val x0 = floor(sx).toInt().coerceIn(0, src.width - 1)
        val y0 = floor(sy).toInt().coerceIn(0, src.height - 1)
        val x1 = (x0 + 1).coerceAtMost(src.width - 1)
        val y1 = (y0 + 1).coerceAtMost(src.height - 1)
        val fx = sx - x0
        val fy = sy - y0

        val c00 = src.getPixel(x0, y0)
        val c10 = src.getPixel(x1, y0)
        val c01 = src.getPixel(x0, y1)
        val c11 = src.getPixel(x1, y1)

        fun lerpChannel(shift: Int): Int {
            val v00 = (c00 ushr shift) and 0xFF
            val v10 = (c10 ushr shift) and 0xFF
            val v01 = (c01 ushr shift) and 0xFF
            val v11 = (c11 ushr shift) and 0xFF
            val top = v00 + (v10 - v00) * fx
            val bot = v01 + (v11 - v01) * fx
            return (top + (bot - top) * fy).roundToInt().coerceIn(0, 255)
        }

        val r = lerpChannel(16)
        val g = lerpChannel(8)
        val b = lerpChannel(0)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun recordHue(weights: DoubleArray, pixel: Int) {
        val bin = (rgbToHueDeg(pixel) * HUE_BINS / 360f).roundToInt() % HUE_BINS
        weights[bin] += rgbChromaWeight(pixel)
    }

    // 从白描边关联的笔画中取实测峰值，避免红蓝等双色的平均色相落在两个峰之间。
    private fun foregroundHues(weights: DoubleArray): List<Float> {
        val strongest = weights.maxOrNull() ?: 0.0
        if (strongest == 0.0) return listOf(0f)
        val result = mutableListOf<Float>()
        for (bin in weights.indices.sortedByDescending { weights[it] }) {
            if (weights[bin] < strongest * 0.12 || result.size == 3) break
            val hue = bin * 360f / HUE_BINS
            if (result.none { circularHueDiffDeg(it, hue) <= 30f }) result.add(hue)
        }
        return result
    }

    internal fun rgbToHueDeg(argb: Int): Float {
        val r = ((argb ushr 16) and 0xFF) / 255f
        val g = ((argb ushr 8) and 0xFF) / 255f
        val b = (argb and 0xFF) / 255f
        val maxC = maxOf(r, g, b)
        val minC = minOf(r, g, b)
        val delta = maxC - minC
        if (delta < 1e-4f) return 0f
        val h = when (maxC) {
            r -> ((g - b) / delta) % 6f
            g -> (b - r) / delta + 2f
            else -> (r - g) / delta + 4f
        } * 60f
        return if (h < 0f) h + 360f else h
    }

    private fun rgbChromaWeight(argb: Int): Double {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return ((maxOf(r, g, b) - minOf(r, g, b)).toDouble() / 255.0).coerceAtLeast(0.05)
    }

    private fun circularHueDiffDeg(a: Float, b: Float): Float {
        val d = abs(a - b) % 360f
        return if (d > 180f) 360f - d else d
    }

    private fun countVividInGridBox(
        isVivid: BooleanArray,
        gw: Int,
        minGx: Int,
        minGy: Int,
        maxGx: Int,
        maxGy: Int
    ): Int {
        var count = 0
        for (gy in minGy..maxGy) {
            val rowOff = gy * gw
            for (gx in minGx..maxGx) {
                if (isVivid[rowOff + gx]) count++
            }
        }
        return count
    }

    private fun isCoveredByExisting(candidate: PixelBox, existingBoxes: List<PixelBox>): Boolean {
        val candArea = candidate.width.toLong() * candidate.height.toLong()
        if (candArea <= 0L) return true
        for (ex in existingBoxes) {
            if (ex.isEmpty) continue
            val inter = candidate.intersect(ex) ?: continue
            val interArea = inter.width.toLong() * inter.height.toLong()
            val exArea = ex.width.toLong() * ex.height.toLong()
            val unionArea = (candArea + exArea - interArea).coerceAtLeast(1L)
            val iou = interArea.toFloat() / unionArea.toFloat()
            val coverage = interArea.toFloat() / candArea.toFloat()
            if (coverage >= 0.40f || iou >= 0.25f) return true
        }
        return false
    }

    private fun formatDeg(deg: Double): String = "${deg.roundToInt()}d"
}
