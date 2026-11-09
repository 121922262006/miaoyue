package com.dsh.comic.translate

import android.graphics.Rect
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 「塞得下」不等于「读得顺」—— 2026-11-10 真机截图回归。
 *
 * 起因：`3948727-[fu-ta] SUCCUDOKI!` 第 17 页，「笨拙但是如果用手的话，
 * 应该会勃起吧」被排成每行 3~4 字、五六行堆成方块。旧 `fits()` 判它
 * **通过**（高度够、宽度够、avg 3 字/行 > 1.6），所以撑开分支根本不走。
 *
 * 本类钉住三件事：
 * 1. 纯几何判据 [BubbleRenderer.fits] 的旧契约不变（[BubbleLayoutTest] 那组用例不动）；
 * 2. 新增的 [BubbleRenderer.fitsReadable] 会把这种碎字判掉；
 * 3. **撑开之后**的二分同样受它约束 —— 否则框变宽了、字号又被放大回去，
 *    碎字在宽框里原样复活（第一版只改触发条件时真机踩到的坑）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BubbleReadabilityTest {

    /** 真机窄框：2048 页面上的 60×400，最小字号 18.432。 */
    private val narrow = Rect(0, 0, 60, 400)
    private val longLine = "笨拙但是如果用手的话，应该会勃起吧"
    private val min2048 = BubbleRenderer.minFontSize(2048f)

    @Test
    fun `截图样本 几何塞得下但行宽不可读`() {
        assertTrue("旧判据确实会放行碎字（这是要修的 bug，不是测试写错）",
            BubbleRenderer.fits(longLine, narrow, min2048, false))
        assertFalse("新判据必须挡掉 3 字/行",
            BubbleRenderer.fitsReadable(longLine, narrow, min2048, false))
    }

    @Test
    fun `撑开后的宽框 可读且能放大字号`() {
        val wide = widen(narrow, longLine, min2048)
        assertTrue(wide.width() > narrow.width() * 2)
        assertTrue("撑开后在最小字号下可读",
            BubbleRenderer.fitsReadable(longLine, wide, min2048, false))
        assertTrue("撑开后能找到更大的字号",
            BubbleRenderer.fitsReadable(longLine, wide, 30f, false))
    }

    @Test
    fun `撑开后字号放大过头 仍会被行宽下限挡住`() {
        val wide = widen(narrow, longLine, min2048)
        // 60px 字号在这个宽度下每行只能放 5~6 字，但高度余量大，纯 fits 会放行
        assertTrue(BubbleRenderer.fits(longLine, wide, 60f, false))
        assertFalse("关键回归：可读性约束在撑开后的二分里也必须生效",
            BubbleRenderer.fitsReadable(longLine, wide, 60f, false))
    }

    @Test
    fun `短句豁免 不为凑字数而撑开`() {
        val strip = Rect(736, 289, 764, 482)   // 真机 28×193，页面 900
        val min900 = BubbleRenderer.minFontSize(900f)
        assertTrue(BubbleRenderer.fits("又来了员", strip, min900, false))
        assertTrue("4 个字本来一行就写完，不该被判成不可读",
            BubbleRenderer.fitsReadable("又来了员", strip, min900, false))
    }

    @Test
    fun `竖排译文不受横排行宽约束`() {
        val strip = Rect(736, 289, 764, 482)
        val min900 = BubbleRenderer.minFontSize(900f)
        assertTrue(BubbleRenderer.fits("また負けた", strip, min900, true))
        assertTrue(BubbleRenderer.fitsReadable("また負けた", strip, min900, true))
    }

    @Test
    fun `正常宽气泡两种判据都放行`() {
        val roomy = Rect(100, 100, 500, 300)
        assertTrue(BubbleRenderer.fits(longLine, roomy, 20f, false))
        assertTrue(BubbleRenderer.fitsReadable(longLine, roomy, 20f, false))
    }

    @Test
    fun `竖长条形状仍强制撑开 与行宽判据互补`() {
        assertTrue(
            BubbleRenderer.needsWidenForHorizontalZh(
                Rect(736, 200, 806, 700), vertical = true, useVertical = false
            )
        )
        assertFalse(
            BubbleRenderer.needsWidenForHorizontalZh(
                Rect(100, 100, 500, 300), vertical = false, useVertical = false
            )
        )
    }

    /** 复刻 drawText 撑开分支的宽度算法，供上面的用例复算。 */
    private fun widen(rect: Rect, text: String, size: Float): Rect {
        val pad = maxOf(6f, size * 0.6f)
        val needW = BubbleRenderer.wrap(text, Float.MAX_VALUE, size)
            .maxOf { BubbleRenderer.measure(it, size) }
        val halfW = maxOf(rect.width() / 2f, needW / 2f + pad)
        val cx = rect.exactCenterX()
        return Rect((cx - halfW).toInt(), rect.top, (cx + halfW).toInt(), rect.bottom)
    }
}
