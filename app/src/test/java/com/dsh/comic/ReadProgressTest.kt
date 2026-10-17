package com.dsh.comic

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 「读完了吗」的边界：末页算完成、页数未知不算完成。 */
class ReadProgressTest {

    @Test
    fun lastPageCountsAsFinished() {
        assertTrue(ReadProgress.isFinished(lastPageIndex = 39, total = 40))
        assertTrue(ReadProgress.isFinished(lastPageIndex = 0, total = 1))
    }

    @Test
    fun notAtLastPageIsUnfinished() {
        assertFalse(ReadProgress.isFinished(lastPageIndex = 38, total = 40))
        assertFalse(ReadProgress.isFinished(lastPageIndex = 0, total = 40))
    }

    @Test
    fun unknownPageCountIsNeverFinished() {
        // 还没数页（total<=0）：保守当作没读完，别误标
        assertFalse(ReadProgress.isFinished(lastPageIndex = 0, total = 0))
        assertFalse(ReadProgress.isFinished(lastPageIndex = 5, total = -3))
        // 没读过
        assertFalse(ReadProgress.isFinished(lastPageIndex = -1, total = 40))
    }
}
