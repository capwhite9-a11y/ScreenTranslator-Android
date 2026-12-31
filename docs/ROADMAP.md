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
- 实测复杂网点底、密排拟声词与长条漫场景下的 `DbNetBoxDecoder` 阈值（`dbNetThreshold` / `scoreThreshold`）与韩语 MAD 空格恢复效果；
- 视真实样张反馈评估接入双输出头 `comic-text-detector`（显式气泡框 + 像素级字形分割掩膜）以及可选移除 ML Kit CJK OCR 进一步压低 APK 体积至 ~20 MiB。
