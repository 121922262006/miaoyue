package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ProgressThrottle] 的纯 JVM 单测。
 *
 * 盯的核心是一件事：**节流不能把"最后一次写"吃掉**。
 * 阅读器的进度是"退出后从哪继续读"的唯一依据，丢了就是用户回到错的地方，
 * 而且这种 bug 不会崩、不会报错，只会被当成"这 App 记不住位置"。
 *
 * 时间全部由参数传入，所以这里不依赖 `SystemClock`，跑得比真机稳。
 */
class ProgressThrottleTest {

    private val K = "chapter-a"

    @Test
    fun firstOfferWritesImmediately() {
        val t = ProgressThrottle(500)
        assertTrue("第一次没有任何历史，必须立即写", t.offer(K, 0, now = 1_000))
    }

    @Test
    fun samePageIsRedundantAndDoesNotQueue() {
        val t = ProgressThrottle(500)
        t.offer(K, 7, now = 1_000)
        assertTrue("同章同页应当被判为冗余", t.isRedundant(K, 7))
        // 同一页反复上报：不该写，也不该攒（攒了会在 500ms 后写一次没意义的重复）
        assertFalse(t.offer(K, 7, now = 1_100))
        assertFalse("同一页不该产生 pending", t.hasPending())
        assertNull(t.takePending(now = 9_999))
    }

    @Test
    fun differentPageWithinIntervalIsQueuedNotWritten() {
        val t = ProgressThrottle(500)
        t.offer(K, 7, now = 1_000)          // 立即写，savedAt = 1000
        assertFalse("100ms 内的翻页应被节流", t.offer(K, 8, now = 1_100))
        assertTrue(t.hasPending())
        assertEquals("攒着的这次还要等 400ms", 400L, t.pendingDelay(now = 1_100))
    }

    @Test
    fun pendingIsDeliveredOnceAndOnlyOnce() {
        val t = ProgressThrottle(500)
        t.offer(K, 7, now = 1_000)
        t.offer(K, 8, now = 1_100)

        val first = t.takePending(now = 1_500)
        assertEquals("chapter-a" to 8, first)
        assertFalse("取过一次就不该再有 pending", t.hasPending())
        assertNull("重复取必须返回 null，否则会重复写", t.takePending(now = 1_600))
    }

    @Test
    fun pendingKeepsTheNewestPageWhileThrottled() {
        // 连续快滚：1 秒内翻 40 页，只有第一次立即写，其余都攒着，
        // 攒的永远是**最新**那一页（不是第一页，也不是每一页都排一次）
        val t = ProgressThrottle(500)
        var immediate = 0
        for (p in 0 until 40) {
            if (t.offer(K, p, now = 1_000 + p * 10L)) immediate++
        }
        assertEquals("400ms 内只该有第一次立即写", 1, immediate)
        assertEquals("攒下来的必须是最新页", K to 39, t.takePending(now = 1_400))
    }

    @Test
    fun afterIntervalElapsedOfferWritesImmediatelyAgain() {
        val t = ProgressThrottle(500)
        t.offer(K, 0, now = 1_000)
        t.offer(K, 1, now = 1_100)          // 被节流，攒着
        assertTrue("过了 500ms 就该重新立即写", t.offer(K, 2, now = 1_500))
        assertFalse("立即写之后 pending 必须被清掉", t.hasPending())
    }

    @Test
    fun markWrittenClearsStalePending() {
        // onPause 的兜底写走 markWritten：它写的是更新的位置，旧的攒着没意义
        val t = ProgressThrottle(500)
        t.offer(K, 0, now = 1_000)
        t.offer(K, 1, now = 1_100)
        assertTrue(t.hasPending())

        t.markWritten(K, 1, now = 1_200)
        assertFalse("外部写了之后 pending 应当被清掉", t.hasPending())
        assertNull(t.takePending(now = 1_500))
    }

    @Test
    fun pendingEqualtoSavedIsDropped() {
        // 攒着的那次正好等于已经写过的位置（例如来回翻又翻回来）→ 不该再写一次
        val t = ProgressThrottle(500)
        t.offer(K, 5, now = 1_000)
        t.offer(K, 6, now = 1_050)
        t.offer(K, 5, now = 1_060)          // 又回到 5
        assertNull("攒的值等于已写值，不必再写", t.takePending(now = 1_500))
    }

    @Test
    fun differentChapterIsNotRedundantEvenWithSamePage() {
        // 跨章后页号会重新从 0 数：第 2 章第 3 页 ≠ 第 1 章第 3 页
        val t = ProgressThrottle(500)
        t.offer("chapter-a", 3, now = 1_000)
        assertFalse("换了章就不是同一页", t.isRedundant("chapter-b", 3))
        assertTrue(t.offer("chapter-b", 3, now = 1_600))
    }

    @Test
    fun pendingDelayIsZeroWhenNothingQueued() {
        val t = ProgressThrottle(500)
        assertEquals(0L, t.pendingDelay(now = 1_000))
    }
}
