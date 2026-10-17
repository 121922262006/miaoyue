package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 双页「左右交换」（P0-2）的纯逻辑测试。
 *
 * 钉住三件事：
 * 1. 交换只发生在**整对**内（封面独占时从 1/2 起算）；
 * 2. 落单的最后一页不换（半对没有左右）；
 * 3. 各种边界 position（回收/预载会到处问）不产生越界页号。
 */
class DualPairTest {

    private fun shown(count: Int, coverAlone: Boolean, swap: Boolean): List<Int> =
        (0 until count).map { DualPair.pageAt(it, count, coverAlone, swap) }

    @Test
    fun swapOff_isIdentity() {
        for (coverAlone in listOf(false, true)) {
            assertEquals(listOf(0, 1, 2, 3, 4), shown(5, coverAlone, swap = false))
        }
    }

    @Test
    fun swapOn_pairsAreExchanged() {
        assertEquals(listOf(1, 0, 3, 2, 5, 4), shown(6, coverAlone = false, swap = true))
    }

    @Test
    fun swapOn_coverAloneKeepsFirstPageAndPairsFromOne() {
        assertEquals(listOf(0, 2, 1, 4, 3), shown(5, coverAlone = true, swap = true))
    }

    @Test
    fun swapOn_oddLastPageStaysAlone() {
        // 5 页（无封面独占）：0/1、2/3 互换，第 5 页（下标 4）落单保持原样
        assertEquals(listOf(1, 0, 3, 2, 4), shown(5, coverAlone = false, swap = true))
        // 封面独占 + 6 页：0 独占，1/2、3/4 互换，下标 5 落单
        assertEquals(listOf(0, 2, 1, 4, 3, 5), shown(6, coverAlone = true, swap = true))
    }

    @Test
    fun edgeCases_neverOutOfBounds() {
        assertEquals(0, DualPair.pageAt(0, 1, coverAlone = true, swap = true))
        assertEquals(0, DualPair.pageAt(0, 1, coverAlone = false, swap = true))
        assertEquals("页数为 0 时原样返回", 7, DualPair.pageAt(7, 0, coverAlone = false, swap = true))
        assertEquals("负槽位原样返回", -3, DualPair.pageAt(-3, 8, coverAlone = false, swap = true))
        assertEquals("越界槽位原样返回", 99, DualPair.pageAt(99, 8, coverAlone = false, swap = true))
    }

    @Test
    fun swapIsAnInvolution() {
        // 交换是对合映射：换两次必然回到原样。钉住这个性质，
        // 以后有人改成"整体倒序"或"旋转"就会在这里暴露。
        for (count in 1..7) for (coverAlone in listOf(false, true)) {
            for (p in 0 until count) {
                val m1 = DualPair.pageAt(p, count, coverAlone, true)
                val m2 = DualPair.pageAt(m1, count, coverAlone, true)
                assertEquals("count=$count coverAlone=$coverAlone p=$p", p, m2)
            }
        }
    }
}
