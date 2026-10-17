package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 跨章连续滚动的槽位空间（P0-9 S1）。
 *
 * 钉住的是"一错就翻页串了/进度写错章"的点：
 * 槽位与章页号的双向换算互逆、前插后旧槽位的平移量、零页章只占分隔条、
 * 乱序追加必须当场炸（静默吞掉就会变成难查的错位）。
 */
class ChapterWindowTest {

    private fun seg(ch: Int, pages: Int, key: String = "ch$ch") = ChapterWindow.Seg(ch, key, pages)

    @Test
    fun emptyWindow_hasNoSlotsAndLocatesNothing() {
        val w = ChapterWindow()
        assertTrue(w.isEmpty())
        assertEquals(0, w.totalSlots())
        assertNull(w.locate(0))
        assertEquals(-1, w.slotOf(0, 0))
        assertEquals(-1, w.minCh())
        assertEquals(-1, w.maxCh())
    }

    @Test
    fun singleChapter_hasHeaderThenPages() {
        val w = ChapterWindow()
        w.append(seg(0, 10))
        // 1 个分隔条 + 10 页
        assertEquals(11, w.totalSlots())
        assertEquals(ChapterWindow.Slot(0, ChapterWindow.HEADER), w.locate(0))
        assertEquals(ChapterWindow.Slot(0, 0), w.locate(1))
        assertEquals(ChapterWindow.Slot(0, 9), w.locate(10))
        assertNull(w.locate(11))
        assertNull(w.locate(-1))
    }

    @Test
    fun appendTwoChapters_secondStartsAfterFirst() {
        val w = ChapterWindow()
        w.append(seg(0, 10))
        w.append(seg(1, 5))
        // 11 + (1 + 5) = 17
        assertEquals(17, w.totalSlots())
        assertEquals(11, w.startOf(1))
        assertEquals(ChapterWindow.Slot(1, ChapterWindow.HEADER), w.locate(11))
        assertEquals(ChapterWindow.Slot(1, 0), w.locate(12))
        assertEquals(ChapterWindow.Slot(1, 4), w.locate(16))
        assertNull(w.locate(17))
    }

    @Test
    fun slotOf_isInverseOfLocate_forEveryPage() {
        val w = ChapterWindow()
        w.append(seg(0, 10))
        w.append(seg(1, 5))
        w.append(seg(2, 1))
        for (slot in 0 until w.totalSlots()) {
            val s = w.locate(slot)!!
            assertEquals(
                "槽位 $slot 反解成 ${s.chIndex}/${s.pageIndex} 后再正算不一致",
                slot, w.slotOf(s.chIndex, s.pageIndex)
            )
        }
    }

    @Test
    fun prepend_shiftsAllOldSlotsAndReportsInsertedCount() {
        val w = ChapterWindow()
        w.append(seg(1, 5))
        val inserted = w.prepend(seg(0, 10))
        // 前插一章 10 页 = 1 + 10 个槽位
        assertEquals(11, inserted)
        assertEquals(11 + 6, w.totalSlots())
        // 旧的第 1 章整体后移 11
        assertEquals(11, w.startOf(1))
        assertEquals(ChapterWindow.Slot(0, 0), w.locate(1))
        assertEquals(ChapterWindow.Slot(1, 0), w.locate(12))
        assertEquals(0, w.minCh())
        assertEquals(1, w.maxCh())
    }

    @Test
    fun zeroPageChapter_occupiesHeaderSlotOnly() {
        val w = ChapterWindow()
        w.append(seg(0, 0))
        w.append(seg(1, 3))
        // 第 0 章只有分隔条（占 1 个槽位）
        assertEquals(1, w.startOf(1))
        assertEquals(ChapterWindow.Slot(0, ChapterWindow.HEADER), w.locate(0))
        // 第 1 章的槽位 1 是它自己的分隔条，页 0 在槽位 2
        assertEquals(ChapterWindow.Slot(1, ChapterWindow.HEADER), w.locate(1))
        assertEquals(ChapterWindow.Slot(1, 0), w.locate(2))
        // 1（零页章分隔条） + 1 + 3
        assertEquals(5, w.totalSlots())
        // 零页章的页号一律越界
        assertEquals(-1, w.slotOf(0, 0))
    }

    @Test
    fun slotOf_unknownChapterOrBadPage_isMinusOne() {
        val w = ChapterWindow()
        w.append(seg(0, 3))
        assertEquals(-1, w.slotOf(7, 0))
        assertEquals(-1, w.slotOf(0, -5))
        assertEquals(-1, w.slotOf(0, 3))
        // HEADER 哨兵即使传负数也应解析成分隔条，而不是页
        assertEquals(0, w.slotOf(0, ChapterWindow.HEADER))
    }

    @Test
    fun appendOutOfOrder_throws() {
        val w = ChapterWindow()
        w.append(seg(2, 3))
        try {
            w.append(seg(1, 3))
            fail("往末尾追加更小的章索引必须抛异常（否则槽位会乱）")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("append"))
        }
        try {
            w.append(seg(2, 4))
            fail("重复追加同一章必须抛异常")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("append"))
        }
    }

    @Test
    fun prependOutOfOrder_throws() {
        val w = ChapterWindow()
        w.prepend(seg(1, 3))
        try {
            w.prepend(seg(2, 3))
            fail("往开头插更大的章索引必须抛异常")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("prepend"))
        }
    }

    @Test
    fun neighborLookup_onlyWithinWindow() {
        val w = ChapterWindow()
        w.append(seg(3, 2))
        w.append(seg(4, 2))
        assertNull(w.nextCh(4))
        assertEquals(4, w.nextCh(3))
        assertNull(w.prevCh(3))
        assertEquals(3, w.prevCh(4))
        // 不在窗口内
        assertNull(w.nextCh(9))
        assertNull(w.prevCh(9))
        assertFalse(w.contains(9))
        assertTrue(w.contains(3))
    }

    @Test
    fun pagesAndKeyAreReadable() {
        val w = ChapterWindow()
        w.append(seg(0, 7, key = "abc.cbz"))
        assertEquals(7, w.pagesOf(0))
        assertEquals("abc.cbz", w.keyOf(0))
        assertNull(w.keyOf(1))
    }
}
