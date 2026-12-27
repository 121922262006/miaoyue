package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 条漫自动判定。
 *
 * 关键立场：**宁可漏判（让用户手动切），也不要误判** —— 误判会把一本页漫的阅读模式改掉，
 * 用户下次打开发现"怎么变了"，打扰远大于省一次手动切换。所以样本不足一律不下结论。
 */
class WebtoonDetectorTest {

    private fun page(w: Int, h: Int) = ImageSize.Size(w, h)

    /** 常见页漫：约 1.4 比例 */
    private fun mangaPage() = page(1400, 2000)

    /** 常见条漫：约 4~8 比例 */
    private fun stripPage() = page(800, 4800)

    @Test
    fun detectsLongStripFromSamples() {
        val sizes = List(5) { stripPage() }
        assertTrue(WebtoonDetector.isLongStrip(sizes))
    }

    @Test
    fun normalMangaIsNotLongStrip() {
        assertFalse(WebtoonDetector.isLongStrip(List(5) { mangaPage() }))
        // 略高的页面（1.8）也不该被判成条漫
        assertFalse(WebtoonDetector.isLongStrip(List(5) { page(1000, 1800) }))
    }

    @Test
    fun oneOddCoverDoesNotFlipTheVerdict() {
        // 条漫的第一页常常是方形的封面/广告：用中位数就不会被带偏
        val sizes = listOf(page(1200, 1200), stripPage(), stripPage(), stripPage(), stripPage())
        assertTrue(WebtoonDetector.isLongStrip(sizes))
        // 反过来：页漫里夹一张长图，也不该被判成条漫
        val manga = listOf(page(1200, 1200), mangaPage(), stripPage(), mangaPage(), mangaPage())
        assertFalse(WebtoonDetector.isLongStrip(manga))
    }

    @Test
    fun tooFewSamplesMeansNoVerdict() {
        assertFalse("只有 1 页不下结论", WebtoonDetector.isLongStrip(listOf(stripPage())))
        assertFalse(WebtoonDetector.isLongStrip(listOf(stripPage(), stripPage())))
        assertTrue("刚好 3 页可以判", WebtoonDetector.isLongStrip(List(3) { stripPage() }))
        assertFalse(WebtoonDetector.isLongStrip(emptyList()))
    }

    @Test
    fun unreadablePagesAreIgnoredNotCountedAsSamples() {
        // 读不出尺寸的页不算样本：否则 5 页里 3 页读不出就"样本充足"了，其实只有 2 页
        val sizes = listOf(stripPage(), stripPage(), null, null, null)
        assertFalse(WebtoonDetector.isLongStrip(sizes))
        val sizes2 = listOf(stripPage(), stripPage(), stripPage(), null, null)
        assertTrue(WebtoonDetector.isLongStrip(sizes2))
    }

    @Test
    fun zeroSizedPagesAreIgnored() {
        val sizes = listOf(page(0, 0), page(0, 100), stripPage(), stripPage(), stripPage())
        assertTrue(WebtoonDetector.isLongStrip(sizes))
    }

    @Test
    fun onlyFirstPagesAreSampled() {
        // 第 1 页是封面、之后是条漫：只看前 5 页时样本里条漫占多数
        val sizes = listOf(mangaPage(), stripPage(), stripPage(), stripPage(), stripPage()) +
            List(50) { mangaPage() }
        assertTrue("只看前几页", WebtoonDetector.isLongStrip(sizes))
        assertFalse("把后面 50 页页漫也算进来就不该判条漫", WebtoonDetector.isLongStrip(sizes, maxPages = 55))
    }

    @Test
    fun thresholdBoundary() {
        // 恰好越过阈值（2.2）
        assertTrue(WebtoonDetector.isLongStrip(List(3) { page(1000, 2200) }))
        assertFalse(WebtoonDetector.isLongStrip(List(3) { page(1000, 2100) }))
    }

    @Test
    fun sampleIndexesCoverShortBooks() {
        assertEquals(listOf(0, 1, 2), WebtoonDetector.sampleIndexes(3))
        assertEquals(emptyList<Int>(), WebtoonDetector.sampleIndexes(0))
        assertEquals(listOf(0, 1, 2, 3, 4), WebtoonDetector.sampleIndexes(100))
    }

    /** R31：非法抽样上限（0/负数）不能抛异常，按“不下结论/不抽样”处理。 */
    @Test
    fun nonPositiveMaxPagesIsSafe() {
        val strips = List(3) { stripPage() }
        assertFalse(WebtoonDetector.isLongStrip(strips, 0))
        assertFalse(WebtoonDetector.isLongStrip(strips, -1))
        assertEquals(emptyList<Int>(), WebtoonDetector.sampleIndexes(3, 0))
        assertEquals(emptyList<Int>(), WebtoonDetector.sampleIndexes(3, -2))
    }
}
