package com.dsh.comic

import android.content.Context
import android.net.ConnectivityManager
import com.dsh.comic.source.Chapter
import com.dsh.comic.source.ComicSource
import com.dsh.comic.source.DownloadBandwidth
import com.dsh.comic.source.DownloadKeepAliveService
import com.dsh.comic.source.DownloadNet
import com.dsh.comic.source.DownloadTuning
import com.dsh.comic.source.ProxyConfig
import com.dsh.comic.source.RetryPolicy
import com.dsh.comic.source.RiskControl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/**
 * 全局下载队列（P1-⑪）。
 *
 * 与「在详情页点下载」的区别：那是**一本书一次**的临时任务，退出页面就没了；
 * 这里是**跨书排队**的队列——可以连着给几本书排上，然后去干别的，
 * 队列在后台按「同源串行、跨源并行」的规矩慢慢跑，随时能取消/暂停/重试。
 *
 * 防封策略复用 [KeyedLimiter]：目标站几乎都按 IP 限速，
 * **同一源同时只跑一个任务**。
 *
 * R42 扩展：
 * - A-01：状态新增 [State.PAUSED]（手动暂停，重启后仍保持）与 [State.WAITING_FOR_WIFI]（等待 Wi-Fi），
 *   提供 [pause] / [resume] / [pauseAll] / [resumeAll]；
 * - A-03：仅 Wi-Fi 下载开关（[Prefs.downloadWifiOnly]）在队列启动前判定，蜂窝下不发请求；
 * - A-06：自动重试次数与下次重试时间戳随任务落盘（[DownloadQueuePersist.Record]），
 *   未到时间不调度；任务身份按对象比对，取消 / 重入队后的迟到结果不会污染新任务。
 */
object DownloadQueue {

    enum class State { QUEUED, RUNNING, PAUSED, WAITING_FOR_WIFI, DONE, FAILED, CANCELED }

    /** R64：Mihon 扩展章节的下载载荷（仅内存队列持有；进程重启后由扩展重新入队）。 */
    data class MihonJob(
        val source: eu.kanade.tachiyomi.source.Source,
        val manga: eu.kanade.tachiyomi.source.model.SManga,
        val chapter: eu.kanade.tachiyomi.source.model.SChapter,
    )

    data class Task(
        val id: String,
        val source: ComicSource,
        val bookTitle: String,
        val chapter: Chapter,
        val addedAt: Long = System.currentTimeMillis(),
        @Volatile var state: State = State.QUEUED,
        @Volatile var note: String = "",
        @Volatile var error: String = "",
        /** 已后台自动重试次数（瞬时失败才计入；手动 [retry] 清零）；随任务落盘（A-06）。 */
        @Volatile var autoRetries: Int = 0,
        /** 下次允许自动重试的时间戳（毫秒，0 = 立即）；随任务落盘（A-06）。 */
        @Volatile var nextRetryAt: Long = 0L,
        /**
         * 这一章的**未来书架 key**。
         *
         * 口径与下载落点严格一致：`SourceEngine.fetchChapter` 用 `id = ComicCache.remoteId(origin)`
         * 建**目录副本**，而目录副本的 `Comic.key` 就是 `remoteId(origin)`（见 [ComicCache.localFile]）。
         * 有了这个 key，就能按书架同口径**精确**判断"这个任务属不属于私密书"，
         * 不必再拿书名去猜（同名公开书不再被误藏）。
         */
        val comicKey: String = "",
        /** R64：非空表示这是 Mihon 扩展章节任务，执行时走 [MihonDownload.fetchChapter] 而非规则引擎。 */
        val mihon: MihonJob? = null,
    ) {
        val title: String get() = chapter.title
        /** 是否处于在途（排队 / 下载中 / 暂停 / 等待 Wi-Fi）。 */
        val isPending: Boolean get() = DownloadQueuePersist.isPending(state)
    }

    /** 跨源并行上限（同源永远串行） */

    /** 自动重试上限：瞬时失败最多后台重排一次，再失败转 FAILED 等手动重试 */
    private const val MAX_AUTO_RETRIES = 1

    /**
     * 可被自动重试的传输类 IO 异常 simpleName。
     *
     * Fetcher 会把原始 IO 包成 [FetchException]（不再挂 cause），所以从消息首段
     * （`${e.javaClass.simpleName}: ...`）识别；原始未包裹的 IO 走下面的类型分支。
     */
    private val TRANSIENT_IO_CLASSES = setOf(
        "UnknownHostException", "ConnectException", "SocketTimeoutException",
        "NoRouteToHostException", "PortUnreachableException", "SSLException",
        "InterruptedIOException",
    )

    /**
     * 这次失败是否值得后台自动重试一次。
     *
     * 瞬时（可重试）：网络 IO 家族（超时 / 连不上 / DNS / 路由 / SSL 中断），以及 HTTP 5xx 与 429；
     * 永久（不重试）：400/401/403/404/410、规则解析失败、JS/归档损坏等——再试一次不会变好。
     * 已用自动重试次数（[autoRetries]）达到上限后不再重试。
     */
    internal fun shouldAutoRetry(error: Throwable, autoRetries: Int): Boolean {
        if (autoRetries >= MAX_AUTO_RETRIES) return false
        when (error) {
            is java.net.UnknownHostException,
            is java.net.ConnectException,
            is java.net.SocketTimeoutException,
            is java.net.NoRouteToHostException,
            is java.net.PortUnreachableException,
            is javax.net.ssl.SSLException,
            is java.io.InterruptedIOException -> return true
        }
        val msg = error.message.orEmpty()
        if (TRANSIENT_IO_CLASSES.contains(msg.substringBefore(':').trim())) return true
        val code = Regex("HTTP\\s+(\\d{3})").find(msg)?.groupValues?.getOrNull(1)?.toIntOrNull()
        return code != null && (code == 429 || code in 500..599)
    }

    /**
     * A-03 网络分流判据（纯函数）：仅 Wi-Fi 开关打开且当前不在 Wi-Fi 时拒绝启动。
     */
    internal fun networkAllows(wifiOnly: Boolean, onWifi: Boolean): Boolean = !wifiOnly || onWifi

    /**
     * A-02 通知摘要（纯函数）：正在下载 / 排队 / 暂停 / 等待 Wi-Fi 条数拼成一行通知文案。
     * 全部为 0 时返回准备态占位。
     */
    internal fun summaryText(running: Int, queued: Int, paused: Int, waiting: Int): String {
        val parts = ArrayList<String>()
        if (running > 0) parts.add("正在下载 $running 项")
        if (queued > 0) parts.add("排队 $queued")
        if (paused > 0) parts.add("暂停 $paused")
        if (waiting > 0) parts.add("等待 Wi-Fi $waiting")
        return if (parts.isEmpty()) "正在准备下载…" else parts.joinToString(" · ")
    }

    /** 当前队列的通知摘要（供前台服务进度通知使用）。 */
    private fun notificationSummary(): String {
        val c = counts()
        return summaryText(
            c[State.RUNNING.ordinal], c[State.QUEUED.ordinal],
            c[State.PAUSED.ordinal], c[State.WAITING_FOR_WIFI.ordinal],
        )
    }

    /** A-06 退避时间戳（纯函数）：第 n 次自动重试失败后的下次重试时刻。 */
    internal fun nextRetryAt(now: Long, autoRetries: Int): Long =
        now + RetryPolicy.backoffMs(autoRetries.coerceAtLeast(1))

    private val tasks = LinkedHashMap<String, Task>()
    private val jobs = HashMap<String, Job>()
    private val limiter = KeyedLimiter(DownloadTuning.DEFAULT_CONCURRENCY)
    private var lastConcurrency = -1
    private var appCtx: Context? = null
    private var scope: CoroutineScope? = null
    private var retryTimer: Job? = null
    private var netCallback: Any? = null
    private val seq = AtomicInteger(0)

    /**
     * 队列代次：IO 读盘恢复窗口内发生取消 / 清空时递增，恢复线程据此放弃按旧记录重建，
     * 避免把用户刚取消的任务复活回队列。
     */
    private val queueEpoch = AtomicInteger(0)

    /**
     * 恢复决策纯函数：读盘时记下的代次与锁内重建时一致才应用恢复；不一致（窗口内被取消/清空）
     * 就放弃重建。抽成函数便于单测。
     */
    internal fun shouldApplyRestore(epochAtRead: Int, currentEpoch: Int): Boolean =
        epochAtRead == currentEpoch

    /**
     * 留痕书名兜底：空白/纯空白 → 「未命名」，与全站书名口径一致，
     * 避免永久失败留痕渲染成「《》章节：原因」。
     */
    internal fun failureBookTitle(bookTitle: String): String =
        bookTitle.trim().ifBlank { "未命名" }

    /**
     * 留痕章节名兜底：空白/纯空白 → 「第 ? 话」，与在线列表章节占位口径一致，
     * 避免留痕渲染成「《书》：原因」（章节名缺位）。
     */
    internal fun failureChapterTitle(chapterTitle: String): String =
        chapterTitle.trim().ifBlank { "第 ? 话" }

    /**
     * 队列自己的作用域：**与任何 Activity 无关**，进程活多久它活多久。
     *
     * 原来用的是调用方传进来的 **Activity lifecycleScope**，
     * 于是"返回键退出书架 / 屏幕旋转"销毁 Activity 时，**正在下载的任务会被一起取消** ——
     * 用户看到的是"我的下载怎么全变已取消了"。下载是后台任务，生命周期不该绑在界面上。
     */
    private val appScope: CoroutineScope get() = QueueScope.app

    /** 由 Activity 在创建时挂上（用 applicationContext，避免持有 Activity）。 */
    fun attach(ctx: Context) {
        appCtx = ctx.applicationContext
        if (scope == null) scope = appScope
        // B-01：进程入口刷新一次代理配置并重建抓取客户端
        runCatching { ProxyConfig.refresh(appCtx!!) }
        registerNetworkCallback()
        restoreAsync()
    }

    /** 网络变化监听（A-03）：切回 Wi-Fi / 断网恢复时把「等待 Wi-Fi」任务放回排队。 */
    private fun registerNetworkCallback() {
        if (netCallback != null) return
        val ctx = appCtx ?: return
        runCatching {
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) = onNetworkChanged()
                override fun onLost(network: android.net.Network) = onNetworkChanged()
            }
            cm.registerDefaultNetworkCallback(cb)
            netCallback = cb
        }
    }

    /** 网络状态变化（或设置页改了仅 Wi-Fi 开关）后重新评估等待项；线程安全。 */
    fun onNetworkChanged() {
        synchronized(this) { pump() }
    }

    /** 正在恢复盘上待办的标记：防多次 attach 并发触发双恢复。 */
    @Volatile
    private var restoring = false

    /**
     * 进程重启后从盘上恢复排队任务：读盘 → 找源 → 重建 Task 全部放到 IO 线程，
     * 恢复完才在对象锁内搬运内存并交 [pump] 接管。
     *
     * 重入守卫：内存非空或正在恢复则跳过；文件 IO 不持对象锁，避免与入队/收尾互锁。
     *
     * 竞态守卫：IO 读盘窗口内用户触发取消 / 清空（见 [cancel] / [cancelAll] /
     * [cancelBySource]）会递增 [queueEpoch]；锁内重建前比对代次，不一致则放弃按旧记录
     * 重建，并把当前内存队列覆盖落盘，避免复活已取消任务。`clearFinished` / `remove`
     * 只动终态、不清在途，不递增代次。
     *
     * 原 QUEUED 保持 QUEUED，原 RUNNING（中断在途）重置为 QUEUED 重新排队；
     * 原 PAUSED 保持 PAUSED（重启后仍暂停，A-01）；原 WAITING_FOR_WIFI 回到 QUEUED 由网络判定重评；
     * 自动重试次数与下次重试时间戳一并恢复（A-06）；书源已被删的记录直接跳过；损坏 JSON 兜底为空。
     */
    private fun restoreAsync() {
        val ctx = appCtx ?: return
        val s = scope ?: return
        synchronized(this) {
            if (tasks.isNotEmpty() || restoring) return
            restoring = true
        }
        s.launch(Dispatchers.IO) {
            try {
                val epoch0 = queueEpoch.get()
                val records = DownloadQueuePersist.load(ctx)
                val sources = runCatching { SourceStore.list(ctx) }.getOrDefault(emptyList())
                synchronized(this@DownloadQueue) {
                    if (!shouldApplyRestore(epoch0, queueEpoch.get())) {
                        // 读盘窗口内队列被取消/清空：用当前内存覆盖旧文件，不再按旧记录重建。
                        persist()
                        return@synchronized
                    }
                    for (r in records) {
                        val source = sources.firstOrNull { it.id == r.sourceId } ?: continue
                        val key = "${source.id}|${r.chapterUrl}"
                        // 与刚入队的在途任务去重：源+章相同不再补一条。
                        if (tasks.values.any { "${it.source.id}|${it.chapter.url}" == key }) continue
                        val chapter = Chapter(title = r.chapterTitle, url = r.chapterUrl)
                        val comicKey = ComicCache.remoteId(SourceEngine.originOf(source, chapter.url))
                        val id = "dq-${seq.incrementAndGet()}"
                        tasks[id] = Task(
                            id = id,
                            source = source,
                            bookTitle = r.bookTitle,
                            chapter = chapter,
                            comicKey = comicKey,
                            state = DownloadQueuePersist.restoreState(r.state),
                            autoRetries = r.retries,
                            nextRetryAt = r.nextRetryAt,
                        )
                    }
                    pump()
                }
            } finally {
                synchronized(this@DownloadQueue) { restoring = false }
            }
        }
    }

    /** 把当前在途任务（QUEUED / RUNNING / PAUSED / WAITING_FOR_WIFI）刷新落盘；终态不写。 */
    @Synchronized
    private fun persist() {
        val ctx = appCtx ?: return
        val records = tasks.values.mapNotNull { t ->
            if (!DownloadQueuePersist.isPending(t.state)) return@mapNotNull null
            // R64：Mihon 任务持有扩展 Source 对象，无法用 sourceId 从 SourceStore 重建；
            // 不落盘（进程被杀后需重新进扩展页入队），避免恢复时变成找不到源的僵尸任务。
            if (t.mihon != null) return@mapNotNull null
            DownloadQueuePersist.Record(
                sourceId = t.source.id,
                bookTitle = t.bookTitle,
                chapterUrl = t.chapter.url,
                chapterTitle = t.chapter.title,
                state = t.state,
                retries = t.autoRetries,
                nextRetryAt = t.nextRetryAt,
            )
        }
        DownloadQueuePersist.save(ctx, records)
    }

    /** 仅供测试注入自带作用域；生产代码必须用 [attach]（见 [QueueScope] 的说明）。 */
    internal fun attachForTest(ctx: Context, scope: CoroutineScope) {
        appCtx = ctx.applicationContext
        this.scope = scope
    }

    @Synchronized
    fun snapshot(): List<Task> = tasks.values.toList()

    @Synchronized
    fun counts(): IntArray {
        val c = IntArray(State.values().size)
        for (t in tasks.values) c[t.state.ordinal]++
        return c
    }

    /** 活跃在途数（排队 + 下载中）；暂停 / 等待 Wi-Fi 不算活跃。 */
    fun pendingCount(): Int = counts().let { it[State.QUEUED.ordinal] + it[State.RUNNING.ordinal] }

    @Synchronized
    fun pausedCount(): Int =
        tasks.values.count { it.state == State.PAUSED || it.state == State.WAITING_FOR_WIFI }

    /**
     * 入队若干章；已在队列里的（同源同章节在途）不会重复排；
     * R99：已失败（FAILED）的同名任务不再挡住入队，原地复活重排且不新增第二条记录。
     */
    @Synchronized
    fun enqueue(source: ComicSource, bookTitle: String, chapters: List<Chapter>): Int {
        if (chapters.isEmpty()) return 0
        val incomingByKey = LinkedHashMap<String, Chapter>()
        for (ch in chapters) {
            val key = "${source.id}|${ch.url}"
            if (!incomingByKey.containsKey(key)) incomingByKey[key] = ch
        }
        val plan = buildEnqueuePlan(incomingByKey.keys)
        val byId = tasks.values.associateBy { it.id }
        for (rid in plan.reviveIds) {
            byId[rid]?.let { requeueFailedLocked(it) }
        }
        for (key in plan.newKeys) {
            val ch = incomingByKey[key] ?: continue
            val id = "dq-${seq.incrementAndGet()}"
            // 顺带算出这一章下载后的书架 key（口径见 Task.comicKey 注释）
            val comicKey = ComicCache.remoteId(SourceEngine.originOf(source, ch.url))
            tasks[id] = Task(id, source, bookTitle, ch, comicKey = comicKey)
        }
        pump()
        persist()
        return plan.reviveIds.size + plan.newKeys.size
    }

    /** 基于当前 tasks 构建入队规划（调用方须已持有对象锁）。 */
    private fun buildEnqueuePlan(incomingKeys: Collection<String>): DownloadEnqueuePlan.Plan {
        val existing = tasks.values.map {
            DownloadEnqueuePlan.Existing(
                it.id,
                "${it.source.id}|${it.chapter.url}",
                it.isPending,
                it.state == State.FAILED,
            )
        }
        return DownloadEnqueuePlan.plan(existing, incomingKeys.toList())
    }

    /**
     * R64：把 Mihon 扩展选中的章节批量入全局下载队列。
     *
     * 用合成 ComicSource/Chapter 占位（`mihon://<source.id>`），真实抓取走 [Task.mihon]；
     * 复用队列的暂停/继续/重试/取消、同源串行、前台保活服务与完成通知。
     * 同一扩展源同一漫画同一章在途时不会重复入队。
     */
    @Synchronized
    fun enqueueMihon(
        source: eu.kanade.tachiyomi.source.Source,
        manga: eu.kanade.tachiyomi.source.model.SManga,
        bookTitle: String,
        chapters: List<eu.kanade.tachiyomi.source.model.SChapter>,
    ): Int {
        if (chapters.isEmpty()) return 0
        val sourceId = "mihon://${source.id}"
        val synthSource = ComicSource(id = sourceId, name = source.name.ifBlank { "Mihon" })
        val title = bookTitle.ifBlank { "Mihon 漫画" }
        val incomingByKey = LinkedHashMap<String, eu.kanade.tachiyomi.source.model.SChapter>()
        for (ch in chapters) {
            val chapterUrl = "${manga.url}\n${ch.url}"
            val key = "$sourceId|$chapterUrl"
            if (!incomingByKey.containsKey(key)) incomingByKey[key] = ch
        }
        val plan = buildEnqueuePlan(incomingByKey.keys)
        val byId = tasks.values.associateBy { it.id }
        for (rid in plan.reviveIds) {
            byId[rid]?.let { requeueFailedLocked(it) }
        }
        for (key in plan.newKeys) {
            val ch = incomingByKey[key] ?: continue
            val chapterUrl = "${manga.url}\n${ch.url}"
            val id = "dq-${seq.incrementAndGet()}"
            val chapter = Chapter(title = ch.name, url = chapterUrl)
            val origin = "mihon://${source.id}/${manga.url}/${ch.url}"
            val comicKey = ComicCache.remoteId(origin)
            tasks[id] = Task(
                id = id,
                source = synthSource,
                bookTitle = title,
                chapter = chapter,
                comicKey = comicKey,
                mihon = MihonJob(source, manga, ch),
            )
        }
        pump()
        persist()
        return plan.reviveIds.size + plan.newKeys.size
    }

    @Synchronized
    fun cancel(id: String) {
        val t = tasks[id] ?: return
        if (t.isPending) {
            jobs.remove(id)?.cancel()
            t.state = State.CANCELED
            t.note = "已取消"
            queueEpoch.incrementAndGet()
            persist()
        }
    }

    @Synchronized
    fun cancelAll() {
        var n = 0
        for (t in tasks.values) {
            if (t.isPending) {
                jobs.remove(t.id)?.cancel()
                t.state = State.CANCELED
                t.note = "已取消"
                n++
            }
        }
        // 没有在途任务可取消时不抬代次：避免无谓作废正在飞的盘上恢复（与 cancelBySource 口径一致）。
        // 落盘照旧调用：persist 只写在途任务，空队列写空清单，保证文件与内存一致。
        if (n > 0) queueEpoch.incrementAndGet()
        persist()
    }

    /**
     * 只取消**某个源**的任务；返回取消条数。
     *
     * 详情页的「停止」原来调的是 [cancelAll]，会把队列里**别的书**也停掉。
     * 用户点的是"停这一本"，语义必须按源收窄。
     */
    @Synchronized
    fun cancelBySource(sourceId: String): Int {
        var n = 0
        for (t in tasks.values) {
            if (t.source.id != sourceId) continue
            if (t.isPending) {
                jobs.remove(t.id)?.cancel()
                t.state = State.CANCELED
                t.note = "已取消"
                n++
            }
        }
        if (n > 0) queueEpoch.incrementAndGet()
        persist()
        return n
    }

    /** 某个源还有多少任务在队列里（排队 / 下载 / 暂停 / 等待 Wi-Fi）。 */
    @Synchronized
    fun pendingCountOfSource(sourceId: String): Int {
        var n = 0
        for (t in tasks.values) {
            if (t.source.id == sourceId && t.isPending) n++
        }
        return n
    }

    // - ----- ----- ----- A-01：暂停 / 继续 / 批量操作 ----- ----- -----

    /**
     * 手动暂停一条在途任务（QUEUED / RUNNING）：取消当前协程，状态转 [State.PAUSED] 并落盘。
     * 已通过完整性校验落盘的页不会回滚（下一次继续下载会按回执复用）。
     *
     * @return 是否真的暂停了一条
     */
    @Synchronized
    fun pause(id: String): Boolean {
        val t = tasks[id] ?: return false
        if (t.state != State.QUEUED && t.state != State.RUNNING) return false
        t.state = State.PAUSED
        t.note = "已暂停"
        jobs.remove(id)?.cancel()
        persist()
        return true
    }

    /** 继续一条手动暂停的任务。 */
    @Synchronized
    fun resume(id: String): Boolean {
        val t = tasks[id] ?: return false
        if (t.state != State.PAUSED) return false
        t.state = State.QUEUED
        t.note = "排队中…"
        pump()
        persist()
        return true
    }

    /** 批量暂停所有在途任务；返回暂停条数。 */
    @Synchronized
    fun pauseAll(): Int {
        var n = 0
        for (t in tasks.values) {
            if (t.state == State.QUEUED || t.state == State.RUNNING) {
                t.state = State.PAUSED
                t.note = "已暂停"
                jobs.remove(t.id)?.cancel()
                n++
            }
        }
        persist()
        return n
    }

    /** 批量继续所有手动暂停任务；返回继续条数。 */
    @Synchronized
    fun resumeAll(): Int {
        var n = 0
        for (t in tasks.values) {
            if (t.state == State.PAUSED) {
                t.state = State.QUEUED
                t.note = "排队中…"
                n++
            }
        }
        if (n > 0) pump()
        persist()
        return n
    }

    @Synchronized
    fun retry(id: String) {
        val t = tasks[id] ?: return
        // R47 / A-07：手动重试立即解除该源的风控冷却；同源被冷却停排的任务一并放行
        RiskControl.clear(t.source.id)
        if (t.state == State.QUEUED || t.state == State.RUNNING) {
            t.nextRetryAt = 0L
            t.note = "排队中…"
            pump()
            persist()
            return
        }
        if (t.state == State.FAILED || t.state == State.CANCELED) {
            t.state = State.QUEUED
            t.error = ""
            t.note = ""
            // 手动重试重新给满自动重试次数，并清掉退避时间
            t.autoRetries = 0
            t.nextRetryAt = 0L
            pump()
            persist()
        }
    }

    /** 把 FAILED 任务原地复位为 QUEUED 并清空失败/退避状态（调用方须已持有对象锁）。 */
    private fun requeueFailedLocked(t: Task) {
        t.state = State.QUEUED
        t.error = ""
        t.note = "排队中…"
        t.autoRetries = 0
        t.nextRetryAt = 0L
    }

    /**
     * R99：一键重试全部 [State.FAILED] 任务（不动 DONE / CANCELED / 在途任务）：
     * 清零错误、自动重试次数与退避时间，并解除相关源的风控冷却。返回重新排队条数。
     */
    @Synchronized
    fun retryFailed(): Int {
        val sourceIds = HashSet<String>()
        var n = 0
        for (t in tasks.values) {
            if (t.state != State.FAILED) continue
            requeueFailedLocked(t)
            sourceIds.add(t.source.id)
            n++
        }
        if (n > 0) {
            for (sid in sourceIds) RiskControl.clear(sid)
            pump()
            persist()
        }
        return n
    }

    @Synchronized
    fun clearFinished() {
        tasks.entries.removeAll { it.value.state == State.DONE || it.value.state == State.CANCELED }
        persist()
    }

    /**
     * 从队列移除一条**终态**任务（主要是永久失败：源失效 / 章节被删）。
     *
     * 只允许动 FAILED / CANCELED / DONE：在途（QUEUED / RUNNING / PAUSED / WAITING_FOR_WIFI）任务不受影响——
     * 要停在途任务请用 [cancel] / [pause]。移除前若残留 job 句柄一并摘除取消。
     *
     * @return 是否真的移除了一条（id 不存在或在途时返回 false）
     */
    @Synchronized
    fun remove(id: String): Boolean {
        val t = tasks[id] ?: return false
        if (t.isPending) return false
        jobs.remove(id)?.cancel()
        tasks.remove(id)
        persist()
        return true
    }

    /**
     * 把 QUEUED 的任务真正跑起来（已经跑着的不重复启动）。
     *
     * R42：
     * - 仅 Wi-Fi 开关下不在 Wi-Fi 时，QUEUED 转 [State.WAITING_FOR_WIFI] 不发请求（A-03）；
     * - 尚未到 [Task.nextRetryAt] 的任务不调度，并用一个定时协程在到期时重新 [pump]（A-06）。
     *
     * ⚠ 锁语义（修正）：必须与 [enqueue]/[cancel]/[cancelAll] 的 `@Synchronized`
     * 用**同一把锁**（即 `DownloadQueue` 这个对象监视器）。启动协程的 lambda 带
     * `CoroutineScope` receiver，块内写 `synchronized(this)` 锁到的是 **CoroutineScope**，
     * 两把锁互不相干 ⇒ 收尾时的 `jobs.remove` 与 `tasks` 遍历会和 UI 线程的入队真并发，
     * 表现为 `ConcurrentModificationException`、丢任务或留下永远 RUNNING 的僵尸条目。
     */
    @Synchronized
    private fun pump() {
        val ctx = appCtx ?: return
        val sc = scope ?: return
        // A-04：并发度 / 限速设置对后续排队的任务立即生效
        val conc = Prefs.downloadConcurrency(ctx)
        if (conc != lastConcurrency) {
            limiter.setMaxParallel(conc)
            lastConcurrency = conc
        }
        DownloadBandwidth.configure(Prefs.downloadLimitKib(ctx))
        val allowed = networkAllows(Prefs.downloadWifiOnly(ctx), DownloadNet.isWifi(ctx))
        val now = System.currentTimeMillis()
        var nextWakeAt = Long.MAX_VALUE
        var dirty = false
        for (t in tasks.values) {
            if (t.state == State.WAITING_FOR_WIFI) {
                if (!allowed) continue
                t.state = State.QUEUED
                t.note = "排队中…"
                dirty = true
            }
            if (t.state != State.QUEUED) continue
            if (jobs[t.id]?.isActive == true) continue
            if (!allowed) {
                t.state = State.WAITING_FOR_WIFI
                t.note = "等待 Wi-Fi"
                dirty = true
                continue
            }
            if (t.nextRetryAt > now) {
                if (t.nextRetryAt < nextWakeAt) nextWakeAt = t.nextRetryAt
                continue
            }
            // R47 / A-07：该源处于风控冷却时不再发请求，等冷却到期由定时器重新 pump
            val riskUntil = RiskControl.blockedUntil(t.source.id)
            if (riskUntil > now) {
                t.nextRetryAt = maxOf(t.nextRetryAt, riskUntil)
                t.note = "触发网站风控，冷却中…"
                if (t.nextRetryAt < nextWakeAt) nextWakeAt = t.nextRetryAt
                continue
            }
            launchTask(ctx, sc, t)
        }
        if (dirty) persist()
        if (nextWakeAt != Long.MAX_VALUE && retryTimer?.isActive != true) {
            val waitMs = (nextWakeAt - System.currentTimeMillis()).coerceAtLeast(1L)
            retryTimer = sc.launch {
                try {
                    delay(waitMs)
                } finally {
                    synchronized(DownloadQueue) {
                        retryTimer = null
                        pump()
                    }
                }
            }
        }
    }

    /** 真正启动一条任务（调用方已持有对象锁）。 */
    private fun launchTask(ctx: Context, sc: CoroutineScope, t: Task) {
        t.state = State.RUNNING
        t.note = "排队中…"
        t.nextRetryAt = 0L
        jobs[t.id] = sc.launch(Dispatchers.IO) {
            // A-02：任务开始前抬前台保活服务（引用计数），等它 startForeground 就绪（最多 10s）再联网；
            // 服务启动失败 / 通知权限未授 / 超时一律降级为进程内继续，不把系统限制算成下载失败。
            val gate = runCatching { DownloadKeepAliveService.begin(ctx, notificationSummary()) }.getOrNull()
            try {
                if (gate != null) {
                    withTimeoutOrNull(DownloadKeepAliveService.GATE_TIMEOUT_MS) { gate.await() }
                }
                limiter.withKey(t.source.id) {
                    t.note = "正在解析…"
                    runCatching { DownloadKeepAliveService.update(ctx, notificationSummary()) }
                    val mj = t.mihon
                    if (mj != null) {
                        // R64：Mihon 扩展章节，走扩展自己的取页/取图逻辑
                        kotlinx.coroutines.runBlocking { MihonDownload.fetchChapter(ctx, mj.source, mj.manga, mj.chapter) { msg ->
                            if (t.state == State.RUNNING) {
                                t.note = msg
                                runCatching { DownloadKeepAliveService.update(ctx, notificationSummary()) }
                            }
                        } }
                    } else {
                        SourceEngine.fetchChapter(ctx, t.source, t.bookTitle, t.chapter) { msg ->
                            if (t.state == State.RUNNING) {
                                t.note = msg
                                runCatching { DownloadKeepAliveService.update(ctx, notificationSummary()) }
                            }
                        }
                    }
                }
                // 任务身份保护：只有仍是同一条任务对象且仍处于 RUNNING 时才写完成态
                synchronized(DownloadQueue) {
                    if (tasks[t.id] === t && t.state == State.RUNNING) {
                        t.state = State.DONE
                        t.note = "已完成"
                        t.autoRetries = 0
                        t.nextRetryAt = 0L
                    }
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                synchronized(DownloadQueue) {
                    // 暂停 / 取消已在调用方改好状态；只兜底仍在 RUNNING 的异常取消
                    if (tasks[t.id] === t && t.state == State.RUNNING) {
                        t.state = State.CANCELED
                        t.note = "已取消"
                    }
                }
                throw ce
            } catch (ex: Exception) {
                if (ex is kotlinx.coroutines.CancellationException) throw ex
                var stale = false
                synchronized(DownloadQueue) { stale = tasks[t.id] !== t }
                if (!stale) {
                    val risk = RiskControl.decodeSignal(ex.message)
                    val nowRisk = System.currentTimeMillis()
                    if (risk is RiskControl.Hit.ShortWait) {
                        // 短等待重试：不进 1h 冷却、也不占自动重试次数
                        synchronized(DownloadQueue) {
                            if (tasks[t.id] === t) {
                                t.state = State.QUEUED
                                t.nextRetryAt = nowRisk + risk.waitMs
                                t.note = "触发网站风控，短等待重试…"
                            }
                        }
                    } else if (risk is RiskControl.Hit.Block) {
                        // 冷却：该源在途任务全部停排，写 nextRetryAt=until 等定时器到期恢复
                        val until = RiskControl.block(t.source.id, risk.waitMs, nowRisk)
                        synchronized(DownloadQueue) {
                            for (o in tasks.values) {
                                if (o.source.id != t.source.id || o === t) continue
                                if (o.state == State.QUEUED || o.state == State.RUNNING) {
                                    jobs.remove(o.id)?.cancel()
                                    o.state = State.QUEUED
                                    o.nextRetryAt = maxOf(o.nextRetryAt, until)
                                    o.note = "触发网站风控，已暂停下载"
                                }
                            }
                            if (tasks[t.id] === t) {
                                t.state = State.QUEUED
                                t.nextRetryAt = until
                                t.note = "触发网站风控，已暂停下载"
                            }
                        }
                    } else if (shouldAutoRetry(ex, t.autoRetries)) {
                        // 瞬时失败：记次数并写下次重试时间（退避），到点由定时协程重新 pump
                        t.autoRetries++
                        t.state = State.QUEUED
                        t.nextRetryAt = nextRetryAt(System.currentTimeMillis(), t.autoRetries)
                        t.note = "排队中…"
                    } else {
                        t.state = State.FAILED
                        t.error = ex.message ?: ex.javaClass.simpleName
                        t.note = "失败"
                        // 永久失败终态留痕：瞬时自动重试走上面 QUEUED 分支，不留痕，避免抖动刷屏。
                        // record 内部已 runCatching，落盘在 IO 线程（本任务就在 Dispatchers.IO）。
                        // key = 书+章稳定标识：同书同章反复失败只留首条，不重复追加。
                        val book = failureBookTitle(t.bookTitle)
                        val chapter = failureChapterTitle(t.chapter.title)
                        FailureLog.record(
                            ctx, "download",
                            buildString {
                                append("《").append(book).append("》")
                                append(chapter).append("：").append(t.error)
                            },
                            key = "$book|${t.chapter.url}",
                        )
                    }
                }
            } finally {
                // ★ 必须锁 `DownloadQueue` 本身（不是块内 receiver 的 CoroutineScope），
                // 否则与 enqueue/cancel 的 @Synchronized 不是同一把锁 —— 见 pump 的说明。
                synchronized(DownloadQueue) { jobs.remove(t.id) }
                // 下载是离线缓存增长的主要来源：收尾时按用户开关做一次自动清理
                runCatching { OfflineTrim.autoTrimIfEnabled(ctx) }
                // 状态落盘：完成 / 失败 / 取消 / 自动重排后刷新在途清单
                synchronized(DownloadQueue) { persist() }
                // 一个任务结束后接着排下一个（同源会自然被 limiter 串起来）
                synchronized(DownloadQueue) { pump() }
                // A-02：引用计数归 0（队列里再无在跑任务）才真正停前台服务并释放唤醒锁
                runCatching { DownloadKeepAliveService.stop(ctx) }
            }
        }
    }

    /** 给 UI 用的一行文案 */
    fun describe(t: Task): String = when (t.state) {
        State.QUEUED -> "排队中"
        State.RUNNING -> t.note.ifEmpty { "下载中" }
        State.PAUSED -> "已暂停"
        State.WAITING_FOR_WIFI -> "等待 Wi-Fi"
        State.DONE -> "已完成"
        State.FAILED -> "失败：${t.error.ifEmpty { "未知原因" }}"
        State.CANCELED -> "已取消"
    }
}