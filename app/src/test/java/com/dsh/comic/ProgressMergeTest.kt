package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 阅读进度合并（换源场景）。
 *
 * 这个逻辑错了不会崩，只会让用户"回到更早的一页"——而且很难归因（用户会以为是自己记错了）。
 * 所以四种情况逐一钉住：一边没有、两边都有（时间新/旧/相同）、两边都没有。
 */
class ProgressMergeTest {

    @Test
    fun onlyOneSideHasProgress() {
        // 只在新位置读过 → 页码与时间都取它
        val d = ProgressMerge.decide(pageA = 0, atA = 0L, pageB = 12, atB = 500L)
        assertEquals(12, d.page)
        assertEquals(500L, d.at)
        assertTrue(d.changed)

        // 只在旧位置读过
        val d2 = ProgressMerge.decide(pageA = 50, atA = 900L, pageB = 0, atB = 0L)
        assertEquals(50, d2.page)
        assertEquals(900L, d2.at)
        assertTrue(d2.changed)
    }

    @Test
    fun newerTimestampWinsEvenWithSmallerPage() {
        // 关键场景：旧位置读到 50 页（较早），新位置读到 3 页但**更近**（用户在新位置重看过）
        // → 时间新的赢，否则用户会回到 50 页、读到一半发现"这不是我刚看的地方"
        val d = ProgressMerge.decide(pageA = 50, atA = 100L, pageB = 3, atB = 900L)
        assertEquals(3, d.page)
        assertEquals(900L, d.at)
        assertTrue(d.changed)
    }

    @Test
    fun olderSideIsOverwrittenSoReadingResumesCorrectly() {
        // 反过来：旧位置更新 → 用户点开新位置的书应当接到那个进度
        val d = ProgressMerge.decide(pageA = 77, atA = 2000L, pageB = 5, atB = 100L)
        assertEquals("必须用较新的 77 页", 77, d.page)
        assertEquals(2000L, d.at)
    }

    @Test
    fun sameTimestampKeepsTheFartherPage() {
        // 时间相同（例如都不带时间戳的老数据）：取页码大的，至少不会"越换越靠前"
        val d = ProgressMerge.decide(pageA = 40, atA = 500L, pageB = 9, atB = 500L)
        assertEquals(40, d.page)
        assertEquals(500L, d.at)
    }

    @Test
    fun bothEmptyNeedsNoWrite() {
        val d = ProgressMerge.decide(0, 0L, 0, 0L)
        assertFalse("两边都没读过就不该写盘", d.changed)
        assertEquals(0, d.page)
    }

    @Test
    fun alreadyConsistentNeedsNoWrite() {
        // 两边本来就一样 → 不写盘（换源可能涉及成百上千本，省掉无谓的写）
        val d = ProgressMerge.decide(24, 777L, 24, 777L)
        assertFalse(d.changed)
    }

    @Test
    fun negativeOrGarbagePagesAreClamped() {
        // 进度里不该有负数，但真出现了也不能原样搬到另一个 key 上
        val d = ProgressMerge.decide(pageA = -5, atA = 800L, pageB = 2, atB = 100L)
        assertEquals("负页码要夹到 0", 0, d.page)
    }

    @Test
    fun bothEmptyButPagesDifferIsTreatedAsEmpty() {
        // at=0 表示"没有阅读记录"，此时页码即使非 0 也不该被当成进度传播
        val d = ProgressMerge.decide(pageA = 10, atA = 0L, pageB = 0, atB = 0L)
        assertFalse(d.changed)
    }
}
