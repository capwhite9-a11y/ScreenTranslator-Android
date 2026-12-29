package com.screentrans.app.ocr

import android.graphics.Bitmap
import com.screentrans.app.model.OcrScript
import com.screentrans.app.model.OcrTextBlock

/**
 * 离线 OCR 引擎统一接口
 * 默认由 MlKitOcrEngine 实现，后续可无缝替换为 PaddleOCR / ONNX Runtime。
 */
interface OcrEngine {
    /**
     * 对整屏或裁切后的 Bitmap 执行文字识别，并返回合并后的文本块及背景采样颜色。
     */
    suspend fun recognize(bitmap: Bitmap, script: OcrScript): List<OcrTextBlock>

    /** 释放底层识别器资源 */
    fun close()
}
