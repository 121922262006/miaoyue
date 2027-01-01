package com.dsh.comic

import com.dsh.comic.NovelChapterPrefetch.Target
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * R112：小说翻页模式邻章预读窗口纯逻辑。
 */
class NovelChapterPrefetchTest {

    private fun d(
        page: Int,
        count: Int,
        hasNext: Boolean = true,
        hasPrev: Boolean = true,
        nextReady: Boolean = false,
        prevReady: Boolean = false,
        ahead: Int = NovelChapterPrefetch.AHEAD_PAGES,
    ) = NovelChapterPrefetch.decide(
        pageIndex = page,
        pageCount = count,
        hasNext = hasNext,
        hasPrev = hasPrev,
        nextReady = nextReady,
        prevReady = prevReady,
        ahead = ahead,
    )

    @Test
    fun nearEndPrefetchesNextChapter() {
        // 10 页章：第 9、10 页（下标 8、9）进入末 2 页窗口 → 预读下一章
        assertEquals(Target.NEXT, d(8, 10))
        assertEquals(Target.NEXT, d(9, 10))
        // 窗口外（下标 7 = 倒数第 3 页）不乱预读（既不在章首也不在章末）
        assertEquals(Target.NONE, d(7, 10))
    }

    @Test
    fun nearStartPrefetchesPrevChapter() {
        // 第 1、2 页（下标 0、1）进入前 2 页窗口 → 预读上一章
        assertEquals(Target.PREV, d(0, 10))
        assertEquals(Target.PREV, d(1, 10))
        // 下标 2 = 第 3 页，离章首已超过窗口
        assertEquals(Target.NONE, d(2, 10))
    }

    @Test
    fun firstAndLastPageWithoutNeighborsDoNothing() {
        // 第一章首页没有上一章、最后一章末页没有下一章
        assertEquals(Target.NONE, d(0, 10, hasPrev = false))
        assertEquals(Target.NONE, d(9, 10, hasNext = false))
        // 无窗口差异：中间页即使两头都有邻章也不预读
        assertEquals(Target.NONE, d(5, 10))
    }

    @Test
    fun readyTargetsAreNotRequestedAgain() {
        assertEquals(Target.NONE, d(8, 10, nextReady = true, hasPrev = false))
        assertEquals(Target.NONE, d(0, 10, prevReady = true))
        // 章末下一章已就绪、同页又不在章首 → 什么都不做
        assertEquals(Target.NONE, d(8, 10, nextReady = true))
    }

    @Test
    fun shortChapterPrefersNextThenFallsBackToPrev() {
        // 3 页短章：下标 1 同时落进「前 2 页」与「末 2 页」→ 先下一章，下一章就绪后再上一章
        assertEquals(Target.NEXT, d(1, 3))
        assertEquals(Target.PREV, d(1, 3, nextReady = true))
        // 单页章（整章 1 页）：同页两头都挨着，先预读下一章
        assertEquals(Target.NEXT, d(0, 1))
        assertEquals(Target.PREV, d(0, 1, nextReady = true))
        // 两头都已就绪 / 不可用 → 不发起
        assertEquals(Target.NONE, d(0, 1, nextReady = true, prevReady = true))
        assertEquals(Target.NONE, d(0, 1, hasNext = false, hasPrev = false))
    }

    @Test
    fun customWindowChangesBoundary() {
        // 窗口 1 页：只有倒数第 1 / 第 1 页触发
        assertEquals(Target.NONE, d(8, 10, ahead = 1))
        assertEquals(Target.NEXT, d(9, 10, ahead = 1))
        assertEquals(Target.PREV, d(0, 10, ahead = 1))
        assertEquals(Target.NONE, d(1, 10, ahead = 1))
        // 窗口 3 页：下标 7 触发下一章，下标 2 触发上一章
        assertEquals(Target.NEXT, d(7, 10, ahead = 3))
        assertEquals(Target.PREV, d(2, 10, ahead = 3))
        // 窗口关闭（0 / 负数）一律不预读
        assertEquals(Target.NONE, d(9, 10, ahead = 0))
        assertEquals(Target.NONE, d(0, 10, ahead = -3))
    }

    @Test
    fun invalidPageOrCountDoesNothing() {
        // 占位页 / 未分页时 pageCount=0；越界页下标同样不触发
        assertEquals(Target.NONE, d(0, 0))
        assertEquals(Target.NONE, d(0, -1))
        assertEquals(Target.NONE, d(-1, 10))
        assertEquals(Target.NONE, d(10, 10))
        assertEquals(Target.NONE, d(Int.MAX_VALUE, 10))
    }

    @Test
    fun defaultWindowMatchesConstant() {
        // 不传 ahead 时使用 AHEAD_PAGES（默认 2），且与显式传 2 结果一致
        assertEquals(2, NovelChapterPrefetch.AHEAD_PAGES)
        assertEquals(d(7, 10, ahead = 2), d(7, 10))
        assertEquals(Target.NEXT, d(8, 10))
    }
}
