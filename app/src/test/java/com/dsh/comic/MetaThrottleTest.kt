package com.dsh.comic

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * R79 / 清单 B-07：[MetaThrottle] 的纯 JUnit 测试（虚拟时钟 + 虚拟 sleeper，不碰网络 / Android）。
 *
 * 覆盖：配置钳制与归一、相邻请求最小间隔、同关键词串行、不同关键词并行上限、
 * 单次失败 15 分钟退避、连续 3 次失败熔断、成功清零、按路径 / 全部重置、取消不算失败。
 */
class MetaThrottleTest {

    /** 可控时钟：now 是虚拟毫秒，sleeper 只记账并把时间往前推。 */
    private class FakeTime(start: Long = 0L) {
        var now: Long = start
        val waits = ArrayList<Long>()
        val clock: () -> Long = { now }
        val sleeper: suspend (Long) -> Unit = { ms ->
            if (ms > 0) {
                waits.add(ms)
                now += ms
            }
        }
    }

    @Test
    fun helpersClampAndNormalize() {
        assertEquals(1, MetaThrottle.sanitizeConcurrency(0))
        assertEquals(4, MetaThrottle.sanitizeConcurrency(99))
        assertEquals(2, MetaThrottle.sanitizeConcurrency(2))
        assertEquals(0L, MetaThrottle.sanitizeIntervalMs(-5))
        assertEquals(5000L, MetaThrottle.sanitizeIntervalMs(99_999))
        assertEquals(600L, MetaThrottle.sanitizeIntervalMs(600))

        assertEquals("one punch man", MetaThrottle.queryKey("  One   Punch\tMan "))
        assertEquals("", MetaThrottle.queryKey("   "))

        assertEquals("api.bgm.tv", MetaThrottle.hostKey("https://API.BGM.TV/search/subject/x?a=1"))
        assertEquals("i0.hdslb.com", MetaThrottle.hostKey("http://i0.hdslb.com:8080/a.jpg"))
        assertEquals("just-text", MetaThrottle.hostKey(" Just-Text "))

        assertEquals("1 分钟", MetaThrottle.minutesText(1))
        assertEquals("1 分钟", MetaThrottle.minutesText(60_000))
        assertEquals("2 分钟", MetaThrottle.minutesText(60_001))
        assertEquals("15 分钟", MetaThrottle.minutesText(15 * 60 * 1000L))

        assertTrue(MetaThrottle.describeBackoff("api.bgm.tv", 60_000).contains("退避"))
        assertTrue(MetaThrottle.describeBreaker("api.bgm.tv", 3, 60_000).contains("熔断"))
        assertTrue(MetaThrottle.describeBreaker("api.bgm.tv", 3, 60_000).contains("连续失败 3 次"))
        assertTrue(MetaThrottle.DEFAULT_CONCURRENCY in MetaThrottle.CONCURRENCY_CHOICES)
        assertTrue(MetaThrottle.DEFAULT_INTERVAL_MS in MetaThrottle.INTERVAL_CHOICES.toList())
    }

    @Test
    fun pacingEnforcesMinimumIntervalBetweenStarts() = runBlocking {
        val ft = FakeTime()
        val t = MetaThrottle(clock = ft.clock, sleeper = ft.sleeper)
        t.configure(2, 600)
        repeat(4) { i ->
            // 每次请求本身耗时 100ms
            val r = t.run("api.bgm.tv", "q$i") { ft.now += 100; "v$i" }
            assertTrue(r is MetaThrottle.Result.Ok)
        }
        // 第 1 次 t=0 发出耗时到 100 → 第 2 次等 500ms；之后每次都是「间隔 600 − 请求 100 = 500」
        assertEquals(listOf(500L, 500L, 500L), ft.waits)
    }

    @Test
    fun sameQueryDoesNotRunConcurrently() = runBlocking {
        val t = MetaThrottle(clock = { 1_000L }, sleeper = { })
        t.configure(4, 0)
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val first = launch {
            t.run("api.bgm.tv", "One Punch Man") {
                val n = active.incrementAndGet()
                peak.updateAndGet { maxOf(it, n) }
                started.complete(Unit)
                gate.await()
                active.decrementAndGet()
                "a"
            }
        }
        started.await()
        // 同关键词（仅大小写 / 空白不同）第二次调用必须等第一次结束
        val second = launch {
            t.run("api.bgm.tv", "  one   punch man ") {
                val n = active.incrementAndGet()
                peak.updateAndGet { maxOf(it, n) }
                active.decrementAndGet()
                "b"
            }
        }
        repeat(30) { yield() }
        assertEquals(1, active.get())
        assertEquals(1, peak.get())
        gate.complete(Unit)
        first.join()
        second.join()
        assertEquals(1, peak.get())
        assertEquals(0, active.get())
    }

    @Test
    fun differentQueriesRunInParallelUpToLimit() = runBlocking {
        val t = MetaThrottle(clock = { 1_000L }, sleeper = { })
        t.configure(2, 0)
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val gate = CompletableDeferred<Unit>()
        val jobs = (1..3).map { i ->
            launch {
                t.run("api.bgm.tv", "q$i") {
                    val n = active.incrementAndGet()
                    peak.updateAndGet { maxOf(it, n) }
                    try {
                        gate.await()
                    } finally {
                        active.decrementAndGet()
                    }
                    "v$i"
                }
            }
        }
        var spins = 0
        while (active.get() < 2 && spins < 500) {
            yield()
            spins++
        }
        assertEquals(2, active.get())
        assertEquals(2, peak.get())
        gate.complete(Unit)
        jobs.joinAll()
        assertEquals(2, peak.get())
        assertEquals(0, active.get())
    }

    @Test
    fun failureBacksOffPathFor15Minutes() = runBlocking {
        val ft = FakeTime(1_000_000L)
        val t = MetaThrottle(clock = ft.clock, sleeper = ft.sleeper)
        val calls = AtomicInteger(0)
        val r1 = t.run("api.bgm.tv", "naruto") {
            calls.incrementAndGet()
            throw IOException("HTTP 429")
        }
        assertTrue(r1 is MetaThrottle.Result.Failed)
        val st = t.blockedStatuses().single()
        assertEquals(MetaThrottle.BlockKind.BACKOFF, st.kind)
        assertEquals(1, st.failures)
        assertEquals(MetaThrottle.PATH_BACKOFF_MS, st.retryAfterMs)
        assertTrue(t.isBlocked())
        assertTrue(t.blockedSummary().contains("退避"))
        assertTrue(t.blockedSummary().contains("15 分钟"))

        // 退避期内换关键词也直接拦下、不执行请求
        val r2 = t.run("api.bgm.tv", "bleach") {
            calls.incrementAndGet()
            "ok"
        }
        assertTrue(r2 is MetaThrottle.Result.Blocked)
        assertEquals(MetaThrottle.BlockKind.BACKOFF, (r2 as MetaThrottle.Result.Blocked).kind)
        assertEquals(1, calls.get())

        // 另一个域名不受影响
        val r3 = t.run("graphql.anilist.co", "naruto") { "ani" }
        assertTrue(r3 is MetaThrottle.Result.Ok)

        // 退避到期后自动恢复；成功清零失败计数
        ft.now += MetaThrottle.PATH_BACKOFF_MS + 1
        assertFalse(t.isBlocked())
        val r4 = t.run("api.bgm.tv", "bleach") {
            calls.incrementAndGet()
            "ok"
        }
        assertTrue(r4 is MetaThrottle.Result.Ok)
        assertEquals(2, calls.get())
        val after = t.status().first { it.path == "api.bgm.tv" }
        assertEquals(0, after.failures)
        assertEquals(MetaThrottle.BlockKind.NONE, after.kind)
    }

    @Test
    fun threeConsecutiveFailuresTripBreakerUntilManualReset() = runBlocking {
        val ft = FakeTime()
        val t = MetaThrottle(clock = ft.clock, sleeper = ft.sleeper)
        val calls = AtomicInteger(0)
        for (i in 0 until 3) {
            val r = t.run("api.bgm.tv", "q$i") {
                calls.incrementAndGet()
                throw IOException("boom")
            }
            assertTrue(r is MetaThrottle.Result.Failed)
            if (i < 2) ft.now += MetaThrottle.PATH_BACKOFF_MS + 1
        }
        val st = t.blockedStatuses().single()
        assertEquals(MetaThrottle.BlockKind.BREAKER, st.kind)
        assertEquals(3, st.failures)
        assertEquals(MetaThrottle.BREAKER_MS, st.retryAfterMs)
        assertTrue(t.blockedSummary().contains("熔断"))
        assertTrue(t.blockedSummary().contains("连续失败 3 次"))

        // 熔断期内（未到期）换关键词也拦下、不发请求
        val blocked = t.run("api.bgm.tv", "fresh") {
            calls.incrementAndGet()
            "x"
        }
        assertTrue(blocked is MetaThrottle.Result.Blocked)
        assertEquals(MetaThrottle.BlockKind.BREAKER, (blocked as MetaThrottle.Result.Blocked).kind)
        assertEquals(3, calls.get())

        ft.now += MetaThrottle.BREAKER_MS - 1
        assertTrue(t.run("api.bgm.tv", "fresh") { calls.incrementAndGet(); "x" } is MetaThrottle.Result.Blocked)
        assertEquals(3, calls.get())

        // 手动重试：reset 清空退避/熔断，下一次即可放行
        t.reset()
        assertTrue(t.blockedStatuses().isEmpty())
        val ok = t.run("api.bgm.tv", "fresh") {
            calls.incrementAndGet()
            "x"
        }
        assertTrue(ok is MetaThrottle.Result.Ok)
        assertEquals(4, calls.get())
    }

    @Test
    fun successResetsFailureStreak() = runBlocking {
        val ft = FakeTime()
        val t = MetaThrottle(clock = ft.clock, sleeper = ft.sleeper)
        repeat(2) { i ->
            t.run("api.bgm.tv", "q$i") { throw IOException("x") }
            ft.now += MetaThrottle.PATH_BACKOFF_MS + 1
        }
        assertEquals(2, t.status().single().failures)
        val ok = t.run("api.bgm.tv", "q2") { "y" }
        assertTrue(ok is MetaThrottle.Result.Ok)
        val st = t.status().single()
        assertEquals(0, st.failures)
        assertEquals(MetaThrottle.BlockKind.NONE, st.kind)
        assertEquals(0L, st.retryAfterMs)
    }

    @Test
    fun resetSinglePathKeepsOtherPaths() = runBlocking {
        val ft = FakeTime()
        val t = MetaThrottle(clock = ft.clock, sleeper = ft.sleeper)
        t.run("a.com", "q") { throw IOException("x") }
        t.run("b.com", "q") { throw IOException("x") }
        assertEquals(listOf("a.com", "b.com"), t.blockedStatuses().map { it.path })
        t.reset("a.com")
        assertEquals(listOf("b.com"), t.blockedStatuses().map { it.path })
        t.reset()
        assertTrue(t.blockedStatuses().isEmpty())
        assertFalse(t.isBlocked())
    }

    @Test
    fun configureAppliesImmediatelyAndClamps() = runBlocking {
        val ft = FakeTime()
        val t = MetaThrottle(clock = ft.clock, sleeper = ft.sleeper)
        assertEquals(2, t.currentConcurrency())
        assertEquals(600L, t.currentIntervalMs())
        t.run("a.com", "q1") { "1" }
        t.configure(99, -1)
        assertEquals(4, t.currentConcurrency())
        assertEquals(0L, t.currentIntervalMs())
        t.run("a.com", "q2") { "2" }
        assertTrue(ft.waits.isEmpty())

        t.configure(1, 300)
        t.run("b.com", "q1") { "1" }
        t.run("b.com", "q2") { "2" }
        assertEquals(listOf(300L, 300L), ft.waits)
    }

    @Test
    fun cancellationIsNotCountedAsFailure() = runBlocking {
        val t = MetaThrottle(clock = { 0L }, sleeper = { })
        val res = runCatching {
            t.run("a.com", "q") { throw CancellationException("cancel") }
        }
        assertTrue(res.isFailure)
        assertTrue(res.exceptionOrNull() is CancellationException)
        assertTrue(t.status().isEmpty())
        assertFalse(t.isBlocked())
    }
}
