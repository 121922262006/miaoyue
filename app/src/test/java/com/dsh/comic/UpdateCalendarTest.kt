package com.dsh.comic

import java.util.Calendar
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 追更日历（P0-5 缺项）的纯逻辑测试。
 *
 * 全部用固定时区 GMT+08:00 + 固定日期 2026-10-17 12:00 构造数据，
 * 钉住四件事：按天分组、逾期单独成桶、窗口边界左闭右开、记录不足只计数。
 */
class UpdateCalendarTest {

    private val tz = TimeZone.getTimeZone("GMT+08:00")

    /** 2026-10-17 12:00（+08:00） */
    private val now = at(2026, 10, 17, 12)

    private fun at(y: Int, mo: Int, d: Int, h: Int, m: Int = 0): Long =
        Calendar.getInstance(tz).apply {
            clear()
            set(y, mo - 1, d, h, m, 0)
        }.timeInMillis

    /** 用"上次更新 + 固定节奏"构造一本可预测的书：expected 由 log 末项 + 中位间隔算出。 */
    private fun book(title: String, expectedAt: Long, intervalMs: Long = UpdateCalendar.DAY_MS): OnlineBooks.Item {
        val last = expectedAt - intervalMs
        return OnlineBooks.Item(
            key = "src|$title",
            sourceId = "src",
            bookUrl = "u/$title",
            title = title,
            updateLog = listOf(last - intervalMs, last),
        )
    }

    private fun dayStart(ms: Long): Long = UpdateCalendar.dayStart(ms, tz)

    @Test
    fun dayStart_isLocalMidnight() {
        assertEquals(at(2026, 10, 17, 0), dayStart(now))
        assertEquals("午夜前 1ms 属于前一天", at(2026, 10, 16, 0), dayStart(at(2026, 10, 17, 0) - 1))
        assertEquals("午夜整属于当天", at(2026, 10, 17, 0), dayStart(at(2026, 10, 17, 0)))
    }

    @Test
    fun groupsByExpectedDay_andSortsWithinDay() {
        val a = book("今天下午更", expectedAt = at(2026, 10, 17, 15))
        val b = book("今天早上更", expectedAt = at(2026, 10, 17, 9))   // 09:00 < now? 已过 → 逾期
        val c = book("明天更", expectedAt = at(2026, 10, 18, 9))
        val d = book("后天更", expectedAt = at(2026, 10, 19, 10))

        val cal = UpdateCalendar.build(listOf(a, b, c, d), now, tz = tz)

        assertEquals("逾期（今天 9 点已过预测）单独成桶", listOf("今天早上更"), cal.overdue.map { it.title })
        assertEquals(
            listOf(at(2026, 10, 17, 0), at(2026, 10, 18, 0), at(2026, 10, 19, 0)),
            cal.days.map { it.startMs },
        )
        assertEquals(listOf("今天下午更"), cal.days[0].items.map { it.title })
        assertEquals(listOf("明天更"), cal.days[1].items.map { it.title })
        assertEquals(listOf("后天更"), cal.days[2].items.map { it.title })
        assertEquals(0, cal.unpredicted)
    }

    @Test
    fun daysOnlyContainNonEmptyDays() {
        val a = book("今天", expectedAt = at(2026, 10, 17, 20))
        val b = book("第三天", expectedAt = at(2026, 10, 19, 20))

        val cal = UpdateCalendar.build(listOf(a, b), now, tz = tz)
        assertEquals("空的天不出现（明天没书就不占位）", 2, cal.days.size)
        assertEquals(at(2026, 10, 19, 0), cal.days[1].startMs)
    }

    @Test
    fun windowBoundary_isHalfOpen() {
        // 窗口 = 10-17 00:00 起 7 天 = [10-17 00:00, 10-24 00:00)
        val lastSecond = book("窗口内最后一小时", expectedAt = at(2026, 10, 23, 23))
        val outside = book("窗口之外", expectedAt = at(2026, 10, 24, 0))   // 恰好 = windowEnd

        val cal = UpdateCalendar.build(listOf(lastSecond, outside), now, days = 7, tz = tz)
        assertEquals("左闭右开：windowEnd 整点不算", 1, cal.plannedCount)
        assertEquals("窗口之外既不加日历也不算逾期", 0, cal.overdue.size)
        assertEquals(listOf("窗口内最后一小时"), cal.days.last().items.map { it.title })
    }

    @Test
    fun overdueSortedNewestFirst() {
        val older = book("更早逾期", expectedAt = at(2026, 10, 15, 8))
        val newer = book("最近逾期", expectedAt = at(2026, 10, 17, 6))

        val cal = UpdateCalendar.build(listOf(older, newer), now, tz = tz)
        assertEquals(listOf("最近逾期", "更早逾期"), cal.overdue.map { it.title })
        assertTrue("逾期不占未来格子", cal.days.isEmpty())
    }

    @Test
    fun insufficientLogOnlyCounted() {
        val once = OnlineBooks.Item("s|1", "s", "u1", "只查过一次", updateLog = listOf(at(2026, 10, 16, 10)))
        val none = OnlineBooks.Item("s|2", "s", "u2", "没有记录")

        val cal = UpdateCalendar.build(listOf(once, none), now, tz = tz)
        assertEquals("记录不足只计数，不瞎排", 2, cal.unpredicted)
        assertTrue(cal.isEmpty)
        assertEquals(0, cal.plannedCount)
    }

    @Test
    fun daysParameterShrinksWindow() {
        val tomorrow = book("明天", expectedAt = at(2026, 10, 18, 9))
        val cal = UpdateCalendar.build(listOf(tomorrow), now, days = 1, tz = tz)
        assertEquals("只算今天", 0, cal.plannedCount)
        assertTrue(cal.days.isEmpty())
    }

    @Test
    fun rhythmLabelSpeaksHuman() {
        assertEquals("约 12 小时更一次", UpdateCalendar.rhythmLabel(12L * 60 * 60 * 1000))
        assertEquals("约 2 天更一次", UpdateCalendar.rhythmLabel(36L * 60 * 60 * 1000))
        assertEquals("约 3 天更一次", UpdateCalendar.rhythmLabel(3 * UpdateCalendar.DAY_MS))
    }
}
