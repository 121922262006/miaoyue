package com.dsh.comic

import java.util.Calendar as JavaCalendar
import java.util.TimeZone

/**
 * 追更日历（调研 P0-5 的缺项「日历视图」，2026-10-17 补）。
 *
 * 现状：在线书更新已有 [UpdatePredictor] 的「下次预计」能力，但那是**一本书一行**的
 * 文字提示，回答不了用户真正的问题——「**接下来几天哪几本会更新**」。
 * 本对象把预测按天聚合，并单独分出「过了预计时间还没更」的（拖更提醒），
 * 设置页拿它画一个 7 天的小日历。
 *
 * 口径（和 [UpdatePredictor] 保持一致，别在这里另造一套）：
 * - 「预计时间」= 最近一次发现新章 + 节奏中位数（[UpdatePredictor.nextExpected]）；
 * - 记录不足（< 2 次更新）的书**不进日历**，只计数（[Calendar.unpredicted]）——
 *   它们仍按旧规则每次检查，只是没资格占预测位；
 * - 已过预计时间的进 [Calendar.overdue]，不占未来的格子：预测时间早于现在，
 *   放进「今天」会误导成"马上更"；
 * - 窗口 = 今天 0 点起 [days] 天（含今天、不含第 days 天 0 点），边界一律左闭右开。
 *
 * 为什么按本地时区切天：日历是给人看的，"今天/明天"必须和用户手机的日历一致。
 * 纯逻辑（[TimeZone] 是参数），可直接单测。
 */
object UpdateCalendar {

    /** 日历里的一项 */
    data class Entry(
        val key: String,
        val title: String,
        /** 预计更新时间（epoch ms） */
        val expectedAt: Long,
        /** 学到的节奏（中位数），展示"3 天更一次"用 */
        val intervalMs: Long,
    )

    /** 有内容的一天（空的天不出现在结果里，避免 UI 画一堆空行） */
    data class Day(val startMs: Long, val items: List<Entry>)

    data class Calendar(
        /** 未来窗口内有预计更新的日子，按时间升序；每天内的书按预计时间升序 */
        val days: List<Day>,
        /** 已过预计时间、还没发现新章的（按预计时间**从新到旧**——最近拖更的最值得看） */
        val overdue: List<Entry>,
        /** 更新记录不足、无法预测的书数 */
        val unpredicted: Int,
    ) {
        val plannedCount: Int get() = days.sumOf { it.items.size }
        val isEmpty: Boolean get() = days.isEmpty() && overdue.isEmpty()
    }

    /**
     * 把在线书登记册聚合成日历。
     *
     * @param days 未来窗口天数（含今天）；<= 0 视为 1（只算今天）
     */
    fun build(
        items: List<OnlineBooks.Item>,
        now: Long,
        days: Int = 7,
        tz: TimeZone = TimeZone.getDefault(),
    ): Calendar {
        val span = days.coerceAtLeast(1)
        val todayStart = dayStart(now, tz)
        val windowEnd = todayStart + span * DAY_MS

        val overdue = ArrayList<Entry>()
        val byDay = HashMap<Long, MutableList<Entry>>()
        var unpredicted = 0

        for (i in items) {
            val interval = UpdatePredictor.medianInterval(i.updateLog)
            val last = i.updateLog.maxOrNull()
            if (interval == null || last == null) {
                unpredicted++
                continue
            }
            val expected = last + interval
            val e = Entry(i.key, i.title, expected, interval)
            when {
                expected < now -> overdue.add(e)
                expected >= windowEnd -> Unit              // 一周以外：排不进日历，也不算拖更
                else -> byDay.getOrPut(dayStart(expected, tz)) { ArrayList() }.add(e)
            }
        }

        val dayList = byDay.entries
            .sortedBy { it.key }
            .map { (start, list) -> Day(start, list.sortedBy { it.expectedAt }) }
        overdue.sortByDescending { it.expectedAt }

        return Calendar(dayList, overdue, unpredicted)
    }

    /** [ms] 所在自然日的 0 点（按 [tz]）。公开给 UI 做"今天/明天"标签与单测对账。 */
    fun dayStart(ms: Long, tz: TimeZone = TimeZone.getDefault()): Long {
        // ⚠ 用别名 JavaCalendar：本对象里有一个同名嵌套类型 [Calendar]（日历结果），
        //   不别名的话这里解析到嵌套类型，全部成员都"不存在"。
        val cal = JavaCalendar.getInstance(tz)
        cal.timeInMillis = ms
        cal.set(JavaCalendar.HOUR_OF_DAY, 0)
        cal.set(JavaCalendar.MINUTE, 0)
        cal.set(JavaCalendar.SECOND, 0)
        cal.set(JavaCalendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    const val DAY_MS = 24L * 60 * 60 * 1000

    /** 节奏的人话（"3 天更一次"）；给日历条目当副标题。 */
    fun rhythmLabel(intervalMs: Long): String = when {
        intervalMs < 36L * 60 * 60 * 1000 -> "约 ${(intervalMs + 3_599_999) / 3_600_000} 小时更一次"
        else -> "约 ${(intervalMs + DAY_MS - 1) / DAY_MS} 天更一次"
    }
}
