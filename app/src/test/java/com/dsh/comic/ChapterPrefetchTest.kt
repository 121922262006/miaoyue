package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 跨章预取决策（P0-9 S3 纯逻辑）。
 *
 * 钉住的是"滑到章末会不会卡/会不会重复抓章"这类只有真机才暴露、但边界能穷举的问题：
 * 章末边界、章首边界、零页章、分隔条槽位、无邻居章、已有任务在跑。
 */
class ChapterPrefetchTest {

    @Test
    fun nearEnd_withNext_prefetchesForward() {
        val d = ChapterPrefetch.decide(pageIndex = 18, pageCount = 20, hasNext = true, hasPrev = true, busy = false)
        assertTrue(d.needNext)
        assertFalse(d.needPrev)
    }

    @Test
    fun exactBoundary_isInclusive() {
        // 第 (pageCount - EDGE_PAGES) 页正好在边界上，必须触发（差一页就来不及）
        val d = ChapterPrefetch.decide(
            pageIndex = 20 - ChapterPrefetch.EDGE_PAGES, pageCount = 20,
            hasNext = true, hasPrev = false, busy = false,
        )
        assertTrue("边界页必须触发预取", d.needNext)
    }

    @Test
    fun oneBeforeBoundary_doesNotPrefetch() {
        val d = ChapterPrefetch.decide(
            pageIndex = 20 - ChapterPrefetch.EDGE_PAGES - 1, pageCount = 20,
            hasNext = true, hasPrev = false, busy = false,
        )
        assertFalse(d.needNext)
    }

    @Test
    fun lastPage_ofLastChapter_doesNothing() {
        // 全书最后一章的最后页：没有下一章可抓，不能反复空转
        val d = ChapterPrefetch.decide(pageIndex = 19, pageCount = 20, hasNext = false, hasPrev = true, busy = false)
        assertFalse(d.any)
    }

    @Test
    fun nearStart_withPrev_prefetchesBackward() {
        val d = ChapterPrefetch.decide(pageIndex = 1, pageCount = 30, hasNext = true, hasPrev = true, busy = false)
        assertTrue(d.needPrev)
        assertFalse(d.needNext)
    }

    @Test
    fun shortChapter_isBothNearStartAndEnd_endWins() {
        // 一章只有 3 页时两头都算"边界区"——往下读的概率更高，所以往后预取优先
        val d = ChapterPrefetch.decide(pageIndex = 1, pageCount = 3, hasNext = true, hasPrev = true, busy = false)
        assertTrue(d.needNext)
        assertFalse("同一次只做一个方向，避免并发抓两章", d.needPrev)
    }

    @Test
    fun busy_blocksEverything() {
        val d = ChapterPrefetch.decide(pageIndex = 19, pageCount = 20, hasNext = true, hasPrev = true, busy = true)
        assertFalse("已有任务在跑时绝不重复触发", d.any)
    }

    @Test
    fun zeroPageChapter_doesNothing() {
        val d = ChapterPrefetch.decide(pageIndex = 0, pageCount = 0, hasNext = true, hasPrev = true, busy = false)
        assertFalse(d.any)
    }

    @Test
    fun headerSlot_doesNothing() {
        // 分隔条槽位传 pageIndex = -1：不该触发预取
        val d = ChapterPrefetch.decide(
            pageIndex = ChapterWindow.HEADER, pageCount = 20,
            hasNext = true, hasPrev = true, busy = false,
        )
        assertFalse(d.any)
    }

    @Test
    fun keepSet_containsCurrentAndNeighbors() {
        assertEquals(setOf(3), ChapterPrefetch.keepSet(3, hasNext = false, hasPrev = false))
        assertEquals(setOf(3, 4), ChapterPrefetch.keepSet(3, hasNext = true, hasPrev = false))
        assertEquals(setOf(3, 4, 2), ChapterPrefetch.keepSet(3, hasNext = true, hasPrev = true))
        assertEquals(setOf(3, 2), ChapterPrefetch.keepSet(3, hasNext = false, hasPrev = true))
    }

    // ---- R71 / C-08：相邻章失败暂停连续加载 ----

    @Test
    fun failAction_nextAdjacentPausesAutoNext() {
        assertEquals(ChapterPrefetch.FailAction.PAUSE_AUTO_NEXT, ChapterPrefetch.failAction(forward = true, adjacent = true))
        // 上一章 / 远端预取失败只冷却，不影响当前阅读与向后续章
        assertEquals(ChapterPrefetch.FailAction.COOLDOWN, ChapterPrefetch.failAction(forward = false, adjacent = true))
        assertEquals(ChapterPrefetch.FailAction.COOLDOWN, ChapterPrefetch.failAction(forward = true, adjacent = false))
        assertEquals(ChapterPrefetch.FailAction.COOLDOWN, ChapterPrefetch.failAction(forward = false, adjacent = false))
        // 默认按相邻接续章口径
        assertEquals(ChapterPrefetch.FailAction.PAUSE_AUTO_NEXT, ChapterPrefetch.failAction(forward = true))
        assertEquals(30_000L, ChapterPrefetch.FAIL_COOLDOWN_MS)
    }

    @Test
    fun nextPaused_blocksAutoNextPrefetchAtChapterEnd() {
        // 下一章失败已暂停：章末不再自动抓下一章（不会一直空抓）
        val d = ChapterPrefetch.decide(
            pageIndex = 19, pageCount = 20, hasNext = true, hasPrev = true, busy = false, nextPaused = true,
        )
        assertFalse("暂停自动续章后不得自动抓下一章", d.needNext)
        assertFalse("章末（非章首）也不该转去预取上一章", d.needPrev)
        assertFalse(d.any)
    }

    @Test
    fun nextPaused_stillAllowsPrevPrefetchOnSinglePageChapter() {
        // 单页章：章首章末重叠；下一章暂停时仍可按需预取上一章
        val d = ChapterPrefetch.decide(
            pageIndex = 0, pageCount = 1, hasNext = true, hasPrev = true, busy = false, nextPaused = true,
        )
        assertFalse(d.needNext)
        assertTrue("上一章仍可预取", d.needPrev)
    }

    @Test
    fun nextPaused_doesNotAffectPrevSideOrNoNext() {
        // 章首预取上一章不受 nextPaused 影响
        val d = ChapterPrefetch.decide(
            pageIndex = 0, pageCount = 30, hasNext = true, hasPrev = true, busy = false, nextPaused = true,
        )
        assertTrue(d.needPrev)
        assertFalse(d.needNext)
        // 最后一章（没有下一章）nextPaused 不影响既有判断
        val last = ChapterPrefetch.decide(
            pageIndex = 19, pageCount = 20, hasNext = false, hasPrev = true, busy = false, nextPaused = true,
        )
        assertFalse(last.any)
    }

    @Test
    fun nextPausedFalse_keepsLegacyForwardPrefetch() {
        // 默认（未暂停）行为不变：章末照常预取下一章
        val d = ChapterPrefetch.decide(
            pageIndex = 19, pageCount = 20, hasNext = true, hasPrev = true, busy = false,
        )
        assertTrue(d.needNext)
    }
}
