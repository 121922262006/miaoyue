package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [ReaderBarInsets] 顶/底栏系统栏避让纯计算的回归测试。
 *
 * 口径：
 * - 工具栏展开：顶栏 top = 设计内边距 + 状态栏顶部 inset；底栏 bottom = 设计内边距 + 导航栏底部 inset。
 * - 沉浸态（工具栏收起）：两栏 GONE，inset 不计入 padding。
 * - 取不到 inset（null）按 0 兜底；负值钳到 0。
 */
class ReaderBarInsetsTest {

    /** 8dp @ 1.5 密度（模拟器实测口径） */
    private val baseTop = 12
    /** 4dp @ 1.5 密度 */
    private val baseBottom = 6

    @Test
    fun shownAddsStatusTopAndNavBottomInsets() {
        val p = ReaderBarInsets.paddings(
            statusTop = 36,
            navBottom = 0,
            barsShown = true,
            baseTopPadPx = baseTop,
            baseBottomPadPx = baseBottom,
        )
        assertEquals("顶栏 = 设计内边距 + 状态栏顶部 36px", 48, p.topBarTop)
        assertEquals("底栏 = 设计内边距 + 导航栏底部 0", 6, p.bottomBarBottom)
    }

    @Test
    fun immersiveIgnoresInsets() {
        val p = ReaderBarInsets.paddings(
            statusTop = 36,
            navBottom = 24,
            barsShown = false,
            baseTopPadPx = baseTop,
            baseBottomPadPx = baseBottom,
        )
        assertEquals("沉浸态顶栏只用设计内边距", baseTop, p.topBarTop)
        assertEquals("沉浸态底栏只用设计内边距", baseBottom, p.bottomBarBottom)
    }

    @Test
    fun zeroInsetsLeaveBasePadding() {
        val p = ReaderBarInsets.paddings(
            statusTop = 0,
            navBottom = 0,
            barsShown = true,
            baseTopPadPx = baseTop,
            baseBottomPadPx = baseBottom,
        )
        assertEquals(baseTop, p.topBarTop)
        assertEquals(baseBottom, p.bottomBarBottom)
    }

    @Test
    fun unavailableInsetsFallBackToBase() {
        // 取不到 inset（首帧未分发 / rootWindowInsets 为 null）：按 0 兜底，只用设计内边距
        val p = ReaderBarInsets.paddings(
            statusTop = null,
            navBottom = null,
            barsShown = true,
            baseTopPadPx = baseTop,
            baseBottomPadPx = baseBottom,
        )
        assertEquals("inset 不可用：顶栏不加避让", baseTop, p.topBarTop)
        assertEquals("inset 不可用：底栏不加避让", baseBottom, p.bottomBarBottom)
    }

    @Test
    fun negativeInsetsCoercedToZero() {
        val p = ReaderBarInsets.paddings(
            statusTop = -12,
            navBottom = -8,
            barsShown = true,
            baseTopPadPx = baseTop,
            baseBottomPadPx = baseBottom,
        )
        assertEquals(baseTop, p.topBarTop)
        assertEquals(baseBottom, p.bottomBarBottom)
    }

    @Test
    fun largeNavBarBottomIsAdded() {
        val p = ReaderBarInsets.paddings(
            statusTop = 0,
            navBottom = 48,
            barsShown = true,
            baseTopPadPx = baseTop,
            baseBottomPadPx = baseBottom,
        )
        assertEquals(baseTop, p.topBarTop)
        assertEquals("底栏 = 设计内边距 + 手势条 48px", 54, p.bottomBarBottom)
    }

    @Test
    fun zeroBasePaddingPassesInsetsThrough() {
        val p = ReaderBarInsets.paddings(
            statusTop = 36,
            navBottom = 24,
            barsShown = true,
            baseTopPadPx = 0,
            baseBottomPadPx = 0,
        )
        assertEquals(36, p.topBarTop)
        assertEquals(24, p.bottomBarBottom)
    }
}
