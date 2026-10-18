# 任务卡 T3：术语表管理界面（独立 Activity）

> 给外部 AI 的完整任务说明，可整篇复制。你有本机文件读取权限，请直接读源码。

## 0. 边界

**允许新建/修改的文件，只有这两个**：
```
新建：app/src/main/java/com/dsh/comic/GlossaryActivity.kt
修改：app/src/main/java/com/dsh/comic/Pages.kt   （只加一个入口，改动不超过 30 行）
```

**严禁碰** `ReaderActivity.kt`（另有人在改，会冲突）、`MangaOcr.kt`、`translate/GlossaryStore.kt`、`translate/TermExtractor.kt`、任何 `.xml` 布局、`AndroidManifest.xml`、任何 `build.gradle`。

**不许运行 gradle / adb / 编译。**

> 注意：因为是**代码建 View + 用 `Intent` 显式启动**，不需要改 manifest（`GlossaryActivity` 用代码 `Intent(this, GlossaryActivity::class.java)` 启动即可）。如果你认为必须改 manifest，写进报告，不要动手。

## 1. 项目

| 项 | 值 |
|---|---|
| 根目录 | `C:/Users/17003/.zcode/workspace/default/comic_reader` |
| 技术栈 | Kotlin + Android 原生 View（**不是 Compose**），minSdk 24 |
| 定位 | 个人自用本地漫画阅读器，零数据外传 |
| 注释语言 | 中文，解释「为什么」，不是「做了什么」 |

## 2. 背景：术语表目前是「死代码」

生肉翻译的链路是：OCR 出日文 → **术语掩码**（把「佐藤さん」换成私用区占位符）→ 在线翻译 → 还原成锁定的中文译法。

掩码依赖 `GlossaryStore.load(ctx, bookKey)` 读到的条目。但：

- `GlossaryStore.save()` 在**生产代码里零调用**
- `TermExtractor.extract()` 在**生产代码里零调用**
- 整个 App 里没有任何界面能创建术语表

结果：术语表文件永远不存在 → 掩码恒为空转 → 「全书译法统一」这个核心卖点**目前完全没生效**，而且用户完全不知道。

你的任务就是补上这个界面。

## 3. 必须先读的源码

1. `app/src/main/java/com/dsh/comic/translate/GlossaryStore.kt` —— 全文。重点：`load()` / `save()` / `version()` / `file()` 的签名，以及 `mergeCandidates()`（如果存在，看它干什么）
2. `app/src/main/java/com/dsh/comic/translate/Glossary.kt` —— `GlossaryEntry(ja, zh)` 的定义
3. `app/src/main/java/com/dsh/comic/translate/TermExtractor.kt` —— 全文。`extract()` 的入参出参
4. `app/src/main/java/com/dsh/comic/Pages.kt` —— 只看它怎么往设置页加一行（找一个已有的「输入框 + 说明文字」行作为模板），**不要通读**
5. `app/src/main/java/com/dsh/comic/UiKit.kt`（若存在）—— `dp()` 等工具函数

## 4. 要做的事

### 4.1 新建 `GlossaryActivity`

**用代码建 View，不许新增 layout xml。** 参照项目现有 Activity 的写法（`Pages.kt` 里能看到风格）。

Intent 入参：
- `book_key: String`（必填，书级 key，由调用方传）
- `book_title: String`（选填，仅用于标题显示）

界面结构（从上到下）：
1. 顶部标题栏：返回按钮 + 标题「术语表 · <book_title>」+ 右侧「保存」按钮
2. 一行说明文字（小字灰色）：「日文原文 → 固定中文译法。这里填过的词，全书都会按这个译法翻译。」
3. 一个可滚动的条目列表，每行是：
   - 左：日文（可编辑输入框）
   - 中：一个「→」
   - 右：中文（可编辑输入框）
   - 最右：删除按钮（×）
4. 底部两个按钮：「+ 添加一条」、「从本书自动抽取」

### 4.2 数据读写

- 打开时：`GlossaryStore.load(this, bookKey)` 填充列表
- 点「保存」：把当前列表里 **ja 和 zh 都非空** 的条目，调 `GlossaryStore.save(this, bookKey, entries)`，然后 `finish()`
- 返回键：如果有未保存改动，弹确认框（`AlertDialog`：「有未保存的修改，确定放弃？」），确认后才 `finish()`
- 用 `onBackPressedDispatcher` 或 `onBackPressed` 覆写都可以，但要**真的拦住**

### 4.3 「从本书自动抽取」

这个按钮**不需要真的去解码整本书**（那太重、会 OOM，也不在你的边界内）。做法：

- 弹一个 `AlertDialog`，说明：「自动抽取需要先有已翻译的页面作为语料。请在阅读器里翻译几页之后再回来。」
- 或者：如果 `GlossaryStore` 里有现成的候选来源（比如 `mergeCandidates` 能从已存译文里抽），就用它；**没有就只弹说明，不要自己造数据**

**绝对不要**在这个 Activity 里去调 `PageLoader` / `MangaOcr` / 解码图片。

### 4.4 `Pages.kt` 加入口

在设置页合适的位置（例如「翻译」相关分组附近，或跟彩云 Token 那一行同组）加一行：
- 标题：「术语表」
- 副标题：「管理全书译法的固定用词」
- 点击：需要 `bookKey`。**设置页没有「当前书」概念**，所以点击时弹一个列表，列出 `filesDir/glossary/` 下所有已存在的术语表文件（用 `GlossaryStore.file()` 或 `dir()` 反推文件名），选一个进入；如果目录为空，就提示「还没有任何书的术语表，先在阅读器里翻译几页」。

> 如果 `GlossaryStore` 没有暴露「列出所有 bookKey」的能力，**不要改 GlossaryStore**。改成：点击时弹 `EditText` 让用户手动输入书名 key —— 丑但可用，并在报告里说明这是妥协。

## 5. 硬约束

1. 只碰 `GlossaryActivity.kt`（新建）和 `Pages.kt`（≤30 行改动）
2. 不跑 gradle / adb / 不编译
3. 不新增第三方依赖；只用 Android SDK + 项目已有类
4. 注释中文、简短
5. Kotlin 1.9 语法；所有符号必须 import
6. 界面配色沿用项目现有风格（先看 `Pages.kt` 里怎么设背景色和文字色，**别自己发明一套**）
7. 不要动 `GlossaryStore` 的任何逻辑，只调它的公开方法

## 6. 交付

写到：
```
C:/Users/17003/.zcode/workspace/default/glm_outbox/T3/app/src/main/java/com/dsh/comic/GlossaryActivity.kt
C:/Users/17003/.zcode/workspace/default/glm_outbox/T3/app/src/main/java/com/dsh/comic/Pages.kt
```
完整文件，不要 diff。

## 7. 自检

1. `bookKey` 从 Intent 拿，为空时怎么处理？
2. 「保存」按钮：空条目（ja 或 zh 有一个空）有没有被过滤掉？
3. 返回时未保存改动的确认框真的拦住了吗？在哪一行？
4. 有没有在 UI 线程做文件 IO？（`GlossaryStore.load/save` 是同步的，要放 IO 线程）
5. `Pages.kt` 改了几行？有没有动到别的逻辑？
6. 有没有碰 manifest / layout xml / 别的 .kt？
7. 拿不准的地方列出来。
