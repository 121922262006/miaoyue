package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PageBookmarksTest {

    @Test
    fun encode_filtersNegativeDeduplicatesAndSorts() {
        assertEquals("0,2,10", PageBookmarks.encode(listOf(10, 2, -1, 2, 0)))
        assertEquals("", PageBookmarks.encode(listOf(-1, -2)))
    }

    @Test
    fun decode_toleratesBadTokensAndDuplicates() {
        assertEquals(listOf(0, 2, 10), PageBookmarks.decode("10,2,bad,-1,2,,0"))
        assertEquals(emptyList<Int>(), PageBookmarks.decode(null))
        assertEquals(emptyList<Int>(), PageBookmarks.decode(""))
    }

    @Test
    fun encodeDecode_roundTrip() {
        val pages = listOf(0, 3, 25, 99)
        assertEquals(pages, PageBookmarks.decode(PageBookmarks.encode(pages)))
    }

    @Test
    fun pageIndexIsZeroBased() {
        // 页 0 是封面第一页；UI 负责显示 +1
        assertTrue(PageBookmarks.decode(PageBookmarks.encode(listOf(0))).contains(0))
    }
}
