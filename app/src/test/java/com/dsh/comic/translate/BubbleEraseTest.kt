package com.dsh.comic.translate

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 译文覆盖渲染的**底色/擦除**回归 —— 2026-11-14 真机截图。
 *
 * 起因（用户原话）：
 * - 「翻译后有的字体太小难以看清」
 * - 「有的直接用白框覆盖原对话框，导致漫画细节被遮挡」
 * - 「白框互相覆盖，导致已经翻译过的文本被遮挡」
 *
 * 三条里前两条都能在截图里量出来：
 * 1. 白块的 RGB 是 `(248,248,248)` —— 正是 [BubbleRenderer] 里 5bit 量化的底色；
 * 2. 白块边界是**直角**（`setPixels` 的矩形），不是 `drawRoundRect` 的圆角。
 *
 * 据此定位到旧 [BubbleRenderer.eraseText] 的两步阈值：
 * `flat = 底色×0.85` 刷 `[0.85,1.0]`、`ink = 底色×0.92` 刷 `[0,0.92)`，
 * 并集覆盖整个亮度区间 —— 等于无条件把**整个 OCR 框**刷成底色。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BubbleEraseTest {

    /** 旧实现量化出来的白：255 → 248，铺在 255 的纸面上就是一块浅灰矩形。 */
    private val quantizedWhite = Color.rgb(248, 248, 248)

    @Test
    fun `擦原文只擦墨迹 亮像素一个都不许动`() {
        val bmp = Bitmap.createBitmap(80, 60, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.WHITE)
        // 一条黑色笔画
        for (x in 10..70) bmp.setPixel(x, 30, Color.BLACK)
        val rect = Rect(0, 0, 80, 60)

        BubbleRenderer.eraseText(bmp, rect, quantizedWhite)

        // 笔画被填成底色（这是要的）
        assertEquals(quantizedWhite, bmp.getPixel(40, 30))
        // 关键回归：远离笔画的纸面必须还是 255。
        // 旧实现会把它"归一化"成 248 —— 于是整个框变成一个看得见的浅灰矩形。
        assertEquals(255, Color.red(bmp.getPixel(5, 5)))
        assertEquals(255, Color.red(bmp.getPixel(75, 55)))
        assertEquals(255, Color.red(bmp.getPixel(40, 5)))
    }

    @Test
    fun `底块只盖文字 框内远离文字的空白保持纸面颜色`() {
        val src = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
        src.eraseColor(Color.WHITE)
        // 竖长条气泡：宽 100、高 300 —— 典型的"必须撑开"形状
        val b = Bubble(
            rect = Rect(50, 50, 150, 350),
            text = "ああああ",
            lines = emptyList(),
            vertical = true,
        )

        val out = BubbleRenderer.renderPage(src, listOf(b), mapOf("ああああ" to "译文"))
        assertNotNull(out)

        // 文字块在框中间，框顶部（y≈60）必须原样是纸面的 255。
        // 旧实现里 eraseText 会把整框刷成 248，底块又铺满整框高度，这里必然不是 255。
        assertEquals(255, Color.red(out!!.getPixel(60, 60)))
        assertEquals(255, Color.red(out.getPixel(140, 60)))
        assertEquals(255, Color.red(out.getPixel(60, 340)))
    }

    @Test
    fun `看得清的字号门槛 明显高于几何下限`() {
        // 2048 页面：几何下限 18.4px，但缩到 1080 屏宽只剩 9.7px —— 就是糊字的来源
        assertEquals(18.432f, BubbleRenderer.minFontSize(2048f), 0.001f)
        assertEquals(43.008f, BubbleRenderer.comfortFontSize(2048f), 0.001f)
        assertTrue(
            "可读目标必须高于几何下限，否则二分退到 minSize 也算过关",
            BubbleRenderer.comfortFontSize(2048f) > BubbleRenderer.minFontSize(2048f) * 2f,
        )
        // 1080 页面：兜底字号 15.1px，缩到屏宽约 15px，勉强能读
        assertTrue(BubbleRenderer.hardMinFontSize(1080f) >= 15f)
    }
}
