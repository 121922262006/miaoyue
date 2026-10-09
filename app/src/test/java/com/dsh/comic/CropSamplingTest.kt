package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 裁边缩略图的缩放策略。
 *
 * 这一条是**实测出来的**：长条页原来按"最长边缩到 256"，800×6000 变成 34×256，
 * 左右各 10px 的留白只剩 0.4 像素，列检测失效 → 长条页的白边裁不掉。
 * 改成按宽度缩之后才有意义，同时用像素上限防止极端条漫申请过大数组。
 */
class CropSamplingTest {

    private val stripRatio = PageSizing.LONG_STRIP_RATIO

    @Test
    fun normalPageUsesLongestSide() {
        // 1400x2000 普通页 → 最长边 256（即 2000→256）
        val s = CropSampling.thumbScale(1400, 2000, longStrip = false)
        assertEquals(256f, 2000 * s, 1f)
        assertTrue(1400 * s <= 256f)
    }

    @Test
    fun smallPageIsNotUpscaled() {
        // 比上限还小的一页：不放大也不缩小
        assertEquals(1f, CropSampling.thumbScale(200, 200, longStrip = false), 0.0001f)
        assertEquals(1f, CropSampling.thumbScale(120, 180, longStrip = true), 0.0001f)
        // 只要最长边超上限就等比缩小（普通页规则），但**绝不放大**
        val s = CropSampling.thumbScale(200, 300, longStrip = false)
        assertTrue("只能是缩小：$s", s < 1f && s > 0f)
        assertEquals(256f, 300 * s, 1f)
    }

    @Test
    fun stripPageScalesByWidthSoVerticalMarginsStayVisible() {
        // 800x6000：按宽度缩到 256 → 缩略图 256x1920；左右各 10px 的留白变成 3.2px（可判）
        val s = CropSampling.thumbScale(800, 6000, longStrip = true)
        val tw = 800 * s
        val th = 6000 * s
        assertEquals(256f, tw, 1f)
        assertEquals(1920f, th, 5f)
        assertTrue("左右留白必须有 ≥2 像素", 10 * s >= 2f)
    }

    @Test
    fun extremeStripIsCappedByPixelBudget() {
        // 800x20000 条漫：按宽度缩会得到 256x6400（160 万像素，可接受）
        val s = CropSampling.thumbScale(800, 20000, longStrip = true)
        val pixels = (800 * s).toDouble() * (20000 * s)
        assertTrue("像素数不能超上限", pixels <= CropSampling.MAX_PIXELS * 1.02)
        // 更极端：完全不缩会导致几十 MB，必须被压下来
        val s2 = CropSampling.thumbScale(4000, 100000, longStrip = true)
        val pixels2 = (4000 * s2).toDouble() * (100000 * s2)
        assertTrue("超长页也要压到上限内", pixels2 <= CropSampling.MAX_PIXELS * 1.02)
        assertTrue("而且仍然要有一定宽度", 4000 * s2 >= 32f)
    }

    @Test
    fun neverReturnsZeroOrGarbage() {
        for ((w, h) in listOf(0 to 100, 100 to 0, -5 to 20, 1 to 1, 100000 to 100000)) {
            val s = CropSampling.thumbScale(w, h, longStrip = true)
            assertTrue("($w,$h) 的缩放必须为正且 ≤1：$s", s > 0f && s <= 1f)
        }
    }

    @Test
    fun thresholdMatchesTheRestOfTheCode() {
        // 与 PageSizing / WebtoonDetector 用同一个阈值，避免"三处各写一个数"
        assertEquals(2.2f, stripRatio, 0.0001f)
        val strip = ImageSize.Size(800, 6000)
        assertTrue(strip.ratio >= stripRatio)
        val page = ImageSize.Size(1400, 2000)
        assertTrue(page.ratio < stripRatio)
    }
}
