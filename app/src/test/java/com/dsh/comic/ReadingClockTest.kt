package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 阅读时长结算：按真实经过时间记整秒，零头留下不丢。
 * 这是「读几秒就退出 → 统计里是 0」那个体感问题的回归钉。
 */
class ReadingClockTest {

    private val start = 1_000_000L

    @Test
    fun recordsWholeSeconds() {
        val r = ReadingClock.flush(pendingMs = 0L, sinceMs = start, nowMs = start + 42_000L)
        assertEquals("42 秒如实记上", 42, r.seconds)
        assertEquals("整秒时没有零头", 0L, r.pendingMs)
    }

    @Test
    fun shortSegmentStillCounts() {
        // 原来要够 10 秒才记，读 9 秒等于 0；现在 9 秒就是 9 秒
        val r = ReadingClock.flush(0L, start, start + 9_400L)
        assertEquals(9, r.seconds)
        assertEquals("400ms 零头留下", 400L, r.pendingMs)
    }

    @Test
    fun leftoverCarriesAcrossSegments() {
        // 第一段 400ms
        var r = ReadingClock.flush(0L, start, start + 400L)
        assertEquals(0, r.seconds)
        assertEquals(400L, r.pendingMs)
        // 第二段（切章/回前台）再 700ms → 400+700 = 1100ms = 1 秒 + 100ms
        r = ReadingClock.flush(r.pendingMs, start + 500_000L, start + 500_700L)
        assertEquals("跨段累加，零头不丢", 1, r.seconds)
        assertEquals(100L, r.pendingMs)
    }

    @Test
    fun notCountingRecordsNothingAndKeepsPending() {
        // sinceMs <= 0：已暂停，一秒都不该记；零头也不能被清掉
        val r = ReadingClock.flush(700L, 0L, start + 99_999L)
        assertEquals(0, r.seconds)
        assertEquals(700L, r.pendingMs)
    }

    @Test
    fun clockAnomalyRecordsZero() {
        // now < since（时钟重置）：本段按 0 算，绝不出负时长
        val r = ReadingClock.flush(0L, start, start - 5_000L)
        assertEquals(0, r.seconds)
        assertEquals(0L, r.pendingMs)
    }
}
