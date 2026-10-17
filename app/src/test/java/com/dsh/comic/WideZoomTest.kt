package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 宽图自动放大与缩放起始位置（P1-10）的纯 JVM 测试。
 *
 * 这两条逻辑各自都能"跑起来看不出错、实际很烦人"：
 * 放大规则错 → 竖版单页也被放大（每次都要手动缩小回去）；
 * 起始位置错 → 右→左阅读的宽图从**左**缘开始（等于从第二页读起）。
 */
class WideZoomTest {

    @Test
    fun shouldAutoZoom_onlyForWidePagesAndWhenEnabled() {
        // 1600x1000：宽高比 1.6 ≥ 1.25 → 宽页
        assertTrue(WideZoom.shouldAutoZoom(1600, 1000, true))
        // 恰好卡阈值（1.25）也算宽页
        assertTrue(WideZoom.shouldAutoZoom(1250, 1000, true))
        // 竖版单页：绝不放大
        assertFalse(WideZoom.shouldAutoZoom(1000, 1600, true))
        // 接近但不够宽（1.2）：不放大
        assertFalse(WideZoom.shouldAutoZoom(1200, 1000, true))
        // 用户关了
        assertFalse(WideZoom.shouldAutoZoom(1600, 1000, false))
        // 脏数据
        assertFalse(WideZoom.shouldAutoZoom(0, 0, true))
    }

    @Test
    fun targetScale_fillsHeight() {
        assertEquals(2f, WideZoom.targetScale(1080, 2000, 1600, 1000), 0.0001f)
        assertEquals("高度为 0 时退化为 1×，不做除零", 1f, WideZoom.targetScale(1080, 0, 1600, 0), 0.0001f)
        assertEquals(1f, WideZoom.targetScale(0, 0, 100, 100), 0.0001f)
    }

    @Test
    fun startLeft_noOverflowAlwaysCenters() {
        // 图比视口窄：无论设置和对齐方向，都居中
        assertEquals(50f, WideZoom.startLeft(500f, 400f, atReadingEdge = true, rtl = true), 0.0001f)
        assertEquals(50f, WideZoom.startLeft(500f, 400f, atReadingEdge = false, rtl = false), 0.0001f)
    }

    @Test
    fun startLeft_overflowRespectsReadingDirection() {
        // 图宽 1000，视口 500 → 溢出 500
        assertEquals("右→左：从右缘开始", -500f, WideZoom.startLeft(500f, 1000f, true, true), 0.0001f)
        assertEquals("左→右：从左缘开始", 0f, WideZoom.startLeft(500f, 1000f, true, false), 0.0001f)
        assertEquals("关掉「对齐」：居中", -250f, WideZoom.startLeft(500f, 1000f, false, true), 0.0001f)
    }
}
