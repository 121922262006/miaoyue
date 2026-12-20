package com.dsh.comic.tasks

import android.content.Context
import com.dsh.comic.AppScope
import com.dsh.comic.Comic
import com.dsh.comic.ComicCache
import com.dsh.comic.ComicSession
import com.dsh.comic.MangaOcr
import com.dsh.comic.PageLoader
import com.dsh.comic.Prefs
import com.dsh.comic.ReaderActivity
import com.dsh.comic.TranslateKeepAliveService
import com.dsh.comic.UiKit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.launch

/**
 * 多本翻译队列的**执行器**。
 *
 * ## 为什么要脱离阅读器
 *
 * 原来的整本翻译只能在阅读器里跑（`ReaderActivity.chapterJob`），一次一本、还得开着界面。
 * 用户想「睡前排 5 本、早上全好」是做不到的。
 *
 * 这里沿用 `OfflineEnhanceWorker` 的做法：**不开界面**，直接
 * `ComicSession.open → PageLoader → TranslateRunner`，逐本串行。
 *
 * ## 为什么串行
 *
 * OCR 服务有全局锁、Ollama 限并发 1，并行只会互相抢锁；
 * 而且每页位图几十 MB，并行会把内存翻倍。串行既快又省。
 *
 * ## 生命周期
 *
 * 跑在 [AppScope.io]（进程级），配合 [TranslateKeepAliveService] 提优先级。
 * 每本自己的断点由 `TranslateRunner` 的 `task.json` 保证 ——
 * 进程真被杀掉，下次进 App 重新 [start] 会从断点续。
 */
object TranslateQueueRunner {

    @Volatile private var job: Job? = null

    /** 用户点了取消（协作式：当前页跑完就停）。 */
    @Volatile private var stopRequested = false

    @Volatile var currentIndex: Int = -1
        private set
    @Volatile var totalBooks: Int = 0
        private set

    /**
     * 当前正在跑（或收尾前刚跑完）的队列条目 bookKey；无在途任务为 null。
     * 供阅读器章节翻译入口查重：队列在跑同一本书时，章节翻译不再重复起第二个执行器。
     */
    @Volatile var currentBookKey: String? = null
        private set

    val isRunning: Boolean get() = job?.isActive == true

    /** 队列 Runner 是否正在跑指定的这本书（同书才拦，别的书放行，不互相饿死）。 */
    fun isRunningBook(key: String?): Boolean =
        isRunning && key != null && key == currentBookKey

    /**
     * 执行器的终态 → 队列条目状态（纯函数，单测直接钉）。
     *
     * ★ **取消不是完成**。原来 `runAll` 里一律写死 `DONE`，于是用户点「停止」之后
     * 那本书被标成完成 —— 而队列只跑 `!isTerminal` 的条目，剩下没翻的页从此再也
     * 不会被翻，界面上还显示「完成 37/158」。
     *
     * 取消要退回 [TranslateQueue.WAITING]：`TranslateRunner` 的 task.json 断点还在，
     * 下次点「开始」会从断点续上，语义与「上次跑到一半退出去了」完全一致。
     */
    internal fun statusFor(status: TaskStatus): String = when (status) {
        TaskStatus.CANCELLED -> TranslateQueue.WAITING
        TaskStatus.FAILED -> TranslateQueue.FAILED
        else -> TranslateQueue.DONE
    }

    /**
     * 异常分支的队列状态：协作式取消（外部作用域取消 / 主动停止）退回 [TranslateQueue.WAITING]
     * （断点还在，点开始可续），其余不可恢复的错误才落 [TranslateQueue.FAILED]。
     */
    internal fun statusForError(err: Throwable, stopRequested: Boolean): String =
        if (err is CancellationException || stopRequested) TranslateQueue.WAITING else TranslateQueue.FAILED

    /**
     * 队列条目记的「累计已翻页数」：用执行器返回的 cursor（含快进跳过的已有译文页），
     * 不能用本轮 processed（done+skipped+failed）——断点续跑时上一轮已处理的页不计进本轮，
     * 用 processed 会把完成后的 done 缩成本轮页数（真机实测 16 页只剩 5）。
     *
     * cursor 每翻完一页（含跳过/失败）与快进都会推进；完成时 cursor == total。
     * 夹在 0..total 之间，防脏档越界。
     *
     * public：阅读器章节翻译的通知进度也复用这套累计口径，不复制实现。
     */
    fun queueDoneFor(t: TranslateTask): Int =
        t.cursor.coerceIn(0, t.total)

    /**
     * 队列当前还剩多少页没翻：未完成条目各自 `(total - done)` 之和，逐项夹到非负；
     * 终态条目（已完成 / 失败）不再占“还剩”。续跑条目的 `done` 是累计口径，已翻页不重复算。
     * 纯函数，便于单测钉住边界（空表、续跑、终态、done>total 脏档）。
     */
    internal fun remainPagesFor(items: List<TranslateQueue.Item>): Int =
        items.filter { !it.isTerminal }.sumOf { (it.total - it.done).coerceAtLeast(0) }

    /**
     * 收尾是否补发完成/停止通知。队列已被整体清空（「清除全部译文」）时不补发，
     * 避免取消后弹一条「全部完成 · 0 本 · 可以出门了」的误报。
     */
    internal fun shouldAnnounceFinish(items: List<TranslateQueue.Item>): Boolean =
        items.isNotEmpty()

    /**
     * finally 收尾（停保活服务、清索引）是否该由本次协程来做。
     *
     * - `current === finished`：正常跑完 / 被 stop / 外部作用域取消 —— 自己收尾。
     * - `current == null`：abort 已把 [job] 认领置空且**没有新任务接管** —— 保活服务
     *   只能由本次收尾来停（否则 abort 后前台服务永远停不掉、通知栏一直挂着）。
     * - 其它（新 start 已把 [job] 换成新任务）：旧协程不得停掉新任务的保活服务，
     *   也不能把新任务的 currentIndex/totalBooks 清零。
     */
    internal fun shouldFinalizeJob(current: Job?, finished: Job?): Boolean =
        current == null || current === finished

    /**
     * 收尾写回的状态基线：自己跑之前把条目标成 RUNNING，只能从 RUNNING 回写。
     * 条目已是别的终态（或被新任务接管后的状态）时，旧任务的收尾不覆盖它。
     */
    internal fun mayWriteBackFrom(prevStatus: String): Boolean =
        prevStatus == TranslateQueue.RUNNING

    /**
     * 章节翻译入口是否应被队列 Runner 拦截：队列在跑**同一本书**才拦；
     * 队列没在跑、或在跑别的书都放行（两条链路不互相饿死）。纯函数便于单测。
     */
    internal fun shouldBlockChapterTranslate(queueRunningBook: String?, chapterBook: String?): Boolean =
        queueRunningBook != null && chapterBook != null && queueRunningBook == chapterBook

    /**
     * 队列条目开跑前是否应跳过：阅读器章节翻译正在跑**同一本书**则跳过（保持 WAITING，
     * 不移出队列，下一轮再跑到它）；不同书 / 无章节翻译放行。纯函数便于单测。
     */
    internal fun shouldSkipQueueItem(queueItemBook: String?, chapterBook: String?): Boolean =
        chapterBook != null && queueItemBook != null && chapterBook == queueItemBook

    fun stop() {
        stopRequested = true
    }

    /**
     * 立即取消在途任务（「清除全部译文」用）：协程 Job 取消并置空，不等当前页跑完。
     *
     * 与 [stop] 的协作式不同：[stop] 只在下一页开始前检查，当前页会跑完；abort 直接取消
     * Job，取消按 CancellationException 向上传播。runAll 收尾会把这本书归回 WAITING
     * （不是 FAILED/DONE，见 [statusForError]）；若队列已被整体清空，update 的空表防线
     * 不会把条目重建出来。
     */
    fun abort() {
        stopRequested = true
        job?.cancel()
        job = null
        currentIndex = -1
        totalBooks = 0
        currentBookKey = null
    }

    /**
     * 开始（或续跑）队列。已在跑就忽略。
     *
     * 幂等：进程重启后调一次即可，会跳过已完成的、从每本的断点继续。
     */
    fun start(ctx: Context) {
        if (isRunning) return
        val app = ctx.applicationContext
        stopRequested = false
        TranslateKeepAliveService.start(app)
        // LAZY：先把 Job 赋给 job 字段再启动协程。否则协程体（及其 finally 的
        // shouldFinalizeJob(job, me) 归属判断）可能抢在 `job = launched` 之前跑完，
        // 让收尾被跳过、保活服务停不掉。
        val launched = AppScope.io.launch(start = CoroutineStart.LAZY) {
            val me = coroutineContext[Job]
            try {
                runAll(app)
            } finally {
                // 只认本次协程：abort 后旧协程收尾、或新 start 已接管时，不能停掉新任务的
                // 保活服务，也不能把新任务的 currentIndex/totalBooks 清零。
                if (shouldFinalizeJob(job, me)) {
                    TranslateKeepAliveService.stop(app)
                    currentIndex = -1
                    totalBooks = 0
                    currentBookKey = null
                }
            }
        }
        job = launched
        launched.start()
    }

    private suspend fun runAll(ctx: Context) {
        val me = coroutineContext[Job]
        val items = TranslateQueue.snapshot(ctx)
        totalBooks = items.size
        if (items.isEmpty()) return

        // 【批量翻译必须先探活云端 OCR】
        //
        // 真机事故：PC 上的 OCR 服务没起的那 3 分半，队列照跑不误，
        // 每页静默回退手机端 ML Kit，跑出来的零气泡率是 61%~84%
        // （服务起来后同样几本只有 10%~41%）。等于整本书"翻译完成"却全是生肉，
        // 更糟的是 0 气泡的页会被写成空记录、之后重跑被断点快进跳过 —— 永久废掉。
        //
        // 所以：配了端点却连不上时**直接中止**，一本都不跑。
        // 用户没配云端 OCR（返回 null）时不拦 —— 那种情况手机端就是预期路径。
        // 刻意**不改书的状态**：留在 QUEUED，修好隧道再点一次「开始」就能续上。
        val ocrReady = runCatching { MangaOcr.probeCloudOcr(ctx) }.getOrNull()
        if (ocrReady == false) {
            android.util.Log.w("TranslateQueue", "云端 OCR 连不上，中止本次队列")
            TranslateKeepAliveService.update(ctx, "已中止：云端 OCR 连不上，请检查 PC 服务与转发")
            return
        }

        // 书本目录只解析一次：ComicCache.comics 是走盘的，逐本再查一遍没有必要
        val byKey = runCatching { ComicCache.comics(ctx).associateBy { it.key } }
            .getOrDefault(emptyMap())

        // **小本优先**。
        //
        // 队列里混着 500+ 页的大本子和 16~25 页的小册子。按加入顺序跑时，
        // 大本子会先占掉几个小时，用户「想先看几本」的诉求一直落空。
        // 这里把未完成的按页数升序排 —— 小册子几分钟就完成，用户马上有东西可读。
        // 已完成的条目保持原样（它们本来就会被跳过）。
        val ordered = items.filter { it.isTerminal } +
            items.filter { !it.isTerminal }.sortedBy { it.total }
        for ((i, item) in ordered.withIndex()) {
            if (stopRequested) break
            // 退出循环的三个条件：主动停止（stopRequested，上一行）；job 已被 abort 置空
            // 或被新 start 换成别的任务（job !== me）；或本协程已被外部取消（me 不再
            // active，runCatching 会吞掉 CE，不自己退就会把剩余条目逐个标成等待）。
            // 注意不能复用 shouldFinalizeJob：它对 job == null（abort 认领）返回 true 是
            // 为了收尾停保活，用在这里反而不退循环。
            if (job !== me || me?.isActive != true) break
            if (item.isTerminal) continue
            // 阅读器章节翻译正在跑同一本书：跳过这本（保持 WAITING，不移出队列），
            // 避免第二个执行器并发写同一 task.json / TranslateStore；下一轮再跑到它。
            if (shouldSkipQueueItem(item.bookKey, ReaderActivity.chapterTranslatingKey)) continue
            currentIndex = i
            currentBookKey = item.bookKey
            TranslateQueue.update(ctx, item.bookKey) { it.copy(status = TranslateQueue.RUNNING, message = null) }
            // 通知里带**总进度 + 预计剩余时间**。
            // 场景是「出门前把书都翻好」：用户要的是「还要多久能走」，
            // 而不是「当前这本书第几页」。按实测 4 秒/页估算。
            // 剩余页按当时的最新队列快照算：续跑条目已翻的页不计、终态条目不占剩余；
            // 不能用 loop 开头的 items 旧快照（整轮不动 / 虚高）。IO 协程里 load 一次开销可忽略。
            val snapshot = TranslateQueue.snapshot(ctx)
            val remainPages = remainPagesFor(snapshot)
            val etaMin = (remainPages * 4 / 60)
            TranslateKeepAliveService.update(
                ctx,
                "第 ${i + 1}/${items.size} 本 · 还剩 ${remainPages} 页 · 约 ${etaMin} 分钟" +
                    " · OCR ${com.dsh.comic.MangaOcr.lastOcrMode}",
            )

            val result = runCatching { runOne(ctx, item, byKey[item.bookKey]) }
            val err = result.exceptionOrNull()
            if (err != null) {
                // 打不开/解码失败 = 这本书自己的问题，跳过它继续下一本。
                // 重试同一本只会卡住整条队列（同 OfflineEnhanceWorker 的取舍）。
                // 协作式取消退回 WAITING（断点可续），其余不可恢复错误才落 FAILED。
                val st = statusForError(err, stopRequested)
                TranslateQueue.update(ctx, item.bookKey) { prev ->
                    if (!shouldFinalizeJob(job, me) || !mayWriteBackFrom(prev.status)) return@update prev
                    prev.copy(
                        status = st,
                        message = if (st == TranslateQueue.WAITING) "已停止（可继续）" else (err.message ?: "未知错误"),
                    )
                }
                android.util.Log.w("TranslateQueue", "第 ${i + 1} 本失败，跳过: ${item.title}", err)
                continue
            }
            // ★【被取消的书不能标 DONE】。
            //
            // 原来这里无条件写 `status = DONE`，于是用户点「停止」之后，正在跑的
            // 那本被标成**完成** —— 而队列只跑 `!isTerminal` 的条目，这本书剩下的页
            // 从此再也不会被翻，界面上还显示「完成 37/158」。用户唯一的办法是重新
            // 加一遍队列（等于从头再来）。
            //
            // 现在按执行器返回的**真实终态**分流：取消就退回 WAITING（可续跑，
            // `TranslateRunner` 的 task.json 断点还在），失败已经在上面处理掉了。
            val t = result.getOrNull()
            if (t == null) {
                TranslateQueue.update(ctx, item.bookKey) { prev ->
                    if (!shouldFinalizeJob(job, me) || !mayWriteBackFrom(prev.status)) return@update prev
                    prev.copy(status = TranslateQueue.FAILED, message = "没有拿到执行结果")
                }
                continue
            }
            TranslateQueue.update(ctx, item.bookKey) { prev ->
                if (!shouldFinalizeJob(job, me) || !mayWriteBackFrom(prev.status)) return@update prev
                val st = statusFor(t.status)
                prev.copy(
                    status = st,
                    // total 用执行器实际页数刷新，避免入队时快照陈旧（章节页数后来变了）。
                    total = t.total.coerceAtLeast(0),
                    done = queueDoneFor(t),
                    // 完成时清掉旧消息；被停止的留一句人话（否则队列里只显示"等待中"，
                    // 用户不知道是自己停的还是没跑过）；失败用执行器给的原因。
                    message = when (st) {
                        TranslateQueue.DONE -> null
                        TranslateQueue.WAITING -> "已停止（可继续）"
                        else -> t.message
                    },
                )
            }
        }

        // 全部跑完：留一条完成通知。
        // 文案刻意写成「可以出门了」——这个队列的典型用法就是
        // 「出门前把书翻好，路上离线读」，用户需要的是一个明确的**可以走了**的信号。
        val after = TranslateQueue.snapshot(ctx)
        // 队列已被整体清空（「清除全部译文」+ abort），或本任务已被新 start 接管：
        // 不再补发完成/停止通知，避免误报。
        if (!shouldFinalizeJob(job, me) || !shouldAnnounceFinish(after)) return
        val okBooks = after.count { it.status == TranslateQueue.DONE }
        val failBooks = after.count { it.status == TranslateQueue.FAILED }
        val waitBooks = after.count { !it.isTerminal }
        val tail = if (failBooks > 0) "（$failBooks 本失败，可单独重跑）" else ""
        if (waitBooks > 0) {
            // 用户按了「停止」：没跑的书已退回等待（不是完成），断点都还在，
            // 再点一次「开始」就从断点续上 —— 别报「全部完成」骗人。
            TranslateKeepAliveService.update(ctx, "已停止 · 完成 $okBooks 本 · 还有 $waitBooks 本可继续")
        } else {
            TranslateKeepAliveService.update(ctx, "全部完成 · $okBooks 本$tail · 可以出门了")
        }
    }

    /**
     * 跑一本，返回执行器给出的**最终任务状态**。
     *
     * ★ 原来返回「完成页数」，把终态丢了 —— 调用方只能假设"没抛异常就是
     *   跑完了"，于是用户点停止时这本书被标成 DONE（见 runAll 里的说明）。
     *   现在把 [TranslateTask] 原样带出去，由调用方按 `status` 决定落什么队列状态。
     */
    private suspend fun runOne(
        ctx: Context,
        item: TranslateQueue.Item,
        known: Comic? = null,
    ): TranslateTask {
        // 先在缓存里找，找不到就**用入队时存的原始信息重建** ——
        // 书架上大多是直接读外部存储（SAF）的书，它们不在 ComicCache 里；
        // 只查缓存会导致「书架有书但队列一本都跑不了」。
        // `known` 由 runAll 一次性解析好的 map 传入，省掉每本一次全表解析。
        val comic = known
            ?: runCatching {
                Comic(
                    uri = android.net.Uri.parse(item.uri),
                    title = item.title,
                    kind = Comic.Kind.valueOf(item.kind),
                    pageCount = item.total,
                    sizeBytes = item.sizeBytes,
                    cached = false,
                )
            }.getOrNull()
            ?: run {
                // 书源已删 / 不可读：别把条目留成 FAILED 死条目，先把它从队列移除，再抛错。
                // 队列已被清空 / 被新任务接管时 remove 也是无害的空操作。
                TranslateQueue.remove(ctx, item.bookKey)
                error("书上找不到这本书（可能已删除）")
            }
        val session = ComicSession.open(ctx, comic)
        return session.use { s ->
            val dm = ctx.resources.displayMetrics
            val loader = PageLoader(
                s,
                dm.widthPixels,
                dm.heightPixels,
                Prefs.resolutionScale(ctx),
                Prefs.cropBorders(ctx),
                lowRam = UiKit.isLowRam(ctx),
            )
            val storeKey = s.comic.key
            // 与 ReaderActivity.translatedFileAt 的 probe 日志配对。
            // 两边把 key/页数并排打出来，才能判断「跑批写的位置」和「阅读器查的位置」是否同一处。
            runCatching {
                android.util.Log.i(
                    "TranslateKey",
                    "queue storeKey=$storeKey pages=${s.pageCount} " +
                        "title=${comic.title} uri=${comic.uri} kind=${comic.kind}",
                )
            }
            val task = TranslateTask(
                id = "queue-$storeKey",
                bookKey = storeKey,
                start = 0,
                end = s.pageCount - 1,
                status = TaskStatus.RUNNING,
            )
            val runner = TranslateRunner(ctx, loader, storeKey, glossaryBookKey = storeKey)
            val finalTask = runner.run(task) { t ->
                // 已翻页数用累计口径（cursor，夹在 0..total），与队列写回的 done 一致；
                // 不能用本轮 processed —— 断点续跑时上一轮已处理的页不计进本轮。
                TranslateKeepAliveService.update(
                    ctx,
                    "第 ${currentIndex + 1}/$totalBooks 本 · ${queueDoneFor(t)}/${t.total} 页" +
                        " · OCR ${com.dsh.comic.MangaOcr.lastOcrMode}",
                )
                if (stopRequested) runner.cancel()
            }
            finalTask
        }
    }
}
