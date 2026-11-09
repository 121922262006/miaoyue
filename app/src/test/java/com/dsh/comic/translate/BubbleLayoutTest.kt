package com.dsh.comic.translate

import android.graphics.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 锁住 `BubbleRenderer` 的排版判定，重点回答一个问题：
 * **什么样的气泡框才会走进"横向撑开"分支？**
 *
 * 背景（2026-10-20 旧机实测）：28px 宽的竖条气泡（页面 900px）翻译后仍排成
 * 2 字/行、字号 ~14px，**没有**撑开。原因是撑开的触发条件只有
 * `fits(…, minFontSize) == false`，而 minFontSize 下 2 字/行已经满足
 * `avgPerLine >= NARROW_LINE_CHARS(1.6)`。
 *
 * 反推结论：文本框宽度必须 < 2 × minFontSize ≈ **页短边的 1.8%**，
 * 或者高度不足以放下 minFontSize 的行数，才会撑开。下面的用例把这个边界钉死。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BubbleLayoutTest {

    /** 2026-10-20 真机 manifest 里的实际框：28 × 193，页面 900×1350。 */
    @Test
    fun deviceNarrowStrip_fitsAtMinSize_soWideningIsSkipped() {
        val rect = Rect(736, 289, 764, 482)
        val min = BubbleRenderer.minFontSize(900f)
        assertEquals(8.1f, min, 0.001f)

        assertTrue(BubbleRenderer.fits("又来了员", rect, min, vertical = false))
        // 撑开分支只在 min 都塞不下时才走；这里塞得下，所以永远不撑开。
        // 这与真机截图一致：2~3 字/行 + 小字号，但白块没被横向拉开。
    }

    /** 页面 900px 时，宽度压到 12px（< 2×8.1）才会触发撑开。 */
    @Test
    fun stripNarrowerThanTwoMinChars_triggersWidening() {
        val rect = Rect(100, 100, 112, 500)

        assertFalse(BubbleRenderer.fits("又来了员", rect, BubbleRenderer.minFontSize(900f), false))
    }

    /** 撑开后（按 needW 重算宽度）确实能找到比 minSize 大的字号。 */
    @Test
    fun widenedRect_allowsBiggerFontThanMinSize() {
        val rect = Rect(100, 100, 112, 500)
        val min = BubbleRenderer.minFontSize(900f)
        val needW = BubbleRenderer.wrap("又来了员", Float.MAX_VALUE, min).maxOf { BubbleRenderer.measure(it, min) }
        val pad = maxOf(6f, min * 0.6f)
        val halfW = maxOf(rect.width() / 2f, needW / 2f + pad)
        val cx = rect.exactCenterX()
        val wide = Rect((cx - halfW).toInt(), rect.top, (cx + halfW).toInt(), rect.bottom)

        assertTrue(BubbleRenderer.fits("又来了员", wide, min, false))
        // 宽度足够放 3 字/行，二分能往上走：撑开不只是"框变宽、字仍最小"。
        assertTrue(BubbleRenderer.fits("又来了员", wide, 14f, false))
    }

    /** 交接文档 §4.3 的「60px 宽 / 400px 高」在 2048 页面上其实塞得下，也不会撑开。 */
    @Test
    fun docCase_60pxWide400pxTall_doesNotWiden() {
        val rect = Rect(0, 0, 60, 400)
        val min = BubbleRenderer.minFontSize(2048f)
        assertEquals(18.432f, min, 0.001f)

        assertTrue(BubbleRenderer.fits("我一直在说话", rect, min, false))
    }

    /** 2048 页面上的临界宽度：36px 放不下 2 字（2×18.432=36.864），必然撑开。 */
    @Test
    fun docCase_boundaryWidth_isTwoMinChars() {
        val min = BubbleRenderer.minFontSize(2048f)

        assertFalse(BubbleRenderer.fits("我一直在说话", Rect(0, 0, 36, 400), min, false))
        assertTrue(BubbleRenderer.fits("我一直在说话", Rect(0, 0, 37, 400), min, false))
    }

    /** 竖排（含假名）走另一条判定：单列 4 字在 28px 宽的框里照样塞得下。 */
    @Test
    fun verticalKanaFitsInNarrowStrip() {
        val rect = Rect(736, 289, 764, 482)
        assertTrue(BubbleRenderer.fits("また負け", rect, BubbleRenderer.minFontSize(900f), true))
    }

    /** 度量口径：CJK 1em、ASCII 0.55em；wrap 按宽度断行且不丢字。 */
    @Test
    fun measureAndWrapConventions() {
        assertEquals(20f, BubbleRenderer.measure("中文", 10f), 0.001f)
        assertEquals(11f, BubbleRenderer.measure("ab", 10f), 0.001f)

        val lines = BubbleRenderer.wrap("一二三四五", 20f, 10f)
        assertEquals(listOf("一二", "三四", "五"), lines)
        assertEquals("一二三四五", lines.joinToString(""))
    }

/**
     * ★ 2026-11-09（真机 P0）：**竖长条气泡里的横排中文必须强制撑开**。
     *
     * 起因：`3948727-[fu-ta] SUCCUDOKI!` 第 9 页，竖排日文气泡里的中文被排成
     * 每行 2 个字的竖条，读起来像「明明天 的 要简 洁 晚 哦」。
     *
     * 注意为什么**不能**只调 `fits()` 的每行字数门槛（试过，被本类上一个失败用例打回）：
     * `fits()` 是二分找最大可用字号，门槛抬高只会让二分退到更小的字号，
     * 「2 字/行」依旧成立 —— 字变小、竖条还在，撑开分支照样不走。
     * 所以判据必须是**形状**：高 > 宽×2 的竖长条，直接当"塞不下"处理。
     */
    @Test
    fun verticalStripWithHorizontalChinese_forcesWiden() {
        // 真机竖排气泡：约 70 宽 × 500 高（页面 900）
        assertTrue(
            BubbleRenderer.needsWidenForHorizontalZh(
                Rect(736, 200, 806, 700), vertical = true, useVertical = false
            )
        )
        // 反之都不该撑开：
        // ① 横排气泡
        assertFalse(
            BubbleRenderer.needsWidenForHorizontalZh(
                Rect(100, 100, 500, 300), vertical = false, useVertical = false
            )
        )
        // ② 译文本身要竖排（含假名）
        assertFalse(
            BubbleRenderer.needsWidenForHorizontalZh(
                Rect(736, 200, 806, 700), vertical = true, useVertical = true
            )
        )
        // ③ 方一点的气泡（高不到宽×2）
        assertFalse(
            BubbleRenderer.needsWidenForHorizontalZh(
                Rect(700, 200, 820, 420), vertical = true, useVertical = false
            )
        )
    }
}