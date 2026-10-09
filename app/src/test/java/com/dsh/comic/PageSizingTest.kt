package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 连续滚动下的占位高度（条漫"不跳"的关键）。
 *
 * 边界都是真实会遇到的：普通页漫不能被撑高（否则快速翻页变成长滚动）、
 * 尺寸未知时要退回原行为、异常长宽比要有上限兜住。
 */
class PageSizingTest {

    private val w = 1080

    private fun strip(h: Int) = ImageSize.Size(800, h)
    private fun mangaPage() = ImageSize.Size(1400, 2000)

    @Test
    fun longStripPageExpandsToItsFullHeight() {
        // 800x4800 → 比例 6 → 1080 宽时高 6480
        val h = PageSizing.itemHeight(strip(4800), w, continuous = true, fitWidth = true)
        assertTrue(PageSizing.isSeamless(h))
        assertEquals(6480, h)
    }

    @Test
    fun normalMangaPageStaysOneScreen() {
        // 页漫必须是"一屏一页"，撑高会毁掉翻页手感
        assertEquals(
            PageSizing.MATCH_PARENT,
            PageSizing.itemHeight(mangaPage(), w, continuous = true, fitWidth = true)
        )
    }

    @Test
    fun onlyAppliesToContinuousFitWidth() {
        // 翻页模式（ViewPager2）里 item 必须是一屏
        assertEquals(
            PageSizing.MATCH_PARENT,
            PageSizing.itemHeight(strip(4800), w, continuous = false, fitWidth = true)
        )
        // 适高/整屏模式下，长条页也不该撑高（高度由屏幕决定）
        assertEquals(
            PageSizing.MATCH_PARENT,
            PageSizing.itemHeight(strip(4800), w, continuous = true, fitWidth = false)
        )
    }

    @Test
    fun unknownSizeFallsBackToOldBehaviour() {
        assertEquals(PageSizing.MATCH_PARENT, PageSizing.itemHeight(null, w, true, true))
        // 宽为 0 的坏数据
        assertEquals(PageSizing.MATCH_PARENT, PageSizing.itemHeight(ImageSize.Size(0, 100), w, true, true))
        // 宽度还没测量出来（onBind 时 viewWidth 可能为 0）
        assertEquals(PageSizing.MATCH_PARENT, PageSizing.itemHeight(strip(4800), 0, true, true))
    }

    @Test
    fun thresholdMatchesTheDetector() {
        // 阈值两侧（比例 2.2 刚好算长条）
        assertEquals(PageSizing.LONG_STRIP_RATIO, WebtoonDetector.LONG_STRIP_RATIO, 0.0001f)
        val just = ImageSize.Size(1000, 2200)
        assertTrue(PageSizing.isSeamless(PageSizing.itemHeight(just, w, true, true)))
        val below = ImageSize.Size(1000, 2100)
        assertFalse(PageSizing.isSeamless(PageSizing.itemHeight(below, w, true, true)))
    }

    @Test
    fun absurdRatioIsCapped() {
        // 比例 100 的怪图不能撑出天价高度
        val h = PageSizing.itemHeight(ImageSize.Size(100, 10000), w, true, true)
        assertEquals(PageSizing.MAX_HEIGHT_PX, h)
    }

    @Test
    fun heightScalesWithWidth() {
        val a = PageSizing.itemHeight(strip(4800), 720, true, true)
        val b = PageSizing.itemHeight(strip(4800), 1440, true, true)
        assertEquals(2.0f, b.toFloat() / a, 0.01f)
    }
}
