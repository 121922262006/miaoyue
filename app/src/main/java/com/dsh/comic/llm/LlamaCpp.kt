package com.dsh.comic.llm

import android.content.Context
import com.dsh.comic.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * JNI 桥：native 实现在 `app/src/main/cpp/llama_jni.cpp`（链接 vendored llama.cpp）。
 *
 * ## 为什么单独一个纯桥对象
 * [System.loadLibrary] 放在 companion/object 的 init 里，单元测试（JVM）一碰这个类
 * 就会 UnsatisfiedLinkError。所以加载动作收进 [lib]，由 [LlamaCppTranslator.prepare]
 * 在真机路径上才调用 —— 接口层保持「纯 Kotlin 可单测」的既有边界。
 */
object LlamaCppNative {

    @Volatile
    private var libLoaded = false

    /** 幂等加载 libllama_jni.so。失败（.so 缺失/ABI 不符）返回 false，不抛异常。 */
    fun lib(): Boolean {
        if (libLoaded) return true
        return runCatching {
            System.loadLibrary("llama_jni")
            libLoaded = true
        }.isSuccess
    }

    /**
     * native 库是否已加载。
     *
     * 调用方用它在 [com.dsh.comic.llm.LlamaCppTranslator.close] 里挡掉
     * 「没加载就调 free」——那会抛 UnsatisfiedLinkError，虽然被 runCatching 吞掉，
     * 但 logcat 里刷一条 "No implementation found for ... free"，看着像崩了。
     */
    fun isLibLoaded(): Boolean = libLoaded

    /**
     * 加载 GGUF 模型。幂等：重复调用且已加载时直接返回 true。
     *
     * @param modelPath GGUF 文件绝对路径
     * @param contextSize 上下文长度（token）。prompt + 译文必须放得下
     * @param threads 推理线程数
     */
    external fun load(modelPath: String, contextSize: Int, threads: Int): Boolean

    /**
     * 一次对话式补全：native 侧用模型的 chat template 包 system/user，
     * 贪心+轻采样生成到 EOS 或 [maxTokens] 止。
     * @param sakura true = 用 Sakura 官方推荐采样参数（temp 0.1 / top_p 0.3 /
     * frequency_penalty 0.1）；false = 通用参数（temp 0.2 / top_p 0.95）。
     * 官方 README 明确：不按它的推荐参数不保证与说明一致的质量。
     * @return 生成的文本；native 失败返回 null
     */
    external fun complete(system: String, user: String, maxTokens: Int, sakura: Boolean): String?

    /** 释放模型与上下文。未加载时调用是空操作。 */
    external fun free()

    /** 最近一次 complete 的统计（token 数/是否 EOG/耗时/输出头部）。部分 EMUI 真机吞应用 logcat，落文件是唯一观测通道。 */
    external fun lastStats(): String?
}

/**
 * llama.cpp 本地翻译后端 —— [LlmTranslator] 的真实现。
 *
 * 注册：`App.onCreate` 里 `LlmBackends.register(LlamaCppTranslator)`。
 * 注册≠可用：[isReady] 只有模型真的加载进内存才为 true，
 * 没就绪时 [LlmBackends.active] 返回 null，上层自然走在线降级 ——
 * 与 NoopTranslator 的行为完全一致，上层零感知。
 *
 * ## 生命周期
 * - 加载：**只有** [prepare]（幂等、可并发，内部互斥）。触发点是"第一次真的要翻译"——
 * `MangaOcr` 在每次翻译前会 `takeIf { !it.isReady }?.prepare`。
 * **不再有启动预热**。预热一次要常驻 ~1GB 原生内存（真机
 * `Native Heap 951 MB`），而这个 App 本体只要几十 MB —— 为一个偶尔才用的功能
 * 常驻 1GB，在 4~6 GB 的机器上等于把自己排到 LMK 第一顺位。代价是本次进程里
 * 第一次翻译多等约 1.5 秒。
 * - 释放：[close]（删/换模型）、[releaseIfIdle]（`App.onTrimMemory` 在
 * 界面不可见或系统吃紧时调用），进程退出由系统回收。
 */
/**
 * 加载 [targetId] 之前是否需要先释放当前已加载的模型（纯函数，单测可直接跑）。
 *
 * 为什么必须释放：native 的 `load` 是**幂等**的 —— 已经加载着模型时直接返回 true，
 * **不会换成新模型**（见 `llama_jni.cpp`：`if (g_state.model && g_state.ctx) return JNI_TRUE;`）。
 * 所以「已加载 A、要加载 B」时如果直接调 load，Kotlin 侧会把 `loadedModelId` 记成 B，
 * native 实际跑的仍是 A —— 设置页显示 B 已就绪、译文却是 A 产出的（假数据）。
 * 必须先 free 掉旧句柄再 load（v0.13.465）。
 */
internal fun shouldFreeBeforeLoad(ready: Boolean, loadedId: String?, targetId: String): Boolean =
    (ready || loadedId != null) && loadedId != targetId

/**
 * 推理线程数策略（纯函数，单测可直接跑，不碰 native）：
 * - 小模型（1.5B/1.7B/3B/4B/MiniCPM）：`coerceIn(2, 4)`，与 v0.13.448 完全一致；
 * - 旗舰档大模型（7B/8B）：`coerceIn(2, 6)`，高核数设备多给 2 线程，低核数不超订。
 */
internal fun threadsForModel(cores: Int, largeModel: Boolean): Int =
    if (largeModel) cores.coerceIn(2, 6) else cores.coerceIn(2, 4)

/**
 * 单次生成 token 止损线（按本批行数动态）：
 * - 小批（≤4 行，含单句重问）：维持 320，保留「没吐 EOS 也不能等太久」的止损思想；
 * - 5–6 行：512；
 * - 大模型 10 行批（≥7 行）：768，避免长页 320 token 截断（截断会导致行数校验失败→无谓降级）。
 * 真机教训：768 上限 × 没吐 EOS × 老 Kirin 960 ≈ 烧 14 分钟才走降级，所以只对 7 行以上批次放开，
 * 小模型 4 行批仍是 320，不把老设备风险带回来。
 */
internal fun maxTokensForLines(lineCount: Int): Int = when {
    lineCount <= 4 -> 320
    lineCount <= 6 -> 512
    else -> 768
}

object LlamaCppTranslator : LlmTranslator {

    override val id: String = "llama_cpp"

    /**
     * 上下文长度。
     *
     * 从 4096 降到 2048：一页漫画对白的 prompt（系统提示 + 术语表 +
     * 几个气泡）通常只有几百 token，4096 用不满；而 Sakura-1.5B 的 KV cache
     * 约 172 KB/token（2 × 28 层 × 12 头 × 128 维 × 2 B），4096 就是 ~700 MB
     * —— 这正是真机上 native heap 涨到 826 MB 的主因。2048 直接省一半，
     * 在 7.6 GB 内存的手机上这 350 MB 是"能不能跑起来"的差别。
     */
    private const val CONTEXT_SIZE = 2048

    /** 单次生成的默认止损线（≤4 行批）。7 行以上批按 [maxTokensForLines] 动态放宽到 768。
     * 真机教训：768 上限 × 没吐 EOS × Kirin 960 ≈ 烧 14 分钟才走降级；所以只对 7 行以上批次放开。 */
    private const val MAX_TOKENS = 320

    private val loadMutex = Mutex()

    /**
     * 正在进行的推理数。
     *
     * 为了 [releaseIfIdle] 能安全地"没人用就把模型还给系统"。
     * `close` 会调 native 的 `free`，如果这时另一个线程正在 `complete` 里，
     * 就是**释放后使用** —— 原生层的 use-after-free，表现为随机崩溃或读到大块垃圾。
     * `loadMutex` 管不住这条路径（[translate] 不持锁），所以单独数一个计数。
     */
    private val inFlight = java.util.concurrent.atomic.AtomicInteger(0)

    @Volatile
    private var ready = false

    /**
     * 当前**实际加载**的模型 id（null = 没加载）。
     *
     * 。原来只有一个 `ready` 布尔值，不记录加载的是谁，
     * 于是"设置页显示已就绪"无法自证 —— 真机测试时因此拿过一组假数据：
     * 切到 3B 后设置页显示「3B · 已就绪」，实际推理跑的仍是 1.5B，
     * 测出「1.5B 18 秒 / 3B 18 秒」，差点写出"模型大小不影响耗时"的错结论。
     * 现在 [isReadyFor] 要求"已加载 **且** 是当前选中的那个"才算就绪。
     */
    @Volatile
    private var loadedModelId: String? = null

    override fun isReady(): Boolean = ready && loadedModelId != null

    /** 已加载的模型 id（设置页排查/测试时用）。 */
    fun loadedModelIdOrNull(): String? = loadedModelId

    /**
     * 是否已加载 [modelId] 这个模型。
     * 比 [isReady] 严格：要求"加载的就是它"，而不是"加载了随便哪一个"。
     */
    fun isReadyFor(modelId: String): Boolean = ready && loadedModelId == modelId

    override suspend fun prepare(): Boolean = loadMutex.withLock {
        val ctx = LlmRuntime.appContext ?: return@withLock false
        val model = LlmRuntime.selectedModel(ctx) ?: return@withLock false
        // 已加载且就是当前选中的模型 → 直接复用；不匹配则走完整重载。
        // 这一条是防御：即使调用方忘了 close，也不会拿旧模型冒充新模型。
        if (ready && loadedModelId == model.id) return@withLock true
        val file = LlmModelManager.file(ctx, model)
        if (!LlmModelManager.isDownloaded(ctx, model)) return@withLock false
        if (!LlamaCppNative.lib()) return@withLock false

        // 已加载的是另一个模型（备份恢复改了选中模型等没走 reload 的路径）：
        // native load 幂等、不会换模型，必须先 free 旧句柄再加载（v0.13.465，见 shouldFreeBeforeLoad）
        if (shouldFreeBeforeLoad(ready, loadedModelId, model.id)) {
            freeNative()
            ready = false
            loadedModelId = null
        }

        // 线程数：小模型**钳到 4**。主流 SoC 是 4 大核 + 4 小核（A73/A55、A78/A55），
        // 6 线程会把一半压到小核上——真机实测（Mate9SE/Kirin960）过订阅反而更慢。
        // 剩下 2 个核留给 UI/解码（这个 App 一边翻页一边推理）。
        // 旗舰档大模型（7B/8B）计算量更大，放宽到 [2, 6]（小模型仍 [2, 4] 不变）。
        val threads = threadsForModel(Runtime.getRuntime().availableProcessors(), model.largeBatch)
        val wasReady = ready
        val wasModelId = loadedModelId
        val ok = withContext(Dispatchers.IO) {
            runCatching { LlamaCppNative.load(file.absolutePath, CONTEXT_SIZE, threads) }
                .getOrDefault(false)
        }
        ready = ok
        loadedModelId = if (ok) model.id else null
        android.util.Log.i("LlamaCpp", "load ${model.id} -> $ok")
        // 只在状态真的变了才通知：加载失败时 ready 本来就是 false、loadedModelId 本来是 null，
        // 那次"失败的重试"不该让设置页白重建一次文案。
        if (wasReady != ready || wasModelId != loadedModelId) LlmRuntime.notifyStateChanged()
        ok
    }

    override suspend fun translate(lines: List<String>, prompt: LlmPrompt.Bundle): List<String>? =
        withContext(Dispatchers.IO) {
            if (!ready) return@withContext null
            // 计数必须在**真正调 native 之前**加，之后减 —— releaseIfIdle 靠它判断
            // "现在有没有人在用 native 句柄"（见 inFlight 的注释）。
            inFlight.incrementAndGet()
            try {
                val raw = runCatching {
                    val isSakura = prompt.style == LlmPrompt.STYLE_SAKURA ||
                        prompt.style == LlmPrompt.STYLE_SAKURA_V2
                    // Qwen3 默认开 thinking：官方 soft switch 是在 user 末尾加 /no_think。
                    // 不关的话输出 <think>…</think> 会撑爆行数校验 → 整页降级。
                    val user = if (loadedModelId?.startsWith("qwen3", ignoreCase = true) == true) {
                        prompt.user.trimEnd() + "\n/no_think"
                    } else prompt.user
                    LlamaCppNative.complete(prompt.system, user, maxTokensForLines(prompt.lines.size), isSakura)
                }.getOrNull()
                // 推理统计落盘（files/llm/last_infer.txt）：EMUI 真机吞应用 logcat，
                // 排障只能看文件。覆盖写，只留最近一次；complete 失败也要记录。
                runCatching {
                    LlamaCppNative.lastStats()?.let { stats ->
                        java.io.File(LlmRuntime.modelDir(), "last_infer.txt").writeText(
                            "${System.currentTimeMillis()}\n$stats\npromptChars=${prompt.user.length}\n"
                        )
                    }
                }
                if (raw == null) return@withContext null
                // 行数校验在这里做：错位的译文不能进缓存（LlmPrompt.parseOutput 的契约）
                LlmPrompt.parseOutput(raw, lines.size)
            } finally {
                inFlight.decrementAndGet()
            }
        }

    /**
     * 没有任何推理在跑、也没在加载时，把模型还给系统。返回是否真的释放了。
     *
     * 给 `App.onTrimMemory` 用。这是整个进程最大的一块内存
     * （真机 ~951 MB），而"界面不可见 / 系统吃紧"时它毫无用处。
     *
     * 两道保险：
     * 1. `inFlight != 0` → 正在推理，不能释放（否则 native 层 use-after-free）；
     * 2. `tryLock` 拿不到 `loadMutex` → 正在 [prepare] 加载，等它跑完再说。
     *
     * 释放后 [isReady] 变 false，下一次翻译由 `MangaOcr` 就地 `prepare` 补回来。
     */
    fun releaseIfIdle(): Boolean {
        if (!ready) return false
        if (inFlight.get() != 0) return false
        if (!loadMutex.tryLock()) return false
        try {
            // 拿到锁之后再确认一次：等锁的这段时间里可能刚好来了一次推理
            if (!ready || inFlight.get() != 0) return false
            close()
            android.util.Log.i("LlamaCpp", "releaseIfIdle -> freed")
            return true
        } finally {
            loadMutex.unlock()
        }
    }

    /** 释放 native 句柄（不碰 ready/loadedModelId，不发通知）；没加载过 native 库时是空操作。 */
    private fun freeNative() {
        // 只在库真的加载过时才调 free：没加载时调它会抛 UnsatisfiedLinkError
        // （logcat 刷一条 "No implementation found"），runCatching 吞得掉但很难看。
        if (LlamaCppNative.isLibLoaded()) runCatching { LlamaCppNative.free() }
    }

    override fun close() {
        val had = ready || loadedModelId != null
        freeNative()
        ready = false
        loadedModelId = null
        // 这里要发通知，但**必须在 finally 之外**——调用方
        // `releaseIfIdle` 是持着 `loadMutex` 进来的，通知里如果同步回头调
        // `prepare` 会自己等自己（死锁）。订阅方只做「切主线程改一行文案」，
        // 不回头碰 native，所以安全；这条约束写在 LlmRuntime.stateListeners 上。
        // `had` 是为了"本来就没加载"的空 close 不白喊一次（`reload` 会先
        // close 再 prepare，两次通知会被 UI 合成一次刷新，无害但没必要）。
        if (had) LlmRuntime.notifyStateChanged()
    }
}

/**
 * 本地 LLM 的运行时粘合：进程级 Context、当前选中的模型、启动预热。
 *
 * 为什么不用单例 Context 以外的东西：[LlmModelManager]/[Prefs] 都是
 * `Context` 入参风格，这里持有 application context（不持 Activity，不泄漏）。
 */
object LlmRuntime {

    @Volatile
    var appContext: Context? = null
        private set

    /** App 启动时调用一次。只挂 context，加载动作走 [warmUp]。 */
    fun attach(ctx: Context) {
        appContext = ctx.applicationContext
    }

    /** 用户当前选中的模型（Prefs），且文件确实下载完整；没选/没下完返回 null。 */
    fun selectedModel(ctx: Context): LlmModelManager.Model? {
        val id = Prefs.llmModelId(ctx).takeIf { it.isNotEmpty() } ?: return null
        val m = LlmModelManager.bundledModels().firstOrNull { it.id == id } ?: return null
        return if (LlmModelManager.isDownloaded(ctx, m)) m else null
    }

    /**
     * 内存紧张 / 界面不可见时把已加载的模型还给系统。返回是否真的释放了。
     *
     * 取代了原来的 [warmUp]（启动预热）。
     * 预热的代价是**常驻 ~1GB**，收益只是"第一次翻译快 1.5 秒"；而按需加载本来就是
     * `MangaOcr` 的既有路径。这里补上相反的一半：**该还的时候要还得掉**，
     * 否则用户翻译过一次之后，那 1GB 就一直挂到进程被杀。
     *
     * 由 `App.onTrimMemory` 在 `UI_HIDDEN` / `RUNNING_LOW` 及以上时调用。
     */
    fun releaseIfIdle(): Boolean = LlamaCppTranslator.releaseIfIdle()

    /** 换模型/删除模型后调用：先放掉旧模型再按新选择重新加载。 */
    suspend fun reload() {
        LlamaCppTranslator.close()
        LlamaCppTranslator.prepare()
    }

    /** 模型文件落盘位置（设置页显示占用用）。 */
    fun dir(ctx: Context): File = LlmModelManager.dir(ctx)

    /** 无 Context 场景（translate 内部）取模型目录；未初始化时退到 /data/local/tmp（写不进就算了，调用方 runCatching）。 */
    internal fun modelDir(): File =
        appContext?.let { LlmModelManager.dir(it) } ?: File("/data/local/tmp")

    // ==================================================================
    // 就绪状态变更通知
    // ==================================================================

    /**
     * 「模型有没有加载」这件事的订阅者。
     *
     * 修一个显示滞后 —— `onTrimMemory` 里把模型释放掉之后，设置页
     * 「本地翻译模型」那行的副标题还写着「已就绪」，要切走再切回来（整页重建）
     * 才会变成「已下载，待加载」。用户看到的是一个**说谎的界面**：以为 1GB 还在
     * 内存里，或者反过来以为模型坏了。
     *
     * 为什么不用 `StateFlow`：订阅方是设置页那几个纯 View（`Pages` 是 object、
     * 没有 lifecycleScope 可用），为一行文案在 UI 层引入 Flow 收集器不值当。
     * 这里就是个极简的观察者列表，够用且好测。
     *
     * ⚠ **回调可能在任意线程**：`releaseIfIdle` 由 `App.onTrimMemory` 触发，
     * 而 trim 回调不保证在主线程。订阅方必须自己切线程（见
     * `LibraryActivity.llmStateListener`）。
     * ⚠ **回调里不要回头同步调 [releaseIfIdle] / [reload]**：`close` 是在持有
     * `loadMutex` 的情况下发通知的，同步回头会自己等自己。
     */
    private val stateListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    fun addStateListener(l: () -> Unit) {
        stateListeners.addIfAbsent(l)
    }

    fun removeStateListener(l: () -> Unit) {
        stateListeners.remove(l)
    }

    /**
     * 通知所有订阅者「就绪状态变了」。
     *
     * 只在状态**真的变了**的时候由 [LlamaCppTranslator] 调用（见 `prepare`/`close`），
     * 不是每次开关都喊。每个回调单独 `runCatching`：一个订阅方抛异常不能连累
     * 其他订阅方，更不能把异常带回 `onTrimMemory`（那里抛异常 = 进程崩）。
     */
    internal fun notifyStateChanged() {
        if (stateListeners.isEmpty()) return
        for (l in stateListeners) runCatching { l() }
    }
}
