# ScreenTranslator · 屏幕翻译

在 Android 设备上通过悬浮球完成屏幕文字识别、段落合并、本机离线机翻（或自定义在线 API 翻译）以及原位覆盖渲染。

- **未填写在线 API 时默认使用离线机翻**：内置 **Google ML Kit On-Device Translation**（+ Language Identification 自动检测源语种），首次按语言对下载约 30MB 离线包后即可完全断网使用。
- **App 内独立页面配置在线 API（无需改代码）**：主界面提供独立的 **「配置翻译 API」** 按钮，支持在 App 内直接切换 **OpenAI 兼容接口（DeepSeek / GPT / 硅基流动 / Ollama）**、**DeepL** 与 **自定义 HTTP JSON（自由请求体模板 + 响应 JSON 路径）**，并内置一键预设与实测连接。
- 主界面的翻译引擎卡片同时显示当前配置与本次会话最近一次实际使用的引擎。在线 API 关闭或配置不完整时，实际引擎显示为离线机翻 · Google ML Kit。

## 自动连翻与译文显示

- **P0 自动连翻防闪**。静止画面上的探测不会隐藏悬浮球或译文层。帧差只比较有效内容区，排除系统栏、屏幕切口和应用自己的悬浮层。确认画面已变化并停稳后，才进行一次干净截屏和识别。相同结果跳过重绘。手动关闭译文后，静止画面和迟到的翻译结果都不会让译文层重新弹出。
- **P1 竖排气泡与横排全文**。日文竖排列按从右到左的阅读顺序归并到各自气泡，减少逐列翻译造成的断句。横排内容支持全文面板，可按阅读顺序集中查看译文。

## 项目结构

```text
app/src/main/
├── AndroidManifest.xml
├── java/com/screentrans/app/
│   ├── MainActivity.kt                      主控制台（权限、语言、离线包管理、API 配置入口）
│   ├── ApiConfigActivity.kt                 独立「配置翻译 API」页面（零改代码配置 + 测试连接）
│   ├── capture/ScreenCaptureManager.kt      MediaProjection + VirtualDisplay 单帧截屏
│   ├── service/TranslatorForegroundService.kt 前台服务与完整 OCR → 翻译 → 渲染流水线
│   ├── overlay/
│   │   ├── FloatingBallView.kt              可拖拽吸边悬浮球（点按单翻 / 长按连翻 / ×停服）
│   │   └── TranslationOverlayView.kt        全屏覆盖层 + StaticLayout 二分自适应字号排版
│   ├── ocr/
│   │   ├── OcrEngine.kt
│   │   ├── MlKitOcrEngine.kt                ML Kit 离线拉丁/中文/日文/韩文 OCR
│   │   ├── TextBlockMerger.kt               同行/同段智能合并（CJK 无空格 / 拉丁文空格）
│   │   ├── BackgroundColorSampler.kt        纯 Bitmap 边缘 32 点中位色取色 + W3C 对比度配色
│   │   └── FrameChangeDetector.kt           64×64 灰度 MAD 帧差检测（自动连翻跳过静止帧）
│   ├── translator/
│   │   ├── TranslationEngine.kt             可插拔翻译引擎契约
│   │   ├── MlKitOfflineTranslator.kt        默认离线机翻引擎（ML Kit 翻译 + 语种自动识别）
│   │   ├── ConfigurableApiTranslator.kt     App 内配置驱动的在线 API 引擎（OpenAI / DeepL / 自定义 JSON）
│   │   ├── TranslatorRegistry.kt            自动路由（未填 API 回退离线机翻）+ 500 条 LRU 缓存
│   │   └── TranslationMemoryCache.kt        线程安全译文内存缓存
│   └── model/ScreenTransModels.kt           共享数据模型、协议与鉴权枚举
└── res/
    ├── layout/activity_main.xml             主控制台布局
    ├── layout/activity_api_config.xml       独立翻译 API 配置页布局
    ├── values/                              文案、配色、Material 3 主题
    ├── drawable/                            矢量图标前景/背景
    └── mipmap-anydpi-v26/                   自适应启动图标
```

## 在 Android Studio 中运行

1. 选择 **File → Open** 打开含 `settings.gradle.kts` 的项目根目录；确保安装 **Android SDK Platform 35** 且 Gradle JDK 设为 **17**。
2. 项目使用 **Gradle 8.9**（与 AGP 8.7.3 匹配）。因目录中仅含 `gradle-wrapper.properties`，首次同步可在 Android Studio 设置中指定本地 Gradle 8.9 或由 IDE 自动生成 Wrapper。
3. 连接 Android 8.0（API 26）及以上真机或模拟器并运行 `app`。
4. 首次使用步骤：
   - 授予 **悬浮窗权限**（通知权限可选）；
   - 如需纯离线使用，点击主界面 **「下载当前语言离线包」** 提前下载对应语言模型（或直接启动并在首次翻译时自动下载）；
   - 如需使用在线翻译/大模型，点击主界面 **「配置翻译 API」** 填写参数并测试通过；
   - 点击 **「启动悬浮翻译」** 并在系统录屏授权弹窗确认；
   - 切到目标画面，轻点悬浮球翻译当前屏幕，长按切换自动连翻，点击译文任意处关闭。

## App 内配置在线 API 说明（免改代码）

点击主界面 **「配置翻译 API」** 进入独立配置页：

1. **开启「启用在线翻译 API」**（若关闭开关或点击「清空切回离线」，将立刻回退到本机 ML Kit 离线机翻）。
2. **选择协议或点击顶部一键预设**：
   - **OpenAI 兼容接口**：填入 Endpoint（如 `https://api.deepseek.com/chat/completions` 或本地 Ollama 地址）、API Key 与 Model 名称，可选自定义翻译 System Prompt。
   - **DeepL 接口**：填入 Free/Pro Endpoint 与 API Key（自动使用 `Authorization: DeepL-Auth-Key`）。
   - **自定义 HTTP JSON 接口**：直接在页面内填写：
     - **鉴权方式**：`Bearer` / `DeepL-Auth-Key` / 自定义请求头名（如 `X-API-Key`）/ 无鉴权；
     - **请求体 JSON 模板**：批量模式用 `{{texts_json}}`（如 `{"source":"{{source}}","target":"{{target}}","texts":{{texts_json}}}`），逐条模式用 `{{text}}`，同时支持 `{{source}}`、`{{target}}`、`{{model}}`；
     - **响应译文 JSON 路径**：支持点路径、数组下标与通配符，例如 `translations`、`data.translations`、`translations[*].text`、`choices[0].message.content`；
     - **附加请求头**（每行 `Key: Value`）与 **超时秒数**。
3. 点击 **「测试接口」** 实测单句翻译结果，通过后点 **「保存配置」** 即生效。

### 在线 API 的数据边界

截屏和 OCR 始终在设备端完成，在线 API 只替换翻译阶段，不接收屏幕截图。常规屏幕翻译仅在开启在线 API 且配置完整时，才会向所填地址发送识别出的文字和语言代码（具体字段由协议或模板决定）。请求也会带上协议所需的模型、提示词、术语表及所配置的鉴权和附加请求头（如适用）。密钥保存在本机应用的私有存储中，不写入日志。公网接口建议使用 HTTPS。

点击 **「测试接口」** 会使用表单配置发送内置示例文字。关闭在线 API 开关时也可主动测试，测试不会读取屏幕内容，也不会启用后续的在线屏幕翻译。

> 开发者如需接入非 JSON/签名型专有协议（如百度/腾讯 MD5/HMAC 签名），仍可新建类实现 `TranslationEngine` 并通过 `TranslatorRegistry.register(...)` 扩展。
