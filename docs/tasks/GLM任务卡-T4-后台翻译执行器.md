# 任务卡 T4：后台整章翻译执行器（TranslateRunner）

> 给外部 AI 的完整任务说明，可整篇复制。你有本机文件读取权限，请直接读源码。

## 0. 边界

**允许新建/修改的文件，只有这三个**：
```
新建：app/src/main/java/com/dsh/comic/tasks/TranslateRunner.kt
新建：app/src/test/java/com/dsh/comic/tasks/TranslateProgressTest.kt
修改：app/src/main/java/com/dsh/comic/tasks/TranslateTask.kt   （只允许新增字段/方法，不许删改已有字段）
```

**严禁碰** `ReaderActivity.kt`、`MangaOcr.kt`、`BubbleRenderer.kt`、`TranslateStore.kt`、`GlossaryStore.kt`、任何 `.xml`、`AndroidManifest.xml`、`build.gradle`。

**不许运行 gradle / adb / 编译。**

## 1. 项目

| 项 | 值 |
|---|---|
| 根目录 | `C:/Users/17003/.zcode/workspace/default/comic_reader` |
| 技术栈 | Kotlin + Android 原生 View，minSdk 24，Kotlin 协程 |
| 定位 | 个人自用本地漫画阅读器，零数据外传 |
| 注释语言 | 中文，解释「为什么」 |

## 2. 背景

生肉翻译目前只能**一页一页手动点**。整章几十页，用户不可能守着点。

`tasks/TranslateTask.kt` 里**已经定义好了状态机数据类**（`TaskStatus` 枚举 + `TranslateTask` data class，含 `cursor` 断点、`done/skipped/failed` 计数、`progress` 计算），但**执行器从来没写**。

你的任务就是写这个执行器。

## 3. 必须先读的源码

1. `app/src/main/java/com/dsh/comic/tasks/TranslateTask.kt` —— 全文，这是你的数据结构
2. `app/src/main/java/com/dsh/comic/MangaOcr.kt` —— `PageTranslator.translateBubbles()` 的签名与返回语义（`null` = OCR 失败；空 list = 没认到字）
3. `app/src/main/java/com/dsh/comic/translate/BubbleRenderer.kt` —— `renderPage()` 签名
4. `app/src/main/java/com/dsh/comic/translate/TranslateStore.kt` —— `savePage()` / `load()` / `manifest()` 签名
5. `app/src/main/java/com/dsh/comic/PageLoader.kt` —— 构造函数与 `get(index: Int): Bitmap?`
6. `app/src/main/java/com/dsh/comic/AtomicWrite.kt` —— 原子写工具（项目里已有，别自己造）
7. `app/src/test/java/com/dsh/comic/translate/TranslateGlossaryTest.kt` —— **照着它的风格写测试**（纯 JVM、JUnit4、不依赖 Android 框架）

## 4. 设计约束（重要，照做）

### 4.1 只做「单章」范围

`PageLoader` 的构造需要 `ComicSession` + 屏幕尺寸，重建整本书的会话代价大且容易出错。

所以本任务**只翻一章**：`start..end` 是**章内页号**，执行器直接复用调用方传进来的那个 `PageLoader`。

跨章批量留给后续任务，**不要自己发明跨章逻辑**。

### 4.2 两个 key 必须分开

| 用途 | 参数名 | 说明 |
|---|---|---|
| 术语表 | `glossaryBookKey` | **书级** key，传给 `translateBubbles(ctx, page, glossaryBookKey)` |
| 译文落盘 | `storeKey` | **章级** key，传给 `TranslateStore.savePage(ctx, storeKey, ...)` |

因为 `savePage` 的 `index` 是章内页号，用书级 key 会让不同章的同号页互相覆盖。

### 4.3 状态机逻辑必须与 IO 解耦

把「下一页该干什么」抽成一个**纯逻辑类**（建议 `TranslateProgress`，放在 `TranslateRunner.kt` 同一个文件里即可），它不依赖 Android、不依赖协程，输入输出都是纯数据：

```kotlin
// 示意，具体签名你定，但要能被 JUnit 直接测
class TranslateProgress(task: TranslateTask) {
    fun onPageDone(): TranslateTask
    fun onPageSkipped(): TranslateTask
    fun onPageFailed(msg: String?): TranslateTask
    fun pause(): TranslateTask
    fun resume(): TranslateTask
    fun cancel(): TranslateTask
    fun isFinished(): Boolean
}
```
`TranslateRunner` 只负责「取图 → OCR → 翻译 → 渲染 → 落盘 → 通知进度」的编排。

这样单测不需要 mock Android，直接测 `TranslateProgress`。

### 4.4 断点续跑

- 每翻完一页（无论 done / skipped / failed），**立刻**把当前 `TranslateTask` 原子写到磁盘：
  `<files>/translate/<storeKey>/task.json`
  （用项目已有的 `AtomicWrite`，不要用 `File.writeText`）
- 提供 `loadSaved(ctx, storeKey): TranslateTask?`，供上层启动时恢复
- 恢复时从 `cursor` 继续，已完成的页不重复处理（`TranslateStore.load()` 能查到已翻页，可用来跳过）

### 4.5 暂停 / 取消

- 用**协作式**取消：每页开始前检查一个 `@Volatile var paused: Boolean` 和一个 `Job.isActive`
- 暂停时状态置 `PAUSED` 并落盘，不占线程（用 `suspendCancellableCoroutine` 或 `while (paused) delay(200)`，选简单的那种）
- 取消时状态置 `CANCELLED` 并落盘，协程正常结束（**不要抛 CancellationException 出去**，或者抛了要在上层接住，说明清楚）

### 4.6 进度回调

```kotlin
fun interface ProgressListener { fun onUpdate(t: TranslateTask) }
```
每页结束后回调一次。**回调在哪个线程要写清楚**，并且在 KDoc 里说明调用方是否需要自己切主线程。

## 5. 失败处理（这是最容易糊弄过去的地方，必须分清）

| 情况 | 判据 | 计数 |
|---|---|---|
| 位图取不到 | `loader.get(i) == null` | `failed`，`message` 记「第 N 页读取失败」 |
| OCR 失败 | `translateBubbles(...) == null` | `failed`，`message` 取 `MangaOcr.lastError()` |
| 该页没日文 | 返回的 `bubbles.isEmpty()` | **`skipped`**（这是正常结果，不是失败） |
| 译文全空 | `zh` 里所有 value 都为空 | `skipped`（没译出来，但页已处理） |
| 渲染失败 | `renderPage(...) == null` | **仍然 `done`**，但要 `savePage(..., bitmap = null)` 把文本落盘 |

「跳过」和「失败」混在一起会让用户以为功能坏了——`TranslateTask` 的注释里写明了这一点。

**任何单页异常都不许让整个任务崩掉**：每页处理包 `runCatching`，异常计入 `failed`，继续下一页。只有协程被取消才终止。

## 6. 硬约束

1. 只碰上面列的三个文件
2. 不跑 gradle / adb / 不编译
3. 不新增第三方依赖
4. 注释中文、简短
5. **不要 recycle 传进 `renderPage` 的原位图**（它来自 `PageLoader` 的 LruCache，回收了后续翻页会崩）
6. 所有磁盘 IO / OCR / 渲染都在 `Dispatchers.IO`
7. 不要动 `TranslateTask` 已有字段的语义（`total` / `processed` / `progress` 的计算公式别改）

## 7. 交付

```
C:/Users/17003/.zcode/workspace/default/glm_outbox/T4/app/src/main/java/com/dsh/comic/tasks/TranslateRunner.kt
C:/Users/17003/.zcode/workspace/default/glm_outbox/T4/app/src/main/java/com/dsh/comic/tasks/TranslateTask.kt
C:/Users/17003/.zcode/workspace/default/glm_outbox/T4/app/src/test/java/com/dsh/comic/tasks/TranslateProgressTest.kt
```
完整文件，不要 diff。

## 8. 自检

1. `glossaryBookKey` 和 `storeKey` 分别传给了哪个函数？有没有用反？
2. 断点落盘在哪个位置？每页都写吗？用的是 `AtomicWrite` 还是 `writeText`？
3. 暂停时会不会占着线程空转？恢复时从哪里继续？
4. 五种失败情况分别计入 `done` / `skipped` / `failed` 的哪一种？
5. `runCatching` 包住了单页处理吗？某一页抛异常会不会终止整个任务？
6. `TranslateProgressTest` 覆盖了哪几个用例？能不能脱离 Android 在纯 JVM 跑？
7. 有没有 recycle 原图？
8. 拿不准的地方。
