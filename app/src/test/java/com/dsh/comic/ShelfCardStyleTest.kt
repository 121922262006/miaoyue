package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 书架卡片 / 继续阅读横幅的进度口径测试（UI P1 / v0.13.462）。
 *
 * 背景：同一个「读到哪」原来有三套算法 —— 网格角标 `${last + 1}/$total`、
 * 继续阅读横幅 `last * 100 / total`（第一页读完显示「进度 0%」）、
 * 已读判定 `ReadProgress.isFinished`。本轮统一到 [ShelfCardProgress]，
 * 横幅文案走 [ContinueCopy]。这里把口径钉死。
 */
class ShelfCardStyleTest {

    // ================= ShelfCardProgress.percent =================

    @Test
    fun percentCountsCurrentPageAsRead() {
        // last 是 0 基的「最后停留页」；读到第 1 页 = 已读 1 页 = 1/40 = 2.5% → 向上取整 3%
        assertEquals(3, ShelfCardProgress.percent(0, 40))
        // 第 12 页 / 40 → 12/40 = 30%
        assertEquals(30, ShelfCardProgress.percent(11, 40))
        // 最后一页 → 100%
        assertEquals(100, ShelfCardProgress.percent(39, 40))
    }

    @Test
    fun percentClampsOutOfRange() {
        assertEquals(100, ShelfCardProgress.percent(40, 40))
        assertEquals(100, ShelfCardProgress.percent(99, 40))
        assertEquals(0, ShelfCardProgress.percent(-5, 40))
        assertEquals(0, ShelfCardProgress.percent(10, 0))
        assertEquals(0, ShelfCardProgress.percent(10, -3))
    }

    @Test
    fun percentNeverZeroForNonEmptyBook() {
        // 旧口径 last * 100 / total 在第一页时是 0%；新口径向上取整，读过就至少 1%
        assertEquals(1, ShelfCardProgress.percent(0, 200))
        assertTrue(ShelfCardProgress.percent(0, 200) > 0)
    }

    // ================= ShelfCardProgress.visible =================

    @Test
    fun progressBarOnlyForStartedBooksWithKnownTotal() {
        assertFalse("没读过不画条", ShelfCardProgress.visible(0, 40, opened = false))
        assertTrue("翻到过第 2 页以后就画", ShelfCardProgress.visible(1, 40, opened = false))
        assertFalse("总页数未知不画", ShelfCardProgress.visible(1, 0, opened = true))
        assertFalse("都没有不画", ShelfCardProgress.visible(0, 0, opened = false))
    }

    @Test
    fun openedButStillOnFirstPageStillShowsBar() {
        // v0.13.464：只读到第 1 页（last=0）但打开过的书，横幅显示 34%、卡片也要有进度条
        assertTrue(ShelfCardProgress.visible(0, 40, opened = true))
        assertTrue(ShelfCardProgress.visible(0, 3, opened = true))
    }

    // ================= ContinueCopy.progressLine =================

    @Test
    fun continueLineMergesPageAndPercent() {
        assertEquals("上次读到 第 12 / 40 页 · 30%", ContinueCopy.progressLine(12, 40))
        assertEquals("上次读到 第 1 / 40 页 · 3%", ContinueCopy.progressLine(1, 40))
        assertEquals("上次读到 第 40 / 40 页 · 100%", ContinueCopy.progressLine(40, 40))
    }

    @Test
    fun continueLineWithoutTotalShowsPageOnly() {
        assertEquals("上次读到 第 12 页", ContinueCopy.progressLine(12, 0))
        assertEquals("上次读到 第 12 页", ContinueCopy.progressLine(12, -1))
    }

    @Test
    fun continueLineClampsPageToOne() {
        // 防御：lastPage 异常为 -1 时 page=0，不能显示「第 0 页」
        assertEquals("上次读到 第 1 / 40 页 · 3%", ContinueCopy.progressLine(0, 40))
    }
}
