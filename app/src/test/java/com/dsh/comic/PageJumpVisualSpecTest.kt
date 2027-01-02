package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [PageJumpVisualSpec] 纯 JVM 单测（R133，零 Android 依赖、零 Robolectric）。 */
class PageJumpVisualSpecTest {

    @Test
    fun currentPageLabelClampsProgressAndHandlesNonPositiveTotal() {
        assertEquals("当前第 1 页 · 共 5 页", PageJumpVisualSpec.currentPageLabel(0, 5))
        assertEquals("当前第 3 页 · 共 5 页", PageJumpVisualSpec.currentPageLabel(2, 5))
        assertEquals("当前第 5 页 · 共 5 页", PageJumpVisualSpec.currentPageLabel(4, 5))
        assertEquals("当前第 5 页 · 共 5 页", PageJumpVisualSpec.currentPageLabel(99, 5))
        assertEquals("当前第 1 页 · 共 5 页", PageJumpVisualSpec.currentPageLabel(-3, 5))
        assertEquals("当前第 1 页 · 共 0 页", PageJumpVisualSpec.currentPageLabel(0, 0))
        assertEquals("当前第 1 页 · 共 0 页", PageJumpVisualSpec.currentPageLabel(5, -2))
    }

    @Test
    fun quickTargetsLargeBookGivesFiveEvenTargets() {
        val q = PageJumpVisualSpec.quickTargets(200)
        assertEquals(listOf("首页", "25%", "50%", "75%", "末页"), q.map { it.label })
        assertEquals(listOf(1, 50, 100, 150, 200), q.map { it.page })
        val hundred = PageJumpVisualSpec.quickTargets(100)
        assertEquals(listOf(1, 25, 50, 75, 100), hundred.map { it.page })
    }

    @Test
    fun quickTargetsTotalOneAndNonPositiveAreEmpty() {
        assertTrue(PageJumpVisualSpec.quickTargets(1).isEmpty())
        assertTrue(PageJumpVisualSpec.quickTargets(0).isEmpty())
        assertTrue(PageJumpVisualSpec.quickTargets(-10).isEmpty())
    }

    @Test
    fun quickTargetsSmallTotalsDedupByPageAndKeepBounds() {
        val five = PageJumpVisualSpec.quickTargets(5)
        assertEquals(listOf("首页", "50%", "75%", "末页"), five.map { it.label })
        assertEquals(listOf(1, 3, 4, 5), five.map { it.page })

        val two = PageJumpVisualSpec.quickTargets(2)
        assertEquals(listOf("首页", "末页"), two.map { it.label })
        assertEquals(listOf(1, 2), two.map { it.page })

        val three = PageJumpVisualSpec.quickTargets(3)
        assertEquals(listOf(1, 2, 3), three.map { it.page })

        assertEquals(listOf(1, 2, 3, 4), PageJumpVisualSpec.quickTargets(4).map { it.page })

        for (total in 2..30) {
            val pages = PageJumpVisualSpec.quickTargets(total).map { it.page }
            assertTrue("total=$total pages=$pages", pages.all { it in 1..total })
            assertEquals("total=$total 去重", pages.distinct(), pages)
            assertTrue(pages.size <= 5)
        }
    }

    @Test
    fun parsePageAcceptsValidNumbersAndSurroundingWhitespace() {
        assertEquals(1, PageJumpVisualSpec.parsePage("1", 500))
        assertEquals(500, PageJumpVisualSpec.parsePage("500", 500))
        assertEquals(42, PageJumpVisualSpec.parsePage("  \n 42 \t ", 500))
        assertEquals(Int.MAX_VALUE, PageJumpVisualSpec.parsePage("2147483647", Int.MAX_VALUE))
    }

    @Test
    fun parsePageRejectsZeroNegativeOutOfRangeAndNonPositiveTotal() {
        assertNull(PageJumpVisualSpec.parsePage("0", 5))
        assertNull(PageJumpVisualSpec.parsePage("-1", 5))
        assertNull(PageJumpVisualSpec.parsePage("6", 5))
        assertNull(PageJumpVisualSpec.parsePage("100", 5))
        assertNull(PageJumpVisualSpec.parsePage("-0", 5))
        assertNull(PageJumpVisualSpec.parsePage("1", 0))
        assertNull(PageJumpVisualSpec.parsePage("1", -3))
    }

    @Test
    fun parsePageRejectsBlankNonNumericAndOverflowStrings() {
        assertNull(PageJumpVisualSpec.parsePage("", 100))
        assertNull(PageJumpVisualSpec.parsePage("   ", 100))
        assertNull(PageJumpVisualSpec.parsePage("abc", 100))
        assertNull(PageJumpVisualSpec.parsePage("1.5", 100))
        assertNull(PageJumpVisualSpec.parsePage("1 2", 100))
        assertNull(PageJumpVisualSpec.parsePage("99999999999999999999999", Int.MAX_VALUE))
        assertNull(PageJumpVisualSpec.parsePage("-99999999999999999999999", Int.MAX_VALUE))
        assertNull(PageJumpVisualSpec.parsePage("9223372036854775808", Int.MAX_VALUE))
        assertNull(PageJumpVisualSpec.parsePage("9223372036854775807", Int.MAX_VALUE))
        assertEquals(Int.MAX_VALUE, PageJumpVisualSpec.parsePage(Int.MAX_VALUE.toString(), Int.MAX_VALUE))
    }

    @Test
    fun clampPageClampsBoundsAndLongExtremes() {
        assertEquals(5, PageJumpVisualSpec.clampPage(5L, 10))
        assertEquals(1, PageJumpVisualSpec.clampPage(0L, 10))
        assertEquals(1, PageJumpVisualSpec.clampPage(-99L, 10))
        assertEquals(10, PageJumpVisualSpec.clampPage(999L, 10))
        assertEquals(10, PageJumpVisualSpec.clampPage(Long.MAX_VALUE, 10))
        assertEquals(1, PageJumpVisualSpec.clampPage(Long.MIN_VALUE, 10))
        assertEquals(1, PageJumpVisualSpec.clampPage(5L, 0))
        assertEquals(1, PageJumpVisualSpec.clampPage(5L, -4))
    }

    @Test
    fun stepStepsOnlyReturnsMeaningfulStepsForTotal() {
        assertEquals(listOf(-10, -5, 5, 10), PageJumpVisualSpec.stepSteps(100))
        assertEquals(listOf(-10, -5, 5, 10), PageJumpVisualSpec.stepSteps(11))
        assertEquals(listOf(-5, 5), PageJumpVisualSpec.stepSteps(10))
        assertEquals(listOf(-5, 5), PageJumpVisualSpec.stepSteps(6))
        assertTrue(PageJumpVisualSpec.stepSteps(5).isEmpty())
        assertTrue(PageJumpVisualSpec.stepSteps(1).isEmpty())
        assertTrue(PageJumpVisualSpec.stepSteps(0).isEmpty())
        assertEquals(PageJumpVisualSpec.stepSteps(50).distinct(), PageJumpVisualSpec.stepSteps(50))
    }

    @Test
    fun stepPageUsesInputValueAndClampsAtEdges() {
        assertEquals(30, PageJumpVisualSpec.stepPage("20", 9, 10, 100))
        assertEquals(1, PageJumpVisualSpec.stepPage("2", 9, -5, 100))
        assertEquals(100, PageJumpVisualSpec.stepPage("98", 9, 10, 100))
        assertEquals(40, PageJumpVisualSpec.stepPage(" 50 ", 9, -10, 100))
        assertEquals(20, PageJumpVisualSpec.stepPage("999", 7, 5, 20))
    }

    @Test
    fun stepPageFallsBackToCurrentPageOnInvalidOrOverflowInput() {
        assertEquals(13, PageJumpVisualSpec.stepPage("", 7, 5, 20))
        assertEquals(3, PageJumpVisualSpec.stepPage("abc", 7, -5, 20))
        assertEquals(13, PageJumpVisualSpec.stepPage("9999999999999999999999", 7, 5, 20))
        assertEquals(1, PageJumpVisualSpec.stepPage("0", 7, -5, 20))
        assertEquals(1, PageJumpVisualSpec.stepPage("5", 7, -5, 5))
        assertEquals(1, PageJumpVisualSpec.stepPage("", 1, -10, 20))
    }

    @Test
    fun visualTokensAndSuffixAreStable() {
        assertEquals(20f, PageJumpVisualSpec.INPUT_SP)
        assertTrue(PageJumpVisualSpec.FIELD_CARD_RADIUS_DP >= 12)
        assertTrue(PageJumpVisualSpec.CARD_GAP_DP >= 8)
        assertEquals("/ 5", PageJumpVisualSpec.totalSuffix(5))
        assertEquals("/ 1", PageJumpVisualSpec.totalSuffix(1))
        assertNotNull(PageJumpVisualSpec.quickTargets(10).firstOrNull())
    }
}
