package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R108：双页配对与阅读方向（rtl）的交互。
 *
 * 钉住四件事：
 * 1. `effectiveSwap(userSwap, rtl)`：RTL 默认互换整对内容，用户「交换左右」再反转一次；
 * 2. 右→左阅读时靠右的槽位显示较小页号（先读的在右），左→右保持槽位原序；
 * 3. 封面独占 / 配对重新起点 / 奇数落单页在 RTL 下仍按原分组边界处理；
 * 4. 叠加后的映射仍是对合（换两次回到原样），越界入参不改语义。
 */
class DualPairDirectionTest {

    private fun row(
        count: Int,
        coverAlone: Boolean,
        userSwap: Boolean,
        rtl: Boolean,
        restarts: List<Int> = emptyList(),
    ): List<Int> {
        val swap = DualPair.effectiveSwap(userSwap, rtl)
        return (0 until count).map { DualPair.pageAt(it, count, coverAlone, swap, restarts) }
    }

    @Test
    fun effectiveSwapIsUserSwapXorRtl() {
        assertFalse(DualPair.effectiveSwap(userSwap = false, rtl = false))
        assertTrue(DualPair.effectiveSwap(userSwap = true, rtl = false))
        assertTrue(DualPair.effectiveSwap(userSwap = false, rtl = true))
        assertFalse(DualPair.effectiveSwap(userSwap = true, rtl = true))
    }

    @Test
    fun ltrDualKeepsSlotOrder() {
        assertEquals(listOf(0, 1, 2, 3, 4, 5), row(6, coverAlone = false, userSwap = false, rtl = false))
    }

    @Test
    fun rtlDualPutsEarlierPageOnRight() {
        // 槽位 0 在左、1 在右：RTL 时较小页号落在右侧槽位（1），下一对同理
        assertEquals(
            listOf(1, 0, 3, 2, 5, 4),
            row(6, coverAlone = false, userSwap = false, rtl = true),
        )
    }

    @Test
    fun userSwapReversesCurrentReadingDirection() {
        // RTL + 用户交换：两次反转抵消，回到从左往右；LTR + 用户交换则互换
        assertEquals(listOf(0, 1, 2, 3, 4, 5), row(6, coverAlone = false, userSwap = true, rtl = true))
        assertEquals(listOf(1, 0, 3, 2, 5, 4), row(6, coverAlone = false, userSwap = true, rtl = false))
    }

    @Test
    fun rtlCoverAloneKeepsCoverAndPairsFromSecondPage() {
        assertEquals(listOf(0, 2, 1, 4, 3, 5), row(6, coverAlone = true, userSwap = false, rtl = true))
        // 5 页封面独占：0 独占，1/2、3/4 成对，无落单
        assertEquals(listOf(0, 2, 1, 4, 3), row(5, coverAlone = true, userSwap = false, rtl = true))
    }

    @Test
    fun rtlSwapRespectsRestartBoundariesAndOddTail() {
        // restarts=[3]：段 [0,3) 为 0/1 + 落单 2；段 [3,8) 为 3/4、5/6 + 落单 7
        assertEquals(
            listOf(1, 0, 2, 4, 3, 6, 5, 7),
            row(8, coverAlone = false, userSwap = false, rtl = true, restarts = listOf(3)),
        )
    }

    @Test
    fun rtlEffectiveSwapIsStillAnInvolution() {
        for (count in 1..8) for (coverAlone in listOf(false, true)) {
            val swap = DualPair.effectiveSwap(userSwap = false, rtl = true)
            for (p in 0 until count) {
                val once = DualPair.pageAt(p, count, coverAlone, swap)
                val twice = DualPair.pageAt(once, count, coverAlone, swap)
                assertEquals("count=$count coverAlone=$coverAlone p=$p", p, twice)
            }
        }
    }
}
