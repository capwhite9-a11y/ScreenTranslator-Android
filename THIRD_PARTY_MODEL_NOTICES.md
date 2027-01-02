# Third-Party Model & Runtime Notices

This application bundles (in `standard` and `full` build flavors) on-device offline comic OCR models and runtime binaries under their respective open-source licenses:

1. **PaddleOCR / RapidOCR PP-OCRv5 Mobile Models**
   - Included models: `ch_PP-OCRv5_det_mobile` (shared detector), `ch_PP-OCRv5_rec_mobile` (Japanese/Chinese/English recognizer), `korean_PP-OCRv5_rec_mobile` (Korean/English recognizer) converted to ONNX Runtime FlatBuffers (`.ort`) format.
   - The Full 5.0.2 bundle uses separate FP32 graphs with constant affine operations folded into adjacent layers. The 5.0.1 source assets remain available in the original Full source set.
   - License: **Apache License 2.0**
   - Upstream repositories:
     - https://github.com/PaddlePaddle/PaddleOCR
     - https://github.com/RapidAI/RapidOCR

2. **ONNX Runtime Mobile (`onnxruntime-android` 1.20.0, `arm64-v8a` and `x86_64`)**
   - The x86_64 native libraries come from the official Android AAR (SHA-256 07a8f71ef890afed8c6087a56220e6d558a492804276ee2dd7cb7f6262242027). The existing arm64 AAR is unchanged.
   - License: **MIT License**
   - Upstream repository: https://github.com/microsoft/onnxruntime

3. **mangaOCR Library**
   - Repository: https://github.com/capwhite9-a11y/mangaOCR (`v1.0.0`)
