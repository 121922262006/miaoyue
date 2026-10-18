# 任务卡 T1：接上「译文覆盖回气泡」的渲染链

> 这份文档是给外部 AI 的完整任务说明，可整篇复制。你有本机文件读取权限，请直接读源码，不要凭空推测。

## 0. 你的边界（最重要，违反即作废）

**只允许修改 1 个文件**：
```
C:/Users/17003/.zcode/workspace/default/comic_reader/app/src/main/java/com/dsh/comic/ReaderActivity.kt
```

以下**一律不许动**：`BubbleRenderer.kt`、`TranslateStore.kt`、`MangaOcr.kt`、`Bubble.kt`、任何 `.xml` 布局、任何 `build.gradle`、任何测试文件。

如果你认为别处也必须改，**不要动手**，写进报告的「建议」一节。

**不许运行 gradle / adb / 编译**。交付方统一编译，避免并发抢 Gradle daemon 与内存。

## 1. 项目

| 项 | 值 |
|---|---|
| 根目录 | `C:/Users/17003/.zcode/workspace/default/comic_reader` |
| 技术栈 | Kotlin + Android 原生 View（**不是 Compose**），minSdk 24 |
| 定位 | 个人自用本地漫画阅读器，零数据外传是硬约束 |
| 语言 | 代码注释全部中文，风格是「解释为什么这么做」，不是「解释做了什么」 |

## 2. 必须先读的源码

按顺序读，读懂了再动手：

1. `ReaderActivity.kt` **949–1017 行** —— 现有 `translateCurrentPage()` 与 `showTranslation()`
2. `ReaderActivity.kt` **495–540 行** —— `chapterKeyOf()` / `chapterSessionOf()` / `bookKeyOf()` 三个取 key 的公共入口，注释里写清了为什么要分开
3. `MangaOcr.kt` **约 419 行起** —— `PageTranslator.translateBubbles()` 的签名与返回值
4. `translate/BubbleRenderer.kt` —— `renderPage()` 的签名与「原页不改、返回新位图」的约定
5. `translate/TranslateStore.kt` —— `savePage()` / `load()` 的签名与目录约定
6. `PageLoader.kt` 约 87 行 —— `fun get(index: Int): Bitmap?`

## 3. 现状（已核实，不是猜测）

`translateCurrentPage()` 目前只调 `PageTranslator.translatePage()`，拿到 `List<Pair<日文, 中文>>`，然后弹一个**纯文本对照对话框**。

**`BubbleRenderer.renderPage` 和 `TranslateStore.savePage` 在全项目里零调用。**

也就是说：「把译文覆盖渲染回原气泡」这个核心能力，代码写好了，但一根线都没接。真机上点「翻译本页」只能看到文字列表，看不到任何画面变化。你的任务就是把这根线接上。

## 4. 要做的事

### 4.1 取图必须按「视口所在章」取

现在的问题：`loader` 字段只在开书时赋值一次，跨章连续滚动之后它仍指向**第 1 章**；而 `current` 是**章内**页号。直接 `loader?.get(current)` 会取到错页。

改成：
```kotlin
chapterLoaders[currentChapter]?.get(current) ?: loader?.get(current)
```
`chapterLoaders` 是 `HashMap<Int, PageLoader>`，在跨章预取/切章时会填充。取不到再退回 `loader`。

### 4.2 两个 key 必须分开用（这是本任务的设计核心，别搞混）

| 用途 | 用哪个 | 为什么 |
|---|---|---|
| **术语表** | `bookKeyOf()`（书级） | 「全书译法统一」是按**书**算的 |
| **译文落盘** | `chapterKeyOf()`（章级） | `TranslateStore.savePage` 的 `index` 是**章内页号**；若用书级 key，不同章的第 3 页会互相覆盖 |

任一返回 null 就**直接 return**，不弹错误框（与项目现有风格一致：能静默就静默，不打扰用户）。

### 4.3 改后的主流程

```
取位图（IO 线程）
  → PageTranslator.translateBubbles(ctx, bmp, bookKey)   // Pair<List<Bubble>, Map<原文, 译文>>?
  → BubbleRenderer.renderPage(bmp, bubbles, zh)          // Bitmap?，可能 null
  → TranslateStore.savePage(ctx, chapterKey, current, bubbles, zh, rendered)
  → 弹全屏预览
```

四个失败分支必须各自明确处理，不许合并：

| 情况 | 判据 | 处理 |
|---|---|---|
| 位图取不到 | `bmp == null` | 沿用现有文案「这一页没能读出来」 |
| OCR 失败 | `translateBubbles` 返回 `null` | 沿用现有「识别失败（${MangaOcr.lastError()}）」 |
| 没认到文字 | 返回的 `bubbles.isEmpty()` | 沿用现有「这一页没认到文字」 |
| 渲染失败 | `renderPage` 返回 `null` | **仍然要 `savePage` 落盘文本**（`bitmap` 传 null），预览退化为显示原图，并明确提示「渲染失败，仅显示原文」 |

所有取图 / OCR / 翻译 / 渲染 / 落盘都在 `Dispatchers.IO`，主线程只负责弹窗和 dismiss loading。loading 遮罩必须在**每个**分支都 dismiss（包括异常分支）。

### 4.4 新增全屏预览

函数建议命名 `showTranslatedPreview(...)`。**用代码建 View，不许新增 layout xml**。

要求：
- 全屏 Dialog：`Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)`
- 一个 `ImageView`，`scaleType = FIT_CENTER`，背景纯黑
- 初始显示**渲染图**；渲染图为 null 时显示**原图**
- **点击画面任意位置切换「译文 / 原文」**，并在底部显示一行小字提示当前状态（如「点一下看原文」/「点一下看译文」）
- **长按** → 打开原有的 `showTranslation(pairs)` 文本对照面板（`pairs` 从 `bubbles` + `zh` 现算：`bubbles.map { it.text to (zh[it.text] ?: "") }`）
- 返回键关闭；再点底部提示文字也关闭

### 4.5 不许破坏现有行为

- `showTranslation()` **原样保留**，不删、不改签名、不改内部逻辑
- 它从「点按钮直接弹」变成「长按预览图弹」，仅此而已
- 不要动 `translateCurrentPage()` 以外的任何既有函数

## 5. 硬约束

1. 只改 `ReaderActivity.kt` 一个文件
2. 不跑 gradle / adb / 不编译
3. 不新增第三方依赖
4. 注释中文、简短（一两句说明动机），不要长篇大论
5. 不顺手重构无关代码、不调整格式、不改 import 顺序 —— 改动面越小越好
6. **位图生命周期**：`renderPage` 内部会 `src.copy()`，返回的是新位图。传进去的 `bmp` 来自 `PageLoader` 的缓存，**绝对不要 `recycle()` 它**，否则后续翻页会崩
7. Kotlin 语法必须能通过 Kotlin 1.9 编译；不要用未导入的符号

## 6. 交付方式

把改好的**完整** `ReaderActivity.kt` 写到：
```
C:/Users/17003/.zcode/workspace/default/glm_outbox/T1/app/src/main/java/com/dsh/comic/ReaderActivity.kt
```
（完整文件，**不要 diff、不要片段**。目录已建好。）

## 7. 报告里必须逐条回答的自检

1. 跨章场景：连续滚到第 2 章再点「翻译本页」，取的是第 2 章的图吗？依据哪一行？
2. `bookKeyOf()` 和 `chapterKeyOf()` 有没有用反？各自传给了哪个函数？
3. 四个失败分支分别落在哪个行号？loading 遮罩是否每个分支都 dismiss 了？
4. 有没有在主线程碰网络、OCR 或大图运算？
5. 有没有动到 `ReaderActivity.kt` 以外的文件？
6. 你改动或新增了哪几个函数？各自行号范围？
7. 有没有你拿不准、需要真机验证的地方？
