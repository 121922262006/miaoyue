package com.dsh.comic

import com.dsh.comic.novel.NovelStore.NovelBookmark
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * R20 / v0.13.485：小说阅读页书签命中纯函数（滚动每帧查询用）契约。
 * 同时钉住页面区间/容差边界，保证「去重 syncPosition」不改变原有命中语义。
 */
class NovelReaderBookmarkScrollTest {

    private fun bm(ch: Int, off: Int) = NovelBookmark(
        ch = ch, off = off, chapterTitle = "第${ch + 1}章", excerpt = "摘录", createdAt = 1L,
    )

    @Test
    fun scrollModeMatchesWithin80Chars() {
        val list = listOf(bm(0, 100), bm(0, 500), bm(1, 200))
        assertEquals(100, NovelReaderActivity.findBookmark(list, 0, false, 0, 0, 180)?.off)
        assertEquals(100, NovelReaderActivity.findBookmark(list, 0, false, 0, 0, 20)?.off)
        assertNull("差 81 字不算同一位置", NovelReaderActivity.findBookmark(list, 0, false, 0, 0, 181))
        assertNull("其他章不命中", NovelReaderActivity.findBookmark(list, 2, false, 0, 0, 200))
        assertEquals(200, NovelReaderActivity.findBookmark(list, 1, false, 0, 0, 120)?.off)
    }

    @Test
    fun pageModeMatchesHalfOpenRange() {
        val list = listOf(bm(0, 120))
        assertEquals(120, NovelReaderActivity.findBookmark(list, 0, true, 100, 200, 0)?.off)
        assertNull("页尾开区间", NovelReaderActivity.findBookmark(list, 0, true, 0, 120, 0))
        assertNull("页头之前", NovelReaderActivity.findBookmark(list, 0, true, 121, 300, 0))
    }

    @Test
    fun pageModeEmptyRangeStillMatchesStartChar() {
        val list = listOf(bm(0, 50), bm(0, 51))
        assertEquals(50, NovelReaderActivity.findBookmark(list, 0, true, 50, 50, 0)?.off)
        // 空页区间被补成 [50,51)：51 不在其中，不会误命中下一字的书签
        assertEquals(50, NovelReaderActivity.findBookmark(list, 0, true, 50, 50, 0)?.off)
        assertNull(NovelReaderActivity.findBookmark(listOf(bm(0, 51)), 0, true, 50, 50, 0))
    }
}