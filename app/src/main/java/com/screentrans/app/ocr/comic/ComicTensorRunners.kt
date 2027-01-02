package com.screentrans.app.ocr.comic

import com.screentrans.app.ocr.RecognitionWork
import com.screentrans.app.ocr.model.ModelLease
import java.io.Closeable
import org.json.JSONException
import org.json.JSONObject

data class ComicPackConfig(
    val detectorInputSize: Int = 640,
    val recognizerHeight: Int = 48,
    val recognizerChannels: Int = 3,
    val blankIndex: Int = 0,
    val scoreThreshold: Float = 0.35f,
    val nmsIouThreshold: Float = 0.45f,
    val rotateVerticalLines: Boolean = true,
    val maxEdgeReOcrPerFrame: Int = 4,
    val alphabet: List<String> = emptyList(),
    val detectorOutputMode: String = "boxes",
    val detectorNormalization: String = "symmetric",
    val dbNetThreshold: Float = 0.30f,
    val dbNetUnclipRatio: Float = 1.6f,
    val recognizerOutputIsProbabilities: Boolean = false,
    val detectorLetterboxMode: String = "center",
    val detectorChannelOrder: String = "rgb",
    val detectorFixedInputSize: Boolean = false,
    val ctdBlockScoreThreshold: Float = 0.40f
) {
    companion object {
        fun parse(configJson: String, vocabText: String): ComicPackConfig {
            val json = try {
                JSONObject(configJson)
            } catch (_: JSONException) {
                JSONObject()
            }
            val defaults = ComicPackConfig()
            fun integer(key: String, fallback: Int, min: Int = 1): Int {
                val value = json.optDouble(key, Double.NaN)
                return if (value >= min && value == value.toInt().toDouble()) value.toInt() else fallback
            }
            fun probability(key: String, fallback: Float) =
                json.optDouble(key, Double.NaN).takeIf { it in 0.0..1.0 }?.toFloat() ?: fallback
            fun positiveFloat(key: String, fallback: Float) =
                json.optDouble(key, Double.NaN).takeIf { it.isFinite() && it > 0.0 }?.toFloat() ?: fallback

            return ComicPackConfig(
                detectorInputSize = integer("detectorInputSize", defaults.detectorInputSize),
                recognizerHeight = integer("recognizerHeight", defaults.recognizerHeight),
                recognizerChannels = integer("recognizerChannels", defaults.recognizerChannels),
                blankIndex = integer("blankIndex", defaults.blankIndex, 0),
                scoreThreshold = probability("scoreThreshold", defaults.scoreThreshold),
                nmsIouThreshold = probability("nmsIouThreshold", defaults.nmsIouThreshold),
                rotateVerticalLines = json.optBoolean("rotateVerticalLines", defaults.rotateVerticalLines),
                maxEdgeReOcrPerFrame = integer("maxEdgeReOcrPerFrame", defaults.maxEdgeReOcrPerFrame, 0),
                alphabet = vocabText.lineSequence().filter { it.isNotEmpty() }.toList(),
                detectorOutputMode = json.optString("detectorOutputMode", defaults.detectorOutputMode)
                    .trim().lowercase().ifEmpty { defaults.detectorOutputMode },
                detectorNormalization = json.optString("detectorNormalization", defaults.detectorNormalization)
                    .trim().lowercase().ifEmpty { defaults.detectorNormalization },
                dbNetThreshold = probability("dbNetThreshold", defaults.dbNetThreshold),
                dbNetUnclipRatio = positiveFloat("dbNetUnclipRatio", defaults.dbNetUnclipRatio),
                recognizerOutputIsProbabilities = json.optBoolean(
                    "recognizerOutputIsProbabilities",
                    defaults.recognizerOutputIsProbabilities
                ),
                detectorLetterboxMode = json.optString("detectorLetterboxMode", defaults.detectorLetterboxMode)
                    .trim().lowercase().takeIf { it == "center" || it == "top_left" } ?: defaults.detectorLetterboxMode,
                detectorChannelOrder = json.optString("detectorChannelOrder", defaults.detectorChannelOrder)
                    .trim().lowercase().takeIf { it == "rgb" || it == "bgr" } ?: defaults.detectorChannelOrder,
                detectorFixedInputSize = json.optBoolean("detectorFixedInputSize", defaults.detectorFixedInputSize),
                ctdBlockScoreThreshold = probability("ctdBlockScoreThreshold", defaults.ctdBlockScoreThreshold)
            )
        }
    }
}

/** Class 0 denotes a text line and class 1 a speech bubble. Coordinates are in input pixels. */
data class DetectorTensorOutput(
    val lefts: FloatArray,
    val tops: FloatArray,
    val rights: FloatArray,
    val bottoms: FloatArray,
    val scores: FloatArray,
    val classIds: IntArray,
    val count: Int,
    val textMaskProb: FloatArray? = null,
    val maskWidth: Int = 0,
    val maskHeight: Int = 0
)

/** Explicit opt-in. Square-only, fixed-size and CTD runners retain their original contract. */
internal interface RectangularDetectorRunner : DetectorTensorRunner {
    fun runRect(inputNchw: FloatArray, width: Int, height: Int, threads: Int, lease: ModelLease): DetectorTensorOutput
}

interface DetectorTensorRunner : Closeable {
    fun run(inputNchw: FloatArray, inputSize: Int, threads: Int, lease: ModelLease): DetectorTensorOutput
    override fun close() {}
}

data class RecognizerTensorOutput(
    val logits: FloatArray,
    val batchSize: Int,
    val timeSteps: Int,
    val vocabSize: Int
)

interface RecognizerTensorRunner : Closeable {
    fun run(
        inputNchw: FloatArray, batchSize: Int, height: Int, width: Int, threads: Int, lease: ModelLease
    ): RecognizerTensorOutput
    override fun close() {}
}

fun interface ThermalTierProvider {
    fun currentTier(): ThermalTier
}

data class B2BatchTelemetry(
    val bucketCount: Int = 0,
    val paddingSavingsPercent: Int = 0,
    val edgeReOcrCount: Int = 0,
    val thermalTier: ThermalTier = ThermalTier.NORMAL,
    val recognizerMs: Long = 0L,
    val recognition: RecognitionWork = RecognitionWork()
)

data class B2DetectorTelemetry(
    val windowCount: Int = 0,
    val bubbleCount: Int = 0,
    val lineCount: Int = 0,
    val thermalTier: ThermalTier = ThermalTier.NORMAL,
    val detectorMs: Long = 0L
)
