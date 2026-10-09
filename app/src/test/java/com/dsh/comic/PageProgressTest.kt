package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 页内进度（条漫"读到一半退出再回来还在原处"）。
 *
 * 重点：
 * - 存的是**比例**，所以同一本书在不同分辨率/不同手机上恢复的位置一致；
 * - 换算要能往返（保存→恢复 得到同一个位置）；
 * - 边界：刚好在页顶不记偏移、读到底不能溢出到下一页。
 */
class PageProgressTest {

    @Test
    fun offsetIsNegativeBecauseItMeansScrolledIn() {
        // 读到 30%，item 高 9600 → 需要把 item 顶部往上推 2880
        assertEquals(-2880, PageProgress.offsetPxFor(0.3f, 9600))
        assertEquals(0, PageProgress.offsetPxFor(0f, 9600))
    }

    @Test
    fun roundTripKeepsThePosition() {
        // 保存→恢复 必须回到原处（这是这个功能唯一要保证的事）
        for (r in listOf(0f, 0.05f, 0.3f, 0.5f, 0.9f, 0.98f)) {
            val h = 9600
            val offset = PageProgress.offsetPxFor(r, h)
            val back = PageProgress.ratioFor(offset, h)
            assertEquals("比例 $r 往返不一致", r, back, 0.001f)
        }
    }

    @Test
    fun differentResolutionsMapToSameRatio() {
        // 1080 宽时高 9600，1440 宽时高 12800 —— 比例必须一致
        val r = 0.4f
        val p1080 = PageProgress.ratioFor(PageProgress.offsetPxFor(r, 9600), 9600)
        val p1440 = PageProgress.ratioFor(PageProgress.offsetPxFor(r, 12800), 12800)
        assertEquals(p1080, p1440, 0.001f)
        assertEquals(r, p1080, 0.001f)
    }

    @Test
    fun neverRestoresAtTheVeryBottom() {
        // 1.0 等于"已经到底"，会表现得像下一页；夹到 0.98
        assertEquals(-9408, PageProgress.offsetPxFor(1.0f, 9600))
        assertEquals(PageProgress.MAX_RATIO, PageProgress.ratioFor(-20000, 9600), 0.0001f)
    }

    @Test
    fun scrollingUpOrOverscrollGivesZero() {
        // item 顶部在列表顶之下（还没滚进去）→ 没有页内偏移
        assertEquals(0f, PageProgress.ratioFor(120, 9600), 0.0001f)
        assertEquals(0f, PageProgress.ratioFor(0, 9600), 0.0001f)
    }

    @Test
    fun degenerateInputsAreSafe() {
        assertEquals(0, PageProgress.offsetPxFor(0.5f, 0))
        assertEquals(0f, PageProgress.ratioFor(-500, 0), 0.0001f)
        assertEquals(0, PageProgress.offsetPxFor(-1f, 9600))       // 负比例按 0 处理
        assertFalse(PageProgress.isMeaningful(1000, 0))
    }

    @Test
    fun onlyTallPagesAreWorthRemembering() {
        // 一屏一页的页漫：比例永远是 0，没必要记录
        assertFalse(PageProgress.isMeaningful(720, 720))
        assertFalse(PageProgress.isMeaningful(800, 720))
        // 条漫页（8 屏）显然值得
        assertTrue(PageProgress.isMeaningful(9600, 720))
    }
}
