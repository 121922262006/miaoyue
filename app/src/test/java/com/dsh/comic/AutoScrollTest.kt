package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自动滚动的速度换算。
 *
 * 关键是**按实际耗时算**（而不是"每帧固定像素"）：掉帧时如果还按帧走，
 * 滚动会突然变慢、看感很差。所以这里重点测 elapsedMs 的作用与退化输入。
 */
class AutoScrollTest {

    private val density = 3f          // 常见 1080p 手机

    @Test
    fun speedTableIsSane() {
        assertEquals("档位 0 是关闭", 0, AutoScroll.dpPerSec(0))
        assertFalse(AutoScroll.isValidLevel(0))
        for (i in 1..5) assertTrue("档位 $i 必须有效", AutoScroll.isValidLevel(i))
        assertFalse(AutoScroll.isValidLevel(6))
        assertFalse(AutoScroll.isValidLevel(-1))
        // 由慢到快，且都在合理区间（太慢没意义、太快看不清）
        for (i in 2..5) assertTrue(AutoScroll.dpPerSec(i) > AutoScroll.dpPerSec(i - 1))
        assertTrue(AutoScroll.dpPerSec(1) >= 10)
        assertTrue(AutoScroll.dpPerSec(5) <= 400)
    }

    @Test
    fun pixelsFollowElapsedTime() {
        // 中档 58dp/s、density 3 → 174 px/s；过 100ms 应滚约 17px
        val p = AutoScroll.pxFor(3, density, 100)
        assertEquals(17, p)
        // 同样时长、翻倍耗时 → 翻倍距离（速度恒定）
        assertEquals(p * 2, AutoScroll.pxFor(3, density, 200))
        // 一整秒 ≈ 174px
        assertEquals(174, AutoScroll.pxFor(3, density, 1000))
    }

    @Test
    fun droppedFramesDoNotSlowItDown() {
        // 掉帧（一帧 100ms）与顺畅（10 帧 ×10ms）走的总距离必须一致
        val dropped = AutoScroll.pxFor(4, density, 100)
        val smooth = (1..10).sumOf { AutoScroll.pxFor(4, density, 10) }
        assertEquals("总距离应当一致（允许取整误差）", dropped.toFloat(), smooth.toFloat(), 10f)
    }

    @Test
    fun densityMatters() {
        // 同样的 dp/s，在高密度屏上要走更多像素，视觉速度才一致
        val low = AutoScroll.pxFor(3, 1f, 1000)
        val high = AutoScroll.pxFor(3, 4f, 1000)
        assertEquals(4f, high.toFloat() / low, 0.01f)
    }

    @Test
    fun degenerateInputsAreZero() {
        assertEquals(0, AutoScroll.pxFor(0, density, 100))      // 关闭
        assertEquals(0, AutoScroll.pxFor(3, density, 0))        // 没耗时
        assertEquals(0, AutoScroll.pxFor(3, density, -5))
        assertEquals(0, AutoScroll.pxFor(3, 0f, 100))           // 密度非法
        assertEquals(0, AutoScroll.pxFor(99, density, 100))     // 档位越界
    }

    @Test
    fun alwaysMovesAtLeastOnePixelWhenOn() {
        // 极小的时间片也不能算出 0（否则会"卡住不动"）
        assertTrue(AutoScroll.pxFor(1, density, 1) >= 1)
    }

    @Test
    fun secondsPerScreenMatchesIntuition() {
        // 一屏 2160px、中档 174px/s → 约 12 秒一屏
        assertEquals(12, AutoScroll.secondsPerScreen(3, 2160, density))
        assertEquals(0, AutoScroll.secondsPerScreen(0, 2160, density))
        assertEquals(0, AutoScroll.secondsPerScreen(3, 0, density))
    }
}
