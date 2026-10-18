# 任务卡 T2：MangaOcr 的内存、崩溃与并发加固

> 这份文档是给外部 AI 的完整任务说明，可整篇复制。你有本机文件读取权限，请直接读源码，不要凭空推测。

## 0. 你的边界（最重要，违反即作废）

**只允许修改 1 个文件**：
```
C:/Users/17003/.zcode/workspace/default/comic_reader/app/src/main/java/com/dsh/comic/MangaOcr.kt
```

以下**一律不许动**：`ReaderActivity.kt`、`BubbleRenderer.kt`、`TranslateStore.kt`、`GlossaryStore.kt`、任何 `.xml`、任何 `build.gradle`、任何测试文件。

如果你认为别处也必须改，**不要动手**，写进报告的「建议」一节。

**不许运行 gradle / adb / 编译**。交付方统一编译。

## 1. 项目

| 项 | 值 |
|---|---|
| 根目录 | `C:/Users/17003/.zcode/workspace/default/comic_reader` |
| 技术栈 | Kotlin + Android 原生 View，minSdk 24 |
| 定位 | 个人自用本地漫画阅读器，零数据外传是硬约束 |
| 语言 | 代码注释全部中文，风格是「解释为什么」，不是「解释做了什么」 |

## 2. 这个文件是什么

`MangaOcr.kt` 里有两个 object：

- `object MangaOcr` —— ML Kit **bundled** 日文 OCR（模型随包，无需 GMS）。`recognize()` 返回 `List<Bubble>?`
- `object PageTranslator` —— 彩云小译批量翻译（主）+ Google gtx 兜底 + 磁盘缓存 + 术语占位符掩码。`translateBatch()` 是核心

文件里**已经修好**两个 bug，**不要回退它们**：
1. `caiyun()` 用 `originals[i]` 而不是 `masked[i]` 当返回 map 的 key
2. `recognize()` 用 `toPageRect(rect, scale)` 把 ML Kit 的缩图坐标换算回原图

## 3. 要修的四件事

### 3.1 临时缩放位图从不回收（内存泄漏）

`recognize()` 里：
```kotlin
val bmp = downscaleIfHuge(page)
```
`downscaleIfHuge()` 在页面长边 > `MAX_LONG_SIDE`（2048）时会 `Bitmap.createScaledBitmap(...)` 造一张**新位图**（ARGB_8888 下约 24MB）。这张图 OCR 用完就没人管了，每次翻译都额外常驻一份，低内存机直接 OOM。

要求：
- OCR 结束后（**必须是 `Tasks.await` 返回之后**，因为 `InputImage` 还持有引用），如果 `bmp !== page`，就 `bmp.recycle()`
- 用 `try/finally` 保证异常路径也回收
- **绝对不能** recycle `page`（它来自 `PageLoader` 的缓存，回收了后续翻页会崩）

### 3.2 OOM / 意外异常会穿出去崩进程

`recognize()` 里 `downscaleIfHuge()` 和 `InputImage.fromBitmap()` 都在 `try` 之外。`createScaledBitmap` 在内存不足时抛 `OutOfMemoryError`，而调用方是 `lifecycleScope.launch { ... }`，**没人接**，直接崩进程，loading 遮罩也不会 dismiss。

要求：把 `recognize()` 的主体整体包进 `runCatching`（或等价的 try/catch Throwable），任何 `Throwable` 都转成 `lastErr = 简短原因; return null`，不要重新抛出。注意保持 `InterruptedException` 时恢复中断标志的现有逻辑。

### 3.3 磁盘缓存不是线程安全的

`PageTranslator` 里：
```kotlin
@Volatile private var cache: MutableMap<String, String>? = null
```
实际存的是裸 `HashMap`。`load()` / `save()` / `translateBatch()` 里的 `cached[k] = v` 都没有同步。手动点翻译和后台批量任务并发时会 `ConcurrentModificationException` 或丢条目。

要求：
- 换成 `LinkedHashMap`（保留插入顺序）
- 所有对 `cache` 的读写放进 `synchronized(锁)` 里；`load()` 的懒初始化也要在锁内做（避免两个线程各建一份）
- `save()` 里现在用 `c.entries.toList().takeLast(2000)` 修剪 —— `HashMap` 的 entries 顺序无意义，这个「只留最近 2000 条」其实不成立。换成 `LinkedHashMap` 后，超出 2000 条时**从头删最旧的**（`while (size > 2000) remove(iterator.next().key)` 之类）
- 注意不要在持有锁的时候做网络请求或磁盘 IO

### 3.4 改了术语表，旧译文仍然命中缓存（静默失效）

`GlossaryStore.version(ctx, bookKey)` 这个函数**已经存在，但全项目零调用**。

后果：用户把「佐藤さん」的译法从「佐藤」改成「佐藤先生」，之后所有页仍然从缓存里拿到旧的「佐藤」，改了等于没改，而且**用户完全看不出来为什么没生效**。

要求：
- `translateBatch()` 里，在拿到 `glossary` 之后取一次版本号（**每个批次只取一次**，不要每句都读文件）：
  ```kotlin
  val ver = bookKey?.let { GlossaryStore.version(ctx, it) } ?: 0
  ```
- 缓存 key 改成 `"v$ver|$原句"` 的形式
- 连带要改的地方（漏一个就会出现「查不到但存了」的不一致）：
  - `translateBatch()` 里 `missing` 的计算（判断缓存命中）
  - `translateBatch()` 里写回 `cached[...]`
  - `translateBatch()` 最后的 `cached.filterKeys { it in lines }` —— 现在是拿原句去 filter 带前缀的 key，必须改成先按前缀拼 key 再 filter，最后返回给调用方的 map 的 key **必须还是原句**
  - `translate()` 里的 `load(ctx)[key]?.let { return it }` 快速返回路径
- 特别注意：`bookKey` 为 null 时（单句翻译路径 `translate()` 会传 null），版本号取 0，行为要和不加前缀时一致
- **返回给调用方的 Map 的 key 永远必须是原句**，前缀只是内部存储用的。这一点如果搞错，会让整个翻译链路静默失效

## 4. 不要做的事

- 不要改 `caiyun()` / `googleGtx()` 的请求协议、端点、超时、重试逻辑
- 不要改 `TermMasker` 的掩码机制
- 不要改 `looksJapanese` 的假名阈值（0.20 是实测定的）
- 不要改 `MAX_LONG_SIDE = 2048`
- 不要顺手重构、不要调整格式、不要改 import 顺序

## 5. 交付方式

把改好的**完整** `MangaOcr.kt` 写到：
```
C:/Users/17003/.zcode/workspace/default/glm_outbox/T2/app/src/main/java/com/dsh/comic/MangaOcr.kt
```
（完整文件，**不要 diff、不要片段**。目录已建好。）

## 6. 报告里必须逐条回答的自检

1. `bmp.recycle()` 放在哪个位置？`Tasks.await` 之前还是之后？异常路径覆盖到了吗？`page` 有没有被误回收？
2. `runCatching` 包住了哪些语句？`InterruptedException` 的中断标志恢复还在吗？
3. 缓存锁的对象是什么？持锁期间有没有做网络请求或磁盘 IO？
4. 缓存 key 的前缀形式是什么？列出**所有**改成新 key 的地方（行号），确认 `missing` 计算、写回、`filterKeys`、`translate()` 快速返回四处都改了
5. 返回给调用方的 Map，key 是原句还是带前缀的？在哪一行保证的？
6. 有没有动到 `MangaOcr.kt` 以外的文件？
7. 有没有你拿不准、需要真机验证的地方？
