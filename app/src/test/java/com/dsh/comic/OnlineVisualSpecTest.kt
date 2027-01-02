package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [OnlineVisualSpec] 纯 JVM 单测（零 Android / Robolectric 依赖）：在线页胶囊按钮、封面圆角、
 * 工具排间距与横向滚动判定、「加载下一页」描边胶囊与文字层次 token。
 */
class OnlineVisualSpecTest {

    @Test
    fun coverAndButtonCornerTokensMatchSpec() {
        assertEquals(8, OnlineVisualSpec.COVER_RADIUS_DP)
        assertEquals(16, OnlineVisualSpec.BUTTON_RADIUS_DP)
        assertTrue(OnlineVisualSpec.BUTTON_RADIUS_DP > OnlineVisualSpec.COVER_RADIUS_DP)
        assertEquals(999, OnlineVisualSpec.MORE_CORNER_DP)
    }

    @Test
    fun pillButtonPaddingAndMinHeightTokens() {
        assertEquals(34, OnlineVisualSpec.BUTTON_MIN_H_DP)
        assertEquals(12, OnlineVisualSpec.BUTTON_H_PAD_DP)
        assertEquals(6, OnlineVisualSpec.BUTTON_V_PAD_DP)
        assertTrue(OnlineVisualSpec.BUTTON_H_PAD_DP > OnlineVisualSpec.BUTTON_V_PAD_DP)
        assertEquals(8, OnlineVisualSpec.TOP_BAR_BUTTON_H_PAD_DP)
        assertTrue("顶栏紧凑内边距应小于标准胶囊", OnlineVisualSpec.TOP_BAR_BUTTON_H_PAD_DP < OnlineVisualSpec.BUTTON_H_PAD_DP)
    }

    @Test
    fun toolSpacingEndOnlyBetweenButtons() {
        assertEquals(8, OnlineVisualSpec.toolSpacingEndDp(0, 6))
        assertEquals(8, OnlineVisualSpec.toolSpacingEndDp(4, 6))
        assertEquals(0, OnlineVisualSpec.toolSpacingEndDp(5, 6))
        assertEquals(0, OnlineVisualSpec.toolSpacingEndDp(0, 1))
        assertEquals(0, OnlineVisualSpec.toolSpacingEndDp(0, 0))
        assertEquals(0, OnlineVisualSpec.toolSpacingEndDp(-1, 6))
        assertEquals(0, OnlineVisualSpec.toolSpacingEndDp(6, 6))
    }

    @Test
    fun toolButtonsWidthSumsWidthsAndInternalGapsOnly() {
        assertEquals(0, OnlineVisualSpec.toolButtonsWidthDp(emptyList()))
        assertEquals(72, OnlineVisualSpec.toolButtonsWidthDp(listOf(72)))
        // 3 个 80dp 胶囊 + 2 段 8dp 间距 = 256（末尾不多加 8dp）
        assertEquals(256, OnlineVisualSpec.toolButtonsWidthDp(listOf(80, 80, 80)))
        // 负宽度项按 0 兜底，不拉低总宽
        assertEquals(88, OnlineVisualSpec.toolButtonsWidthDp(listOf(80, -10)))
    }

    @Test
    fun needsHorizontalScrollDetectsNarrowScreenOverflow() {
        // 详情工具排典型 6 胶囊：继续读(76)+下载全部(88)+选章下载(88)+下载未读(88)+停止(60)+追更(60)
        val widths = listOf(76, 88, 88, 88, 60, 60)
        val total = OnlineVisualSpec.toolButtonsWidthDp(widths)
        assertEquals(500, total)
        // 窄屏 360dp 扣除卡片左右 padding 后可用约 336dp，必须横向滚动
        assertTrue(OnlineVisualSpec.needsHorizontalScroll(336, widths))
        assertTrue(OnlineVisualSpec.needsHorizontalScroll(total - 1, widths))
        // 刚好放下与宽屏留白时不判溢出
        assertFalse(OnlineVisualSpec.needsHorizontalScroll(total, widths))
        assertFalse(OnlineVisualSpec.needsHorizontalScroll(600, widths))
        assertFalse(OnlineVisualSpec.needsHorizontalScroll(320, emptyList()))
    }

    @Test
    fun needsHorizontalScrollCountsContainerPadding() {
        val widths = listOf(100, 100) // 200 + 8 = 208
        assertFalse(OnlineVisualSpec.needsHorizontalScroll(214, widths, containerHPaddingDp = 6))
        assertTrue(OnlineVisualSpec.needsHorizontalScroll(213, widths, containerHPaddingDp = 6))
        // 负 padding 参数兜底为 0
        assertFalse(OnlineVisualSpec.needsHorizontalScroll(208, widths, containerHPaddingDp = -20))
    }

    @Test
    fun moreButtonPillAndRowRhythmTokens() {
        assertEquals(12, OnlineVisualSpec.MORE_H_PAD_DP)
        assertEquals(10, OnlineVisualSpec.MORE_V_PAD_DP)
        assertEquals(132, OnlineVisualSpec.MORE_MIN_W_DP)
        assertEquals(1, OnlineVisualSpec.MORE_STROKE_W_DP)
        assertTrue(OnlineVisualSpec.ROW_V_PAD_DP in 13..14)
        assertEquals(4, OnlineVisualSpec.SUB_TOP_PAD_DP)
        assertTrue(OnlineVisualSpec.LINE_SPACING_EXTRA_DP >= 0)
        assertTrue(OnlineVisualSpec.LINE_SPACING_MULT > 1f)
    }

    @Test
    fun enabledAlphaWeakensDisabledPillsOnly() {
        assertEquals(1f, OnlineVisualSpec.enabledAlpha(true), 1e-5f)
        assertEquals(OnlineVisualSpec.DISABLED_ALPHA, OnlineVisualSpec.enabledAlpha(false), 1e-5f)
        assertTrue(OnlineVisualSpec.DISABLED_ALPHA > 0f)
        assertTrue(OnlineVisualSpec.DISABLED_ALPHA < 0.6f)
    }
}
