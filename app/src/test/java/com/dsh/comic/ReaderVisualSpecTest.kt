package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ReaderVisualSpec] 纯 JVM 单测（R129）：阅读设置行分组区间切分、分隔线判定与尺寸 token。
 */
class ReaderVisualSpecTest {

    @Test
    fun groupRunsEmptyOrAllFalse() {
        assertTrue(ReaderVisualSpec.groupRuns(emptyList()).isEmpty())
        assertTrue(ReaderVisualSpec.groupRuns(listOf(false, false, false)).isEmpty())
        assertTrue(ReaderVisualSpec.groupRuns(listOf(false)).isEmpty())
    }

    @Test
    fun groupRunsAllTrueReturnsSingleFullRun() {
        assertEquals(listOf(0..2), ReaderVisualSpec.groupRuns(listOf(true, true, true)))
        assertEquals(listOf(0..0), ReaderVisualSpec.groupRuns(listOf(true)))
    }

    @Test
    fun groupRunsLeadingAndTrailingFalse() {
        assertEquals(listOf(1..2), ReaderVisualSpec.groupRuns(listOf(false, true, true, false)))
        assertEquals(listOf(0..1), ReaderVisualSpec.groupRuns(listOf(true, true, false)))
        assertEquals(listOf(1..2), ReaderVisualSpec.groupRuns(listOf(false, true, true)))
        assertEquals(listOf(1..1), ReaderVisualSpec.groupRuns(listOf(false, true, false)))
    }

    @Test
    fun groupRunsMultipleRunsKeepSingletonsAndLengths() {
        val runs = ReaderVisualSpec.groupRuns(
            listOf(true, true, false, true, false, false, true, true, true)
        )
        assertEquals(listOf(0..1, 3..3, 6..8), runs)
        assertEquals(listOf(2, 1, 3), runs.map { it.count() })
        assertEquals(6, runs.sumOf { it.count() })
        for (i in 1 until runs.size) {
            assertTrue(runs[i - 1].last + 1 < runs[i].first)
        }
    }

    @Test
    fun groupRunsAlternatingFlagsProduceSingletonRanges() {
        val flags = listOf(true, false, true, false, true)
        val runs = ReaderVisualSpec.groupRuns(flags)
        assertEquals(listOf(0..0, 2..2, 4..4), runs)
        assertEquals(listOf(1, 1, 1), runs.map { it.count() })
    }

    @Test
    fun groupRunsPartitionMatchesOriginalFlagsExactly() {
        val flags = listOf(false, true, true, false, false, true, false, true, true, true, false)
        val runs = ReaderVisualSpec.groupRuns(flags)
        val rebuilt = MutableList(flags.size) { false }
        for (r in runs) for (i in r) rebuilt[i] = true
        assertEquals(flags, rebuilt)
    }

    @Test
    fun hasDividerAfterOnlyBetweenAdjacentRows() {
        assertTrue(ReaderVisualSpec.hasDividerAfter(0, 3))
        assertTrue(ReaderVisualSpec.hasDividerAfter(1, 3))
        assertFalse(ReaderVisualSpec.hasDividerAfter(2, 3))
        assertFalse(ReaderVisualSpec.hasDividerAfter(0, 1))
        assertFalse(ReaderVisualSpec.hasDividerAfter(0, 0))
        assertFalse(ReaderVisualSpec.hasDividerAfter(-1, 3))
        assertFalse(ReaderVisualSpec.hasDividerAfter(3, 3))
    }

    @Test
    fun specTokensMatchCardAndRowDesign() {
        assertEquals(12, ReaderVisualSpec.GROUP_CARD_MARGIN_H_DP)
        assertEquals(8, ReaderVisualSpec.GROUP_CARD_BOTTOM_MARGIN_DP)
        assertEquals(30, ReaderVisualSpec.SECTION_HEADER_H_PAD_DP)
        assertEquals(1, ReaderVisualSpec.GROUP_DIVIDER_H_DP)
        assertEquals(18, ReaderVisualSpec.GROUP_DIVIDER_MARGIN_START_DP)
        assertEquals(14, ReaderVisualSpec.GROUP_DIVIDER_MARGIN_END_DP)
        assertEquals(56, ReaderVisualSpec.ROW_MIN_H_DP)
        assertEquals(12, ReaderVisualSpec.ROW_VALUE_MARGIN_START_DP)
    }

    @Test
    fun groupRunsHandleLargeSparseInput() {
        val flags = MutableList(500) { false }
        flags[10] = true
        flags[499] = true
        assertEquals(listOf(10..10, 499..499), ReaderVisualSpec.groupRuns(flags))
    }
}
