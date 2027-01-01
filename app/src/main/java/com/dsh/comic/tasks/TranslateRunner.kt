package com.dsh.comic.tasks

import android.content.Context
import android.graphics.Bitmap
import com.dsh.comic.AtomicWrite
import com.dsh.comic.FailureLog
import com.dsh.comic.MangaOcr
import com.dsh.comic.PageLoader
import com.dsh.comic.PageTranslator
import com.dsh.comic.Prefs
import com.dsh.comic.translate.BubbleRenderer
import com.dsh.comic.translate.PageTranslation
import com.dsh.comic.translate.TranslateStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 整章翻译的进度回调。
 *
 * ## 线程约定（调用方必读）
 * 回调发生在 **Dispatchers.IO 工作线程**上（执行器全程跑在 IO），**不是主线程**。
 * 调用方若要更新 UI（进度条/按钮），必须自行切主线程，例如：
 * ```
 * runner.run(task) { t -> runOnUiThread { bind(t) } }
 * ```
 * 每页结束（done/skipped/failed 三种都算）后回调一次，另在状态切换（开始/暂停/恢复/收尾）时也会回调。
 */
fun interface ProgressListener {
    fun onUpdate(t: TranslateTask)
}

/**
 * 任务状态机的**纯逻辑**：输入输出都是数据，不碰 Android、不碰协程 —— 单测直接测它。
 *
 * 「下一页该干什么」的所有规则收在这里；[TranslateRunner] 只负责取图→OCR→翻译→渲染→落盘的编排。
 *
 * 终态（CANCELLED/DONE/FAILED）之后一切操作都是 no-op：防止被杀进程后落盘的终态档
 * 被残留回调"复活"，产生计数对不上的脏数据。
 */
class TranslateProgress(task: TranslateTask) {

    var state: TranslateTask = task
        private set

    private fun update(t: TranslateTask): TranslateTask {
        state = t.copy(updatedAt = System.currentTimeMillis())
        return state
    }

    /** 可以处理页的判据：非终态且 cursor 还没越界。 */
    private fun canProcess(): Boolean = !state.status.isTerminal && state.cursor <= state.end

    /** QUEUED → RUNNING。 */
    fun start(): TranslateTask =
        if (state.status == TaskStatus.QUEUED) update(state.copy(status = TaskStatus.RUNNING)) else state

    /** 一页成功：done+1，cursor 前进。允许从 QUEUED 直接进入（首页即成功时不必先显式 start）。 */
    fun onPageDone(): TranslateTask =
        if (!canProcess()) state
        else update(state.copy(status = TaskStatus.RUNNING, done = state.done + 1, cursor = state.cursor + 1, message = null))

    /** 一页跳过（没日文/译文全空）：正常结果，不算失败。 */
    fun onPageSkipped(): TranslateTask =
        if (!canProcess()) state
        else update(state.copy(status = TaskStatus.RUNNING, skipped = state.skipped + 1, cursor = state.cursor + 1, message = null))

    /** 一页失败：failed+1 并记原因，**任务不终止**，下一页继续。 */
    fun onPageFailed(msg: String?): TranslateTask =
        if (!canProcess()) state
        else update(state.copy(status = TaskStatus.RUNNING, failed = state.failed + 1, cursor = state.cursor + 1, message = msg))

    /** RUNNING → PAUSED。QUEUED/终态时暂停无意义，原样返回。 */
    fun pause(): TranslateTask =
        if (state.status == TaskStatus.RUNNING) update(state.copy(status = TaskStatus.PAUSED)) else state

    /** PAUSED → RUNNING。 */
    fun resume(): TranslateTask =
        if (state.status == TaskStatus.PAUSED) update(state.copy(status = TaskStatus.RUNNING)) else state

    /** → CANCELLED（终态），从任何非终态都可达。 */
    fun cancel(): TranslateTask =
        if (!state.status.isTerminal) update(state.copy(status = TaskStatus.CANCELLED)) else state

    /** 所有页处理完 → DONE（终态）。只在 RUNNING 且 cursor 越界时生效。 */
    fun finish(): TranslateTask =
        if (state.status == TaskStatus.RUNNING && isFinished()) update(state.copy(status = TaskStatus.DONE)) else state

    /**
     * 断点快进：把 cursor 直接推到 [to]（不重计 done/skipped）。
     * 用在「task.json 丢了、但 TranslateStore 里译文还在」的场景 —— 那些页是上一轮任务
     * 处理过的，重翻一遍既浪费 OCR/网络，也会把计数灌水。
     */
    fun fastForward(to: Int): TranslateTask =
        if (state.status == TaskStatus.RUNNING && to > state.cursor && to <= state.end + 1) {
            update(state.copy(cursor = to))
        } else state

    /** 终态，或 cursor 已越过末页，都算完成。 */
    fun isFinished(): Boolean = state.status.isTerminal || state.cursor > state.end
}

/**
 * 整章翻译执行器（T4）：把 [TranslateTask] 状态机真正跑起来。
 *
 * ## 范围：只做单章
 * `start..end` 是**章内页号**，直接复用调用方传入的 [loader]（重建整本书的
 * [com.dsh.comic.ComicSession] 代价大且易错）。跨章批量留给后续任务，这里刻意不做。
 *
 * ## 两个 key 必须分开（传反会互相污染）
 * - [glossaryBookKey]：**书级**，给 `PageTranslator.translateBubbles` 查术语表 ——
 * 译法统一是全书维度的需求；
 * - [storeKey]：**章级**，给 `TranslateStore.savePage` 落盘 —— savePage 的 index 是
 * 章内页号，用书级 key 会让不同章的同号页互相覆盖。
 *
 * ## 生命周期
 * ```
 * val runner = TranslateRunner(ctx, loader, storeKey = "book/ch03", glossaryBookKey = "book")
 * val deferred = scope.launch { runner.run(savedTask ?: newTask) { updateUi(it) } }
 * runner.pause / runner.resume / runner.cancel
 * ```
 * 断点档在 `<files>/translate/<storeKey>/task.json`，每页结束立刻原子写；
 * 启动时用 [loadSaved] 恢复。
 *
 * ## 位图所有权
 * [PageLoader.get] 返回的位图在 LruCache 里，**本类绝不 recycle**（回收了后续翻页直接崩）；
 * 渲染产物由 [TranslateStore.savePage] 落盘后交给 GC。
 */
/** 单页处理预算：超过就按失败处理并前进游标（见 run 里的说明）。 */
private const val PAGE_BUDGET_MS = 120_000L

/**
 * 单页「空结果」重试前的等待。
 *
 * 云端 OCR 刚被唤醒/换端点/移动网络切换时，第一发经常返回空或直接超时，
 * 隔几百毫秒再打一次就正常 —— 真机现象正是「第一次跑完整本还是日文，
 * 再点一次就好了」。这个等待要短到用户无感，又不能为 0（立刻打回去
 * 命中的还是同一个坏状态）。
 */
private const val EMPTY_RETRY_DELAY_MS = 700L

class TranslateRunner(
    private val ctx: Context,
    private val loader: PageLoader,
    /** 章级 key：译文与 task.json 落盘 */
    private val storeKey: String,
    /** 书级 key：术语表；可空 */
    private val glossaryBookKey: String?,
) {

    @Volatile private var paused = false
    @Volatile private var cancelRequested = false

    /** run 执行期间持有，用于外部作用域取消时协作检查（见 run 的 KDoc）。 */
    @Volatile private var job: Job? = null

    /**
     * 本轮分步耗时（取图 / 识别翻译 / 重绘 / 落盘），[run] 开始时清零。
     * 进度框与完成提示在回调里实时读取 [TranslateStepTiming.summary]；
     * 只在 [run] 的 IO 线程写入；UI 线程在回调（经主线程 Handler 投递）里读取展示，有 happens-before。
     */
    val timing = TranslateStepTiming()

    /** 请求暂停：当前页处理完即暂停并落盘，线程不空转（轮询 delay 等待）。 */
    fun pause() { paused = true }

    /** 解除暂停，从断点继续。 */
    fun resume() { paused = false }

    /**
     * 请求取消：协作式 —— 当前页处理完即停，置 CANCELLED 落盘后**正常返回**。
     * 刻意不调 `job.cancel` 去打断页内挂起调用：那会让取消路径也抛
     * CancellationException，与「单页异常不拖垮任务」的语义搅在一起。
     */
    fun cancel() { cancelRequested = true }

    /**
     * 执行任务，返回最终状态的 [TranslateTask]。
     *
     * ## 线程与取消
     * 全程在 `Dispatchers.IO`（磁盘 IO / OCR / 渲染都在这）。[listener] 因此也在
     * IO 线程被调，见 [ProgressListener] 的线程约定。
     *
     * 本执行器自身的 [cancel] **不会**抛 CancellationException —— 协程正常结束、正常返回。
     * 唯一会向外抛 CancellationException 的情形是**外部作用域**取消（协程惯例，
     * 上层 `launch` 天然接得住）；即便如此也会先把 CANCELLED 状态落盘再抛。
     *
     * 终态任务直接原样返回，不做任何事。
     */
    suspend fun run(task: TranslateTask, listener: ProgressListener? = null): TranslateTask =
        withContext(Dispatchers.IO) {
            timing.reset()
            job = coroutineContext[Job]
            val progress = TranslateProgress(task)
            try {
                if (progress.state.status.isTerminal) return@withContext progress.state

                // 恢复入口：QUEUED 开跑；上次 PAUSED 的直接续上
                when (progress.state.status) {
                    TaskStatus.QUEUED -> progress.start()
                    TaskStatus.PAUSED -> progress.resume()
                    else -> {}
                }
                persist(progress.state)
                listener?.onUpdate(progress.state)

                // 译文已在 store 里的页直接快进：task.json 丢了也能不重复 OCR
                //
                // 只认「真有气泡」的页。
                // 以前 `keys` 一视同仁，而 0 气泡的页也会被写一条空记录
                // （见 processPage 里 res.first.isEmpty 分支）—— 于是那些页
                // 在下一轮被快进跳过，**永远不再重翻**。真机事故就是这么来的：
                // 云端 OCR 断链期间跑过的页全是空记录，之后重跑一本都补不回来。
                // 空记录本身留着（有诊断价值），但不再当作"已处理"。
                //
                // 光有气泡还不够，**必须真有一句译文**。
                // 反例：OCR 认出了 5 个气泡，但本地/云端/彩云/gtx 四级通道全挂，
                // zh 是空 map。这种页 `bubbles.isNotEmpty` 成立 → 被判「已处理」→
                // 重跑也跳过，于是「重跑一遍还是生肉」永远修不好。
                // 这正是 让失败可见之后，第一次翻旧账就翻出来的那一类。
                val stored = TranslateStore.load(ctx, storeKey)
                    .filterValues { isTranslated(it) }
                    .keys
                var c = progress.state.cursor
                while (c <= progress.state.end && c in stored) c++
                if (c > progress.state.cursor) {
                    progress.fastForward(c)
                    persist(progress.state)
                    listener?.onUpdate(progress.state)
                }

                // 跨页上下文：逐页累积「上一页末两句 原文→译文」，供下一页 prompt 用
                var history: List<String> = emptyList()
                while (!progress.isFinished()) {
                    // 每页开始前：协作式取消检查
                    if (cancelRequested || job?.isActive == false) {
                        progress.cancel()
                        break
                    }
                    // 暂停：轮询等待，不占 CPU；暂停状态先落盘，被杀也能停在 PAUSED
                    if (paused) {
                        progress.pause()
                        persist(progress.state)
                        listener?.onUpdate(progress.state)
                        while (paused && !cancelRequested && job?.isActive != false) delay(200)
                        if (cancelRequested || job?.isActive == false) { progress.cancel(); break }
                        progress.resume()
                        listener?.onUpdate(progress.state)
                    }

                    // 单页必须有超时预算。
                    //
                    // 原来这里是 `history = processPage(...)` 裸调用。而本执行器的取消是
                    // **协作式**的（只在每页开始前检查 `cancelRequested`），于是当前页一旦
                    // 卡在网络调用里（在线翻译的 connect/read 超时叠加重试），
                    // 就会：① 界面永远停在「正在停止…（当前页处理完就停）」；
                    // ② 返回键也让不开，阅读器被整页对话框堵死。
                    // 真机实测：第 11 页挂起 **>10 分钟**仍未退出，只能 force-stop。
                    //
                    // 加预算后：单页最多等 [PAGE_BUDGET_MS]，超时按一次 failed 处理
                    // （`onPageFailed` 会推进游标，不会原地重试同一页），
                    // 取消请求也能在这个预算内真正落地。
                    val budgetResult = withTimeoutOrNull(PAGE_BUDGET_MS) {
                        processPage(progress.state.cursor, progress, history)
                    }
                    if (budgetResult == null) {
                        fail(progress, progress.state.cursor, "第 ${progress.state.cursor + 1} 页超时（${PAGE_BUDGET_MS / 1000} 秒）")
                    } else {
                        history = budgetResult
                    }

                    // 每页结束（done/skipped/failed 都算）立刻原子落盘断点
                    persist(progress.state)
                    listener?.onUpdate(progress.state)
                }

                if (!progress.state.status.isTerminal) progress.finish()
                persist(progress.state)
                listener?.onUpdate(progress.state)
                // 整章结束：把句子缓存的节流窗口补掉（见 PageTranslator.save 的说明）
                PageTranslator.flushCache(ctx)
                progress.state
            } catch (e: CancellationException) {
                // 外部作用域取消：状态照常收尾落盘（NonCancellable —— 已取消的协程里
                // 再调挂起/检查点会立刻再抛），然后把取消按惯例传播给上层
                progress.cancel()
                withContext(NonCancellable) {
                    persist(progress.state)
                    PageTranslator.flushCache(ctx)
                    listener?.onUpdate(progress.state)
                }
                throw e
            } catch (e: Throwable) {
                // 其余异常上浮前补一次落盘：否则节流窗口（≤3 秒）内还没写盘的句子缓存
                // 会随进程/协程一起丢。不改变失败语义——异常照常上抛，这里不替它落终态。
                runCatching { PageTranslator.flushCache(ctx) }
                throw e
            }
        }

    /**
     * 单页处理：取图 → OCR+翻译 → 渲染 → 落盘 → 计数。
     *
     * 五种结果与计数（skipped 和 failed 必须分清）：
     * | 情况 | 判据 | 计数 |
     * | 位图取不到 | loader.get == null | failed |
     * | OCR 失败 | translateBubbles == null | failed（message 取 MangaOcr.lastError） |
     * | 没认到日文 | bubbles.isEmpty | skipped |
     * | 有日文但一句没译出来 | bubbles 非空 且 zh 无有效值 | **failed**（改，原为 skipped） |
     * | 渲染无产出 | renderPage == null | 仍 done，savePage(bitmap=null) 只落文本 |
     *
     * 任何单页异常都不拖垮整个任务：异常计入 failed，继续下一页。
     * 只有 CancellationException 照常上抛 —— 那是取消语义，不是页面失败。
     */
    private suspend fun processPage(
        index: Int,
        progress: TranslateProgress,
        history: List<String>,
    ): List<String> {
        // getForOcr 返回的是**新建位图**（不进缓存），整章循环里必须自己回收；
        // get 返回的是缓存位图，回收了会让翻页直接崩 —— 用 hiRes 只记住"我们自己拥有的那张"。
        // 高清图按 2000 长边算，一页 ARGB_8888 就是 12~24 MB，不回收等于每页漏一张。
        var hiRes: Bitmap? = null
        var nextHistory = history
        try {
            // 高清取图（getForOcr）：屏幕预算会把假名压到 ML Kit 的识别下限以下，
            // 整章翻译的输入质量与「翻译本页」保持一致
            val tLoad = System.nanoTime()
            val bmp = loader.getForOcr(index).also { hiRes = it } ?: loader.get(index)
            timing.record(TranslateStepTiming.Step.LOAD, sinceMs(tLoad))
            if (bmp == null) {
                // 章内页号从 0 计，报给用户按 1 计更自然
                fail(progress, index, "第 ${index + 1} 页读取失败")
            } else {
                // 跨页上下文：把上一页末两句「原文→译文」带进本页 prompt（开关在 translateBubbles 里判）
                //
                // 【「第一次跑完还是日文、再点一次就好了」】
                //
                // 真机反馈：一本从手机导入的书，第一次整本跑完翻回去还是日文，
                // 再跑一次就全好了。这不是 key 对不上（那会一直失败），而是
                // **首轮的空/失败结果被当成这页的最终结论**：
                // - OCR 返回 null（端点刚唤醒、超时、网络切换）→ 记一次 failed 就往前走了
                // - OCR 返回 0 气泡（云端抖动 / 缩图那一发糊了）→ 落一条空记录就往前走了
                // 两者都不会在本轮自动再试，而第二轮因为空记录不算「已处理」
                // （见下面 fastForward 的说明）才会重翻 —— 于是「重试一次就好了」。
                //
                // 这里补一次页内重试，把那个人工动作吃掉。代价只有多一次 OCR 调用，
                // 而且只在**本来就要算失败/跳过**的页上发生。
                val tOcr = System.nanoTime()
                var res = PageTranslator.translateBubbles(ctx, bmp, glossaryBookKey, history, index)
                var attempts = 1
                // 本机路径的「0 气泡」不再无脑重试：ML Kit 认不到字，基本就是这页真的
                // 没有文字（跨页插图、纯背景、网点扉页），重试只会再花一次 OCR + 等待。
                // `res == null`（OCR 真的失败/超时）两种路径都要重试，保持原语义。
                // 判据用「配没配云端端点」而不是 lastSource：云端返回空会回退本机，
                // lastSource 这时是 "local"，可重试的意义恰恰在于"第二次云端可能就好了"。
                val worthRetry = res == null || Prefs.cloudOcrEndpoints(ctx).isNotEmpty()
                if (worthRetry && (res == null || res.first.isEmpty())) {
                    val why = if (res == null) (MangaOcr.lastError() ?: "OCR 失败") else "没认到日文"
                    android.util.Log.i(
                        "TranslateRetry",
                        "第 ${index + 1} 页首轮${if (res == null) "失败" else "空"}（$why），${EMPTY_RETRY_DELAY_MS}ms 后重试",
                    )
                    delay(EMPTY_RETRY_DELAY_MS)
                    val again = PageTranslator.translateBubbles(ctx, bmp, glossaryBookKey, history, index)
                    attempts = 2
                    res = when {
                        // 第二次拿到东西就用它
                        again != null && again.first.isNotEmpty() -> again
                        // 第二次也空：保留第二次的结果（至少原文/译文表可能是新的）
                        again != null -> again
                        // 第二次还失败：有第一次的结果就留着，否则就是失败
                        else -> res
                    }
                }
                // 识别翻译阶段含页内空结果重试，整段计入同一阶段，口径稳定
                timing.record(TranslateStepTiming.Step.OCR, sinceMs(tOcr))
                // 只读快照：下面的 when 分支依赖智能转换，而 `res` 是可变局部量，转不了
                val ocr = res
                // （整本翻译「跑完仍是生肉」排查）：每页落一行诊断。
                //
                // 现象：整本跑完 133/160、云端确实被调用了 138 次，但把书翻回去看
                // 大部分页仍是纯日文；而同一页用「翻译本页」立刻就好。
                // 已有线索：整本跑的时候 OCR 记录能达到 68~101 页/分钟（真实 OCR 一页
                // 要 200~350ms，这个量级不可能），且大量页气泡数只有 0~2（正常页 5~10）。
                // 所以要看**每页进来的位图到底是什么**：尺寸对不对、识别出几块。
                // 这段随诊断开关（Prefs.translateDiag，默认关）走：它定位到问题之后，
                // 留在生产路径上等于每页一次 append + 一次 JSON 序列化，关掉不影响翻译行为。
                if (Prefs.translateDiag(ctx)) runCatching {
                    val dir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
                    if (!dir.exists()) dir.mkdirs()
                    val line = org.json.JSONObject().apply {
                        put("ts", System.currentTimeMillis())
                        put("index", index)
                        put("w", bmp.width); put("h", bmp.height)
                        put("bubbles", ocr?.first?.size ?: -1)
                        put("zh", ocr?.second?.size ?: -1)
                        put("err", if (ocr == null) (MangaOcr.lastError() ?: "?") else "")
                        put("retry", attempts - 1)
                    }.toString()
                    File(dir, "translate_dump.jsonl").appendText(line + "\n")
                }
                when {
                    ocr == null ->
                        fail(progress, index, MangaOcr.lastError() ?: "OCR 失败")

                    ocr.first.isEmpty() -> {
                        // 没日文是正常结果。落一条空记录：断点快进靠 store 判"已处理"，
                        // 不落的话 task.json 一丢这页就得重 OCR 一遍
                        val tSave = System.nanoTime()
                        TranslateStore.savePage(ctx, storeKey, index, emptyList(), emptyMap())
                        timing.record(TranslateStepTiming.Step.SAVE, sinceMs(tSave))
                        progress.onPageSkipped()
                    }

                    else -> {
                        val (bubbles, zh) = ocr
                        // 渲染只是锦上添花：失败/无可渲染内容都返回 null，文本照样落盘，
                        // 之后想重渲可从 manifest 的 bubbles + zh 重来
                        val tRender = System.nanoTime()
                        val rendered = BubbleRenderer.renderPage(bmp, bubbles, zh)
                        timing.record(TranslateStepTiming.Step.RENDER, sinceMs(tRender))
                        // 渲染失败不算页失败（文本已落盘，功能没丢），但要留痕：
                        // 「近 24 小时 · 渲染 3」就是用户知道"这几页读的时候没画出译文"的唯一渠道。
                        if (rendered == null && bubbles.isNotEmpty()) {
                            FailureLog.record(
                                ctx, "render",
                                "重绘失败，本页只落文本（${bubbles.size} 个气泡）", index,
                            )
                        }
                        val tSave = System.nanoTime()
                        TranslateStore.savePage(ctx, storeKey, index, bubbles, zh, rendered)
                        timing.record(TranslateStepTiming.Step.SAVE, sinceMs(tSave))
                        // 「一句都没翻出来」不是「跳过」。
                        //
                        // 原来这里判 `zh.values.all { it.isBlank }` 就记 skipped。
                        // 但 zh 是**空 map** 时 `all` 恒为 true —— 于是「OCR 认出 5 个
                        // 气泡、四级通道全挂」的页被算成「这页没字」，用户看到跳过数
                        // 在涨，实际是彻底失败。两个后果：① 失败率永远是 0，看不见问题；
                        // ② 配合 fastForward 的旧判据，这页下一轮直接跳过，重跑也补不回来。
                        // 现在：有气泡但没译文 → failed（会被记录、会被重试）。
                        if (zh.values.any { it.isNotBlank() }) progress.onPageDone()
                        else fail(
                            progress, index,
                            "有 ${bubbles.size} 个气泡，但所有翻译通道都没产出译文" +
                                PageTranslator.lastCloudError?.takeIf { it.isNotBlank() }
                                    ?.let { "（云端：$it）" }.orEmpty(),
                        )
                        // 只带最后 2 条，控制 prefill 增量（长窗口对旧机不划算）
                        nextHistory = bubbles.takeLast(2).mapNotNull { b ->
                            zh[b.text]?.takeIf { it.isNotBlank() }?.let { "${b.text} → $it" }
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            // 带上异常类型：`t.message` 经常是 null 或一句「null」，
            // 只留 message 的话事后完全看不出是 OOM、解码失败还是网络异常。
            fail(progress, index, "${t.javaClass.simpleName}: ${t.message ?: "无消息"}")
        } finally {
            // 只回收 getForOcr 自己新建的那张；缓存位图（get 路径）由 LruCache 管，碰不得
            hiRes?.recycle()
            // 页数口径 = 尝试处理的页（含读图失败/跳过），与进度框「正在处理第 N 页」一致
            timing.finishPage()
        }
        return nextHistory
    }

    /**
     * 记一次页失败：状态机 + 失败留痕，**两件事必须一起做**。
     *
     * 只调 `onPageFailed` 的话，跑完一本只知道「挂了 30 页」，不知道哪 30 页、
     * 各自为什么 —— 那是 「失败可见化」要解决的原始症状。
     *
     * @param index 章内页号（0 基）。必须在 `onPageFailed` **之前**取值：
     * 它会推进游标，之后再读 `state.cursor` 拿到的是下一页。
     */
    private fun fail(progress: TranslateProgress, index: Int, msg: String) {
        progress.onPageFailed(msg)
        FailureLog.record(ctx, "translate", msg, index)
    }

    /** 单调时钟毫秒差：用 nanoTime 不受系统改时间影响；负值由 [TranslateStepTiming.record] 归零。 */
    private fun sinceMs(startNanos: Long): Long = (System.nanoTime() - startNanos) / 1_000_000L

    /** 断点档原子落盘。写失败不炸任务：断点只是优化，最坏多翻一轮。 */
    private fun persist(t: TranslateTask) {
        runCatching { AtomicWrite.write(taskFile(ctx, storeKey), t.toJson()) }
            .onFailure { FailureLog.record(ctx, "persist", "断点档写入失败：${it.javaClass.simpleName}", t.cursor) }
    }

    companion object {
        /** 断点档路径：与 TranslateStore 同目录（复用同一套 key 清洗，不会分叉）。 */
        fun taskFile(ctx: Context, storeKey: String): File =
            File(TranslateStore.dir(ctx, storeKey), "task.json")

        /**
         * 这页算不算「已经翻译过」——决定重跑时能不能快进跳过。
         *
         * 两个条件缺一不可：
         * 1. **有气泡**：0 气泡 = 这页没字，重跑也不会有（的真机事故）；
         * 2. **至少一句有译文**：有气泡但一句都没翻出来 = 四级通道全挂，
         * 这种页必须重试，否则「重跑一遍还是生肉」永远修不好。
         *
         * 注意 `zh` 是空 map 时 `values.all { it.isBlank }` **恒为 true** ——
         * 用 `all` 判「有没有译文」是错的，必须用 `any { it.isNotBlank }`。
         */
        internal fun isTranslated(p: PageTranslation): Boolean =
            p.bubbles.isNotEmpty() && p.zh.values.any { it.isNotBlank() }

        /**
         * 启动时恢复断点档；不存在/损坏返回 null（上层建新任务即可）。
         * 恢复后 [run] 会自动从 cursor 继续，store 里已有的页不再重复处理。
         */
        fun loadSaved(ctx: Context, storeKey: String): TranslateTask? =
            taskFile(ctx, storeKey)
                .takeIf { it.isFile }
                ?.let { f -> runCatching { f.readText() }.getOrNull() }
                ?.let { s -> runCatching { TranslateTask.fromJson(s) }.getOrNull() }
    }
}
