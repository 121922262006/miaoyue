package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * R110：双页网格里「独占一行的落单页」（封面独占第 0 页 / 各段奇数尾页）的左右补白。
 *
 * 钉住四件事：
 * 1. 只有 `spanFor == 2` 的落单页才补白，成对页恒 (0, 0)；
 * 2. 左→右贴左（右侧补白）、右→左贴右（左侧补白），与阅读起点边缘一致；
 * 3. 补白之和 = 整行宽 − 半行宽，内容宽度恒等于成对页的一列宽（含奇数宽度）；
 * 4. 封面独占 / 配对重新起点 / 单页书 / 非法入参边界。
 */
class DualPairLonePadTest {

    private fun pad(
        viewWidth: Int,
        position: Int,
        pageCount: Int,
        coverAlone: Boolean,
        restarts: List<Int> = emptyList(),
        rtl: Boolean = false,
    ): Pair<Int, Int> =
        DualPair.loneRowPadding(viewWidth, position, pageCount, coverAlone, restarts, rtl)

    @Test
    fun pairedPagesGetNoPadding() {
        for (p in 0..3) assertEquals("p=$p", 0 to 0, pad(1000, p, 4, coverAlone = false))
    }

    @Test
    fun coverAlonePageAlignsToLeadingEdgeForLtr() {
        assertEquals(0 to 500, pad(1000, 0, 5, coverAlone = true))
        assertEquals(0 to 0, pad(1000, 1, 5, coverAlone = true))
        assertEquals(0 to 0, pad(1000, 4, 5, coverAlone = true))
    }

    @Test
    fun rtlAlignsLonePageToRightEdge() {
        assertEquals(500 to 0, pad(1000, 0, 5, coverAlone = true, rtl = true))
        // 5 页无封面独占：0/1、2/3 成对，4 落单 → 贴右
        assertEquals(500 to 0, pad(1000, 4, 5, coverAlone = false, rtl = true))
    }

    @Test
    fun oddTailLonePageIsPadded() {
        assertEquals(0 to 500, pad(1000, 2, 3, coverAlone = false))
        // 封面独占 + 6 页：0 独占；1/2、3/4 成对；5 落单
        assertEquals(0 to 500, pad(1000, 0, 6, coverAlone = true))
        assertEquals(0 to 0, pad(1000, 4, 6, coverAlone = true))
        assertEquals(0 to 500, pad(1000, 5, 6, coverAlone = true))
    }

    @Test
    fun restartBoundariesCreatePaddedLonePages() {
        // restarts=[3]，8 页：0/1、落单 2、3/4、5/6、落单 7
        assertEquals(0 to 500, pad(1000, 2, 8, coverAlone = false, restarts = listOf(3)))
        assertEquals(0 to 0, pad(1000, 3, 8, coverAlone = false, restarts = listOf(3)))
        assertEquals(0 to 500, pad(1000, 7, 8, coverAlone = false, restarts = listOf(3)))
    }

    @Test
    fun oddWidthKeepsContentEqualToHalfColumn() {
        val w = 1081
        val (l, r) = pad(w, 0, 5, coverAlone = true)
        assertEquals(w - w / 2, l + r)
        assertEquals(w / 2, w - l - r)
        val (l2, r2) = pad(w, 0, 5, coverAlone = true, rtl = true)
        assertEquals(w - w / 2, l2 + r2)
        assertEquals(w / 2, w - l2 - r2)
    }

    @Test
    fun singlePageBookIsTreatedAsLonePage() {
        assertEquals(0 to 500, pad(1000, 0, 1, coverAlone = false))
        assertEquals(500 to 0, pad(1000, 0, 1, coverAlone = false, rtl = true))
    }

    @Test
    fun invalidInputsReturnZeroPadding() {
        assertEquals(0 to 0, pad(0, 0, 5, coverAlone = true))
        assertEquals(0 to 0, pad(-100, 0, 5, coverAlone = true))
        assertEquals(0 to 0, pad(1000, -1, 5, coverAlone = true))
        assertEquals(0 to 0, pad(1000, 5, 5, coverAlone = true))
        assertEquals(0 to 0, pad(1000, 0, 0, coverAlone = true))
    }

    @Test
    fun defaultsMatchExplicitLtrWithoutRestarts() {
        assertEquals(
            DualPair.loneRowPadding(720, 4, 5, true, emptyList(), false),
            DualPair.loneRowPadding(720, 4, 5, true),
        )
    }
}
