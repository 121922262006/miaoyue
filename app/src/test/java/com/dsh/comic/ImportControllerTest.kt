package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 离线缓存批量任务失败名单汇总（纯函数，不依赖 Android）。
 *
 * 覆盖：全成功不产出名单；部分失败只列失败源名（成功源不在名单）；
 * 名单过长按上限省略并保留总数；全失败的「检查网络」主干由调用方保留，这里只补名单。
 */
class ImportControllerTest {

    @Test
    fun emptyFailureListProducesEmptySummary() {
        assertEquals("", formatOfflineFailureSummary(emptyList()))
    }

    @Test
    fun partialFailureListsOnlyFailedNames() {
        val failed = listOf("科技源", "编程源")
        val summary = formatOfflineFailureSummary(failed)
        assertTrue("部分失败应给出失败源个数", summary.contains("有 2 个源没抓到"))
        assertTrue("名单应包含失败源「科技源」", summary.contains("科技源"))
        assertTrue("名单应包含失败源「编程源」", summary.contains("编程源"))
        assertFalse("成功源不应进失败名单", summary.contains("资讯源"))
        assertTrue("尾部保留稍后再试提示", summary.contains("（稍后再试）"))
    }

    @Test
    fun allFailureNamesAreListedByFormatter() {
        // 全失败时调用方保留「检查网络」主干文案；格式化层仍把失败源名整理出来。
        val summary = formatOfflineFailureSummary(listOf("源甲", "源乙"))
        assertTrue(summary.contains("源甲"))
        assertTrue(summary.contains("源乙"))
        assertTrue(summary.contains("有 2 个源没抓到"))
    }

    @Test
    fun overLimitNamesAreEllipsized() {
        val failed = (1..7).map { "源$it" }
        val summary = formatOfflineFailureSummary(failed)
        assertTrue("超限时保留总数 7", summary.contains("等 7 个"))
        for (i in 1..OFFLINE_FAILURE_LIST_LIMIT) assertTrue("前 $i 个应列出", summary.contains("源$i"))
        assertFalse("第 6 个超出上限，不应逐个列出", summary.contains("源6"))
        assertFalse("第 7 个超出上限，不应逐个列出", summary.contains("源7"))
    }
}
