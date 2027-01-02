package com.dsh.comic

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 追更日历「未来 7 天」弹窗卡片化视觉规格（R132 / v0.14.95）。
 *
 * 零 Android import（仅复用纯 JDK 的 [SimpleDateFormat] / [TimeZone] 与纯逻辑 [LibraryA11y]、[UpdateCalendar]），
 * 把 [UpdateCalendar.Calendar] 映射为弹窗可直接渲染的 UI 模型，供纯 JVM 单测 [FollowCalendarVisualSpecTest] 验证：
 * - 顶部摘要文案与逾期胶囊徽标；
 * - 按天分组的「今天/明天/后天/M月d日」标签、近三日/今明胶囊高亮与条数；
 * - 书籍行标题清洗（[LibraryA11y.displayTitle]）、预计时间与节奏标签；
 * - 逾期分组最多 [OVERDUE_MAX_ITEMS] 条截断与「…还有 N 部」剩余文案；
 * - 记录不足提示、底部估算说明与真空态判定。
 */
object FollowCalendarVisualSpec {

    const val CARD_GAP_DP: Int = 10
    const val CARD_PAD_DP: Int = 12
    const val PILL_RADIUS_DP: Int = 100
    const val OVERDUE_MAX_ITEMS: Int = 5

    const val OVERDUE_TITLE: String = "已过预计时间（还没见到新章）"
    const val OVERDUE_SUBTITLE: String = "以下书籍已过预计更新时间，尚未见到新章"
    const val DISCLAIMER: String = "预测只是估算：节奏突变或多章连更都会让实际时间偏移。"
    const val EMPTY_TITLE: String = "还没有追更排期"
    const val EMPTY_GUIDE: String = "去「在线漫画」里下载或打开任意一章，就会自动登记并开始学习这本书的更新节奏。"

    data class HeaderSummary(
        val title: String,
        val overdueBadge: String?,
    ) {
        val hasOverdueBadge: Boolean get() = overdueBadge != null
    }

    data class EntryRow(
        val key: String,
        val title: String,
        val timeLabel: String,
        val rhythmLabel: String,
    )

    data class DaySection(
        val startMs: Long,
        val dayLabel: String,
        val countLabel: String,
        val isNearThreeDays: Boolean,
        val highlightPill: Boolean,
        val rows: List<EntryRow>,
    )

    data class OverdueSection(
        val title: String = OVERDUE_TITLE,
        val subtitle: String = OVERDUE_SUBTITLE,
        val countLabel: String,
        val rows: List<EntryRow>,
        val remainingCount: Int,
        val moreLabel: String?,
    )

    data class FooterHints(
        val unpredictedLabel: String?,
        val disclaimer: String = DISCLAIMER,
    )

    data class EmptyState(
        val title: String = EMPTY_TITLE,
        val guide: String = EMPTY_GUIDE,
    )

    data class Content(
        val isEmptyState: Boolean,
        val header: HeaderSummary,
        val daySections: List<DaySection>,
        val overdue: OverdueSection?,
        val footer: FooterHints,
        val empty: EmptyState?,
    )

    /** 相对今天 0 点的自然日偏移（按 [tz] 切天）；夏令时相邻日 23/25 小时四舍五入到最近整天。 */
    fun dayOffset(startMs: Long, now: Long, tz: TimeZone): Int {
        val todayStart = UpdateCalendar.dayStart(now, tz)
        val targetStart = UpdateCalendar.dayStart(startMs, tz)
        val diffMs = targetStart - todayStart
        return Math.round(diffMs.toDouble() / UpdateCalendar.DAY_MS.toDouble()).toInt()
    }

    /** 相对日标签：0=今天、1=明天、2=后天，其余按 [tz] 输出 M月d日。 */
    fun dayLabel(offsetDays: Int, startMs: Long, tz: TimeZone): String = when (offsetDays) {
        0 -> "今天"
        1 -> "明天"
        2 -> "后天"
        else -> formatDate(startMs, tz, "M月d日")
    }

    fun entryRow(e: UpdateCalendar.Entry, timeLabel: String): EntryRow = EntryRow(
        key = e.key,
        title = LibraryA11y.displayTitle(e.title),
        timeLabel = timeLabel,
        rhythmLabel = UpdateCalendar.rhythmLabel(e.intervalMs),
    )

    /** 把 [UpdateCalendar.Calendar] 组装为 UI 渲染模型；[now] 与 [tz] 可注入保证测试确定性。 */
    fun build(
        cal: UpdateCalendar.Calendar,
        now: Long,
        tz: TimeZone = TimeZone.getDefault(),
    ): Content {
        val emptyState = cal.isEmpty && cal.unpredicted == 0
        val header = HeaderSummary(
            title = "未来 7 天预计更新 ${cal.plannedCount} 部",
            overdueBadge = if (cal.overdue.isNotEmpty()) "逾期 ${cal.overdue.size} 部" else null,
        )
        val daySections = cal.days.map { day ->
            val offset = dayOffset(day.startMs, now, tz)
            DaySection(
                startMs = day.startMs,
                dayLabel = dayLabel(offset, day.startMs, tz),
                countLabel = "${day.items.size} 部",
                isNearThreeDays = offset in 0..2,
                highlightPill = offset in 0..1,
                rows = day.items.map { e ->
                    entryRow(e, formatDate(e.expectedAt, tz, "HH:mm"))
                },
            )
        }
        val overdueSection = if (cal.overdue.isEmpty()) {
            null
        } else {
            val remaining = (cal.overdue.size - OVERDUE_MAX_ITEMS).coerceAtLeast(0)
            OverdueSection(
                countLabel = "${cal.overdue.size} 部",
                rows = cal.overdue.take(OVERDUE_MAX_ITEMS).map { e ->
                    entryRow(e, formatDate(e.expectedAt, tz, "M月d日 HH:mm"))
                },
                remainingCount = remaining,
                moreLabel = if (remaining > 0) "…还有 $remaining 部" else null,
            )
        }
        val footer = FooterHints(
            unpredictedLabel = if (cal.unpredicted > 0) {
                "另有 ${cal.unpredicted} 部更新记录不足，暂无法预测（仍按时照常检查）"
            } else {
                null
            },
        )
        return Content(
            isEmptyState = emptyState,
            header = header,
            daySections = daySections,
            overdue = overdueSection,
            footer = footer,
            empty = if (emptyState) EmptyState() else null,
        )
    }

    private fun formatDate(ms: Long, tz: TimeZone, pattern: String): String =
        SimpleDateFormat(pattern, Locale.CHINA).apply { timeZone = tz }.format(Date(ms))
}
