package com.dsh.comic

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * [StartupTasks]：启动排期搬离主线程之后，行为必须和搬之前一致。
 *
 * ★ 为什么值得测：
 *   这四件事原来同步跑在 `App.onCreate` 里，搬走的风险不是"性能变差"，
 *   而是**悄悄不跑了**（协程没启动 / 延迟写成 0 / 某个任务抛异常把后面的全带停）。
 *   它们都是幂等的后台排期，不跑不会立刻报错 —— 用户过几天才会发现
 *   「追更不提醒了」「备份没做」「新书没被预增强」。这种静默失效最难查。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StartupTasksTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    // ---------------- runAll ----------------

    @Test
    fun `按声明顺序执行`() {
        val order = Collections.synchronizedList(mutableListOf<String>())
        val jobs = listOf(
            StartupTasks.Job("a") { order += "a" },
            StartupTasks.Job("b") { order += "b" },
            StartupTasks.Job("c") { order += "c" },
        )
        assertEquals(3, StartupTasks.runAll(jobs))
        assertEquals(listOf("a", "b", "c"), order)
    }

    @Test
    fun `单个失败不影响后续`() {
        // 真实场景：follow.json 坏了，不该连带自动备份也不排
        val order = Collections.synchronizedList(mutableListOf<String>())
        val jobs = listOf(
            StartupTasks.Job("boom") { throw IllegalStateException("坏 json") },
            StartupTasks.Job("after") { order += "after" },
        )
        val failed = mutableListOf<String>()
        val ok = StartupTasks.runAll(jobs) { j, _ -> failed += j.name }
        assertEquals("失败的不计入成功数", 1, ok)
        assertEquals(listOf("boom"), failed)
        assertEquals("后面的任务必须照跑", listOf("after"), order)
    }

    @Test
    fun `失败不会向上抛`() {
        // onCreate 里包了 runCatching，但 runAll 自己也不该把异常漏出去 ——
        // 否则一次坏 json 就能让启动协程挂掉，后面的三件事永远不跑
        val ok = StartupTasks.runAll(
            listOf(
                StartupTasks.Job("a") { error("x") },
                StartupTasks.Job("b") { throw OutOfMemoryError("极端情况") },
                StartupTasks.Job("c") {},
            )
        ) { _, _ -> }
        assertEquals(1, ok)
    }

    @Test
    fun `空清单返回 0`() {
        assertEquals(0, StartupTasks.runAll(emptyList()))
    }

    // ---------------- jobs ----------------

    @Test
    fun `清单是这五件事且名字不重复`() {
        val names = StartupTasks.jobs(ctx).map { it.name }
        assertEquals(
            listOf(
                "follow-reschedule",
                "auto-backup-reschedule",
                "offline-enhance-enqueue",
                "translate-night-enqueue",
                "online-update-reschedule",
            ),
            names,
        )
        assertEquals("名字重复会让日志分不清是谁失败了", names.size, names.toSet().size)
    }

    // ---------------- R72 / E-02：启动装配顺序契约 ----------------

    @Test
    fun `jobs 严格符合 ORDER 契约`() {
        val jobs = StartupTasks.jobs(ctx)
        assertEquals("任务名序列必须与 ORDER 完全一致", StartupTasks.ORDER, jobs.map { it.name })
        assertTrue("followsContract 必须为真", StartupTasks.followsContract(jobs))
    }

    @Test
    fun `契约自检能识别换序缺项与多出`() {
        val jobs = StartupTasks.jobs(ctx)
        assertFalse("换序算违约", StartupTasks.followsContract(jobs.reversed()))
        assertFalse("缺项算违约", StartupTasks.followsContract(jobs.drop(1)))
        assertFalse("多出算违约", StartupTasks.followsContract(jobs + StartupTasks.Job("extra") {}))
        assertFalse("空清单算违约", StartupTasks.followsContract(emptyList()))
    }

    @Test
    fun `ORDER 无重复且核心五项顺序稳定`() {
        assertEquals("名字不能重复", StartupTasks.ORDER.size, StartupTasks.ORDER.toSet().size)
        assertEquals("首个任务 = 追更重排", "follow-reschedule", StartupTasks.ORDER.first())
        assertEquals(
            "核心五项顺序固定（个人版可在末尾追加专属任务）",
            listOf(
                "follow-reschedule",
                "auto-backup-reschedule",
                "offline-enhance-enqueue",
                "translate-night-enqueue",
                "online-update-reschedule",
            ),
            StartupTasks.ORDER.take(5),
        )
        assertTrue("ORDER 至少含核心五项", StartupTasks.ORDER.size >= 5)
    }

    @Test
    fun `组装清单本身不执行任何任务`() {
        // 这条是"搬出主线程"的前提：jobs(ctx) 只建 lambda。
        // 如果哪天有人在 jobs() 里直接调 Follow.list(ctx) 再包一层，
        // 主线程就又背上了读盘 —— 而这个退化在功能上完全看不出来。
        val jobs = StartupTasks.jobs(ctx)
        assertEquals(5, jobs.size)
        // 组装完没有任何可观察副作用：文件系统里不会多出东西
        val before = ctx.filesDir.list()?.size ?: 0
        StartupTasks.jobs(ctx)
        assertEquals(before, ctx.filesDir.list()?.size ?: 0)
    }

    // ---------------- schedule ----------------

    @Test
    fun `schedule 不在调用线程上执行任务`() = runBlocking {
        // ★ 2026-11-17：这条断言原来写的是「schedule 返回时任务一定还没跑」（计数 == 0）。
        //   那是在赌 Dispatchers.Default 的派发延迟——机器一忙，工作线程可能在
        //   测试线程执行下一行之前就把任务跑完了，于是这条在纯负载下随机翻红
        //   （实测门禁跑 lint 时挂过一次，单跑这条又是绿的）。
        //   真正要守的意图是「不在调用线程上同步执行」，所以改成记录执行线程身份。
        val ranOn = java.util.concurrent.atomic.AtomicReference<Thread?>(null)
        val job = StartupTasks.schedule(
            listOf(StartupTasks.Job("probe") { ranOn.set(Thread.currentThread()) }),
            CoroutineScope(Dispatchers.Default),
            delayMs = 0,
        )
        job.join()
        val worker = ranOn.get()
        assertNotNull("任务必须真的跑过", worker)
        assertNotEquals(
            "schedule 不能在调用线程上同步执行任务",
            Thread.currentThread(), worker,
        )
    }

    @Test
    fun `延迟期间不执行`() = runBlocking {
        val ran = AtomicInteger(0)
        val job = StartupTasks.schedule(
            listOf(StartupTasks.Job("probe") { ran.incrementAndGet() }),
            CoroutineScope(Dispatchers.Default),
            delayMs = 200,
        )
        Thread.sleep(80)
        assertEquals("还没到点就不该跑", 0, ran.get())
        job.join()
        assertEquals(1, ran.get())
    }

    @Test
    fun `延迟结束前 join 会等到全部跑完`() = runBlocking {
        val order = Collections.synchronizedList(mutableListOf<String>())
        val job = StartupTasks.schedule(
            listOf(
                StartupTasks.Job("a") { order += "a" },
                StartupTasks.Job("b") { order += "b" },
            ),
            CoroutineScope(Dispatchers.Default),
            delayMs = 10,
        )
        job.join()
        assertEquals(listOf("a", "b"), order)
    }

    @Test
    fun `默认延迟够让首屏先落地，又不至于拖到下一个窗口`() {
        // 太短 = 没让路（冷启动峰值 300~800ms）；太长 = "装上就锁屏"那轮直接错过
        assertTrue("不能是 0", StartupTasks.DEFAULT_DELAY_MS > 0)
        assertTrue("要盖过冷启动峰值", StartupTasks.DEFAULT_DELAY_MS >= 500)
        assertTrue("别拖太久", StartupTasks.DEFAULT_DELAY_MS <= 3_000)
    }

    @Test
    fun `真实清单在后台跑一遍不会把异常漏出来`() = runBlocking {
        // Robolectric 里 WorkManager 未必初始化好，getInstance 可能抛 ——
        // 这正好验证 runAll 的容错：一个都不能漏到协程外，否则启动协程会挂。
        // 注意这里**只断言不抛**，不断言"四件都成功"（环境不同结果不同）。
        val job = StartupTasks.schedule(ctx, CoroutineScope(Dispatchers.Default), delayMs = 0)
        job.join()
        assertFalse("协程不该以异常结束", job.isCancelled)
    }
}
