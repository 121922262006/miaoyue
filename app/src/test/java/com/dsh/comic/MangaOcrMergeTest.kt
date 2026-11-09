package com.dsh.comic

import android.graphics.Rect
import com.dsh.comic.translate.Bubble
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 气泡碎片合并的定向测试（2026-10-20 真机实测驱动）。
 *
 * ★ 为什么需要：
 *   ML Kit 的 `TextBlock` 是它自己的段落判定，**不是气泡级分组**。气泡里两行
 *   文字只要行距稍大就会被拆成两个 block，`recognize()` 按 block 建 Bubble，
 *   于是一个气泡变成两个语义单元，译文跟着被劈开：
 *   `"佐藤さん、 ちょっと"` → "佐藤同学，可以"、`"来てくれないか。"` → "来一下吗？"
 *   译文没错但句子是断的。本文件把 [MangaOcr.mergeFragments] 的判据钉住。
 *
 * 坐标全部取自真机实测（jp_fit.cbz 第 1 页），不是编的。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MangaOcrMergeTest {

    private fun bubble(
        l: Int, t: Int, r: Int, b: Int,
        text: String,
        vertical: Boolean = false,
    ) = Bubble(rect = Rect(l, t, r, b), text = text, lines = listOf(text), vertical = vertical)

    @Test
    fun `同气泡的两行合并成一句`() {
        // 实测：同一个椭圆气泡里的两行
        val line1 = bubble(778, 254, 972, 354, "佐藤さん、 ちょっと")
        val line2 = bubble(689, 369, 1058, 418, "来てくれないか。")
        val out = MangaOcr.mergeFragments(listOf(line1, line2))
        assertEquals(1, out.size)
        assertEquals("佐藤さん、 ちょっと来てくれないか。", out[0].text)
        // 逐行信息必须保留 —— 渲染排版要靠它
        assertEquals(listOf("佐藤さん、 ちょっと", "来てくれないか。"), out[0].lines)
        // 并集矩形：左上取最小、右下取最大
        assertEquals(Rect(689, 254, 1058, 418), out[0].rect)
    }

    @Test
    fun `气泡间距大时不合并`() {
        // 实测：第 1 个气泡的最后一行 vs 第 3 个气泡的第一行，垂直差 818px
        val a = bubble(689, 369, 1058, 418, "来てくれないか。")
        val c = bubble(766, 1236, 936, 1290, "それは")
        assertEquals(2, MangaOcr.mergeFragments(listOf(a, c)).size)
    }

    @Test
    fun `垂直相邻但水平错开的是两个气泡`() {
        // 上下贴着，但左右完全不重叠 —— 是并排的两个气泡，不能粘
        val a = bubble(100, 500, 400, 560, "ああ")
        val c = bubble(700, 570, 1000, 630, "いい")
        assertEquals(2, MangaOcr.mergeFragments(listOf(a, c)).size)
    }

    @Test
    fun `横排与竖排不合并`() {
        val a = bubble(100, 500, 400, 560, "ああ", vertical = false)
        val c = bubble(100, 570, 400, 630, "いい", vertical = true)
        assertEquals(2, MangaOcr.mergeFragments(listOf(a, c)).size)
    }

    @Test
    fun `竖排按从右往左的顺序合并`() {
        // 竖排：右列先读，左列后读。排序方向反了会拼成"いいああ"
        val right = bubble(400, 100, 460, 500, "ああ", vertical = true)
        val left = bubble(330, 100, 390, 500, "いい", vertical = true)
        val out = MangaOcr.mergeFragments(listOf(left, right))
        assertEquals(1, out.size)
        assertEquals("ああいい", out[0].text)
    }

    @Test
    fun `三行连续合并成一句`() {
        val a = bubble(700, 100, 1000, 160, "いち")
        val b = bubble(700, 175, 1000, 235, "にい")
        val c = bubble(700, 250, 1000, 310, "さん")
        val out = MangaOcr.mergeFragments(listOf(c, a, b))
        assertEquals(1, out.size)
        assertEquals("いちにいさん", out[0].text)
        assertEquals(3, out[0].lines.size)
    }

    @Test
    fun `空列表与单块原样返回`() {
        assertEquals(0, MangaOcr.mergeFragments(emptyList()).size)
        val one = bubble(0, 0, 10, 10, "あ")
        val out = MangaOcr.mergeFragments(listOf(one))
        assertEquals(1, out.size)
        assertEquals("あ", out[0].text)
    }

    /**
     * ★ 2026-11-10 真机量化驱动的回归：**中间夹一个无关块，不能打断合并**。
     *
     * 5 页样本里合并后仍有 8 对块满足同气泡判据，真机表现就是
     * 「こういう風に、いじれば / いいのか?」被拆成两块各译一遍。
     * 旧实现只跟 `out.last()` 比一次，中间插进 B 之后，A 和 C 永远轮不到比较。
     */
    @Test
    fun `中间夹一个无关块时 两侧仍能合并`() {
        // 竖排：右列 A、左列 C 是同一气泡的两列；B 是另一个气泡的块，centerX 正好夹在中间
        val a = bubble(400, 100, 460, 500, "ああ", vertical = true)
        val c = bubble(330, 100, 390, 500, "いい", vertical = true)
        val b = bubble(395, 600, 455, 700, "うう", vertical = true)

        val out = MangaOcr.mergeFragments(listOf(a, b, c))
        assertEquals(2, out.size)
        // A 与 C 必须粘成一句，且顺序是「右列在前」
        assertTrue(out.any { it.text == "ああいい" })
        assertTrue(out.any { it.text == "うう" })
    }

    @Test
    fun `接缝处的多余空白会被清掉`() {
        val a = bubble(700, 100, 1000, 160, "それは ")
        val b = bubble(700, 175, 1000, 235, " ひみつだよ。")
        val out = MangaOcr.mergeFragments(listOf(a, b))
        assertEquals(1, out.size)
        // 日文没有词间空格：接缝两侧的空白都要去掉，拼成连续的一句
        assertEquals("それはひみつだよ。", out[0].text)
    }
}
