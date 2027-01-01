# 迭代记录 R80 · AI 章节总结入口（v0.14.44 · 三参考仓清单 P2 D-10）

## 参考与现状（通读实现后）
- 清单 D-10（参考 kira `lib/api/ai_api.dart:16-80` Provider + 提示词预设；`lib/utils/chapter_summary_cache.dart:4-129` 按章缓存、流式进度、命中不重复请求；`docs/persistence-and-cache.md:114,158`）。
- 喵阅改前：
  - 已有翻译 LLM 链路：`llm/CloudFailover.kt`（多端点排序 + 连续失败熔断 / 401 冷 30 分钟 / sticky 上次成功）、`llm/CloudLlmRequest.kt`（OpenAI 兼容请求体 + max_tokens 估算 + extractContent）、`llm/CloudLlmPresets.kt`（endpoint 归一）、`Prefs.cloudLlmOn/cloudProfiles/cloudProfileIndex/cloudLlmModel/cloudLlmUrl`；但真正的云端调用 `cloudLlm / cloudLlmOnce` 是 `MangaOcr.kt` 的 private，且强绑「翻页译文行数校验」；
  - 小说阅读器 `NovelReaderActivity` 有目录 / 书签 / 搜索 / 标注 / 朗读 / 插图，**没有任何章节总结**（grep 总结/summary 无 UI 入口）；
  - 缓存目录只有 `translate/`、`novels/`、`comics/` 等，没有总结缓存与独立计数。
- 结论（按喵阅结构落地，复用现有云端通道，不建第二套 Provider 配置）：
  1. 新增 `llm/ChapterSummary.kt`：纯逻辑（提示词预设 / 正文节选 / 缓存 key）+ 独立缓存目录 `filesDir/summaries` + 通用单次云端调用（同样走 `CloudFailover.order` 多端点保底与熔断、`CloudLlmRequest.body/extractContent`、`CloudLlmPresets.endpoint`）；
  2. 小说阅读器设置列表第一行新增「AI 章节总结」入口 → `showSummaryDialog()`：预设按钮（剧情梗概 / 人物关系 / 一句话 / 自定义…）、状态行（「AI 生成 · 预设 · 模型 / 缓存命中」）、结果区（可选中复制）、「重新生成」强制重生、「复制」带「【AI 生成】」前缀；生成任务随弹窗关闭 / 页面销毁取消；
  3. 缓存页（`Pages.buildCache`）在「存储分域」与「漫画离线缓存」之间新增「AI 章节总结缓存」行：`N 篇 · 大小`，点按二次确认后清空（只删 summaries，不动译文缓存 / 漫画副本 / 小说正文）。

## 实现
### 1. `llm/ChapterSummary.kt`（新增，`llm/` 子包自动归 translate 区）
- 常量：`DIR_NAME="summaries"`、`MAX_SOURCE_CHARS=6000`、`MAX_TOKENS=800`、`SYSTEM_PROMPT`（只依据正文总结、不编造、只输出总结正文）；
- `enum class Preset(id, title, instruction)`：`PLOT("plot","剧情梗概")`（150~250 字：起因、经过、转折、结尾悬念）、`CAST("cast","人物关系")`（出场人物身份 / 关系 / 作用）、`ONE_LINE("one_line","一句话")`（≤40 字）、`CUSTOM("custom","自定义")`（instruction 空，用用户输入）；`PRESETS` 固定顺序；`presetOf(id)` 未知 / 空回落 `PLOT`；
- `sourceSnippet(text, maxChars=MAX_SOURCE_CHARS)`：trim；超长只取前段并追加「\n…（后文已截断）」；`maxChars<=0` 返回空；
- `buildPrompt(preset, custom, chapterTitle, text, maxChars)`：系统 = `SYSTEM_PROMPT`；用户 = 「章节标题：… / 要求：<instruction 或自定义原文> / 章节正文（节选）：\n<snippet>」；空标题回落「（未命名章节）」；
- `cacheKey(bookKey, chapterIndex, model, presetId, custom, text)`：SHA-256 十六进制，输入 = 书 key / 章序号 / 模型 / 预设 id / trim 后自定义要求 / 正文长度 + 正文全文 —— 切模型、切预设、改自定义要求、正文变化都会换 key 自然重生；
- 缓存：`cacheDir(ctx)=filesDir/summaries`；`cacheFile(ctx,key)=<key>.txt`；`readCache`（不存在 / 空 / 异常 → null）；`writeCache`（先写 `<key>.tmp` 再改名覆盖，原子）；`cacheStats(ctx): Pair<Int, Long>` 只统计 `summaries/*.txt` 的篇数与字节；`clearCache(ctx): Int` 只删 summaries 下的文件并返回删除数；
- `Outcome`：`Ok(summary, fromCache, model)` / `NeedsConfig(message)` / `Failed(message)`；
- `suspend fun summarize(ctx, bookKey, chapterIndex, chapterTitle, text, preset, custom, force=false)`：空正文 → Failed；自定义空要求 → Failed（先于配置检查，提示先填提示词）；未开 `cloudLlmOn` → NeedsConfig（引导去 设置 → 翻译 打开云端 LLM）；profile/模型/地址不全 → NeedsConfig；`force=false` 时命中缓存直接 `Ok(fromCache=true)` 不发请求；否则 `buildPrompt` → `callCloud` → 空响应 → Failed(错误原因)；成功 `writeCache` → `Ok(fromCache=false, model)`；
- `callCloud`：`Prefs.cloudProfiles` → `CloudFailover.Endpoint` → `CloudFailover.order(endpoints, cloudProfileIndex)` 依次尝试；成功 `onSuccess`；失败按 fatal 分 `onAuthFailure` / `onTransportFailure`；返回最后错误；
- `callOnce`：POST `CloudLlmPresets.endpoint(url)`（OpenAI 兼容，temperature 0.4，非流式，connect 5s / read 60s）；401/403 → 鉴权文案（fatal）、404 → 模型/路径文案（fatal）、429/5xx/其它非 2xx → 「云端 LLM 返回 code」、200 但 content 空 → 「响应为空」；IOException → 「网络不可用或请求失败：类名」；`CancellationException` 原样抛。

### 2. `NovelReaderActivity.kt`
- 字段：`summaryDialog` / `summaryJob` / `summaryPreset`（默认 PLOT）/ `summaryCustom`；`onDestroy` 取消任务并关闭弹窗（同 R8 弹窗生命周期约定）；
- `showSettingsDialog()` 列表最上方新增行「AI 章节总结 / 剧情梗概 · 人物关系 · 一句话」→ 关闭设置弹窗并 `showSummaryDialog()`；
- `showSummaryDialog()`：标题「AI 章节总结 · 第 N 章 标题」；内容 = 预设按钮（「预设：<当前>」；点开 `chooseDialog` 四预设；选自定义弹 EditText 填要求，空则提示不切）+ 状态行（`colors.link`）+ 可滚动结果区（`colors.text`，`setTextIsSelectable(true)`，高 280dp）；`start(force)` 取消旧任务 → 状态「正在生成（预设）…」→ `loadChapterText(ch)`（走既有章节缓存）→ 空 / `TEXT_EMPTY` 提示正文未加载 → `ChapterSummary.summarize(...)` → `Ok` 状态行「AI 生成 · 预设 · 缓存命中（不重复请求）」或「AI 生成 · 预设 · 模型」+ 正文；`NeedsConfig` / `Failed` 直接显示 message；预设切换后自动 `start(force=false)`（新 key 自然重生）；中性按钮「重新生成」= `start(force=true)`；正按钮「复制」手动接管（空内容提示不关窗；有内容写剪贴板「【AI 生成】<summary>」+ Feedback.ok）；`setOnDismissListener` 取消任务并置空。

### 3. `Pages.kt`（`buildCache`）
- 「存储分域」块之后、「漫画离线缓存」组之前新增行：`UiKit.rowAction(a, ic_translate, "AI 章节总结缓存", "暂无缓存" 或 "N 篇 · 大小")`；点按有缓存时 `confirmClear("清空 AI 章节总结缓存？…不影响译文缓存、漫画离线副本与小说正文…","清空")` → `ChapterSummary.clearCache` → `buildCache` 重建 + flash「已清空 N 篇 AI 章节总结缓存」。

### 4. `scripts/check_areas.py` + `docs/区域划分.md`（两仓）
- `llm/` 子包自动归 translate；TEST 表 `"ChapterSummaryTest": "translate"`、`"ChapterSummaryCacheTest": "translate"`；区域划分 LLM 包条补 `ChapterSummary.kt`。

## 验收对照
- 同章不重复调用：缓存 key = 书+章+模型+预设+自定义要求+正文；`summarize` 默认 `force=false` 先查缓存命中直接返回（`Ok.fromCache=true`），状态行明示「缓存命中（不重复请求）」；`重新生成` 才 `force=true`；
- 切模型 / 预设后可重生：模型在 key 内、预设 id 在 key 内；切换预设自动重来且新 key 不复用旧缓存；
- 无网络 / 未配 LLM 有引导：未开 `cloudLlmOn` → NeedsConfig 指引「设置 → 翻译 里打开云端 LLM」；缺地址/模型 → NeedsConfig 指引「设置 → 翻译 → 云端 LLM 填写」；网络失败 / HTTP 错误 → Failed 明确原因（鉴权 / 404 / 状态码 / 网络不可用）；多端点保底 + CloudFailover 熔断；
- 与翻译缓存互不污染：独立目录 `filesDir/summaries`，不读写 `translate/`；清空只删 summaries（`ChapterSummaryCacheTest.clearOnlyRemovesSummariesAndKeepsOtherDirs` 断言 translate/novels 文件仍在）；
- 缓存独立计数可清：`cacheStats` 只数 `summaries/*.txt`；缓存页独立行 + 确认清空；
- UI 标注「AI 生成」：状态行固定前缀「AI 生成 · …」，复制内容前缀「【AI 生成】」。

## 测试
- 新增 `ChapterSummaryTest.kt`（纯 JUnit，5 项）：四预设与未知回落、内置预设要求非空/自定义为空；`sourceSnippet` trim / 空 / 边界 / 超长截断 / 小上限；`buildPrompt` 标题+要求+正文（不重复未 trim 原文）；空标题回落与自定义要求原文生效；`cacheKey` 64 位十六进制稳定 + 对书 / 章 / 模型 / 预设 / 自定义 / 正文逐一敏感 + 自定义空白不敏感；空标题与 trim 行为。
- 新增 `ChapterSummaryCacheTest.kt`（Robolectric，5 项）：缓存目录名为 summaries 且在 filesDir 下、与 translate 独立；写读 / 缺省 null / 空内容 / 覆盖 / 只统计 .txt（tmp 不算）；清空只删 summaries 保留 translate 与 novels；未开云端 LLM → NeedsConfig 且不写缓存；空正文 / 自定义空要求 → Failed。

## 门禁
- 公开仓：见 rounds_progress.md R80 条目。
- 个人仓：见 rounds_progress.md R80 条目。

## 已知边界
- 请求是**一次性返回**（非流式）：UI 在生成期间显示「正在生成（预设）…」状态行，生成完成一次性显示结果；清单提到的流式进度未做（OpenAI 兼容流式解析跨端点差异大，本期先用非流式 + 端点级熔断保证稳定）；
- 入口只在**小说阅读器**（阅读设置列表第一行）；漫画阅读器（`ReaderActivity`）暂未加入口（清单允许先小说侧；漫画本就少有长文本正文）；
- 长章只取前 `MAX_SOURCE_CHARS=6000` 字符喂给模型（不做分块 map-reduce 总结，避免多次调用与不可控成本）；
- 总结缓存不进 StorageDomains 的 11 域计数（filesDir 下未知目录归 APP_DATA），单独在缓存页一行展示与清空；
- 云端调用异常归类与翻译通道 `MangaOcr.cloudLlmOnce` 同口径（401/403/404 fatal；其余非 2xx / 空响应按传输失败），但代码独立（不强改翻译链路）。
