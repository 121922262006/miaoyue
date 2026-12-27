package com.dsh.comic

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * [KeyedLimiter] 的并发语义验收。
 *
 * 对应需求：「**单源串行**（防被目标站封 IP）+ 跨源并行（最多 N 个）」。
 */
class KeyedLimiterTest {

    /** 记录「同一 key 内同时执行的任务数」的峰值。 */
    private class ConcurrencyProbe {
        val live = AtomicInteger(0)
        val peak = AtomicInteger(0)

        fun enter() {
            val now = live.incrementAndGet()
            peak.updateAndGet { maxOf(it, now) }
        }

        fun exit() = live.decrementAndGet()
    }

    @Test
    fun sameKeyIsSerialized() = runBlocking {
        val limiter = KeyedLimiter(maxParallel = 4)
        val probe = ConcurrencyProbe()
        val ran = java.util.Collections.synchronizedList(mutableListOf<Int>())

        val jobs = (1..8).map { i ->
            launch(Dispatchers.Default) {
                limiter.withKey("src-A") {
                    probe.enter()
                    try {
                        delay(15)
                        ran.add(i)
                    } finally {
                        probe.exit()
                    }
                }
            }
        }
        jobs.joinAll()

        assertEquals("同一个 key 必须串行，峰值并发应为 1", 1, probe.peak.get())
        assertEquals("8 个任务都要跑完", (1..8).toSet(), ran.toSet())
        // ⚠ 不断言「按提交顺序」：kotlinx 的 Mutex 不保证 FIFO，
        //    并发协程抢锁的顺序由调度器决定。顺序对下载进度没有影响（按计数展示）。
    }

    @Test
    fun differentKeysRunInParallelUpToLimit() = runBlocking {
        val limiter = KeyedLimiter(maxParallel = 3)
        val probe = ConcurrencyProbe()

        val jobs = (1..9).map { i ->
            launch(Dispatchers.Default) {
                limiter.withKey("src-$i") {
                    probe.enter()
                    try {
                        delay(40)
                    } finally {
                        probe.exit()
                    }
                }
            }
        }
        jobs.joinAll()

        assertTrue("不同 key 应能并行（峰值 ${probe.peak.get()} 应 >= 2）", probe.peak.get() >= 2)
        assertTrue("并行度不得超过 maxParallel（峰值 ${probe.peak.get()}）", probe.peak.get() <= 3)
    }

    @Test
    fun mixedKeysStillSerialPerKey() = runBlocking {
        val limiter = KeyedLimiter(maxParallel = 2)
        val perKeyPeak = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()
        val perKeyLive = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()

        fun probeFor(key: String) = perKeyPeak.computeIfAbsent(key) { AtomicInteger(0) }
        fun liveFor(key: String) = perKeyLive.computeIfAbsent(key) { AtomicInteger(0) }

        val jobs = (1..12).map { i ->
            val key = if (i % 2 == 0) "A" else "B"
            launch(Dispatchers.Default) {
                limiter.withKey(key) {
                    val live = liveFor(key).incrementAndGet()
                    probeFor(key).updateAndGet { maxOf(it, live) }
                    try {
                        delay(10)
                    } finally {
                        liveFor(key).decrementAndGet()
                    }
                }
            }
        }
        jobs.joinAll()

        assertEquals(1, probeFor("A").get())
        assertEquals(1, probeFor("B").get())
        // R29：空闲 key 已回收，全部任务结束后锁表应为空（旧实现会留下 2 个永不释放的 Mutex）
        assertEquals(0, limiter.trackedKeys)
    }

    /** R29：空闲 key 的锁条目必须被回收，不能随历史 key 数无限增长。 */
    @Test
    fun trackedKeysAreReleasedAfterUse() = runBlocking {
        val limiter = KeyedLimiter(maxParallel = 2)
        repeat(50) { i -> limiter.withKey("k-$i") { i } }
        assertEquals(0, limiter.trackedKeys)
    }

    /** R29：非法的 maxParallel<=0 不应让任务永远挂起。 */
    @Test
    fun nonPositiveMaxParallelStillRuns() = runBlocking {
        val limiter = KeyedLimiter(maxParallel = 0)
        val v = limiter.withKey("k") { 7 }
        assertEquals(7, v)
        assertEquals(0, limiter.trackedKeys)
    }

    @Test
    fun exceptionsDoNotWedgeTheKey() = runBlocking {
        val limiter = KeyedLimiter(maxParallel = 1)
        runCatching {
            limiter.withKey("src-A") { throw IllegalStateException("boom") }
        }
        // 抛异常后同一 key 仍应可用（许可/锁都被正确释放）
        val ok = limiter.withKey("src-A") { 42 }
        assertEquals(42, ok)
    }
}
