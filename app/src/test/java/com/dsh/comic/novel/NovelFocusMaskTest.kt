package com.dsh.comic.novel

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * R73 / D-11：专注模式上下遮罩的纯几何契约。
 *
 * 为什么值得测：遮罩比例直接决定「文字会不会被压暗盖住」。
 * 拖过界 / 存储被改脏（手改备份、旧版本残留）时，如果不在纯函数里夹住，
 * 两条遮罩可能叠在一起把整屏盖黑，或者把阅读带压到看不见 —— 在 UI 上很难肉眼发现边界条件。
 */
class NovelFocusMaskTest {

    // ---------------- clampPair ----------------

    @Test
    fun `默认与合法值原样通过`() {
        assertEquals(15 to 15, NovelFocusMask.clampPair(15, 15))
        assertEquals(0 to 0, NovelFocusMask.clampPair(0, 0))
        assertEquals(45 to 35, NovelFocusMask.clampPair(45, 35))
        assertEquals("45+35=80 正好到上限仍合法", 80, NovelFocusMask.clampPair(45, 35).let { it.first + it.second })
    }

    @Test
    fun `单侧越界被夹到 0 到 45`() {
        assertEquals(45 to 10, NovelFocusMask.clampPair(99, 10))
        assertEquals(45 to 10, NovelFocusMask.clampPair(46, 10))
        assertEquals(10 to 0, NovelFocusMask.clampPair(10, -8))
        assertEquals(0 to 45, NovelFocusMask.clampPair(-1, 80))
    }

    @Test
    fun `两层之和超 80 时收缩下遮罩`() {
        assertEquals(45 to 35, NovelFocusMask.clampPair(45, 45))
        assertEquals(40 to 40, NovelFocusMask.clampPair(40, 45))
        assertEquals(0 to 45, NovelFocusMask.clampPair(0, 45))
        val (t, b) = NovelFocusMask.clampPair(60, 60)
        assertEquals(45 to 35, t to b)
        assertEquals("无论如何都留出至少 20% 阅读带", true, t + b <= NovelFocusMask.MAX_SUM_PERCENT)
    }

    // ---------------- 像素换算 ----------------

    @Test
    fun `像素高度按比例向下取整且高度非法时为零`() {
        assertEquals(0, NovelFocusMask.topPx(0, 15))
        assertEquals(0, NovelFocusMask.bottomPx(-100, 15))
        assertEquals(150, NovelFocusMask.topPx(1000, 15))
        assertEquals(300, NovelFocusMask.bottomPx(2000, 15))
        assertEquals(0, NovelFocusMask.topPx(1000, 0))
        assertEquals("越界比例同样被夹", 450, NovelFocusMask.topPx(1000, 120))
        assertEquals("向下取整：999*10/100 = 99", 99, NovelFocusMask.topPx(999, 10))
    }

    // ---------------- grab ----------------

    @Test
    fun `命中上边界与下边界的热区`() {
        val h = 1000
        // top 15% → y=150；bottom 15% → 下沿起点 y=850
        assertEquals(NovelFocusMask.WHICH_TOP, NovelFocusMask.grab(150, h, 15, 15, 60))
        assertEquals(NovelFocusMask.WHICH_TOP, NovelFocusMask.grab(200, h, 15, 15, 60))
        assertEquals(NovelFocusMask.WHICH_TOP, NovelFocusMask.grab(100, h, 15, 15, 60))
        assertEquals(NovelFocusMask.WHICH_BOTTOM, NovelFocusMask.grab(850, h, 15, 15, 60))
        assertEquals(NovelFocusMask.WHICH_BOTTOM, NovelFocusMask.grab(810, h, 15, 15, 60))
        assertEquals(NovelFocusMask.WHICH_BOTTOM, NovelFocusMask.grab(900, h, 15, 15, 60))
    }

    @Test
    fun `远离边界的触摸不归遮罩管`() {
        val h = 1000
        assertEquals(NovelFocusMask.WHICH_NONE, NovelFocusMask.grab(500, h, 15, 15, 60))
        assertEquals(NovelFocusMask.WHICH_NONE, NovelFocusMask.grab(211, h, 15, 15, 60))
        assertEquals(NovelFocusMask.WHICH_NONE, NovelFocusMask.grab(789, h, 15, 15, 60))
        // 高度非法 / 负热区：一律不命中
        assertEquals(NovelFocusMask.WHICH_NONE, NovelFocusMask.grab(0, 0, 15, 15, 60))
        assertEquals(NovelFocusMask.WHICH_NONE, NovelFocusMask.grab(150, h, 15, 15, -1))
    }

    @Test
    fun `两条边界都命中时取更近的一边`() {
        // 上 40% 下 40% → 上沿 y=400、下沿起点 y=600；热区 250 → 中间 y=500 两边都命中
        val h = 1000
        assertEquals(NovelFocusMask.WHICH_TOP, NovelFocusMask.grab(480, h, 40, 40, 250))
        assertEquals(NovelFocusMask.WHICH_BOTTOM, NovelFocusMask.grab(520, h, 40, 40, 250))
        // 0% 遮罩：边界线在屏幕顶端 / 底端，仍可拖出来
        assertEquals(NovelFocusMask.WHICH_TOP, NovelFocusMask.grab(10, h, 0, 0, 60))
        assertEquals(NovelFocusMask.WHICH_BOTTOM, NovelFocusMask.grab(990, h, 0, 0, 60))
    }

    // ---------------- dragTo ----------------

    @Test
    fun `拖上边界按 y 占屏高换算并夹取`() {
        val h = 1000
        assertEquals(25 to 15, NovelFocusMask.dragTo(NovelFocusMask.WHICH_TOP, 250, h, 15, 15))
        assertEquals(0 to 15, NovelFocusMask.dragTo(NovelFocusMask.WHICH_TOP, -50, h, 15, 15))
        // y 超出视图底部：先夹到屏高，再被单侧上限 45% 夹住
        assertEquals(45 to 15, NovelFocusMask.dragTo(NovelFocusMask.WHICH_TOP, 5000, h, 15, 15))
        // 上边界拉到 45% 而下方已 40%：之和 85 → 下遮罩被收到 35
        assertEquals(45 to 35, NovelFocusMask.dragTo(NovelFocusMask.WHICH_TOP, 450, h, 15, 40))
    }

    @Test
    fun `拖下边界按剩余高度换算并夹取`() {
        val h = 1000
        assertEquals(15 to 30, NovelFocusMask.dragTo(NovelFocusMask.WHICH_BOTTOM, 700, h, 15, 15))
        assertEquals(15 to 0, NovelFocusMask.dragTo(NovelFocusMask.WHICH_BOTTOM, 1500, h, 15, 15))
        assertEquals(15 to 45, NovelFocusMask.dragTo(NovelFocusMask.WHICH_BOTTOM, -100, h, 15, 15))
        // 下边界往下拉过 45%（y=500 → 50%）被上限夹到 45
        assertEquals(15 to 45, NovelFocusMask.dragTo(NovelFocusMask.WHICH_BOTTOM, 500, h, 15, 15))
    }

    @Test
    fun `非法 which 或高度为零时原样返回`() {
        assertEquals(15 to 15, NovelFocusMask.dragTo(NovelFocusMask.WHICH_NONE, 300, 1000, 15, 15))
        assertEquals(15 to 15, NovelFocusMask.dragTo(NovelFocusMask.WHICH_TOP, 300, 0, 15, 15))
        // 原值本身越界时也会被钳位
        assertEquals(45 to 35, NovelFocusMask.dragTo(NovelFocusMask.WHICH_NONE, 0, 1000, 90, 90))
    }

    // ---------------- 常量 ----------------

    @Test
    fun `常量关系自洽`() {
        assertEquals("上限保证两层之和夹取后仍非负", true, NovelFocusMask.MAX_SUM_PERCENT >= NovelFocusMask.MAX_PERCENT)
        assertEquals("默认两层之和不超过上限", true, NovelFocusMask.DEFAULT_TOP + NovelFocusMask.DEFAULT_BOTTOM <= NovelFocusMask.MAX_SUM_PERCENT)
        assertEquals("默认值本身合法", NovelFocusMask.DEFAULT_TOP to NovelFocusMask.DEFAULT_BOTTOM, NovelFocusMask.clampPair(NovelFocusMask.DEFAULT_TOP, NovelFocusMask.DEFAULT_BOTTOM))
        assertEquals("默认值落在设置档位（0..45 步进 5）里", 0, NovelFocusMask.DEFAULT_TOP % 5)
        assertEquals(0, NovelFocusMask.DEFAULT_BOTTOM % 5)
    }
}
