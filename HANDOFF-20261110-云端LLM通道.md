# 喵阅 · OCR 二次识别证否 + 云端 LLM 通道落点（2026-11-10）

> 承接 `HANDOFF-20261110-三处P0修复与翻译实测.md`（下称**主文档**）。本文件只记**本轮新增**：
> 局部放大二次识别的实测否证、以及「下一步做云端 LLM 通道」这个决策和它的代码落点。
> 项目：`C:\Users\17003\.zcode\workspace\default\comic_reader`；包名 `com.dsh.comic`。
> 工作区**干净**（`git status` 空），HEAD = `573f49e`，门禁 **1558 项全绿**。

---

## 0. 一句话状态

**OCR 端侧调参这条路已经走死并已回退（提交 `2062fe2`）；方向定为「加云端 LLM 翻译通道」，
代码一行未写，落点已侦察完（§4 可以直接照着改）。**

- 已提交：`2062fe2` revert 二次识别、`573f49e` 主文档回填。
- 未做：云端 LLM 通道（本文件 §4 是施工图）、manga-ocr 移植、人工校对锁定。

---

## 1. 本轮做了什么

| # | 产物 | 状态 |
|---|---|---|
| 1 | 5 页真机样本逐条判定二次识别（25 处改动） | ✅ 完成，**净负** |
| 2 | 回退 `refineCrop`（提交 `2062fe2`） | ✅ 完成，门禁 1558 全绿 |
| 3 | 主文档回填：§3 追加三 / §5 踩坑 15-16 / §6 第 4 条重排 | ✅ 完成（`573f49e`） |
| 4 | 三条候选路线的成本对比，用户拍板「云端 LLM 通道」 | ✅ 决策完成 |
| 5 | 云端 LLM 通道的代码落点侦察（本文件 §4） | ✅ 侦察完，未动手 |

回退后 `MangaOcr.kt` 与 `d351cc6` 的差异**只有 7 行注释**（把否证结论留在原地，防止后人重开这条路）。

---

## 2. 关键结论（都有数据）

### 2.1 二次识别：净负，已回退

5 页真机样本、18 个气泡、**改动 25 处（139%）**，逐条人工判定：

| 判定 | 条数 | 例子 |
|---|---|---|
| 改好 | 5 | `食事0日→食事3日`、`なんでない→なんでもない`、`ペっと..→えっと`、删多余 `ト` |
| **改坏** | **11** | 见下三类 |
| 中性（只动标点/空格） | 6 | `絶対に.→絶対に`、`お前.→お前。` |
| 混合 | 3 | `かわいうつて→かわいそうって`（对）但 `駆られちやった→駆られらゃった`（错） |

坏法三类，**都是结构性的，调倍数救不回来**：

1. **字符顺序倒置**：`俺が → が俺`、`ねえだろ! → えなろねだ`、`あすき → きあす「あ`。
   裁剪图放大后 ML Kit 的列检测变了，竖排「右列→左列、列内上→下」重排直接失效。
2. **截断**：`あれ2年の東雲さんだろ... → あれ2年の`（长度只剩 36%）。
3. **新乱码**：`かんけい → けヨか!こい3ん.`、`かんけい → かんけヨかけJん`。

**最关键的一点：字符级误认一个都没修好。** `ちっと → ちょつと`，`っ` 依然是 `つ`。
放大只补了像素，没补模型的语言先验 —— **「看得更清楚」≠「认得对」**。

离线试过用判据救（长度比 0.8~1.25 + LCS ≥ 0.75 + 字母数字不新增）：能挡掉 11 条坏改动里的 9 条，
但会误杀 `ペっと.. → えっと`，且每页 +400ms（中位 389ms）、OCR 文本一变缓存 key 就变
（已翻译的书整本重译）。剩下 4 条改好摊到 90 行/5 页里约 **4.4%**，**不抵代价**。

### 2.2 分辨率不是原因（顺手排除）

`MAX_LONG_SIDE = 2048`，而真机页面是 **1280×1816** —— `downscaleIfHuge` 根本没触发，
ML Kit 是在**全分辨率**下把字认错的。所以「提高输入分辨率」这个方向不用再试。

### 2.3 换通用 OCR 引擎这条路 10-17 已经证否过

`HANDOFF-20261017-生肉翻译评估.md` §2 的实测：**PaddleOCR 日文模型（`rec_ja_v3.onnx`，
仓库 `tools/ocr_models/` 里就有）**在真日漫页 `spike-sample-page.jpg` 上输出
`ゴにロローニサビーン田市当市山旧一式印山王岩出和町…`，置信 **0.302** —— 同样是乱码。

**结论：不是「选哪个引擎」的问题，是「通用文档 OCR」这个类别在漫画上不行。**
要换只能换漫画专用模型（manga-ocr / comic-text-detector），成本见 §3。

### 2.4 端侧质量天花板 = 1.5B 模型 + 通用 OCR

「不影响阅读」这一层已经收口（碎字、句尾 `>`、孤立数字均真机验证消失）。
剩下的错译来自两头：**OCR 字符级误认**（上游）+ **1.5B 小模型的语言能力**（下游）。
两头的端侧方案都已探到边界，所以质量要再上一档，只能换**模型规模**。

---

## 3. 决策：为什么是云端 LLM 通道

现状是**三级降级**（`MangaOcr.translateBatch`）：`本地 LLM(1.5B)` → `彩云` → `Google gtx`。
后两级都是**通用机翻**，没有上下文、不吃术语表、不懂二次元语感 —— 这就是「读起来不像汉化组」的直接原因。

三条路对比（用户已拍板选 1）：

| 方案 | 质量上限 | 成本 | 主要风险 |
|---|---|---|---|
| **1. 加云端 LLM 通道** ✅ | 高（大模型 + Sakura 人设 + 整页上下文 + 术语表全套生效） | 估**几毛~几元/千页**（未实测） | 内容**离开设备**（这本书是成人向）、需要 key |
| 2. 端侧换 manga-ocr | 最高（漫画专用） | 工期**按天** | ~400MB 转 ONNX + 配 comic-text-detector；手机速度未知；安装包体积硬伤 |
| 3. 人工校对 + 锁定 | 确定（人改） | 中等 UI 工作量 | 需要用户参与 |

方案 1 是**唯一不改架构、只加一级通道**的做法：prompt、术语表、掩码、上下文、质量闸门
全部现成，插进去就生效。方案 3 与方案 1 不冲突，可作为后续叠加。

> ⚠ 隐私前提要写进设置页文案：选了云端通道，**日文原文会发到第三方**。默认关闭，用户自己开。

---

## 4. 云端 LLM 通道落点（施工图，尚未动一行代码）

### 4.1 插入位置

`app/src/main/java/com/dsh/comic/MangaOcr.kt`，`translateBatch` 里 **701~716 行**的降级链：

```kotlin
// 现在
val fromLocal   = LlmBackends.active()?.let { ... }?.let { sanitize(it) }
val fromCaiyun  = if (fromLocal == null) caiyun(ctx, masked, missing, legend)?.let { sanitize(it) } else null
val fromGoogle  = if (fromLocal == null && fromCaiyun == null) googleGtx(missing)?.let { sanitize(it) } else null
val fresh       = fromLocal ?: fromCaiyun ?: fromGoogle ?: emptyMap()

// 目标：本地 → 云 LLM → 彩云 → gtx
val fromCloud   = if (fromLocal == null) cloudLlm(ctx, usedGlossary, masked, missing, legend, history)?.let { sanitize(it) } else null
val fromCaiyun  = if (fromLocal == null && fromCloud == null) caiyun(...)?.let { sanitize(it) } else null
val fromGoogle  = if (fromLocal == null && fromCloud == null && fromCaiyun == null) googleGtx(...)?.let { sanitize(it) } else null
val fresh       = fromLocal ?: fromCloud ?: fromCaiyun ?: fromGoogle ?: emptyMap()
```

**顺序的理由**：本地 LLM 仍是第一优先（离线可用、零成本），云 LLM 只在本地没模型/没 ready 时接管，
彩云与 gtx 退化成兜底。这样老用户行为不变。

### 4.2 新函数签名（照 `translateViaLocal` 的形状写，776 行可对照）

```kotlin
private suspend fun cloudLlm(
    ctx: Context,
    glossary: List<GlossaryEntry>,
    masked: List<String>,
    originals: List<String>,
    legend: Map<String, String>,
    history: List<String> = emptyList(),
): Map<String, String>? = withContext(Dispatchers.IO) { /* 见 4.6 */ }
```

### 4.3 现成可复用的件（**不要重写**）

| 件 | 位置 | 用途 |
|---|---|---|
| `LlmPrompt.build(glossary, history, masked, legend, STYLE_SAKURA)` | `llm/LlmPrompt.kt:131` | 返回 `Bundle(system, user, lines, legend)`，直接就是两条 message |
| `LlmPrompt.STYLE_SAKURA` | 同上 | Sakura 人设；**云模型若也是 Sakura 系就用它**，否则 `STYLE_GENERIC` |
| `LlmPrompt.parseOutput(raw, expected)` | `llm/LlmPrompt.kt:198` | 按行切分 + 行数校验，返回 `List<String>?`；**别自己写切行** |
| `TermMasker.unmask(zh, legend)` | `translate/TermMasker.kt` | 占位符还原，模型不守规矩也不会崩 |
| `sanitize(m)` | `MangaOcr.kt:759` | 质量闸门（先 repair 再判坏，坏行不进缓存）。**四个通道共用，新通道必须过** |
| `backoff(attempt)` / `MAX_ATTEMPTS` | `MangaOcr.kt:936 / 488` | 瞬时错误退避重试，`MAX_ATTEMPTS = 3` |

### 4.4 需要新增的 Prefs 键

`app/src/main/java/com/dsh/comic/Prefs.kt`（`K_CAIYUN_TOKEN` 在 851 行附近，getter/setter 在 493~503 行，照抄即可）：

```kotlin
private const val K_CLOUD_LLM_ON    = "cloud_llm_on"      // Boolean，默认 false
private const val K_CLOUD_LLM_URL   = "cloud_llm_url"     // String，空 = 未配置
private const val K_CLOUD_LLM_KEY   = "cloud_llm_key"     // String，空 = 不带 Authorization
private const val K_CLOUD_LLM_MODEL = "cloud_llm_model"   // String，空 = 用默认 model 名

fun cloudLlmOn(c: Context) = sp(c).getBoolean(K_CLOUD_LLM_ON, false)
fun setCloudLlmOn(c: Context, v: Boolean) { sp(c).edit().putBoolean(K_CLOUD_LLM_ON, v).apply() }
// url / key / model 三个 String 照 caiyunToken 的写法（trim，空串表示未配置）
```

**`on` 单独一个开关**：只配了 URL 但没开开关时不能生效，否则用户填一半就开始往云端发原文。

### 4.5 设置页入口

`app/src/main/java/com/dsh/comic/Pages.kt`，**518~545 行**那条「翻译 API Token」（彩云）是现成模板：
`UiKit.rowChevron(...)` → `AlertDialog` + `EditText` + 说明 `TextView`。照抄一份，内容换成：

- 开关：`cloud_llm_on`
- 端点：`https://…/v1/chat/completions`（OpenAI 兼容格式）
- API Key（`TYPE_CLASS_TEXT or TYPE_TEXT_VARIATION_PASSWORD`）
- 模型名
- 说明文案**必须写明**：开启后日文原文会发送到该服务，仅在你信任该端点时使用。

### 4.6 实现要点（都是会踩的地方）

1. **请求体**：OpenAI 兼容 `{"model":…, "messages":[{"role":"system","content":bundle.system},
   {"role":"user","content":bundle.user}], "temperature":0.3, "stream":false}`。
   `bundle.user` 已经含术语表 / 上文 / 占位符对照 / 待译，**不要再拼一遍**。
2. **`max_tokens` 要按输入估**：`masked` 的中文字数 ≈ 日文字数 × 1.6，给 1.5 倍余量、上限 2048。
   写死小值会把长页截断 → `parseOutput` 行数校验失败 → 整批降级，等于白花钱。
3. **超时**：`connectTimeout = 8_000`、`readTimeout = 60_000`。
   注意单页总预算是 `TranslateRunner.PAGE_BUDGET_MS = 120_000`（`tasks/TranslateRunner.kt:132`），
   60s 读取已经吃掉一半，**重试只对 429/5xx 做 1 次**，别用彩云那套 3 次退避。
4. **错误分类**：`401/403` 直接返回 null（key 错，重试无意义，交下一级）；`429/5xx` 退避 1 次；
   其他 4xx 直接 null。**不要吞异常后返回空 map** —— 空 map 会让 `fresh.isEmpty()` 走「什么都没翻到」，
   和「通道失败」在日志上分不开。
5. **HTTP 明文**：先看 `CleartextPolicy.kt`。如果是 `http://` 的自建 Sakura 端点，需要放行；
   如果是 `https://` 则无影响。**这一点动手前必须先确认**（见 §6 第 0 步）。
6. **行数校验**：`parseOutput` 返回 null 或 size 不符 → 返回 null 整批降级。
   半截结果会污染缓存（缓存 key 只看原句 + 术语表版本，一旦落盘就永久命中）。
7. **缓存键不需要改**：通道换了但「原句 + 术语表版本」不变，云通道的译文会覆盖本地通道的旧值 ——
   这正是想要的（用户开了云通道，重翻就该拿到更好的译文）。**但**：如果要做本地/云的 A/B，
   得像 `glossaryAbOff` 那样在 key 前缀里加标记，否则两边互相命中，A/B 直接失效。

### 4.7 单测怎么写（不联网也能测）

`LlmPrompt` 是纯函数、`parseOutput` 是纯函数、`sanitize` 是纯函数 —— 三个都能离线测。
新增建议：
- `CloudLlmRequestTest`：把「估 max_tokens」「构造 JSON」抽成纯函数再测（**别在 suspend 里拼 JSON**）；
- `LlmPromptTest` 补一条：`STYLE_SAKURA` 的 system 里必须含「要求：」结构标记（主文档踩坑，1.5B 模型会把整段 prompt 当正文复述）；
- 行数不符 → null 的分支。

---

## 5. 踩坑（本轮新增，已同步进主文档 §5 的 15/16 条）

15. **「放大再认一遍」是错的修法**：改动率 139% 就说明这不是微调而是重写；
    判价值必须**逐条看 `before => after`**，看总体改动率会得出「有变化」这种没用的结论。
16. **`gate.ps1` 不能用 `powershell.exe -File` 跑**：Windows PowerShell 5.1 按 GBK 解 UTF-8 中文注释
    → `字符串缺少终止符` / `缺少右"}"` 一串 ParserError，看起来像脚本本身坏了。
    用 PowerShell 7 直接 `& '.\scripts\gate.ps1'` 正常。**和「.bat 必须纯 ASCII」是同一类编码坑。**
17. **小模型的 prompt 预算不能直接搬给云模型**（施工时注意）：本地 prompt 为了省 prefill 反复压缩到
    105 字符；云模型 prefill 不要钱，**Sakura 官方完整人设可以放回去**。别为了「两边一致」而沿用压缩版。

---

## 6. 下一步（按顺序，带验收口径）

**第 0 步（动手前必须问清楚）**：云端的**目标端点**是哪一个？

- 自建 Sakura（`http://` 局域网 / `https://` 反代）→ 要确认 `CleartextPolicy` 放行、以及模型名；
- 商业 API（DeepSeek / 通义 / 智谱 等 OpenAI 兼容端点）→ 要确认用户有 key、以及是否接受内容出境/出设备。

**端点定不下来就别写代码** —— 写完了连不上，等于零。

1. **Prefs 四个键 + getter/setter**（纯加，无风险，可先落）。
2. **`cloudLlm()` 实现 + 插入降级链**（§4.1/4.2/4.6）。验收：`assembleDebug` 通过、
   门禁 1558+ 全绿、真机开着云通道翻一页能出中文。
3. **设置页入口**（§4.5）。验收：填 URL + key 后保存、重进设置页值还在、开关关掉后不再发请求。
4. **真机 A/B**：同一页分别用「本地 1.5B」和「云通道」翻，**截图并排**。
   判据不看「通不通顺」这种主观话，看三条：① 有没有把原文漏译成空；② 专名/称谓是否一致；
   ③ 句尾语气词是否像人话。这是主文档 §6 第 2 条「翻译语义」的正式验收。
5. 通过后再考虑：**术语表 LOCK/HINT 拆分**（主文档 §6 第 5 条，现在 2096 条全走掩码，
   `おはようございます` 被锁成「早上好」，角色懒散时该是「早」）。
6. 人工校对 + 锁定（方案 3）作为长期项，不与上面冲突。

**不要再碰的方向**（本轮已证否，别浪费时间）：
- 局部放大 / 锐化 / 二值化等**图像域**调参（§2.1）；
- 提高 OCR 输入分辨率（§2.2，已经是全分辨率）；
- 换通用 OCR 引擎（§2.3，PaddleOCR 已试过）。

---

## 7. 文件与环境

### 7.1 本轮涉及的文件

| 路径 | 说明 |
|---|---|
| `app/src/main/java/com/dsh/comic/MangaOcr.kt`（976 行） | 降级链 701~716、`sanitize` 759、`translateViaLocal` 776、`caiyun` 804、`googleGtx` 897、`MAX_BATCH` 746 |
| `app/src/main/java/com/dsh/comic/llm/LlmPrompt.kt`（227 行） | `build` 131、`parseOutput` 198、`STYLE_SAKURA` |
| `app/src/main/java/com/dsh/comic/Prefs.kt`（1386 行） | `caiyunToken` 493~503、`K_CAIYUN_TOKEN` ~851 |
| `app/src/main/java/com/dsh/comic/Pages.kt`（2795 行） | 设置页「翻译 API Token」模板 518~545 |
| `app/src/main/java/com/dsh/comic/tasks/TranslateRunner.kt` | `PAGE_BUDGET_MS = 120_000`（132 行） |
| `app/src/main/java/com/dsh/comic/translate/TranslationQuality.kt` | 质量闸门（写/读缓存两侧共用） |

### 7.2 命令

```powershell
# 门禁（必须用 PowerShell 7 直接跑，不要 powershell.exe -File）
Set-Location 'C:\Users\17003\.zcode\workspace\default\comic_reader'
& '.\scripts\gate.ps1'          # 期望：[gate] OK 通过：1558 项单测全绿

# 真机
adb devices                     # 期望 2HMYD22331403589  device
adb pull /sdcard/Android/data/com.dsh.comic/files/ocr_dump.jsonl .
```

### 7.3 两份交接文档

| 仓库内 | 上色项目内 |
|---|---|
| `HANDOFF-20261110-三处P0修复与翻译实测.md`（主文档） | `docs\交接-20261110-喵阅三P0修复与翻译实测.md` |
| `HANDOFF-20261110-云端LLM通道.md`（本文件） | `docs\交接-20261110-云端LLM通道.md` |

两份内容**必须 md5 一致**（本轮主文档回填后 md5 = `27c1d1dbafd49d6d0f7ae48fdd6b312f`）。
上色项目根目录是 `C:\Users\17003\WorkBuddy\2026-11-01-21-01-54`。
