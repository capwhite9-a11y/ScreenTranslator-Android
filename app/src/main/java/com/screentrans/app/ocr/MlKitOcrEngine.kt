package com.screentrans.app.ocr

import android.graphics.Bitmap
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.OcrTextBlock
import java.util.EnumMap
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

class MlKitOcrEngine : OcrEngine {
    private val recognizers = EnumMap<OcrScript, TextRecognizer>(OcrScript::class.java)
    private val directExecutor = Executor { it.run() }
    private var closed = false

    override suspend fun recognize(bitmap: Bitmap, script: OcrScript): List<OcrTextBlock> =
        withContext(Dispatchers.Default) {
            require(!bitmap.isRecycled) { "无法识别已回收的位图" }
            bitmap.withReadablePixels { image ->
                val visionText = process(image, script).awaitText()
                ensureActive()
                val blocks = mutableListOf<OcrTextBlock>()
                for (block in visionText.textBlocks) {
                    val lines = block.lines
                    // ML Kit 有时已按从左到右拼接竖排块，保留各列坐标供合并器重排。
                    val split = script == OcrScript.JAPANESE && lines.size > 1 && lines.count { line ->
                        val box = line.boundingBox ?: return@count false
                        TextBlockMerger.hasVerticalAspect(box.width(), box.height())
                    } > lines.size / 2
                    if (split && lines.all { it.boundingBox != null || it.text.isBlank() }) {
                        for (line in lines) {
                            val box = line.boundingBox ?: continue
                            blocks.add(OcrTextBlock(blocks.size, line.text, box))
                        }
                    } else {
                        // 缺少有效行的坐标时保留原块，避免无声丢字。
                        val box = block.boundingBox ?: continue
                        blocks.add(OcrTextBlock(blocks.size, block.text, box, lines.size.coerceAtLeast(1)))
                    }
                }

                TextBlockMerger.merge(blocks, image.width, image.height, script).map { block ->
                    ensureActive()
                    val (background, foreground) = BackgroundColorSampler.sampleColors(image, block.boundingBox)
                    block.copy(backgroundColor = background, textColor = foreground)
                }
            }
        }

    // 提交任务与关闭识别器互斥，等待识别结果时不持有锁。
    @Synchronized
    private fun process(bitmap: Bitmap, script: OcrScript): Task<Text> {
        check(!closed) { "OCR 引擎已关闭" }
        val recognizer = recognizers.getOrPut(script) {
            val options = when (script) {
                OcrScript.LATIN -> TextRecognizerOptions.DEFAULT_OPTIONS
                OcrScript.CHINESE -> ChineseTextRecognizerOptions.Builder().build()
                OcrScript.JAPANESE -> JapaneseTextRecognizerOptions.Builder().build()
                OcrScript.KOREAN -> KoreanTextRecognizerOptions.Builder().build()
            }
            TextRecognition.getClient(options)
        }
        return recognizer.process(InputImage.fromBitmap(bitmap, 0))
    }

    private suspend fun Task<Text>.awaitText(): Text {
        try {
            return suspendCancellableCoroutine { continuation ->
                addOnCompleteListener(directExecutor) { task ->
                    if (!continuation.isActive) return@addOnCompleteListener
                    when {
                        task.isCanceled -> continuation.cancel()
                        task.isSuccessful -> continuation.resume(task.result)
                        else -> continuation.resumeWithException(
                            task.exception ?: IllegalStateException("ML Kit 文字识别失败")
                        )
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            // 取消协程不会停止 ML Kit 读取图片，等任务结束后调用方才能安全回收截图。
            if (!isComplete) {
                suspendCoroutine<Unit> { done ->
                    addOnCompleteListener(directExecutor) { done.resume(Unit) }
                }
            }
            throw cancelled
        }
    }

    @Synchronized
    override fun close() {
        closed = true
        recognizers.values.forEach { it.close() }
        recognizers.clear()
    }
}
