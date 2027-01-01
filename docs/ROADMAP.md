# ScreenTranslator-Android 后续优化路线图

## 1. 边看边自动攒术语表（零额外请求 · 半自动草稿确认）— 已完成接线与 MuMu 实拍
- **状态**：✅ 核心协议、草稿箱持久化、API 配置页与全文阅读页快捷审核弹窗已全部落地（`618/618` 全量单测 + MuMu 实拍通过）；待真机/在线付费 API 连续翻页实测真实模型产出词条质量。
- **目标**：在不增加额外 API 调用次数的前提下，阅读长篇日/韩漫时自动沉淀角色名、地名、组织名与固定称谓，配合 `2–3` 页短滑动历史替代高成本长历史窗口。
- **协议设计（兼容现有结构化 JSON）**：
  - 在 `OnlineTranslationContract.buildSystemContract()` 中增加可选开关 `autoGlossaryExtractEnabled`（默认关闭，保持原静态 Prompt Cache 前缀稳定），并由 `ApiTestClient.sampleConfig()` 强制在试译中关闭。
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
  - 新候选写入本地「待确认术语草稿箱」（`GlossaryDraftStore` + `SharedPreferences` 持久化，不直接静默覆盖用户正式术语表）；
  - 用户可在 API 设置页或全文阅读页（`FullTextReaderActivity` 横滑工具栏「术语草稿 (N)」）一键「采纳 / 改译名 / 忽略 / 清空待确认」；全文页采纳后直接持久化为 Sakura（或兼容既有 JSON）正式词条并自动启用 `MATCHING_ONLY`，同时保留当前跨页对话历史不中断上下文。

## 2. 分块重置上下文窗口（提升长篇 Prompt Cache 命中率）— 已完成接线与 MuMu 实拍
- **状态**：✅ `SlidingTranslationHistory` 分块模式（`CHUNKED_RESET`）、`TranslatorRegistry` 接线（在线路径满页后回落至低水位 `1` 页）及 `ApiConfigActivity` 开关与命中统计展示均已落地并验收；待真实在线网关实测 `cached_tokens` 命中率。
- 将当前的每页滑动淘汰改为「攒到 `maxPages` 后一次性截断回低水位」，使块内历史消息前缀保持字节级一致，进一步降低在线 LLM 跨页输入成本。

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

### 阶段验收记录（2026-12-31 晚间最新进度）

- **最新基线**：FullDebug 全量单测 **53 个套件、618/618 项通过**（0 失败 / 0 错误 / 0 跳过），原始 `.ort` 模型权重保持不变。
- **已完成并验收（JVM 单测 + MuMu 12 实拍）**：
  - **V5 OCR 后处理修复**：合入 `ComicLineFilter` 与 `B3AutoOcrRouter` / `BatchedCtcComicRecognizer` / `CtcPostProcessor` 精调（新增 10 项 `V5PostFilterTest`，保持基线 `.ort` 权重）；另定位并修复日文窄竖列单端受限时复识扩框跨过旋转纵横比导致丢弃留白的边界问题（新增 4 项 `ComicPreprocessorPaddingTest`）。
  - **顶栏遮挡语种路由防护**：`B3AutoOcrRouter` / `B3LanguageClassifier` 在有效画幅顶部 ~12% 候选带识别疑似系统/图库工具栏并排除其对主语种采样、切换否决、页面投票与会话记忆的干扰，同时保护纯顶部页面、气泡正文与大号/Glow 效果字（新增 9 项 `B3TopBarLanguageRoutingTest`，MuMu 韩漫顶栏显露场景实测稳定命中 `KO_EN`）。
  - **全文返回保护与阅读体验**：完成 `FullTextReturnGuard` 返回防误清层与 `FullTextReaderActivity` 筛选/一键复制/「术语草稿 (N)」快捷两级审核与采纳直存生效，MuMu 实拍 0 崩溃、0 `WindowLeaked`。
  - **可选在线 OCR API 与暗色模式优化**：完成 `OnlineOcrCoordinator` / `OcrApiConfigActivity`（默认离线关闭）与 `res/values-night/colors.xml` 夜间对比度优化（MuMu 实测状态胶囊与术语解析绿字对比度达 `8.15:1`–`12.20:1`）。

### 阶段验收记录（2027-01-01 · v0.3.4 真机反馈与 MuMu 复现整改）

- **最新基线**：版本号升级至 **`0.3.4`（`versionCode = 8`）**；FullDebug 全量单测 **59 个套件、695/695 项通过**（0 失败 / 0 错误 / 0 跳过），原始 `.ort` 模型权重保持不变。
- **真机 Showstopper 与体验整改（已落地并入 v0.3.4）**：
  - **R8 ONNX Runtime 保活**：`app/proguard-rules.pro` 新增 `-keep class ai.onnxruntime.** { *; }`，解决 Release 包混淆剥离 `OrtEnvironment.getEnvironment` 等反射方法导致 B2 漫画 OCR 失效的问题；第一轮 MuMu 12 正式签名 Release 包离线实测已确认全程运行 `引擎=B2漫画OCR`（整页 `det=1437ms / rec=2983ms`）。
  - **翻译无响应 / 卡死防护**：为 `MlKitOfflineTranslator` 增加 2s/8s/20s 超时保护（`OfflineFallbackResilienceTest`），配合 `TranslationFrameScheduler` / `AutoTranslateCoordinator` / `TranslatorForegroundService` 点按即时反馈与手动翻译抖动保护，杜绝在线失败回退离线下载导致的调度锁长期阻塞。
  - **气泡自适应竖排嵌字、纯色零残影擦除与工具栏智能避让**：`BubbleTypesetter` 支持动态字号下探（`6.5dp` 硬底线）与自右向左竖排均衡排版（`AdaptiveBubbleTypesetTest`）；`LocalBackgroundInpainter` / `GlyphMaskExtractor` 纯色气泡安全内区不透明擦除消除残影；`OverlayToolbarPlacement` 智能避开气泡与顶栏（`OverlayToolbarPlacementTest`）；`ComicPreprocessor` / `BatchedCtcComicRecognizer` 新增暗底白字反色复识（`DarkBackgroundInversionTest`）。
- **第一轮 MuMu 12 Release 离线复现定位的 4 项残留根因修复（已落地并入 v0.3.4）**：
  - **竖排重叠列拆裂修复**（`TextBlockMerger.kt` + 11 项 `VerticalColumnOverlapMergeTest`）：相邻列 `centerX` 距离 ≥ `0.45 × minW` 时允许重叠至 `0.55 × minW`（短列 `0.45 × minW`），并扫描两列中心间连续贯穿黑边框（≥ 72%），回放 MuMu 5 组分裂白气泡与底边截断气泡坐标全部正确合并为单区域，消除 `voronoi_partition` 误分区与三列夹心拆裂。
  - **开放/漏边气泡防外溢**（`BubbleMaskDetector.kt` + `MangaInPlaceEngineTest`）：按开口侧与远端高未识墨迹侧收紧 `erodedMask` 外扩上限（`24–48px` / `0.28 × sourceDim`），避免中文嵌出气泡压到漫画画面。
  - **极短等价拉丁碎片免擦画**（`MangaInPlaceEngine.kt`）：拦截规范化后等价且长度 ≤ 3 的非 CJK 碎片（如 `mc → mc`、`X → x`），保留原画不生成补丁。
  - **视口边缘截断过滤与 1–3px 贴边加固**（`TranslationContentFilter.kt` + 13 项 `EdgeClippedFilterTest`）：新增 `EDGE_CLIPPED_INCOMPLETE` 跳过未完整显示的边缘对白，并修复 1–3px 缝隙下文字横笔被误认成闭合边框导致漏拦的问题。
- **验证边界**：第一轮 MuMu 12 离线复现使用 v0.3.3+R8 修复包验证了 B2 漫画 OCR 实跑并抓出上述 4 项根因；v0.3.4 新增的 4 项修复目前通过 **695/695 单元测试 + MuMu 坐标回放 + 合成像素回归**验证，**尚待使用 v0.3.4 签名 Release 包在 MuMu 12 与实体 ARM64 手机上完成第二轮实拍对比**。

### 阶段验收记录（2027-01-01 · v0.3.5 无遮挡交互与三轮 MuMu 实拍全过）

- **最新基线**：版本号升级至 **`0.3.5`（`versionCode = 9`）**；FullDebug 全量单测 **63 个套件、750/750 项通过**（0 失败 / 0 错误 / 0 跳过），原始 `.ort` 模型权重保持不变。
- **沉浸式无遮挡交互落地与实拍验收**：
  - **顶部选项栏默认隐藏、双击悬浮球切换显隐**（`FloatingBallTapController` + `OverlayToolbarVisibilityController` + `TranslationOverlayView` / `FloatingBallView`）：`240 ms` 双击消歧不误触发 OCR，同帧切换模式保留展开状态，原图暂隐下收起自动恢复译文，无译文双击弹安全提示（新增 `FloatingBallTapControllerTest` 15 项 + `OverlayToolbarVisibilityTest` 13 项）。
  - **OCR 扫描期间隐藏悬浮球、嵌字结束后恢复**（`ScanBallVisibilityCoordinator` + `TranslatorForegroundService`）：覆盖抓屏→OCR→翻译→嵌字提交全周期，异常/取消/空结果/停服兜底恢复；快速翻页排除区在隐藏及 `350 ms` 过渡窗保留历史球位，OCR 内容过滤绝不排除隐藏球位（新增 `ScanBallVisibilityTest` 16 项）。
- **MuMu 12 第三轮正式签名 Release 包定点验收（4/4 PASS）**：
  - **P0 冷启动首点不取消**（`CaptureFrameGate` + `ScreenCaptureManager` + `CaptureFrameGateTest` 4 项 + `P0AutoTranslateRegressionTest` 24 项）：冷启动单次点击 `task=1` 一次完成 `CLEAN_CAPTURE_START → B3_OCR_ROUTE(backend=comic) → OVERLAY_SHOW`，`fast_page_change = 0`、`TASK_CANCELLED = 0`。
  - **P1 暗灰半透明 RPG 属性框零误嵌**（`BubbleMaskDetector` / `MangaInPlaceEngine` + `MangaInPlaceEngineTest` 28 项）：属性框变化由第二轮 `9,768 px` 降至 **`0 px`**（命中 `complex_bg:open_neutral_gray_panel`）。
  - **P1 开放气泡 `f6_r2` 上缘越界清零**：越界区变化由 `1,926 px` 降至 **`0 px`**，遮罩/排版上缘由 `473 / 506` 收回至 `550 / 561` 且两列正常嵌字。
  - **P1 场景 B 底边 2px 截断 `f6_r10` 前置拦截**（`TranslationContentFilter` + `EdgeClippedFilterTest` 15 项）：在送译前直接命中 `EDGE_CLIPPED_INCOMPLETE`（「视口边缘未显示完整，暂不翻译」），0 引擎输入输出。
- **验证边界**：本轮全部 6 项改动（2 项交互 + 4 项定点修复）均已通过 **750/750 JVM 全量单测**与 **MuMu 12 正式签名 Release 包离线实拍验收**；实体 ARM64 手机原生性能、温升、同签名覆盖升级及真实在线 API 连续翻页测试仍待后续在真机上完成。

### 下一阶段待办与持续精调项

- [x] **图库顶栏遮挡导致语种误判**：已在 `B3AutoOcrRouter` / `B3LanguageClassifier` 落地顶栏排除与路由降权（9 项单测 + MuMu 韩漫顶栏显露实测命中 `KO_EN`），后续仍需在更多实体机型/图库 App 下补充复核。
- [x] **全文返回后的悬浮层恢复**：已完成 `FullTextReturnGuard`（13 项单测 + MuMu 实测保留全部 3 处译文且翻页 `0.80 ms` 极速清屏）。
- [x] **自动术语草稿箱 & 分块上下文重置全链路与 UI**：已完成模型、持久化、设置页与全文页双入口审核及 MuMu 实拍验收（12 项 `P2EnhancementWiringTest` + 11 项 `SlidingTranslationHistoryChunkedTest`）。
- [x] **v0.3.4–v0.3.5 签名包 MuMu 实拍复测（高密度问题页 + 底边截断 + 无遮挡交互）**：已完成三轮 MuMu 12 实拍验收，5 处分裂白气泡、开放气泡防外溢、`mc/X` 原画保留、暗灰属性框防误嵌、2px 底边前置过滤、P0 冷启动首点不取消及悬浮球/选项栏两项新交互全部通过。
- [ ] **真实在线 LLM 连续翻页端到端实测**：在真机/模拟器配置在线 API Key 后连续翻 5–6 页，验证真实模型产出的 `new_terms` 过滤质量与分块重置下的实际 `cached_tokens` 命中表现。
- [ ] **实体 ARM64 手机验证**：在实体手机上实测原生推理性能、内存峰值、温升及持续翻页表现（MuMu 为 `x86_64` 转译，不代表实体手机验收完成）。
- [ ] **原包名同签名覆盖升级（用户真机）**：在用户实体手机上使用与既有安装版一致的签名覆盖升级 `com.screentrans.app` 至 `0.3.5`（`versionCode = 9`），核验既有设置、已下载模型与权限保留。
- [ ] **扩展样本与跨画风验证**：覆盖更多画风、复杂网点底、密排拟声词、长条漫、多屏幕密度场景，以及数据扩充后的日漫小字/促音微调门禁评估。
- [ ] **端侧检测/后处理与包体演进**：结合更多实拍样本调优 `DbNetBoxDecoder` 阈值（`dbNetThreshold` / `scoreThreshold`）与韩语 MAD 空格恢复；视真机反馈评估双输出头 `comic-text-detector` 以及可选移除 ML Kit CJK OCR 以进一步压低 APK 体积至 ~20 MiB。
