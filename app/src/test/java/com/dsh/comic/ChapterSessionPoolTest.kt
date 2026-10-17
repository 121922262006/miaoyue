package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 跨章会话池（P0-9 S2）。
 *
 * 钉住的是"关错章"这类只有在长篇小说式阅读中才会暴露的问题：
 * 当前章被淘汰（画面黑一下）、最久未用的章没被淘汰（内存一直涨）、
 * keep 超过容量时反而把当前章关掉（最糟）。
 */
class ChapterSessionPoolTest {

    @Test
    fun withinCapacity_nothingEvicted() {
        val p = ChapterSessionPool(3)
        p.markOpen(0); p.markOpen(1); p.markOpen(2)
        assertEquals(3, p.size())
        assertTrue(p.evictCandidates().isEmpty())
    }

    @Test
    fun overCapacity_evictsLeastRecentlyUsed() {
        val p = ChapterSessionPool(2)
        p.markOpen(0); p.markOpen(1)
        p.touch(0)                 // 0 变成较新，1 最久未用
        p.markOpen(2)
        assertEquals(3, p.size())
        assertEquals(listOf(1), p.evictCandidates())
    }

    @Test
    fun keep_neverEvictedEvenIfOldest() {
        val p = ChapterSessionPool(2)
        p.markOpen(0); p.markOpen(1); p.markOpen(2)
        // 0 最旧，但它在 keep 里（用户正在看）→ 只能淘汰 1
        assertEquals(listOf(1), p.evictCandidates(keep = setOf(0, 2)))
    }

    @Test
    fun keepLargerThanCapacity_neverEvictsKeptChapters() {
        val p = ChapterSessionPool(2)
        p.markOpen(0); p.markOpen(1); p.markOpen(2); p.markOpen(3)
        // keep 有 3 个 > 容量 2 → 只能淘汰 keep 之外的 3，绝不能动 0/1/2（当前章被关会黑一下）
        val ev = p.evictCandidates(keep = setOf(0, 1, 2))
        assertEquals(listOf(3), ev)
        assertTrue(ev.none { it in setOf(0, 1, 2) })
    }

    @Test
    fun evict_removesFromPoolAndReturnsThem() {
        val p = ChapterSessionPool(2)
        p.markOpen(0); p.markOpen(1); p.markOpen(2)
        val gone = p.evict()
        assertEquals(listOf(0), gone)
        assertEquals(2, p.size())
        assertFalse(p.isOpen(0))
        assertTrue(p.isOpen(1))
        assertTrue(p.isOpen(2))
    }

    @Test
    fun touchOnlyAffectsOpenChapters() {
        val p = ChapterSessionPool(3)
        p.markOpen(0)
        p.touch(9)                 // 没开的章，touch 不该把它加进来
        assertFalse(p.isOpen(9))
        assertEquals(1, p.size())
    }

    @Test
    fun touchUpdatesLruOrder() {
        val p = ChapterSessionPool(2)
        p.markOpen(0); p.markOpen(1)
        p.touch(0)                 // 0 变新，1 变旧
        p.markOpen(2)              // 超容量 → 应淘汰 1
        assertEquals(listOf(1), p.evictCandidates())
        p.evict()
        p.touch(1)                 // 已关闭的章 touch 无效
        assertFalse(p.isOpen(1))
    }

    @Test
    fun markClosed_removesChapter() {
        val p = ChapterSessionPool(3)
        p.markOpen(0); p.markOpen(1)
        p.markClosed(0)
        assertFalse(p.isOpen(0))
        assertEquals(listOf(1), p.openChapters())
    }

    @Test
    fun clear_returnsAllAndEmpties() {
        val p = ChapterSessionPool(3)
        p.markOpen(0); p.markOpen(1)
        assertEquals(setOf(0, 1), p.clear().toSet())
        assertEquals(0, p.size())
        assertTrue(p.openChapters().isEmpty())
    }

    @Test
    fun forDevice_lowRamGetsSmallerWindow() {
        val low = ChapterSessionPool.forDevice(lowRam = true)
        val normal = ChapterSessionPool.forDevice(lowRam = false)
        // 低内存 2（当前 + 下一章），普通 3（前后各一章）
        low.markOpen(0); low.markOpen(1); low.markOpen(2)
        normal.markOpen(0); normal.markOpen(1); normal.markOpen(2)
        assertEquals(1, low.evictCandidates().size)
        assertTrue(normal.evictCandidates().isEmpty())
    }
}
