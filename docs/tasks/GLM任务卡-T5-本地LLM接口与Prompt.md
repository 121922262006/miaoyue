# 任务卡 T5：本地 LLM 翻译 —— 接口层 + Prompt 组装 + 模型管理

> 给外部 AI 的完整任务说明，可整篇复制。你有本机文件读取权限，请直接读源码。

## 0. 边界

**只允许新建这些文件（全部是纯 Kotlin，不碰 native、不碰 UI）**：
```
app/src/main/java/com/dsh/comic/llm/LlmTranslator.kt
app/src/main/java/com/dsh/comic/llm/LlmPrompt.kt
app/src/main/java/com/dsh/comic/llm/LlmModelManager.kt
app/src/test/java/com/dsh/comic/llm/LlmPromptTest.kt
```

**严禁碰**任何已有文件 —— 特别是 `MangaOcr.kt`、`ReaderActivity.kt`、`Pages.kt`、`Prefs.kt`、任何 `.xml`、`AndroidManifest.xml`、`build.gradle`、`CMakeLists.txt`。

**不许运行 gradle / adb / 编译。**

## 1. 项目

| 项 | 值 |
|---|---|
| 根目录 | `C:/Users/17003/.zcode/workspace/default/comic_reader` |
| 技术栈 | Kotlin + Android 原生 View，minSdk 24，`arm64-v8a` + `x86_64` |
| 定位 | 个人自用本地漫画阅读器，**零数据外传是硬约束** |
| 注释语言 | 中文，解释「为什么」 |

## 2. 背景：这是「高配」的第一步

项目当前翻译走在线通道（彩云小译 + Google gtx 兜底）。高配目标是**完全本地**：llama.cpp + GGUF 模型，弱机跑 Q4 量化 ~2B，强机跑 4B+。

但 **native 集成（CMake / NDK / JNI / 推理循环）不在本任务范围内**——那部分由交付方主导，因为涉及构建系统改动，风险高。

你只做三件纯 Kotlin 的事：
1. **定义接口**（让 native 实现以后能直接插进来）
2. **Prompt 组装**（这是翻译质量的关键，纯字符串逻辑，可单测）
3. **模型文件管理**（下载 / 校验 / 存储 / 删除）

## 3. 必须先读的源码

1. `app/src/main/java/com/dsh/comic/MangaOcr.kt` —— 只看 `object PageTranslator` 的 `translateBatch()` / `caiyun()`，理解现有的**术语掩码机制**（`TermMasker.mask/unmask`）和失败降级风格
2. `app/src/main/java/com/dsh/comic/translate/TermMasker.kt` —— 全文，掩码原理
3. `app/src/main/java/com/dsh/comic/translate/Glossary.kt` —— `GlossaryEntry(ja, zh)`
4. `app/src/main/java/com/dsh/comic/translate/GlossaryStore.kt` —— `load()` / `version()`
5. `app/src/main/java/com/dsh/comic/AtomicWrite.kt` —— 原子写工具
6. `app/src/main/java/com/dsh/comic/EnhanceBackend.kt` —— **看它怎么用 registry 模式注册后端**，你的 `LlmTranslator` 接口设计要跟这个风格一致
7. `app/src/test/java/com/dsh/comic/translate/TranslateGlossaryTest.kt` —— 照着写测试

## 4. 要做的事

### 4.1 `LlmTranslator.kt` —— 接口 + 注册表

```kotlin
interface LlmTranslator {
    val id: String                       // 例如 "llama_cpp"
    fun isReady(): Boolean               // 模型是否已加载
    suspend fun prepare(): Boolean       // 加载模型（懒加载，可重复调用）
    suspend fun translate(lines: List<String>, prompt: LlmPrompt.Bundle): List<String>?
    fun close()                          // 释放 native 资源
}
```

要求：
- 用 `object LlmBackends { fun register(t: LlmTranslator); fun get(id: String): LlmTranslator?; fun all(): List<LlmTranslator> }` 做注册表，**照抄 `EnhanceBackend` 的 registry 风格**
- 提供一个 `object NoopTranslator : LlmTranslator`，`isReady() = false`、`translate()` 恒返回 `null` —— 这样上层代码可以先接线，不装 native 也能编译通过、走降级
- **不要**在这里写任何 JNI 声明、`System.loadLibrary`、native 方法

### 4.2 `LlmPrompt.kt` —— Prompt 组装（本任务的核心，必须可单测）

```kotlin
object LlmPrompt {
    data class Bundle(
        val system: String,
        val lines: List<String>,       // 掩码后的原文，与调用方顺序一一对应
        val legend: Map<String, String> // 占位符 → 锁定译法（来自 TermMasker）
    )

    fun build(
        glossary: List<GlossaryEntry>,
        history: List<String>,   // 前文窗口：最近若干句的「原文→译文」，已格式化成一行一条
        maskedLines: List<String>,
        legend: Map<String, String>,
    ): Bundle
}
```

**系统指令必须写死成中文**，内容覆盖这几点（措辞你可以优化，但这几条不能丢）：
- 你是日文漫画对白的翻译器，输出简体中文
- 只输出译文本身，不要解释、不要加引号、不要加「译文：」前缀
- 对白要口语化、简短，符合漫画气泡的篇幅
- 文本里的 `\uE000…\uE001` 形式的占位符**必须原样保留**，不要翻译、不要改写、不要加空格
- 多行输入时，**按行一一对应输出**，行数必须相同

用户消息组装顺序：
1. 术语表（如果有）：`「日文」→「中文」` 一行一条
2. 前文窗口（如果有）：`上文：……`
3. 待译内容：每行一条，带行号或用换行分隔（你定，但要保证能按行解析回来）

要求：
- 纯函数，不碰 Android、不碰文件、不碰网络
- `legend` 里的占位符到译文的映射也要塞进 prompt（让模型知道该保留什么），但**最终还原仍由 `TermMasker.unmask` 做**，不要依赖模型输出正确
- 提供一个 `fun parseOutput(raw: String, expected: Int): List<String>?`：把模型输出按行拆回来，行数不等于 `expected` 时返回 `null`（让上层走降级），并且**去掉模型可能加的编号前缀**（如 `1. `、`- `、`译文：`）

### 4.3 `LlmModelManager.kt` —— 模型文件管理

```kotlin
object LlmModelManager {
    data class Model(
        val id: String,        // "qwen2.5-1.5b-q4"
        val name: String,      // 显示名
        val url: String,       // GGUF 直链
        val sha256: String,    // 校验值，空串表示跳过校验
        val approxBytes: Long,
        val minRamMb: Int,     // 建议最低内存，用于弱机提示
    )

    fun dir(ctx: Context): File              // <files>/llm/
    fun file(ctx: Context, m: Model): File
    fun isDownloaded(ctx: Context, m: Model): Boolean   // 存在且大小匹配
    fun delete(ctx: Context, m: Model): Boolean
    suspend fun download(
        ctx: Context,
        m: Model,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
    ): Boolean
}
```

要求：
- 下载写到 `<file>.part`，**校验通过后**才 rename 成正式文件名（避免半截文件被当成可用模型）
- 支持断点续传：已有 `.part` 时用 `Range` 头续传；服务器不支持 `206` 就从头下
- 提供 `fun bundledModels(): List<Model>` 返回一个**硬编码的候选清单**（2~3 个常见的 GGUF 模型，URL 用 HuggingFace 直链即可，**不要编造不存在的仓库地址** —— 如果你不确定真实 URL，就把 `url` 留空字符串并在注释里写「待填」，不要瞎写）
- 下载用 `HttpURLConnection`（项目里没引入 OkHttp，别加依赖）
- 所有 IO 在 `Dispatchers.IO`
- **不校验 sha256 时要在注释里说明为什么**

### 4.4 测试 `LlmPromptTest.kt`

至少覆盖：
1. 空术语表 + 单行 → prompt 里不含术语表段落
2. 有术语表 → 每条 `日文→中文` 都出现在 prompt 里
3. 占位符 `\uE0000\uE001` 出现在 maskedLines 里时，prompt 里原样保留
4. `parseOutput` 对「带编号前缀」的输出能正确剥掉
5. `parseOutput` 行数不匹配时返回 `null`
6. 前文窗口为空时不产生「上文：」段落

**纯 JVM 测试，不许依赖 Robolectric / Android 框架。**

## 5. 硬约束

1. 只新建那 4 个文件，一个已有文件都不许改
2. 不跑 gradle / adb / 不编译
3. 不新增第三方依赖（不要引入 OkHttp / Gson / kotlinx.serialization）
4. 不写 JNI、不写 `System.loadLibrary`、不改 CMake
5. 注释中文、简短
6. Kotlin 1.9 语法
7. 包名必须是 `com.dsh.comic.llm`

## 6. 交付

```
C:/Users/17003/.zcode/workspace/default/glm_outbox/T5/app/src/main/java/com/dsh/comic/llm/LlmTranslator.kt
C:/Users/17003/.zcode/workspace/default/glm_outbox/T5/app/src/main/java/com/dsh/comic/llm/LlmPrompt.kt
C:/Users/17003/.zcode/workspace/default/glm_outbox/T5/app/src/main/java/com/dsh/comic/llm/LlmModelManager.kt
C:/Users/17003/.zcode/workspace/default/glm_outbox/T5/app/src/test/java/com/dsh/comic/llm/LlmPromptTest.kt
```
完整文件，不要 diff。

## 7. 自检

1. `LlmTranslator` 里有没有混进 JNI / `loadLibrary`？（有就删掉）
2. 系统指令是否覆盖了「只输出译文」「保留占位符」「行数一一对应」三条？
3. `parseOutput` 行数不匹配时返回什么？会不会把错位的译文当成正确结果返回？
4. 下载是不是先写 `.part` 再 rename？断点续传支持 `206` 吗？
5. 模型清单里的 URL 是你编的吗？（编了必须留空并注明「待填」）
6. 6 个测试用例都写了吗？能不能脱离 Android 跑？
7. 有没有改任何已有文件？
