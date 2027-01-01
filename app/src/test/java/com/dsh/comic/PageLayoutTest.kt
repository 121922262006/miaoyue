package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R77 / C-06：页面布局维度（[PageLayout] 单页 / 双页 / 自动）纯逻辑测试。
 * 不碰 Android：只看枚举钳制、AUTO 阈值、模式下并排判定与说明文案。
 */
class PageLayoutTest {

    @Test
    fun constantsAndLabelsMatchOrder() {
        assertEquals(0, PageLayout.SINGLE)
        assertEquals(1, PageLayout.DOUBLE)
        assertEquals(2, PageLayout.AUTO)
        assertEquals(3, PageLayout.COUNT)
        assertEquals(3, PageLayout.LABELS.size)
        assertEquals("单页", PageLayout.label(PageLayout.SINGLE))
        assertEquals("双页并排", PageLayout.label(PageLayout.DOUBLE))
        assertEquals("自动（宽屏双页）", PageLayout.label(PageLayout.AUTO))
    }

    @Test
    fun sanitizeClampsUnknownValuesToSingle() {
        assertEquals(PageLayout.SINGLE, PageLayout.sanitize(-1))
        assertEquals(PageLayout.SINGLE, PageLayout.sanitize(3))
        assertEquals(PageLayout.SINGLE, PageLayout.sanitize(99))
        assertEquals(PageLayout.DOUBLE, PageLayout.sanitize(1))
        assertEquals(PageLayout.AUTO, PageLayout.sanitize(2))
        // label 也不抛：脏值走「单页」
        assertEquals("单页", PageLayout.label(42))
    }

    @Test
    fun autoDoubleUsesWidthThreshold() {
        assertEquals(600, PageLayout.WIDE_DP)
        assertFalse(PageLayout.autoDouble(0))
        assertFalse(PageLayout.autoDouble(360))
        assertFalse(PageLayout.autoDouble(599))
        assertTrue("恰好 600dp 算宽屏", PageLayout.autoDouble(600))
        assertTrue(PageLayout.autoDouble(840))
    }

    @Test
    fun effectivePerLayout() {
        // 单页：任何宽度都单页
        assertFalse(PageLayout.effective(PageLayout.SINGLE, 360))
        assertFalse(PageLayout.effective(PageLayout.SINGLE, 1200))
        // 双页：竖屏小屏也并排（用户强制）
        assertTrue(PageLayout.effective(PageLayout.DOUBLE, 360))
        assertTrue(PageLayout.effective(PageLayout.DOUBLE, 1200))
        // 自动：看阈值
        assertFalse(PageLayout.effective(PageLayout.AUTO, 599))
        assertTrue(PageLayout.effective(PageLayout.AUTO, 600))
    }

    @Test
    fun dualInModeRequiresContinuous() {
        // 翻页模式恒单页：哪怕选双页 / 自动宽屏也不并排（ViewPager 一屏一页）
        assertFalse(PageLayout.dualInMode(PageLayout.DOUBLE, false, 1200))
        assertFalse(PageLayout.dualInMode(PageLayout.AUTO, false, 1200))
        assertFalse(PageLayout.dualInMode(PageLayout.SINGLE, false, 1200))
        // 连续滚动 + 双页：竖屏也并排
        assertTrue(PageLayout.dualInMode(PageLayout.DOUBLE, true, 360))
        // 连续滚动 + 自动：宽屏才并排
        assertFalse(PageLayout.dualInMode(PageLayout.AUTO, true, 599))
        assertTrue(PageLayout.dualInMode(PageLayout.AUTO, true, 600))
        // 连续滚动 + 单页
        assertFalse(PageLayout.dualInMode(PageLayout.SINGLE, true, 1200))
    }

    @Test
    fun columnsFollowDualDecision() {
        assertEquals(2, PageLayout.columns(PageLayout.DOUBLE, true, 360))
        assertEquals(1, PageLayout.columns(PageLayout.DOUBLE, false, 360))
        assertEquals(2, PageLayout.columns(PageLayout.AUTO, true, 720))
        assertEquals(1, PageLayout.columns(PageLayout.AUTO, true, 400))
        assertEquals(1, PageLayout.columns(PageLayout.SINGLE, true, 720))
    }

    @Test
    fun hintsExplainModeAndThreshold() {
        assertTrue(PageLayout.hint(PageLayout.SINGLE, true).contains("每行一页"))
        // 双页 + 翻页模式：提示只在上下连续滚动生效
        val dPage = PageLayout.hint(PageLayout.DOUBLE, false)
        assertTrue(dPage.contains("左右翻页") && dPage.contains("连续"))
        // 双页 + 连续模式：说明叠加特性照常
        val dCont = PageLayout.hint(PageLayout.DOUBLE, true)
        assertTrue(dCont.contains("两页") && dCont.contains("封面"))
        // 自动：文案带阈值
        val auto = PageLayout.hint(PageLayout.AUTO, true)
        assertTrue(auto.contains("600dp"))
        // 脏值按单页给说明
        assertEquals(PageLayout.hint(PageLayout.SINGLE, true), PageLayout.hint(77, true))
    }

    @Test
    fun dualChangedOnlyWhenCrossingThreshold() {
        // 自动：360 → 720 跨阈值 = 变；360 → 599 未跨 = 不变；600 → 1200 都双页 = 不变
        assertTrue(PageLayout.dualChanged(PageLayout.AUTO, true, 360, 720))
        assertFalse(PageLayout.dualChanged(PageLayout.AUTO, true, 360, 599))
        assertFalse(PageLayout.dualChanged(PageLayout.AUTO, true, 600, 1200))
        // 双页 / 单页：宽度变化不改变结果
        assertFalse(PageLayout.dualChanged(PageLayout.DOUBLE, true, 360, 1200))
        assertFalse(PageLayout.dualChanged(PageLayout.SINGLE, true, 360, 1200))
        // 翻页模式下恒单页：AUTO 宽度变化也不算变
        assertFalse(PageLayout.dualChanged(PageLayout.AUTO, false, 360, 1200))
    }
}
