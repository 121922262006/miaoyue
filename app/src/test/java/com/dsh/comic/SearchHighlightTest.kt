package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 搜索命中位置：多命中、大小写不敏感、边界。 */
class SearchHighlightTest {

    @Test
    fun findsAllNonOverlappingMatches() {
        // "火影忍者·火影"：第 2 个「火影」从下标 5 开始（火0 影1 忍2 者3 ·4 火5 影6）
        val r = SearchHighlight.ranges("火影忍者·火影", "火影")
        assertEquals(2, r.size)
        assertEquals(SearchHighlight.Range(0, 2), r[0])
        assertEquals(SearchHighlight.Range(5, 7), r[1])
    }

    @Test
    fun caseInsensitiveForLatin() {
        val r = SearchHighlight.ranges("Naruto naruto", "NARUTO")
        assertEquals(2, r.size)
        assertEquals(SearchHighlight.Range(0, 6), r[0])
        assertEquals(SearchHighlight.Range(7, 13), r[1])
    }

    @Test
    fun blankQueryOrTextGivesNothing() {
        assertTrue(SearchHighlight.ranges("火影", "").isEmpty())
        assertTrue(SearchHighlight.ranges("火影", "   ").isEmpty())
        assertTrue(SearchHighlight.ranges("", "火影").isEmpty())
    }

    @Test
    fun noMatchGivesNothing() {
        assertTrue(SearchHighlight.ranges("海贼王", "火影").isEmpty())
    }

    @Test
    fun matchAtStartAndEndCoverFullRange() {
        val r = SearchHighlight.ranges("abc", "abc")
        assertEquals(1, r.size)
        assertEquals(0, r[0].start)
        assertEquals(3, r[0].end)
    }

    /** R28：小写后长度会变长的字符（İ）不能再让高亮区间相对原文偏移。 */
    @Test
    fun lengthChangingLowercaseDoesNotShiftRanges() {
        val text = "İstanbul 火影"
        val r = SearchHighlight.ranges(text, "火影")
        assertEquals(1, r.size)
        assertEquals("高亮区间必须落在原文的命中子串上", "火影", text.substring(r[0].start, r[0].end))
    }
}
