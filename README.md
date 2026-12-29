# ScreenTranslator · 屏幕翻译（漫画原位嵌字）

在 Android 设备上通过悬浮球完成屏幕文字识别、气泡分组、本机离线机翻（或自定义在线 API 翻译）以及**漫画原位嵌字渲染**。

- **默认漫画原位嵌字模式（`DisplayMode.MANGA_INPLACE`）**：针对纯色/浅渐变对白气泡精准构建字形遮罩、恢复局部气泡底色，并在不规则气泡有效内接区自适应排版中文，不再默认贴上突兀的矩形卡片。
- **未填写在线 API 时默认使用离线机翻**：内置 **Google ML Kit On-Device Translation**（+ Language Identification 自动检测源语种），首次按语言对下载约 30MB 离线包后即可完全断网使用。
- **App 内独立页面配置在线 API（无需改代码）**：主界面提供独立的 **「配置翻译 API」** 按钮，支持在 App 内直接切换 **OpenAI 兼容接口（DeepSeek / GPT / 硅基流动 / Ollama）**、**DeepL** 与 **自定义 HTTP JSON（自由请求体模板 + 响应 JSON 路径）**，并内置一键预设与实测连接。
- **实时展示实际生效引擎**：主界面翻译引擎卡片与悬浮状态同时标明当前配置与最近一次实际使用的引擎；在线 API 关闭或配置不完整时发 **0 网络请求**，自动回退为 `离线机翻 · Google ML Kit`。

---

## v0.2.1 更新与真机复核清单

- [ ] **P0-A 翻页清除**。连续快速翻页，再缓慢滚动。双路径检测到变化后应立即作废旧页，迟到的译文不能重新出现。用单调时钟分别核对 `detect → clearRequested → clearRendered` 两段耗时。
- [ ] **P0-B 分层预览**。在同一帧依次查看「原图ROI → 字形遮罩 → 仅擦字 → 最终嵌字」。确认遮罩内不透明修复覆盖原字笔画，边框和遮罩外画面保持完整。
- [ ] **P1 竖排与断行**。检查日文竖排列簇二次 OCR、列号与从右向左的箭头。三列输入的 6 种排列应得到相同阅读顺序。核对中文断行尽量保留完整词组，避免末行孤字。
- [ ] **离线优先**。下载语言包后开启飞行模式，用默认 Google ML Kit 翻译新页面。在线协议与异常回退仅用本地 MockWebServer 验证，未连接真实云端 API。

## 漫画原位嵌字架构

整体流水线在同一帧原子提交 `InPlaceRenderFrame`，打通 `截屏 → OCR → 气泡分组与区域建模 → 按 regionId 批量翻译 → 字形遮罩与局部背景恢复 → 不规则气泡排版 → 覆盖层渲染`：

1. **纯色气泡字形遮罩（Glyph Mask）**
   - 在气泡有效区域内区分原文字形笔画与底色，生成局部 ROI 2D 字形遮罩（`Mask2D`），仅擦除字形所在像素，避免整块实心矩形盖住气泡边线与分镜线条。
2. **局部背景恢复**
   - 对气泡背景分级评估（`SOLID_BUBBLE` 纯色气泡 / `LIGHT_GRADIENT` 浅渐变 / `COMPLEX_OR_UNSAFE` 复杂背景）。
   - 对安全气泡仅针对字形遮罩生成透明底局部修复补丁（`ArgbImage`），还原局部气泡底色与过渡，尽量保留原气泡形状与周围画面细节。
3. **不规则气泡中文排版**
   - 借助 `Mask2D.widestHorizontalSpanAt(y)` 逐行查询不规则/椭圆/异形气泡内部的可用水平跨度，结合自适应字号与中文断行策略在气泡安全区内排版（`TypesetLine`），确保译文贴合气泡轮廓且不越界。
4. **复杂背景 / 溢出保护原画**
   - 遇到网点、复杂纹理、人物线稿附近、气泡边界不可靠（`FALLBACK_COMPLEX_BG` / `FALLBACK_UNRELIABLE_BUBBLE`），或气泡可用空间不足导致中文译文必然溢出（`FALLBACK_TEXT_OVERFLOW`）时，安全降级**保留原画不涂抹覆盖**，防止破坏画作观感；译文仍完整保留在逐段原文对照面板中。
5. **透传不阻断滑动**
   - 原位嵌字覆盖层在阅读场景下透传触摸事件，不拦截底层漫画 App / 浏览器的上下滚动、左右翻页与双指缩放手势；用户通过悬浮球控制单次翻译、自动连翻、模式切换、清除译文或打开原文对照。
6. **兼容悬浮卡片（`DisplayMode.COMPAT_CARD`）**
   - 保留传统悬浮卡片渲染模式，用户可在主界面或运行时主动切换，适配非漫画界面、弹幕/游戏 UI 等复杂非气泡场景。
7. **同帧调试对照（Debug Overlay）**
   - 支持开启调试叠加层，在同一帧上叠加展示 OCR 原文框、气泡边界、安全排版区、字形遮罩轮廓与各区域状态/降级原因（如复杂背景保护或空间溢出），便于排查定位与排版问题。
8. **逐段原文对照（横排全文面板）**
   - 统一保留每个 `TextRegion` 的原始 OCR 文本、按阅读顺序（含日文竖排从右到左）归并后的原文与中文译文，支持在全文面板中逐段对照阅读（含所有因保护原画而降级的区域）。
9. **按区域 ID 稳定的批量翻译与缓存隔离**
   - 批量翻译通过稳定 `regionId`（如 `f1_r0`）关联原文与译文：OpenAI 兼容接口发送 `{"source":...,"target":...,"items":[{"id":"f1_r0","text":"..."}]}` 并按返回对象中的 `id` 严格归位，服务端乱序返回仍可精确映射回对应气泡；缺漏 ID、重复 ID、未知 ID 或非法 JSON 结构一律抛出 `ParseError` 防止错位污染。
   - 自定义 JSON 协议新增 `{{items_json}}` 占位符，同时 100% 兼容 `{{texts_json}}` 与 `{{text}}`。
   - OpenAI 兼容接口按阅读顺序发送同页未命中缓存的去重区域，利用相邻对白判断指代、语气和省略。各气泡独立返回，其他引擎也不拼接气泡后按字数切分。
   - 缓存按引擎、协议、接口地址、模型、系统提示词、术语表、语言对与规范化文本隔离。调用方通过 `isStillValid` 校验页版本，过期缓存命中和迟到响应均取消。在线失败后成功回退时显示「离线 ML Kit（在线接口失败回退）」。

### 自动连翻防闪

- 静止画面上的帧差探测不会隐藏悬浮球或译文层，仅比较有效内容区并排除系统栏、屏幕切口与应用自身悬浮层。
- 确认画面变化并停稳后才执行一次干净截屏与识别；相同结果跳过重绘；用户手动清除译文后，静止画面和迟到的旧帧结果不会让译文层重新弹出。

---

## 统一坐标映射说明

为消除不同分辨率、挖孔屏/刘海屏、系统导航栏及 `MediaProjection` 留黑导致的错位，全链路强制共享同一帧的 **`FrameCaptureMetadata`**：

- **单一真相元数据**：记录 `frameId`、`timestampMs`、原始捕获宽高（`captureWidth × captureHeight`）、去除留黑后的有效画面区（`contentBoundsInFrame`）、OCR 输入宽高与裁剪/缩放参数（`ocrInputWidth` / `ocrInputHeight` / `cropLeft` / `cropTop` / `scaleX` / `scaleY`）、屏幕旋转角度（`rotationDegrees`）、物理屏幕尺寸（`screenWidth × screenHeight`）以及排除状态栏/导航栏/刘海后的安全显示区（`safeScreenBounds`）。
- **端到端统一换算**：截屏裁剪、OCR 检测框/多边形、气泡分割与字形遮罩、局部修复补丁、中文排版基线、最终覆盖层绘制与同帧调试框全部通过统一坐标映射链路换算，杜绝硬编码状态栏高度或经验偏移量。
- **翻译引擎与坐标完全解耦**：切换离线机翻 / 在线 API 仅替换文本翻译阶段，**绝不修改任何 `TextRegion` 的几何坐标**。

---

## 项目结构

```text
app/src/main/
├── AndroidManifest.xml
├── java/com/screentrans/app/
│   ├── MainActivity.kt                        主控制台（权限、语言、显示模式/调试开关、离线包管理、API 配置入口）
│   ├── ApiConfigActivity.kt                   独立「配置翻译 API」页面（零改代码配置 + 测试连接）
│   ├── capture/ScreenCaptureManager.kt        MediaProjection + VirtualDisplay 单帧截屏与帧元数据采集
│   ├── service/
│   │   ├── TranslatorForegroundService.kt     前台服务与完整截屏 → OCR → 翻译 → 嵌字渲染流水线
│   │   ├── AutoTranslateCoordinator.kt        自动连翻状态机与防闪控制
│   │   └── PipelineDiagnostics.kt             流水线阶段诊断记录
│   ├── overlay/
│   │   ├── FloatingBallView.kt                可拖拽吸边悬浮球（单翻 / 连翻 / 模式与全文控制 / 停服）
│   │   ├── OverlayLayoutPlanner.kt            兼容卡片与覆盖层布局规划
│   │   └── TranslationOverlayView.kt          全屏透传原位嵌字层、兼容卡片层、调试叠加层与逐段原文对照面板
│   ├── ocr/
│   │   ├── OcrEngine.kt / MlKitOcrEngine.kt   ML Kit 离线拉丁/中文/日文/韩文层级 OCR
│   │   ├── TextBlockMerger.kt                 竖排/横排气泡归并与阅读顺序重组
│   │   ├── BackgroundColorSampler.kt          局部背景色采样与对比度配色
│   │   └── FrameChangeDetector.kt             有效内容区 64×64 灰度 MAD 帧差检测
│   ├── translator/
│   │   ├── TranslationEngine.kt               可插拔翻译引擎契约与统一异常类型
│   │   ├── MlKitOfflineTranslator.kt          默认离线机翻引擎（ML Kit 翻译 + 语种自动识别）
│   │   ├── ConfigurableApiTranslator.kt       在线 API 引擎（按 regionId 批量协议 / OpenAI / DeepL / 自定义 JSON）
│   │   ├── TranslatorRegistry.kt              自动路由（未填 API 回退离线）+ 区域 ID 级缓存隔离与批内去重
│   │   └── TranslationMemoryCache.kt          线程安全 500 条 LRU 译文缓存
│   └── model/
│       ├── ScreenTransModels.kt               语言、协议、鉴权、TranslationItem/Request 与会话配置模型
│       ├── MangaTypesetModels.kt              FrameCaptureMetadata、Mask2D、ArgbImage、TextRegion 与 InPlaceRenderFrame
│       └── PixelBox.kt                        纯 Kotlin 像素矩形几何工具
└── res/
    ├── layout/                                主控制台与在线 API 配置页布局
    ├── values/                                文案、配色、Material 3 主题
    ├── drawable/ & mipmap-anydpi-v26/         图标资源
```

> 除上述核心目录外，漫画气泡分割、字形遮罩/局部修复、不规则气泡中文排版与统一坐标映射模块均采用纯 Kotlin 像素缓冲（`ArgbImage` / `Mask2D` / `PixelBox`）实现，确保真机 Bitmap 与 JVM 单元测试共享同一套核心算法。

---

## App 内配置在线 API 说明（免改代码）

点击主界面 **「配置翻译 API」** 进入独立配置页：

1. **开启「启用在线翻译 API」**（若关闭开关或点击「清空切回离线」，将立刻回退到本机 ML Kit 离线机翻）。
2. **选择协议或点击顶部一键预设**：
   - **OpenAI 兼容接口**：填入 Endpoint（如 `https://api.deepseek.com/chat/completions` 或本地 Ollama 地址）、API Key 与 Model 名称；留空 System Prompt 时默认启用带 `regionId` 的 JSON 对象数组协议（要求返回 `[{"id":"f1_r0","translation":"..."}]`，同时兼容纯字符串数组响应）。
   - **DeepL 接口**：填入 Free/Pro Endpoint 与 API Key（自动使用 `Authorization: DeepL-Auth-Key`）。
   - **自定义 HTTP JSON 接口**：直接在页面内填写：
     - **鉴权方式**：`Bearer` / `DeepL-Auth-Key` / 自定义请求头名（如 `X-API-Key`）/ 无鉴权；
     - **请求体 JSON 模板**：支持 `{{items_json}}`（带稳定区域 ID 的对象数组批量模式）、`{{texts_json}}`（字符串数组批量模式）或 `{{text}}`（逐条模式），并支持 `{{source}}`、`{{target}}`、`{{model}}`；
     - **响应译文 JSON 路径**：支持点路径、数组下标与通配符，例如 `translations`、`data.translations`、`translations[*].text`、`choices[0].message.content`；
     - **附加请求头**（每行 `Key: Value`）与 **超时秒数**。
3. 点击 **「测试接口」** 发送内置示例验证连通性，通过后点 **「保存配置」** 即生效。

### 在线 API 的数据与隐私边界

- **图像永不出设备**：截屏、OCR、气泡分析、字形遮罩、背景修复与排版渲染全部在本机执行，**绝不向任何远程接口发送屏幕截图或像素数据**。
- **最小化文本外发**：常规屏幕翻译仅在「开启在线 API 且配置完整」时，才会向用户配置的 Endpoint 发送 OCR 识别出的文字、帧内区域 ID、语言代码、模型名称、提示词/术语表以及用户填写的鉴权与附加请求头。关闭或未配齐时发 **0 网络请求**。
- **密钥与错误脱敏**：API Key 仅保存在本机应用私有 `SharedPreferences`（`MODE_PRIVATE`，且 Manifest 配置 `allowBackup=false` 禁止云备份），不写入日志；HTTP 重定向默认关闭以防鉴权头泄露给跳转目标；超时、断网/拒绝连接、鉴权失败（401/403）及 JSON 解析异常均已脱敏，**绝不透传底层异常 `cause`，绝不泄漏 API Key、请求头、Endpoint 或正文**。公网接口强烈建议使用 HTTPS。
- **测试按钮隔离**：点击 **「测试接口」** 仅发送内置示例文字，不会读取屏幕内容，也不会在关闭在线开关的情况下自动开启后续在线翻译。

> **⚠️ 真机在线 API 未实测声明**：本项目的在线 API 协议（含 OpenAI 兼容按 `regionId` 乱序归位、缺漏/重复/未知 ID 拦截、DeepL、自定义 JSON `{{texts_json}}` / `{{items_json}}`、超时、断网/拒绝连接、401/403/500 脱敏、异常 JSON 结构拦截、以及区域级缓存与离线回退）目前均通过本地回环 `MockWebServer` 单元测试验证，**尚未在真机上连接外部商业在线 API 服务完成实测**。首次接入真实在线服务商前，请务必在 App 内「配置翻译 API」页通过「测试接口」验证连通性与返回格式。

---

## 构建、安装与可执行真机验收步骤

### 1. 环境准备与构建安装

- **环境要求**：Android Studio + **JDK 17** + **Android SDK Platform 35** + **Gradle 8.9**，Android 8.0（API 26）及以上真机（`arm64-v8a`）。
- **本地单元测试与构建**（在项目根目录执行）：
  ```bash
  ./gradlew testDebugUnitTest assembleDebug
  ```
- **安装到已开启 USB 调试的真机**：
  ```bash
  adb install -r app/build/outputs/apk/debug/app-debug.apk
  ```

### 2. 权限与离线引擎就绪验收

1. 启动 **ScreenTranslator**，依次授予 **悬浮窗权限**（通知权限建议同步开启以稳定保活前台服务）。
2. 在未开启在线 API 状态下，确认主界面引擎卡片显示为 **离线机翻 · Google ML Kit**。
3. 选择目标语言对（如 `日语 → 简体中文`），点击 **「下载当前语言离线包」** 并等待下载完成（或在联网环境下首次翻译时自动下载）。
4. 切换主界面显示模式为默认的 **「漫画原位嵌字」**，点击 **「启动悬浮翻译」** 并在系统录屏授权弹窗点击确认，屏幕上出现可拖拽吸边的悬浮球。

### 3. 漫画原位嵌字核心真机验收

打开任意漫画阅读器或高分辨率日漫/美漫样图，逐项核验：

1. **纯色/浅渐变气泡原位嵌字**：
   - 轻点悬浮球翻译当前页，确认纯色白底/浅灰/黑底气泡内的原文被局部擦除，中文译文直接嵌在气泡内部，**无突兀的独立实心卡片框**，气泡外边框与周围分镜线条不被大面积白块遮挡。
2. **竖排日漫气泡与不规则气泡排版**：
   - 在含多列竖排日文与椭圆/尖角气泡的页面点击翻译，确认同一气泡内各列按从右到左顺序合并为完整句子，中文按气泡有效宽度自适应断行与缩放，文字居中清晰且不冲出气泡边缘。
3. **复杂背景与空间溢出原画保护**：
   - 在含网点底纹、跨人物/线稿拟声词或极窄小气泡的页面点击翻译，确认系统自动降级**保留原画不涂抹**，不出现糊脸或遮挡画作的情况。
4. **触摸透传不阻断滑动**：
   - 在原位嵌字译文保持显示期间，直接在画面区域上下滑动、翻页或双指缩放，确认底层漫画 App 正常响应手势、不被译文层阻挡。
5. **同帧调试对照核验**：
   - 开启调试叠加层后再次翻译同一页，确认屏幕上准确标出原文框、气泡框、安全排版区与字形遮罩范围，以及降级区域的明确原因，且所有框线与原图文字精确对齐（无状态栏/刘海偏移）。
6. **逐段原文对照核验**：
   - 打开原文对照 / 全文面板，确认所有已嵌字区域与已降级保护原画的区域均按阅读顺序完整展示「原文 + 译文」对照。
7. **兼容悬浮卡片与自动连翻防闪验收**：
   - 切换为 **「兼容悬浮卡片」** 模式，确认仍以卡片形式正常展示译文。
   - 长按悬浮球开启自动连翻：保持页面静止 5 秒以上，确认悬浮球与译文层不闪烁、不反复隐藏重绘；翻到下一页并停稳后，确认自动完成一次干净识别并更新译文；手动清除译文后保持静止，确认译文层不会自行重新弹出。
8. **在线 API 配置、异常与离线回退验收**：
   - 进入 **「配置翻译 API」**，先保持开关关闭确认发 0 网络请求、仍走离线引擎；
   - 如自备兼容接口，填入配置并点击 **「测试接口」** 验证返回，再尝试断网或输入错误 Key 确认页面给出明确脱敏提示且无崩溃；
   - 点击 **「清空切回离线」** 后重新翻译，确认自动无缝回退到 `离线机翻 · Google ML Kit`，且同一页面各气泡坐标位置与切换前完全一致。
9. **服务退出与资源释放**：
   - 通过悬浮球停止服务，确认悬浮球、译文层与前台通知全部清理完毕，录屏状态图标消失。

> 开发者如需接入非 JSON/签名型专有协议（如百度/腾讯 MD5/HMAC 签名），仍可新建类实现 `TranslationEngine` 并通过 `TranslatorRegistry.register(...)` 扩展。
