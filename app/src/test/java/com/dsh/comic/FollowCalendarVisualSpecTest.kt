package com.dsh.comic

import java.util.Calendar as JavaCalendar
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [FollowCalendarVisualSpec] 纯 JVM 单测（R132，零 Android / 零 Robolectric，固定时区与时间戳）。 */
class FollowCalendarVisualSpecTest {

    private val shanghai: TimeZone = TimeZone.getTimeZone("Asia/Shanghai")

    private fun at(tz: TimeZone, y: Int, m: Int, d: Int, h: Int, min: Int): Long =
        JavaCalendar.getInstance(tz).apply {
            clear()
            set(y, m - 1, d, h, min, 0)
        }.timeInMillis

    private fun entry(key: String, title: String, expectedAt: Long, intervalMs: Long = UpdateCalendar.DAY_MS) =
        UpdateCalendar.Entry(key, title, expectedAt, intervalMs)

    @Test
    fun relativeDayLabelsAndHighlightFlagsForNearThreeDays() {
        val now = at(shanghai, 2027, 1, 2, 15, 30)
        val days = listOf(0, 1, 2, 3, 6).map { offset ->
            val start = UpdateCalendar.dayStart(now, shanghai) + offset * UpdateCalendar.DAY_MS
            UpdateCalendar.Day(start, listOf(entry("k$offset", "书$offset", start + 20 * 3_600_000)))
        }
        val content = FollowCalendarVisualSpec.build(UpdateCalendar.Calendar(days, emptyList(), 0), now, shanghai)
        assertEquals(listOf("今天", "明天", "后天", "1月5日", "1月8日"), content.daySections.map { it.dayLabel })
        assertEquals(listOf(true, true, true, false, false), content.daySections.map { it.isNearThreeDays })
        assertEquals(listOf(true, true, false, false, false), content.daySections.map { it.highlightPill })
        assertTrue(content.daySections.all { it.countLabel == "1 部" && it.rows.size == 1 })
        assertEquals("20:00", content.daySections[0].rows[0].timeLabel)
        assertFalse(content.isEmptyState)
        assertNull(content.empty)
        assertNull(content.overdue)
        assertNull(content.footer.unpredictedLabel)
    }

    @Test
    fun midnightCrossingSeparatesTodayAndTomorrow() {
        val justBeforeMidnight = at(shanghai, 2027, 1, 2, 23, 59) + 59_999L
        val afterMidnight = at(shanghai, 2027, 1, 3, 0, 0)
        val expected = at(shanghai, 2027, 1, 3, 0, 5)
        val day = listOf(UpdateCalendar.Day(UpdateCalendar.dayStart(expected, shanghai), listOf(entry("a", "跨天书", expected))))

        val before = FollowCalendarVisualSpec.build(UpdateCalendar.Calendar(day, emptyList(), 0), justBeforeMidnight, shanghai)
        assertEquals("明天", before.daySections[0].dayLabel)
        assertEquals("00:05", before.daySections[0].rows[0].timeLabel)

        val after = FollowCalendarVisualSpec.build(UpdateCalendar.Calendar(day, emptyList(), 0), afterMidnight, shanghai)
        assertEquals("今天", after.daySections[0].dayLabel)
        assertEquals(0, FollowCalendarVisualSpec.dayOffset(UpdateCalendar.dayStart(expected, shanghai), afterMidnight, shanghai))
    }

    @Test
    fun timezoneInjectionChangesDayLabelAndTimeFormatDeterministically() {
        val now = at(shanghai, 2027, 1, 2, 16, 0) // UTC 2027-01-02 08:00
        // 上海时间 1月3日 00:30 = UTC 1月2日 16:30
        val expected = at(shanghai, 2027, 1, 3, 0, 30)
        val day = listOf(UpdateCalendar.Day(UpdateCalendar.dayStart(expected, shanghai), listOf(entry("tz", "时区书", expected))))
        val cal = UpdateCalendar.Calendar(day, emptyList(), 0)

        val cn = FollowCalendarVisualSpec.build(cal, now, shanghai)
        assertEquals("明天", cn.daySections[0].dayLabel)
        assertEquals("00:30", cn.daySections[0].rows[0].timeLabel)

        val utc = FollowCalendarVisualSpec.build(cal, now, TimeZone.getTimeZone("UTC"))
        // day.startMs 仍是上海 1月3日 0 点，但 dayLabel 按传入时区判相对日；expectedAt 的 HH:mm 明确按 UTC 格式化
        assertEquals("16:30", utc.daySections[0].rows[0].timeLabel)
        assertEquals("今天", utc.daySections[0].dayLabel)
        assertEquals(cn, FollowCalendarVisualSpec.build(cal, now, shanghai))
    }

    @Test
    fun daylightSavingTransitionUsesCalendarDayOffset() {
        val ny = TimeZone.getTimeZone("America/New_York")
        // 2027-03-14 为美国夏令时开始日（当天只有 23 小时）
        val now = at(ny, 2027, 3, 14, 10, 0)
        val tomorrowStart = UpdateCalendar.dayStart(at(ny, 2027, 3, 15, 12, 0), ny)
        val afterTomorrowStart = UpdateCalendar.dayStart(at(ny, 2027, 3, 16, 12, 0), ny)
        assertEquals(1, FollowCalendarVisualSpec.dayOffset(tomorrowStart, now, ny))
        assertEquals(2, FollowCalendarVisualSpec.dayOffset(afterTomorrowStart, now, ny))
        assertEquals("明天", FollowCalendarVisualSpec.dayLabel(1, tomorrowStart, ny))
    }

    @Test
    fun headerSummaryPlannedCountAndOverdueBadge() {
        val now = at(shanghai, 2027, 1, 2, 9, 0)
        val d1 = UpdateCalendar.dayStart(now, shanghai)
        val days = listOf(
            UpdateCalendar.Day(d1, listOf(entry("a", "甲", d1 + 3600_000), entry("b", "乙", d1 + 7200_000))),
            UpdateCalendar.Day(d1 + UpdateCalendar.DAY_MS, listOf(entry("c", "丙", d1 + UpdateCalendar.DAY_MS))),
        )
        val withoutOverdue = FollowCalendarVisualSpec.build(UpdateCalendar.Calendar(days, emptyList(), 2), now, shanghai)
        assertEquals("未来 7 天预计更新 3 部", withoutOverdue.header.title)
        assertNull(withoutOverdue.header.overdueBadge)
        assertFalse(withoutOverdue.header.hasOverdueBadge)
        assertEquals(listOf("2 部", "1 部"), withoutOverdue.daySections.map { it.countLabel })

        val overdue = (1..4).map { entry("o$it", "逾期$it", now - it * UpdateCalendar.DAY_MS) }
        val withOverdue = FollowCalendarVisualSpec.build(UpdateCalendar.Calendar(days, overdue, 0), now, shanghai)
        assertEquals("逾期 4 部", withOverdue.header.overdueBadge)
        assertTrue(withOverdue.header.hasOverdueBadge)
        assertEquals("4 部", withOverdue.overdue?.countLabel)
    }

    @Test
    fun overdueTruncatesAtFiveAndFormatsRemainingLabel() {
        val now = at(shanghai, 2027, 1, 2, 12, 0)
        val eight = (1..8).map { entry("k$it", "逾期书$it", now - it * UpdateCalendar.DAY_MS, 2 * UpdateCalendar.DAY_MS) }
        val over = FollowCalendarVisualSpec.build(UpdateCalendar.Calendar(emptyList(), eight, 0), now, shanghai).overdue
        assertNotNull(over)
        assertEquals(5, over!!.rows.size)
        assertEquals(listOf("k1", "k2", "k3", "k4", "k5"), over.rows.map { it.key })
        assertEquals(3, over.remainingCount)
        assertEquals("…还有 3 部", over.moreLabel)
        assertEquals(FollowCalendarVisualSpec.OVERDUE_TITLE, over.title)

        val exactlyFive = FollowCalendarVisualSpec.build(
            UpdateCalendar.Calendar(emptyList(), eight.take(5), 0), now, shanghai,
        ).overdue!!
        assertEquals(5, exactlyFive.rows.size)
        assertEquals(0, exactlyFive.remainingCount)
        assertNull(exactlyFive.moreLabel)
    }

    @Test
    fun overdueRowShowsDateTimeAndRhythmAndDayRowShowsHourMinute() {
        val now = at(shanghai, 2027, 1, 2, 12, 0)
        val overdueAt = at(shanghai, 2026, 12, 30, 8, 15)
        val futureAt = at(shanghai, 2027, 1, 3, 19, 5)
        val cal = UpdateCalendar.Calendar(
            days = listOf(UpdateCalendar.Day(UpdateCalendar.dayStart(futureAt, shanghai), listOf(entry("f", "未来书", futureAt, 3 * UpdateCalendar.DAY_MS)))),
            overdue = listOf(entry("o", "逾期书", overdueAt, 36L * 60 * 60 * 1000)),
            unpredicted = 0,
        )
        val content = FollowCalendarVisualSpec.build(cal, now, shanghai)
        assertEquals("19:05", content.daySections[0].rows[0].timeLabel)
        assertEquals("约 3 天更一次", content.daySections[0].rows[0].rhythmLabel)
        val oRow = content.overdue!!.rows[0]
        assertEquals("12月30日 08:15", oRow.timeLabel)
        assertEquals("约 2 天更一次", oRow.rhythmLabel)
    }

    @Test
    fun trulyEmptyStateRendersEmptyCardModelAndNoFooterUnpredicted() {
        val now = at(shanghai, 2027, 1, 2, 12, 0)
        val content = FollowCalendarVisualSpec.build(UpdateCalendar.Calendar(emptyList(), emptyList(), 0), now, shanghai)
        assertTrue(content.isEmptyState)
        assertNotNull(content.empty)
        assertEquals("还没有追更排期", content.empty!!.title)
        assertTrue(content.empty.guide.contains("在线漫画"))
        assertTrue(content.empty.guide.contains("更新节奏"))
        assertTrue(content.daySections.isEmpty())
        assertNull(content.overdue)
        assertNull(content.footer.unpredictedLabel)
        assertEquals("未来 7 天预计更新 0 部", content.header.title)
        assertEquals(FollowCalendarVisualSpec.DISCLAIMER, content.footer.disclaimer)
    }

    @Test
    fun onlyUnpredictedIsNotEmptyStateAndShowsFooterHint() {
        val now = at(shanghai, 2027, 1, 2, 12, 0)
        val content = FollowCalendarVisualSpec.build(UpdateCalendar.Calendar(emptyList(), emptyList(), 7), now, shanghai)
        assertFalse(content.isEmptyState)
        assertNull(content.empty)
        assertTrue(content.daySections.isEmpty())
        assertNull(content.overdue)
        assertEquals("另有 7 部更新记录不足，暂无法预测（仍按时照常检查）", content.footer.unpredictedLabel)
        assertEquals("未来 7 天预计更新 0 部", content.header.title)
    }

    @Test
    fun titleCleaningUsesLibraryA11yDisplayTitleAndRhythmNeverBlank() {
        val now = at(shanghai, 2027, 1, 2, 12, 0)
        val items = listOf(
            entry("1", "  航海王  ", now + 3600_000, 12L * 60 * 60 * 1000),
            entry("2", "", now + 7200_000, 60L * 60 * 1000),
            entry("3", "   ", now + 9000_000, UpdateCalendar.DAY_MS),
        )
        val rows = FollowCalendarVisualSpec.build(
            UpdateCalendar.Calendar(listOf(UpdateCalendar.Day(UpdateCalendar.dayStart(now, shanghai), items)), emptyList(), 0),
            now,
            shanghai,
        ).daySections[0].rows
        assertEquals(listOf("航海王", "未命名", "未命名"), rows.map { it.title })
        assertTrue(rows.none { it.title.contains('《') || it.title.contains('　') })
        assertTrue(rows.all { it.rhythmLabel.isNotBlank() && it.rhythmLabel.startsWith("约 ") })
        assertEquals("约 1 小时更一次", rows[1].rhythmLabel)
    }

    @Test
    fun sizeTokensAndOverdueBoundaryConstantsAreValid() {
        assertEquals(5, FollowCalendarVisualSpec.OVERDUE_MAX_ITEMS)
        assertTrue(FollowCalendarVisualSpec.CARD_GAP_DP in 4..24)
        assertTrue(FollowCalendarVisualSpec.CARD_PAD_DP in 8..24)
        assertTrue(FollowCalendarVisualSpec.PILL_RADIUS_DP >= 100)
        assertFalse(FollowCalendarVisualSpec.OVERDUE_SUBTITLE.isBlank())
        assertTrue(FollowCalendarVisualSpec.DISCLAIMER.contains("估算"))
    }
}
