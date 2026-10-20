package com.dsh.comic.llm

import android.content.Context
import com.dsh.comic.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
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
     * 「没加载就调 free()」——那会抛 UnsatisfiedLinkError，虽然被 runCatching 吞掉，
     * 但 logcat 里刷一条 "No implementation found for ... free()"，看着像崩了。
     */
    fun isLibLoaded(): Boolean = libLoaded

    /**
     * 加载 GGUF 模型。幂等：重复调用且已加载时直接返回 true。
     *
     * @param modelPath  GGUF 文件绝对路径
     * @param contextSize 上下文长度（token）。prompt + 译文必须放得下
     * @param threads    推理线程数
     */
    external fun load(modelPath: String, contextSize: Int, threads: Int): Boolean

    /**
     * 一次对话式补全：native 侧用模型的 chat template 包 system/user，
     * 贪心+轻采祥生成到 EOS 或 [maxTokens] 止。
     * @return 生成的文本；native 失败返回 null
     */
    external fun complete(system: String, user: String, maxTokens: Int): String?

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
 * - 加载：[prepare]（幂等、可并发，内部互斥）。触发点有两处：
 *   App 启动时后台预热（已下载模型就绪）＋ 首次翻译前的兜底加载（见 MangaOcr）。
 * - 释放：进程退出由系统回收；设置里删除/换模型时走 [close] 后重新 [prepare]。
 */
object LlamaCppTranslator : LlmTranslator {

    override val id: String = "llama_cpp"

    /**
     * 上下文长度。
     *
     * 2026-10-19 从 4096 降到 2048：一页漫画对白的 prompt（系统提示 + 术语表 +
     * 几个气泡）通常只有几百 token，4096 用不满；而 Sakura-1.5B 的 KV cache
     * 约 172 KB/token（2 × 28 层 × 12 头 × 128 维 × 2 B），4096 就是 ~700 MB
     * —— 这正是真机上 native heap 涨到 826 MB 的主因。2048 直接省一半，
     * 在 7.6 GB 内存的手机上这 350 MB 是"能不能跑起来"的差别。
     */
    private const val CONTEXT_SIZE = 2048

    /** 单次生成的上限。一页对白译文 ~几十 token；320 是「没吐 EOS 也不会等太久」的止损线。
     *  真机教训：768 上限 × 没吐 EOS × Kirin 960 ≈ 烧 14 分钟才走降级。 */
    private const val MAX_TOKENS = 320

    private val loadMutex = Mutex()

    @Volatile
    private var ready = false

    /**
     * 当前**实际加载**的模型 id（null = 没加载）。
     *
     * ★ 2026-10-20 补。原来只有一个 `ready` 布尔值，不记录加载的是谁，
     *   于是"设置页显示已就绪"无法自证 —— 真机测试时因此拿过一组假数据：
     *   切到 3B 后设置页显示「3B · 已就绪」，实际推理跑的仍是 1.5B，
     *   测出「1.5B 18 秒 / 3B 18 秒」，差点写出"模型大小不影响耗时"的错结论。
     *   现在 [isReadyFor] 要求"已加载 **且** 是当前选中的那个"才算就绪。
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
        // 这一条是防御：即使调用方忘了 close()，也不会拿旧模型冒充新模型。
        if (ready && loadedModelId == model.id) return@withLock true
        val file = LlmModelManager.file(ctx, model)
        if (!LlmModelManager.isDownloaded(ctx, model)) return@withLock false
        if (!LlamaCppNative.lib()) return@withLock false

        // 线程数：**钳到 4**。主流 SoC 是 4 大核 + 4 小核（A73/A55、A78/A55），
        // 6 线程会把一半压到小核上——真机实测（Mate9SE/Kirin960）过订阅反而更慢。
        // 剩下 2 个核留给 UI/解码（这个 App 一边翻页一边推理）。
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        val ok = withContext(Dispatchers.IO) {
            runCatching { LlamaCppNative.load(file.absolutePath, CONTEXT_SIZE, threads) }
                .getOrDefault(false)
        }
        ready = ok
        loadedModelId = if (ok) model.id else null
        android.util.Log.i("LlamaCpp", "load ${model.id} -> $ok")
        ok
    }

    override suspend fun translate(lines: List<String>, prompt: LlmPrompt.Bundle): List<String>? =
        withContext(Dispatchers.IO) {
            if (!ready) return@withContext null
            val raw = runCatching {
                LlamaCppNative.complete(prompt.system, prompt.user, MAX_TOKENS)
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
        }

    override fun close() {
        // 只在库真的加载过时才调 free()：没加载时调它会抛 UnsatisfiedLinkError
        // （logcat 刷一条 "No implementation found"），runCatching 吞得掉但很难看。
        if (LlamaCppNative.isLibLoaded()) runCatching { LlamaCppNative.free() }
        ready = false
        loadedModelId = null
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
     * 启动预热：已选且已下载的模型在后台线程加载。
     * 失败静默 —— 翻译时 [LlmBackends.active] 返回 null 走在线，用户无感。
     */
    fun warmUp() {
        val ctx = appContext ?: return
        if (selectedModel(ctx) == null) return
        GlobalScope.launch(Dispatchers.IO) { runCatching { LlamaCppTranslator.prepare() } }
    }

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
}
