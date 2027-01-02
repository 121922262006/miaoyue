package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [StatsDialogVisualSpec] 纯 JVM 单测（R130，零 Android 依赖、零 Robolectric）。 */
class StatsDialogVisualSpecTest {

    @Test
    fun overviewMetricsLabelsAndZeroDataStayStable() {
        val zero = StatsDialogVisualSpec.overviewMetrics(0L, 0, 0)
        assertEquals(3, zero.size)
        assertEquals(listOf("今日时长", "今日页数", "累计页数"), zero.map { it.label })
        assertEquals(listOf("0分", "0", "0"), zero.map { it.value })
        val negative = StatsDialogVisualSpec.overviewMetrics(-50L, -3, -9)
        assertEquals(listOf("0分", "0", "0"), negative.map { it.value })
    }

    @Test
    fun shortDurationBoundariesAndLongMaxValue() {
        assertEquals("0分", StatsDialogVisualSpec.shortDuration(0L))
        assertEquals("0分", StatsDialogVisualSpec.shortDuration(-5L))
        assertEquals("59秒", StatsDialogVisualSpec.shortDuration(59L))
        assertEquals("1分", StatsDialogVisualSpec.shortDuration(60L))
        assertEquals("59分", StatsDialogVisualSpec.shortDuration(3599L))
        assertEquals("1小时", StatsDialogVisualSpec.shortDuration(3600L))
        assertEquals("1小时1分", StatsDialogVisualSpec.shortDuration(3661L))
        val maxExpected = "${Long.MAX_VALUE / 3600L}小时${(Long.MAX_VALUE % 3600L) / 60L}分"
        assertEquals(maxExpected, StatsDialogVisualSpec.shortDuration(Long.MAX_VALUE))
    }

    @Test
    fun formatPagesAndCharsHandleThousandsExtremesAndNegatives() {
        assertEquals("0", StatsDialogVisualSpec.formatPages(-12))
        assertEquals("1,234,567", StatsDialogVisualSpec.formatPages(1234567))
        assertEquals("2,147,483,647", StatsDialogVisualSpec.formatPages(Int.MAX_VALUE))
        assertEquals("0 字", StatsDialogVisualSpec.formatChars(-1))
        assertEquals("9999 字", StatsDialogVisualSpec.formatChars(9999))
        assertEquals("1.0 万字", StatsDialogVisualSpec.formatChars(10000))
        assertEquals("12.5 万字", StatsDialogVisualSpec.formatChars(125000))
        assertEquals("214748.4 万字", StatsDialogVisualSpec.formatChars(Int.MAX_VALUE))
    }

    @Test
    fun groupRowsKeepLabelsLeftAndValuesFormatted() {
        val comic = StatsDialogVisualSpec.comicGroupRows(125L, 12, 7200L, 300, 36000L, 1500)
        assertEquals(listOf("今天", "近 7 天", "累计"), comic.map { it.label })
        assertEquals("2 分钟 · 12 页", comic[0].value)
        assertEquals("2 小时 0 分 · 300 页", comic[1].value)
        assertEquals("10 小时 0 分 · 1,500 页", comic[2].value)
        val novel = StatsDialogVisualSpec.novelGroupRows(60L, 12000, 0L, 0, 3600L, 25000)
        assertEquals(listOf("今天", "近 7 天", "累计"), novel.map { it.label })
        assertEquals("1 分钟 · 1.2 万字", novel[0].value)
        assertEquals("0 分钟 · 0 字", novel[1].value)
        assertEquals("1 小时 0 分 · 2.5 万字", novel[2].value)
    }

    @Test
    fun isGroupAllZeroAndEmptyHints() {
        assertTrue(StatsDialogVisualSpec.isGroupAllZero(0L, 0L, 0L))
        assertTrue(StatsDialogVisualSpec.isGroupAllZero(0L, -5L, 0L))
        assertFalse(StatsDialogVisualSpec.isGroupAllZero(0L, 0L, 1L))
        assertFalse(StatsDialogVisualSpec.isGroupAllZero(Long.MAX_VALUE, 0L))
        assertEquals("暂无漫画阅读记录", StatsDialogVisualSpec.emptyGroupHint(false))
        assertEquals("暂无小说阅读记录", StatsDialogVisualSpec.emptyGroupHint(true))
    }

    @Test
    fun normalizeBarsEmptyAndAllZeroNeverDivideByZero() {
        assertTrue(StatsDialogVisualSpec.normalizeBars(emptyList()).isEmpty())
        val zeros = StatsDialogVisualSpec.normalizeBars(listOf(0L, 0L, 0L, 0L))
        assertEquals(listOf(0f, 0f, 0f, 0f), zeros)
        val negatives = StatsDialogVisualSpec.normalizeBars(listOf(-10L, -1L, 0L))
        assertTrue(negatives.all { it == 0f && it.isFinite() })
    }

    @Test
    fun normalizeBarsPartialDaysAndExtremeLongsStayInUnitInterval() {
        val ratios = StatsDialogVisualSpec.normalizeBars(listOf(0L, 60L, 300L, -5L))
        assertEquals(4, ratios.size)
        assertEquals(0f, ratios[0], 1e-6f)
        assertEquals(0.2f, ratios[1], 1e-6f)
        assertEquals(1f, ratios[2], 1e-6f)
        assertEquals(0f, ratios[3], 1e-6f)
        val huge = StatsDialogVisualSpec.normalizeBars(listOf(1L, Long.MAX_VALUE, Long.MAX_VALUE / 2L))
        assertTrue(huge[0] in 0f..1f && huge[0] > 0f)
        assertEquals(1f, huge[1], 1e-6f)
        assertEquals(0.5f, huge[2], 1e-4f)
        assertTrue(huge.all { it.isFinite() && it in 0f..1f })
    }

    @Test
    fun dayBarRatiosShareScaleAcrossComicAndNovel() {
        val ratios = StatsDialogVisualSpec.dayBarRatios(listOf(120L, 0L, 60L), listOf(60L, 240L, 0L))
        assertEquals(3, ratios.size)
        assertEquals(0.5f, ratios[0].first, 1e-6f)
        assertEquals(0.25f, ratios[0].second, 1e-6f)
        assertEquals(0f, ratios[1].first, 1e-6f)
        assertEquals(1f, ratios[1].second, 1e-6f)
        assertEquals(0.25f, ratios[2].first, 1e-6f)
        assertEquals(0f, ratios[2].second, 1e-6f)
        val allZero = StatsDialogVisualSpec.dayBarRatios(listOf(0L, 0L), listOf(0L, 0L))
        assertEquals(listOf(0f to 0f, 0f to 0f), allZero)
        assertEquals(2, StatsDialogVisualSpec.dayBarRatios(listOf(1L, 2L, 3L), listOf(4L, 5L)).size)
        assertTrue(StatsDialogVisualSpec.dayBarRatios(emptyList(), listOf(1L)).isEmpty())
    }

    @Test
    fun dayLabelsAndSummariesFormats() {
        assertEquals("今天", StatsDialogVisualSpec.dayLabel(0))
        assertEquals("昨天", StatsDialogVisualSpec.dayLabel(1))
        assertEquals("6 天前", StatsDialogVisualSpec.dayLabel(6))
        assertEquals("今天", StatsDialogVisualSpec.dayLabel(-1))
        assertEquals("无记录", StatsDialogVisualSpec.daySummary(0L, 0L))
        assertEquals("漫 2分", StatsDialogVisualSpec.daySummary(120L, 0L))
        assertEquals("小说 5分", StatsDialogVisualSpec.daySummary(0L, 300L))
        assertEquals("漫 2分 · 小 1分", StatsDialogVisualSpec.daySummary(120L, 60L))
    }

    @Test
    fun dayBarItemsEmptyStatePartialDaysAndTokens() {
        val allZeroDays = (0 until 7).map { StatsDialogVisualSpec.DayStat(StatsDialogVisualSpec.dayLabel(it), 0L, 0L) }
        assertFalse(StatsDialogVisualSpec.hasAnyDayData(allZeroDays))
        val zeroItems = StatsDialogVisualSpec.dayBarItems(allZeroDays)
        assertEquals(7, zeroItems.size)
        assertTrue(zeroItems.all { it.isEmpty && it.comicRatio == 0f && it.novelRatio == 0f && it.summary == "无记录" })

        val partialDays = listOf(
            StatsDialogVisualSpec.DayStat("今天", 0L, 0L),
            StatsDialogVisualSpec.DayStat("昨天", 300L, 0L),
            StatsDialogVisualSpec.DayStat("2 天前", 0L, 150L),
        )
        assertTrue(StatsDialogVisualSpec.hasAnyDayData(partialDays))
        val items = StatsDialogVisualSpec.dayBarItems(partialDays)
        assertTrue(items[0].isEmpty && items[0].comicRatio == 0f && items[0].novelRatio == 0f)
        assertFalse(items[1].isEmpty)
        assertEquals(1f, items[1].comicRatio, 1e-6f)
        assertEquals(0.5f, items[2].novelRatio, 1e-6f)
        assertTrue(StatsDialogVisualSpec.dayBarItems(emptyList()).isEmpty())
        assertFalse(StatsDialogVisualSpec.hasAnyDayData(emptyList()))
        assertTrue(StatsDialogVisualSpec.CARD_GAP_DP > 0)
        assertTrue(StatsDialogVisualSpec.EMPTY_GROUP_ALPHA in 0f..1f)
        assertTrue(StatsDialogVisualSpec.RECENT_EMPTY_TEXT.isNotBlank())
    }
}
