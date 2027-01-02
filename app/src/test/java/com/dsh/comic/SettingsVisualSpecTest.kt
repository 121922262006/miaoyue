package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SettingsVisualSpec] 纯 JVM 单测（R125）：设置圆角分组与排序弹窗几何 / 文案口径。
 */
class SettingsVisualSpecTest {

    @Test
    fun groupRunsEmptyOrAllNonRows() {
        assertTrue(SettingsVisualSpec.groupRuns(emptyList()).isEmpty())
        assertTrue(
            SettingsVisualSpec.groupRuns(
                listOf(SettingsVisualSpec.KIND_OTHER, SettingsVisualSpec.KIND_OTHER)
            ).isEmpty()
        )
    }

    @Test
    fun groupRunsSingleRunAndEdges() {
        val rows = SettingsVisualSpec.KIND_ROW
        assertEquals(listOf(0..2), SettingsVisualSpec.groupRuns(listOf(rows, rows, rows)))
        assertEquals(listOf(1..2), SettingsVisualSpec.groupRuns(listOf(0, rows, rows, 0)))
        assertEquals(listOf(0..1), SettingsVisualSpec.groupRuns(listOf(rows, rows, 0)))
        assertEquals(listOf(1..2), SettingsVisualSpec.groupRuns(listOf(0, rows, rows)))
    }

    @Test
    fun groupRunsMultipleRunsPreserveSingletons() {
        val rows = SettingsVisualSpec.KIND_ROW
        val kinds = listOf(rows, rows, 0, rows, 99, rows, rows, rows)
        assertEquals(listOf(0..1, 3..3, 5..7), SettingsVisualSpec.groupRuns(kinds))
    }

    @Test
    fun hasDividerAfterExcludesLastAndOutOfRange() {
        assertTrue(SettingsVisualSpec.hasDividerAfter(0, 3))
        assertTrue(SettingsVisualSpec.hasDividerAfter(1, 3))
        assertFalse(SettingsVisualSpec.hasDividerAfter(2, 3))
        assertFalse(SettingsVisualSpec.hasDividerAfter(0, 1))
        assertFalse(SettingsVisualSpec.hasDividerAfter(0, 0))
        assertFalse(SettingsVisualSpec.hasDividerAfter(-1, 3))
        assertFalse(SettingsVisualSpec.hasDividerAfter(0, -5))
        assertFalse(SettingsVisualSpec.hasDividerAfter(Int.MAX_VALUE, Int.MAX_VALUE))
    }

    @Test
    fun dividerInsetAlignsWithBaseRowTitle() {
        assertEquals(56, SettingsVisualSpec.dividerInsetStartDp())
        assertEquals(18 + 22 + 16, SettingsVisualSpec.dividerInsetStartDp())
        assertEquals(0, SettingsVisualSpec.dividerInsetStartDp(-5, -2, -1))
    }

    @Test
    fun sortDividerSkippedAroundSelectedBand() {
        assertTrue(SettingsVisualSpec.showSortDivider(false, false))
        assertFalse(SettingsVisualSpec.showSortDivider(true, false))
        assertFalse(SettingsVisualSpec.showSortDivider(false, true))
        assertFalse(SettingsVisualSpec.showSortDivider(true, true))
    }

    @Test
    fun sortOptionContentDescriptionMarksSelected() {
        assertEquals("名称 ↑", SettingsVisualSpec.sortOptionContentDescription("名称 ↑", false))
        assertEquals("最近阅读，已选中", SettingsVisualSpec.sortOptionContentDescription("最近阅读", true))
    }

    @Test
    fun spanSummaryKeepsOriginalCopy() {
        assertEquals("瀑布流 · 2 本", SettingsVisualSpec.spanSummaryText(true, 3))
        assertEquals("每行 2 本", SettingsVisualSpec.spanSummaryText(false, 2))
        assertEquals("每行 3 本", SettingsVisualSpec.spanSummaryText(false, 3))
    }

    @Test
    fun tokenValuesMatchDesignTokens() {
        assertEquals(12, SettingsVisualSpec.GROUP_CARD_MARGIN_H_DP)
        assertEquals(1, SettingsVisualSpec.GROUP_DIVIDER_H_DP)
        assertEquals(14, SettingsVisualSpec.GROUP_DIVIDER_MARGIN_END_DP)
        assertEquals(48, SettingsVisualSpec.SORT_OPTION_MIN_H_DP)
        assertTrue(SettingsVisualSpec.SORT_VALUE_PILL_MIN_H_DP >= 34)
    }

    @Test
    fun groupRunsHandleLargeSparseInput() {
        val kinds = MutableList(500) { SettingsVisualSpec.KIND_OTHER }
        kinds[10] = SettingsVisualSpec.KIND_ROW
        kinds[499] = SettingsVisualSpec.KIND_ROW
        assertEquals(listOf(10..10, 499..499), SettingsVisualSpec.groupRuns(kinds))
    }
}
