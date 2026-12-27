package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * R49 / C-07：双页页码显示区间「3–4 / 51」纯函数测试。
 */
class DualPairLabelTest {

    @Test
    fun singleModeKeepsCurrentOverTotal() {
        assertEquals("3 / 51", DualPair.pageLabel(2, 51, coverAlone = false, dual = false))
        assertEquals("1 / 1", DualPair.pageLabel(0, 1, coverAlone = true, dual = true))
    }

    @Test
    fun dualWithoutCoverPairsFromFirstPage() {
        assertEquals("1–2 / 51", DualPair.pageLabel(0, 51, coverAlone = false, dual = true))
        assertEquals("1–2 / 51", DualPair.pageLabel(1, 51, coverAlone = false, dual = true))
        assertEquals("3–4 / 51", DualPair.pageLabel(2, 51, coverAlone = false, dual = true))
        assertEquals("3–4 / 51", DualPair.pageLabel(3, 51, coverAlone = false, dual = true))
    }

    @Test
    fun dualWithCoverAloneLeavesCoverSingle() {
        assertEquals("1 / 51", DualPair.pageLabel(0, 51, coverAlone = true, dual = true))
        assertEquals("2–3 / 51", DualPair.pageLabel(1, 51, coverAlone = true, dual = true))
        assertEquals("2–3 / 51", DualPair.pageLabel(2, 51, coverAlone = true, dual = true))
        assertEquals("4–5 / 51", DualPair.pageLabel(3, 51, coverAlone = true, dual = true))
    }

    @Test
    fun oddLastPageStaysSingle() {
        assertEquals("5 / 5", DualPair.pageLabel(4, 5, coverAlone = false, dual = true))
        assertEquals("3–4 / 5", DualPair.pageLabel(2, 5, coverAlone = false, dual = true))
    }

    @Test
    fun oddLastPageWithCoverAloneStaysSingle() {
        // 页数 4：封面独占后 1/2、3 落单
        assertEquals("4 / 4", DualPair.pageLabel(3, 4, coverAlone = true, dual = true))
        assertEquals("2–3 / 4", DualPair.pageLabel(1, 4, coverAlone = true, dual = true))
    }

    @Test
    fun evenLastPairShowsRange() {
        assertEquals("49–50 / 50", DualPair.pageLabel(49, 50, coverAlone = false, dual = true))
        assertEquals("49–50 / 50", DualPair.pageLabel(48, 50, coverAlone = false, dual = true))
    }

    @Test
    fun outOfRangeCurrentIsClamped() {
        assertEquals("51 / 51", DualPair.pageLabel(999, 51, coverAlone = false, dual = false))
        assertEquals("0 / 0", DualPair.pageLabel(0, 0, coverAlone = false, dual = true))
    }

    @Test
    fun rangeMatchesSwapPairingBoundaries() {
        // 交换只换整对内容，不改分组边界：0/1 一组、2/3 一组
        assertEquals("1–2 / 6", DualPair.pageLabel(1, 6, coverAlone = false, dual = true))
        assertEquals("5–6 / 6", DualPair.pageLabel(5, 6, coverAlone = false, dual = true))
    }
}