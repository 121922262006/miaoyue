package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 宽页拆分 / 纵切的判定逻辑（[PageSlicing]）。
 *
 * 场景：双页扫描图（一张图里并排两页）宽高比很大，直接整页缩到屏幕上会糊成一片；
 * 拆成左右两半分别显示才看得清。右→左阅读（日漫）要先看**右半**。
 */
class PageSlicingTest {

    @Test
    fun wideDoublePageIsDetected() {
        // 双页扫描图的典型比例：3000×2000 左右
        assertTrue(PageSlicing.isWidePage(3000, 2000, enabled = true))
        assertTrue(PageSlicing.isWidePage(2000, 1000, enabled = true))   // 2.0
        assertTrue(PageSlicing.isWidePage(1250, 1000, enabled = true))   // 刚好 1.25
    }

    @Test
    fun normalPagesAreNotWide() {
        assertFalse("单页漫画（竖版）不该被拆", PageSlicing.isWidePage(1000, 1500, enabled = true))
        assertFalse(PageSlicing.isWidePage(1000, 1000, enabled = true))  // 正方形
        assertFalse(PageSlicing.isWidePage(1240, 1000, enabled = true))  // 1.24 < 1.25
    }

    @Test
    fun disabledSwitchWinsAndDegenerateSizesAreSafe() {
        assertFalse("开关关掉后一律不拆", PageSlicing.isWidePage(3000, 2000, enabled = false))
        assertFalse(PageSlicing.isWidePage(3000, 0, enabled = true))
        assertFalse(PageSlicing.isWidePage(0, 1000, enabled = true))
        assertFalse(PageSlicing.isWidePage(0, 0, enabled = true))
    }

    @Test
    fun segmentsCombineWideSplitAndManualSlice() {
        assertEquals("宽页固定 2 段", 2, PageSlicing.segments(wide = true, sliceCount = 4))
        assertEquals("非宽页用用户设的纵切段数", 4, PageSlicing.segments(wide = false, sliceCount = 4))
        assertEquals("都没开就是 1 段", 1, PageSlicing.segments(wide = false, sliceCount = 0))
        assertEquals(1, PageSlicing.segments(wide = false, sliceCount = 1))
    }

    @Test
    fun rtlReadsRightHalfFirst() {
        // 左→右：第 0 段画左半、第 1 段画右半
        assertEquals(0, PageSlicing.drawSegment(wide = true, sliceIndex = 0, reversed = false, segments = 2))
        assertEquals(1, PageSlicing.drawSegment(wide = true, sliceIndex = 1, reversed = false, segments = 2))
        // 右→左：第 0 段就要画右半
        assertEquals(1, PageSlicing.drawSegment(wide = true, sliceIndex = 0, reversed = true, segments = 2))
        assertEquals(0, PageSlicing.drawSegment(wide = true, sliceIndex = 1, reversed = true, segments = 2))
    }

    @Test
    fun reversedOnlyAffectsWidePages() {
        // 纵切不受阅读方向影响（纵向分段本身就是从上到下）
        assertEquals(0, PageSlicing.drawSegment(wide = false, sliceIndex = 0, reversed = true, segments = 4))
        assertEquals(2, PageSlicing.drawSegment(wide = false, sliceIndex = 2, reversed = true, segments = 4))
    }
}
