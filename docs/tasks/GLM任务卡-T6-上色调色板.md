# 任务卡 T6：上色跨页一致性 —— 调色板提取与颜色吸附

> 给外部 AI 的完整任务说明，可整篇复制。你有本机文件读取权限，请直接读源码。

## 0. 边界

**只允许新建这些文件**：
```
app/src/main/java/com/dsh/comic/color/Palette.kt          （纯算法，不依赖 Android）
app/src/main/java/com/dsh/comic/color/PaletteStore.kt     （Android 侧：读写 + Bitmap 适配）
app/src/test/java/com/dsh/comic/color/PaletteTest.kt
```

**严禁碰** `ColorizeBackend.kt`、`EnhanceBackend.kt`、`OfflineEnhanceWorker.kt`、`ReaderActivity.kt`、任何 `.xml`、`build.gradle`。

> 说明：把调色板接进上色管线（改 `ColorizeBackend`）**不在本任务内**。那一步由交付方做，因为要动已经跑通、且有三个实测修复不许回退的代码。

**不许运行 gradle / adb / 编译。**

## 1. 项目

| 项 | 值 |
|---|---|
| 根目录 | `C:/Users/17003/.zcode/workspace/default/comic_reader` |
| 技术栈 | Kotlin + Android 原生 View，minSdk 24 |
| 定位 | 个人自用本地漫画阅读器，零数据外传 |
| 注释语言 | 中文，解释「为什么」 |

## 2. 背景：当前上色的「串色」问题

AI 上色已端到端跑通（`manga-colorization-v2`，ONNX，4.3~5.2 s/页）。但模型是**逐页独立推理**的，没有任何跨页记忆。

后果：同一个角色在第 3 页头发是栗色、第 8 页变成偏红、第 12 页变成灰紫。用户一眼就能看出「这不是一个人」。

解法分两步：
1. **全书提色板**：把整本书已上色的页做聚类，提取 N 个主色，存成这本书的「调色板」
2. **吸附**：推理时把输出颜色向调色板最近的色拉近（钉色约束是更进一步的版本，不在本任务内）

你只做**算法 + 存储**，不做接线。

## 3. 必须先读的源码

1. `app/src/main/java/com/dsh/comic/ColorizeBackend.kt` —— **只看** `chromaOf()`（约 538 行）和 `autoLevels()`（约 487 行），理解项目里现有的颜色计算风格（都是纯 `FloatArray` 运算，不碰 Bitmap 内部）。**不要改这个文件。**
2. `app/src/main/java/com/dsh/comic/translate/TranslateStore.kt` —— 看它怎么做 JSON 持久化 + `AtomicWrite` + `schemaVersion`，**照这个风格写你的存储**
3. `app/src/main/java/com/dsh/comic/AtomicWrite.kt` —— 原子写工具
4. `app/src/test/java/com/dsh/comic/translate/TranslateGlossaryTest.kt` —— 照着写测试

## 4. 要做的事

### 4.1 `Palette.kt` —— 纯算法（**不许 import 任何 android.* 或 java.io.* 以外的框架类**）

```kotlin
object Palette {
    /**
     * 从像素样本里聚出 k 个主色。
     * @param pixels ARGB 像素（已降采样，调用方负责）
     * @param k 期望色数，建议 8~12
     * @return 主色列表，按「出现权重」降序；不足 k 个时返回实际数量
     */
    fun cluster(pixels: IntArray, k: Int): List<Int>

    /**
     * 把一个颜色吸附到调色板里最近的一个。
     * @param strength 0f = 原色不动，1f = 完全替换为最近主色
     */
    fun snap(color: Int, palette: List<Int>, strength: Float): Int

    /** 两个颜色的距离（用于找最近主色）。用加权 RGB 或转 Lab 都行，说明你的选择理由。 */
    fun distance(c1: Int, c2: Int): Float
}
```

算法要求：
- **KMeans**（k-means++ 初始化更好，但不是必须）
- 迭代上限要设（例如 20 次），收敛阈值要设 —— 手机上不能无限迭代
- 初始中心用**确定性**方式选（不要用 `Random()` 无种子，否则同一本书两次提取结果不同，用户会觉得功能不稳定）。要么固定种子，要么用 k-means++ 的确定性变体
- 性能：`pixels` 可能上万个，k=10、20 次迭代 = 20 万次距离计算，可以接受；但**不要**在算法内部做任何 Bitmap 操作

### 4.2 `PaletteStore.kt` —— Android 侧

```kotlin
object PaletteStore {
    data class BookPalette(
        val bookKey: String,
        val colors: List<Int>,
        val samplePages: Int,
        val updatedAt: Long,
        val schemaVersion: Int = 1,
    )

    fun file(ctx: Context, bookKey: String): File      // <files>/palette/<sanitized>.json
    fun load(ctx: Context, bookKey: String): BookPalette?
    fun save(ctx: Context, bookKey: String, palette: BookPalette)   // 用 AtomicWrite
    fun clear(ctx: Context, bookKey: String)

    /** 把一批已上色的页降采样后交给 [Palette.cluster]。 */
    fun extractFrom(pages: List<Bitmap>, k: Int = 10): List<Int>

    /** 对一张已上色的页做吸附，返回新位图（不改原图）。 */
    fun applyTo(src: Bitmap, palette: List<Int>, strength: Float = 0.35f): Bitmap?
}
```

要求：
- `extractFrom`：每页先**逐级折半缩到长边 ≤ 256** 再取像素（直接一步 `createScaledBitmap` 是抽样不是平均，项目里踩过这个坑，见 `ColorizeBackend` 的注释）
- 采样步长要够大（例如每 4 像素取 1 个），避免把几百万像素全塞进 `cluster`
- `applyTo`：
  - **只对饱和度高于阈值的像素做吸附**。白色气泡、黑色描边、灰色网点如果也被拉向主色，整页会发脏 —— 这是必须避免的
  - `strength` 按 `snap()` 的语义做线性混合，不要直接替换
  - 返回 `src.copy(ARGB_8888, true)` 的新图，**不许修改 src**
- 存储用 `AtomicWrite`，JSON 里带 `schemaVersion`
- 文件名用和 `TranslateStore` 一样的 `sanitize` 策略（只留 `[A-Za-z0-9._-]`，截断 80）

### 4.3 测试 `PaletteTest.kt`（纯 JVM，不许 Robolectric）

至少覆盖：
1. 输入 3 种颜色各 100 个像素、k=3 → 返回 3 个主色，且与输入颜色接近（误差 < 8）
2. 输入 1 种颜色、k=10 → 返回 1 个（不足 k 时不能返回空或重复色）
3. `snap(color, palette, 0f)` == 原色（完全不变）
4. `snap(color, palette, 1f)` == 最近主色
5. `snap` 的 `strength` 取中间值 → 结果在两者之间
6. 空 palette 时 `snap` 不崩（返回原色）
7. `cluster` 对同一输入跑两次，结果**完全一致**（确定性）

## 5. 硬约束

1. 只新建那 3 个文件
2. 不跑 gradle / adb / 不编译
3. 不新增第三方依赖
4. `Palette.kt` 里**不许出现 `android.` 前缀的 import** —— 它要能在纯 JVM 测试里跑
5. 注释中文、简短
6. Kotlin 1.9 语法
7. 包名必须是 `com.dsh.comic.color`

## 6. 交付

```
C:/Users/17003/.zcode/workspace/default/glm_outbox/T6/app/src/main/java/com/dsh/comic/color/Palette.kt
C:/Users/17003/.zcode/workspace/default/glm_outbox/T6/app/src/main/java/com/dsh/comic/color/PaletteStore.kt
C:/Users/17003/.zcode/workspace/default/glm_outbox/T6/app/src/test/java/com/dsh/comic/color/PaletteTest.kt
```
完整文件，不要 diff。

## 7. 自检

1. `Palette.kt` 有没有 import `android.*`？（有就删）
2. `cluster` 的随机性来源是什么？同一输入两次结果一致吗？
3. `applyTo` 会不会把白色气泡/黑色描边也拉偏？阈值是多少、依据是什么？
4. `applyTo` 有没有修改传入的 `src`？
5. `extractFrom` 是怎么降采样的？一步缩到底还是逐级折半？
6. 7 个测试用例都写了吗？能不能脱离 Android 跑？
7. 拿不准的地方。
