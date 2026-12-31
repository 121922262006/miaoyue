package com.dsh.comic.novel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** R63 / D-07：小说阅读字数区间去重纯逻辑单测。 */
class NovelReadingStatTest {

    private fun seg(ch: Int, s: Int, e: Int) = NovelReadingStat.Segment(ch, s, e)

    @Test
    fun add_newSegmentCountsFullLength() {
        val r = NovelReadingStat.add(emptyList(), seg(0, 0, 120))
        assertEquals(120, r.added)
        assertEquals(listOf(seg(0, 0, 120)), r.ranges)
    }

    @Test
    fun add_sameSegmentSameDayAddsZero() {
        val first = NovelReadingStat.add(emptyList(), seg(0, 0, 120))
        val again = NovelReadingStat.add(first.ranges, seg(0, 0, 120))
        assertEquals("同段当天反复读不翻倍", 0, again.added)
        assertEquals(first.ranges, again.ranges)
    }

    @Test
    fun add_partialOverlapCountsOnlyUnseenPart() {
        val first = NovelReadingStat.add(emptyList(), seg(0, 100, 200))
        val r = NovelReadingStat.add(first.ranges, seg(0, 150, 260))
        assertEquals(60, r.added)
        assertEquals(listOf(seg(0, 100, 260)), r.ranges)
    }

    @Test
    fun add_containedSegmentAddsZeroAndKeepsOuter() {
        val first = NovelReadingStat.add(emptyList(), seg(0, 100, 300))
        val r = NovelReadingStat.add(first.ranges, seg(0, 150, 200))
        assertEquals(0, r.added)
        assertEquals(listOf(seg(0, 100, 300)), r.ranges)
    }

    @Test
    fun add_adjacentSegmentsMergeWithoutExtraCount() {
        val a = NovelReadingStat.add(emptyList(), seg(0, 0, 50))
        val b = NovelReadingStat.add(a.ranges, seg(0, 50, 100))
        assertEquals(50, b.added)
        assertEquals(listOf(seg(0, 0, 100)), b.ranges)
    }

    @Test
    fun add_sameOffsetsDifferentChapterAreIndependent() {
        val a = NovelReadingStat.add(emptyList(), seg(0, 0, 100))
        val b = NovelReadingStat.add(a.ranges, seg(1, 0, 100))
        assertEquals(100, b.added)
        assertEquals(listOf(seg(0, 0, 100), seg(1, 0, 100)), b.ranges)
    }

    @Test
    fun add_invalidSegmentIsNoop() {
        val base = listOf(seg(0, 10, 20))
        assertEquals(0, NovelReadingStat.add(base, seg(-1, 0, 10)).added)
        assertEquals(0, NovelReadingStat.add(base, seg(0, 30, 30)).added)
        assertEquals(0, NovelReadingStat.add(base, seg(0, 40, 30)).added)
        assertEquals(base, NovelReadingStat.add(base, seg(0, 30, 30)).ranges)
    }

    @Test
    fun encodeDecode_roundTripAndNormalized() {
        val list = listOf(seg(2, 10, 30), seg(0, 5, 15), seg(0, 0, 10))
        val enc = NovelReadingStat.encode(list)
        assertEquals("0:0-15;2:10-30", enc)
        assertEquals(listOf(seg(0, 0, 15), seg(2, 10, 30)), NovelReadingStat.decode(enc))
        assertEquals("", NovelReadingStat.encode(emptyList()))
        assertTrue(NovelReadingStat.decode("").isEmpty())
        assertTrue(NovelReadingStat.decode(null).isEmpty())
    }

    @Test
    fun decode_skipsDirtyEntriesWithoutThrowing() {
        val raw = "bad;0:10-20;1:x-5;2:5;3:9-3;-1:0-5;4:0-0;5:1-2:junk; 6:7-9 "
        val out = NovelReadingStat.decode(raw)
        assertEquals(listOf(seg(0, 10, 20), seg(6, 7, 9)), out)
    }

    @Test
    fun totalChars_mergesOverlappingRanges() {
        val list = listOf(seg(0, 0, 100), seg(0, 50, 120), seg(1, 0, 30))
        assertEquals(150, NovelReadingStat.totalChars(list))
    }
}
