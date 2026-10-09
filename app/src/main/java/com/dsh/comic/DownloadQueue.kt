package com.dsh.comic

import android.content.Context
import com.dsh.comic.source.Chapter
import com.dsh.comic.source.ComicSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

/**
 * 全局下载队列（P1-⑪）。
 *
 * 与「在详情页点下载」的区别：那是**一本书一次**的临时任务，退出页面就没了；
 * 这里是**跨书排队**的队列——可以连着给几本书排上，然后去干别的，
 * 队列在后台按「同源串行、跨源并行」的规矩慢慢跑，随时能取消/重试。
 *
 * 防封策略复用 [KeyedLimiter]：目标站几乎都按 IP 限速，
 * **同一源同时只跑一个任务**（Mihon 也是这个工程决策）。
 */
object DownloadQueue {

    enum class State { QUEUED, RUNNING, DONE, FAILED, CANCELED }

    data class Task(
        val id: String,
        val source: ComicSource,
        val bookTitle: String,
        val chapter: Chapter,
        val addedAt: Long = System.currentTimeMillis(),
        @Volatile var state: State = State.QUEUED,
        @Volatile var note: String = "",
        @Volatile var error: String = "",
    ) {
        val title: String get() = chapter.title
    }

    /** 跨源并行上限（同源永远串行） */
    private const val MAX_PARALLEL_SOURCES = 2

    private val tasks = LinkedHashMap<String, Task>()
    private val jobs = HashMap<String, Job>()
    private val limiter = KeyedLimiter(MAX_PARALLEL_SOURCES)
    private var appCtx: Context? = null
    private var scope: CoroutineScope? = null
    private val seq = AtomicInteger(0)

    /**
     * 队列自己的作用域：**与任何 Activity 无关**，进程活多久它活多久。
     *
     * ★ 2026-10-10（钉子）：原来用的是调用方传进来的 **Activity lifecycleScope**，
     *   于是"返回键退出书架 / 屏幕旋转"销毁 Activity 时，**正在下载的任务会被一起取消** ——
     *   用户看到的是"我的下载怎么全变已取消了"。下载是后台任务，生命周期不该绑在界面上。
     */
    private val appScope: CoroutineScope get() = QueueScope.app

    /** 由 Activity 在创建时挂上（用 applicationContext，避免持有 Activity）。 */
    fun attach(ctx: Context) {
        appCtx = ctx.applicationContext
        if (scope == null) scope = appScope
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
        val c = IntArray(5)
        for (t in tasks.values) c[t.state.ordinal]++
        return c
    }

    fun pendingCount(): Int = counts().let { it[State.QUEUED.ordinal] + it[State.RUNNING.ordinal] }

    /** 入队若干章；已在队列里的（同源同章节）不会重复排。 */
    @Synchronized
    fun enqueue(source: ComicSource, bookTitle: String, chapters: List<Chapter>): Int {
        var added = 0
        for (ch in chapters) {
            val key = "${source.id}|${ch.url}"
            if (tasks.values.any { "${it.source.id}|${it.chapter.url}" == key && it.state != State.DONE && it.state != State.CANCELED }) continue
            val id = "dq-${seq.incrementAndGet()}"
            tasks[id] = Task(id, source, bookTitle, ch)
            added++
        }
        pump()
        return added
    }

    @Synchronized
    fun cancel(id: String) {
        val t = tasks[id] ?: return
        if (t.state == State.RUNNING || t.state == State.QUEUED) {
            jobs.remove(id)?.cancel()
            t.state = State.CANCELED
            t.note = "已取消"
        }
    }

    @Synchronized
    fun cancelAll() {
        for (t in tasks.values) {
            if (t.state == State.QUEUED || t.state == State.RUNNING) {
                jobs.remove(t.id)?.cancel()
                t.state = State.CANCELED
                t.note = "已取消"
            }
        }
    }

    @Synchronized
    fun retry(id: String) {
        val t = tasks[id] ?: return
        if (t.state == State.FAILED || t.state == State.CANCELED) {
            t.state = State.QUEUED
            t.error = ""
            t.note = ""
            pump()
        }
    }

    @Synchronized
    fun clearFinished() {
        tasks.entries.removeAll { it.value.state == State.DONE || it.value.state == State.CANCELED }
    }

    /** 把 QUEUED 的任务真正跑起来（已经跑着的不重复启动）。 */
    private fun pump() {
        val ctx = appCtx ?: return
        val sc = scope ?: return
        for (t in tasks.values) {
            if (t.state != State.QUEUED) continue
            if (jobs[t.id]?.isActive == true) continue
            t.state = State.RUNNING
            t.note = "排队中…"
            jobs[t.id] = sc.launch(Dispatchers.IO) {
                try {
                    limiter.withKey(t.source.id) {
                        t.note = "正在解析…"
                        SourceEngine.fetchChapter(ctx, t.source, t.bookTitle, t.chapter) { msg ->
                            t.note = msg
                        }
                    }
                    t.state = State.DONE
                    t.note = "已完成"
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    t.state = State.CANCELED
                    t.note = "已取消"
                    throw ce
                } catch (ex: Exception) {
                    t.state = State.FAILED
                    t.error = ex.message ?: ex.javaClass.simpleName
                    t.note = "失败"
                } finally {
                    synchronized(this) { jobs.remove(t.id) }
                    // 下载是离线缓存增长的主要来源：收尾时按用户开关做一次自动清理
                    runCatching { OfflineTrim.autoTrimIfEnabled(ctx) }
                    // 一个任务结束后接着排下一个（同源会自然被 limiter 串起来）
                    synchronized(this) { pump() }
                }
            }
        }
    }

    /** 给 UI 用的一行文案 */
    fun describe(t: Task): String = when (t.state) {
        State.QUEUED -> "排队中"
        State.RUNNING -> t.note.ifEmpty { "下载中" }
        State.DONE -> "已完成"
        State.FAILED -> "失败：${t.error.ifEmpty { "未知原因" }}"
        State.CANCELED -> "已取消"
    }
}
