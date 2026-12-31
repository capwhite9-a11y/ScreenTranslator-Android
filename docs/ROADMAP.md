# ScreenTranslator-Android 后续优化路线图

## 1. 边看边自动攒术语表（零额外请求 · 半自动草稿确认）
- **目标**：在不增加额外 API 调用次数的前提下，阅读长篇日/韩漫时自动沉淀角色名、地名、组织名与固定称谓，配合 `2–3` 页短滑动历史替代高成本长历史窗口。
- **协议设计（兼容现有结构化 JSON）**：
  - 在 `OnlineTranslationContract.buildSystemContract()` 中增加可选开关 `autoGlossaryExtractEnabled`（默认关闭，保持原静态 Prompt Cache 前缀稳定）。
  - 开启时允许模型在原 JSON 响应中附带可选数组：
    ```json
    {
      "translations": [{"id": "f1_r0", "translation": "..."}],
      "new_terms": [{"src": "アリス", "dst": "爱丽丝", "note": "角色名"}]
    }
    ```
  - 缺失或非法的 `new_terms` 不影响主译文解析，严格做到向后兼容。
- **客户端去噪与交互**：
  - 自动过滤已有术语、单字通用词、纯标点/数字、以及高频代词；
  - 新候选写入本地「待确认术语草稿箱」（不直接静默覆盖用户正式术语表）；
  - 用户在全文页或 API 设置页一键「采纳 / 忽略 / 改译名」，采纳后自动追加为 Sakura 格式并刷新缓存。

## 2. 分块重置上下文窗口（提升长篇 Prompt Cache 命中率）
- 将当前的每页滑动淘汰改为「攒到 `highWater`（如 5 页）后一次性截断回最近 `lowWater`（如 2 页）」，使连续 3 页内的历史消息前缀保持字节级一致，进一步降低在线 LLM 跨页输入成本。

## 3. 端侧 B2 漫画 OCR 持续精调

### 阶段验收记录（2026-12-31）

- **状态**：**P1 韩漫效果字已完成指定样图的 MuMu 安装版验收，原包升级与实体机待验**（未更换模型权重，沿用 PP-OCRv5 DBNet + FP32 识别器基线）。
- **验收范围与结果**（MuMu 12 / Android 12 / 横屏 `1600×900` / 密度 `1.5`，x86_64 转译 `arm64-v8a`；证据文件：`DELIVERY.md`、`inplace.png`、`card_first.png`、`full_after.png`、`jp_to_ko.png`、`handoff-checks.json`、`checks.json`、`routes.log`）：
  - 在图库中隐藏顶部操作栏后，`AUTO` 自动识别、简体中文离线翻译、手动悬浮球与真实系统悬浮窗全流程通过；早期 `preview.png` 为固定文案「译文」的离屏画布验证，本轮以真实安装版截图 `inplace.png` 与 `full_after.png` 为准。
  - 指定韩漫样图（`ko_sfx_sample.jpg`）三处效果字全部命中：顶部 `갸웃?` → `歪头?`（交付报告行文记作「歪头？」），左下跨分镜线及右下两处 `두근` → `扑通`。该 3/3 结果仅覆盖当前指定样图与设备条件，**不外推为全量准确率**。
  - 卡片模式重新触发翻译并切回嵌字模式后，三处旁注均保持可见，两种模式画页 RGB 逐像素一致；与关闭翻译（`closed.png`）对比，画页区（`x ∈ [451, 1149]`）总计变化 `2,298` 像素，三个原字参考框内变化均为 `0` 像素，原画保持完好。
  - 两张日漫回归样图（`01_page1.png`、`02_page2.png`）均正常路由至 `JP_ZH_EN` 并在气泡内显示中文（本轮未逐句评估日漫机翻质量）。
  - 原工程 FullDebug 全量单测 **43 个套件、502 项通过**，失败、错误、跳过均为 `0`（与此前 P2 482 项、早期 P1 495 项属不同阶段快照，不累加）。
- **识别改进与离线翻译修正区分**：
  - **韩文 OCR 识别改进**：通过横屏深色留边裁剪、亮色细笔画提取与跨分镜线候选补框提升效果字召回，涉及 `app/src/main/java/com/screentrans/app/ocr/comic/SlidingWindowComicDetector.kt`、`GlowLettering.kt`、`BatchedCtcComicRecognizer.kt`、`ocr/b3/B3AutoOcrRouter.kt` 与 `model/MangaTypesetModels.kt`。
  - **旁注排版与原画保护**：`inpaint/MangaInPlaceEngine.kt`、`inpaint/SfxCaption.kt`、`overlay/TranslationOverlayView.kt` 统一嵌字/卡片两种模式的旁注位置，采用不擦除原画的旁注渲染。
  - **离线中文效果词修正**：新增 `translator/OfflineSfxGlossary.kt`、`app/src/main/assets/ko_sfx_zh_cn.tsv`（内置 40 条韩文效果词）及单测 `app/src/test/java/com/screentrans/app/translator/OfflineSfxGlossaryTest.kt`，并在 `service/TranslatorForegroundService.kt` 接入；仅在离线简中、效果字区域、整词匹配且已有离线机翻输出时修正展示文本，保留原始机翻字段，普通对白与在线 API 不走该词表。
- **安装边界**：
  - 实际安装并验收的产物为独立并行包 `screen-translator-live.apk`（应用名「屏幕翻译 · P1验证」，包名 `com.screentrans.app.p1live`，SHA-256 `f2a71c370253792b9e97491482269523050dda8641daba7730102cc905663240`）。
  - 原包名 `com.screentrans.app` 对应 `app-full-debug.apk`（SHA-256 `e714e24adddc04c42255141826a68226c512cdd914b96eca7a096d9228bc4b90`），因当前调试签名与旧版不一致，尚未完成同签名覆盖升级验证，旧应用及本地数据均保留；两份 APK 内置 `assets/mangaocr/*` 模型逐文件哈希一致。
- **P2 模型选择与内存改造基线（保留原结论）**：
  - FullDebug 本地 ZIP 优先选择、重开与卸载恢复已验证通过（阶段基线 482 项单测）；MuMu 两轮 6 组热识别测试仅支持 Java 堆已用量下降，识别耗时与进程峰值内存（PSS/VmHWM）存在波动，仍待实体手机复核。

### 下一阶段待办与持续精调项

- [ ] **实体 ARM64 手机验证**：在实体手机上实测原生推理性能、内存峰值、温升及持续翻页表现（MuMu 为 `x86_64` 转译，不代表实体手机验收完成）。
- [ ] **图库顶栏遮挡导致语种误判**：排查顶部操作栏遮挡原图时 `AUTO` 沿用日文模型（`JP_ZH_EN`）的问题（见 `gallery_toolbar.png`、日志任务 5）。
- [ ] **全文返回后的悬浮层恢复**：排查从横排全文返回阅读界面时图库操作栏重现触发清层、旧译文未自动恢复的问题（见 `restored.png`）。
- [ ] **原包名同签名覆盖升级**：使用与旧版一致的签名对 `com.screentrans.app` 完成覆盖安装，核验既有设置、已下载模型与权限保留。
- [ ] **扩展样本与在线 API 端到端验证**：覆盖更多画风、复杂网点底、密排拟声词、长条漫、多屏幕密度场景，以及真实在线 API 端到端流程。
- [ ] **端侧检测/后处理与包体演进**：结合更多实拍样本调优 `DbNetBoxDecoder` 阈值（`dbNetThreshold` / `scoreThreshold`）与韩语 MAD 空格恢复；视真实样张反馈评估双输出头 `comic-text-detector`（显式气泡框 + 像素级字形分割掩膜）以及可选移除 ML Kit CJK OCR 以进一步压低 APK 体积至 ~20 MiB。
