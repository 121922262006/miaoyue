package com.dsh.comic

import java.util.Locale

/**
 * 阅读统计弹窗圆角卡片与 7 天条形比例纯视觉规格（R130 / v0.14.93）。
 *
 * 零 Android import（仅复用纯 JDK 的 [Fmt] 与 [Locale]），供纯 JVM 单测 [StatsDialogVisualSpecTest] 直接验证：
 * - 顶部 3 枚概览指标块文案与非负夹紧、漫画/小说分组行模型、全空分组判定与提示；
 * - 最近 7 天时长横向 bar 归一化比例（恒在 0..1f，全 0 / 空列表不除零）与右侧短文本。
 */
object StatsDialogVisualSpec {

    const val CARD_GAP_DP: Int = 10
    const val CARD_PAD_DP: Int = 12
    const val METRIC_TILE_RADIUS_DP: Int = 12
    const val BAR_TRACK_RADIUS_DP: Int = 3
    const val EMPTY_GROUP_ALPHA: Float = 0.55f

    const val EMPTY_COMIC_HINT: String = "暂无漫画阅读记录"
    const val EMPTY_NOVEL_HINT: String = "暂无小说阅读记录"
    const val RECENT_EMPTY_TEXT: String = "最近 7 天还没有阅读记录，开始阅读后会在这里生成每日趋势"

    data class OverviewMetric(val label: String, val value: String)

    data class GroupRow(val label: String, val value: String)

    data class DayStat(val label: String, val comicSec: Long, val novelSec: Long)

    data class DayBarItem(
        val label: String,
        val comicRatio: Float,
        val novelRatio: Float,
        val summary: String,
        val isEmpty: Boolean,
    )

    /** 千分位整数（页数用）：负数夹紧为 0，避免脏数据出现「-3」。 */
    fun formatPages(pages: Int): String =
        String.format(Locale.US, "%,d", pages.coerceAtLeast(0))

    /** 字数展示：沿用既有「过万折算 x.x 万字」口径，负数兜底为 0 字。 */
    fun formatChars(chars: Int): String {
        val n = chars.coerceAtLeast(0)
        return if (n >= 10000) String.format(Locale.US, "%.1f 万字", n / 10000.0) else "$n 字"
    }

    /** 紧凑时长（窄指标块与条形图右侧短文本用）：0/负 -> "0分"，<60s -> "N秒"，<1h -> "N分"，否则 "X小时Y分"。 */
    fun shortDuration(seconds: Long): String {
        val s = seconds.coerceAtLeast(0L)
        return when {
            s <= 0L -> "0分"
            s < 60L -> "${s}秒"
            s < 3600L -> "${s / 60L}分"
            else -> {
                val h = s / 3600L
                val m = (s % 3600L) / 60L
                if (m == 0L) "${h}小时" else "${h}小时${m}分"
            }
        }
    }

    /** 顶部概览卡固定 3 枚指标：今日时长 / 今日页数 / 累计页数，零数据时文案与结构同样完整。 */
    fun overviewMetrics(todaySec: Long, todayPages: Int, totalPages: Int): List<OverviewMetric> = listOf(
        OverviewMetric("今日时长", shortDuration(todaySec)),
        OverviewMetric("今日页数", formatPages(todayPages)),
        OverviewMetric("累计页数", formatPages(totalPages)),
    )

    /** 漫画分组「今天 / 近 7 天 / 累计」三行，行标签在左、值在右。 */
    fun comicGroupRows(
        todaySec: Long,
        todayPages: Int,
        weekSec: Long,
        weekPages: Int,
        totalSec: Long,
        totalPages: Int,
    ): List<GroupRow> = listOf(
        GroupRow("今天", "${Fmt.duration(todaySec)} · ${formatPages(todayPages)} 页"),
        GroupRow("近 7 天", "${Fmt.duration(weekSec)} · ${formatPages(weekPages)} 页"),
        GroupRow("累计", "${Fmt.duration(totalSec)} · ${formatPages(totalPages)} 页"),
    )

    /** 小说分组「今天 / 近 7 天 / 累计」三行（只读既有统计，不新增小说功能）。 */
    fun novelGroupRows(
        todaySec: Long,
        todayChars: Int,
        weekSec: Long,
        weekChars: Int,
        totalSec: Long,
        totalChars: Int,
    ): List<GroupRow> = listOf(
        GroupRow("今天", "${Fmt.duration(todaySec)} · ${formatChars(todayChars)}"),
        GroupRow("近 7 天", "${Fmt.duration(weekSec)} · ${formatChars(weekChars)}"),
        GroupRow("累计", "${Fmt.duration(totalSec)} · ${formatChars(totalChars)}"),
    )

    /** 分组所有指标均 <= 0 视为全空分组（收起明细行，只留一句淡化提示，减少全零噪音）。 */
    fun isGroupAllZero(vararg values: Long): Boolean = values.all { it <= 0L }

    fun emptyGroupHint(isNovel: Boolean): String = if (isNovel) EMPTY_NOVEL_HINT else EMPTY_COMIC_HINT

    /**
     * 单序列按最大值归一化到 0..1f：空列表返回空列表；全 0（或全负）时全部返回 0f，不除零、不产生 NaN。
     * 使用 Double 计算比例，避免 Long 极值转 Float 精度损失或除法溢出。
     */
    fun normalizeBars(values: List<Long>): List<Float> {
        if (values.isEmpty()) return emptyList()
        val maxValue = values.maxOrNull() ?: 0L
        if (maxValue <= 0L) return List(values.size) { 0f }
        return values.map { v ->
            (v.coerceAtLeast(0L).toDouble() / maxValue.toDouble()).toFloat().coerceIn(0f, 1f)
        }
    }

    /**
     * 7 天漫画/小说共用同一最大值尺度（同一弹窗里不同日期与类型之间可比长短）：
     * 两序列长度不一致时取较短长度配对；全 0 时两列比例全为 0f。
     */
    fun dayBarRatios(comicSeconds: List<Long>, novelSeconds: List<Long>): List<Pair<Float, Float>> {
        val size = minOf(comicSeconds.size, novelSeconds.size)
        if (size == 0) return emptyList()
        val maxValue = maxOf(
            (0 until size).maxOf { comicSeconds[it].coerceAtLeast(0L) },
            (0 until size).maxOf { novelSeconds[it].coerceAtLeast(0L) },
        )
        if (maxValue <= 0L) return List(size) { 0f to 0f }
        return List(size) { i ->
            val c = (comicSeconds[i].coerceAtLeast(0L).toDouble() / maxValue.toDouble()).toFloat().coerceIn(0f, 1f)
            val n = (novelSeconds[i].coerceAtLeast(0L).toDouble() / maxValue.toDouble()).toFloat().coerceIn(0f, 1f)
            c to n
        }
    }

    /** 相对今天的偏移天数 → 行标签：0=今天、1=昨天、>=2=N 天前；负偏移兜底为「今天」。 */
    fun dayLabel(offsetDays: Int): String = when (offsetDays) {
        0 -> "今天"
        1 -> "昨天"
        else -> if (offsetDays > 1) "$offsetDays 天前" else "今天"
    }

    /** 条形行右侧短文本：只显示有数据的一侧，全无记录显示「无记录」。 */
    fun daySummary(comicSec: Long, novelSec: Long): String {
        val c = comicSec.coerceAtLeast(0L)
        val n = novelSec.coerceAtLeast(0L)
        return when {
            c <= 0L && n <= 0L -> "无记录"
            c > 0L && n > 0L -> "漫 ${shortDuration(c)} · 小 ${shortDuration(n)}"
            c > 0L -> "漫 ${shortDuration(c)}"
            else -> "小说 ${shortDuration(n)}"
        }
    }

    fun hasAnyDayData(days: List<DayStat>): Boolean = days.any { it.comicSec > 0L || it.novelSec > 0L }

    /** 把 7 天输入组装成 UI 可直接渲染的 bar 行模型；空列表返回空列表。 */
    fun dayBarItems(days: List<DayStat>): List<DayBarItem> {
        if (days.isEmpty()) return emptyList()
        val ratios = dayBarRatios(days.map { it.comicSec }, days.map { it.novelSec })
        return days.mapIndexed { index, d ->
            val isEmpty = d.comicSec <= 0L && d.novelSec <= 0L
            DayBarItem(
                label = d.label,
                comicRatio = ratios[index].first,
                novelRatio = ratios[index].second,
                summary = daySummary(d.comicSec, d.novelSec),
                isEmpty = isEmpty,
            )
        }
    }
}
