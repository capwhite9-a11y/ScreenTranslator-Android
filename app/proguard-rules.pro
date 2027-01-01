# 保留共享枚举与数据模型名称，确保 SharedPreferences / Intent Extra 中的 enum.name 持久化稳定。
-keep class com.screentrans.app.model.** { *; }

# 保留公开翻译与 OCR 契约接口，方便后续扩展与调试排查。
-keep interface com.screentrans.app.translator.TranslationEngine { *; }
-keep interface com.screentrans.app.ocr.OcrEngine { *; }

# OrtReflectionSession 按名称查找环境、SessionOptions、OptLevel 及张量接口。
# JNI 也会反查 Java 类与成员，需连同内部类、构造器、方法和字段一起保留。
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**
