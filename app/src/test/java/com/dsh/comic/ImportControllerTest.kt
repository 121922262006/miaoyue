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

    @Test
    fun duplicateFailureNamesAreDeduplicated() {
        val failed = listOf("科技源", "科技源", "编程源")
        val summary = formatOfflineFailureSummary(failed)
        assertTrue("总数按去重后口径 2", summary.contains("有 2 个源没抓到"))
        assertEquals("重复名只出现一次", 1, summary.split("科技源").size - 1)
        assertTrue("另一个失败源仍在名单", summary.contains("编程源"))
    }

    @Test
    fun dedupedCountIsUsedInEllipsisTail() {
        // 7 个不同源 + 其中一个重复，去重后仍是 7；省略计数必须是 7 而不是原始 8。
        val failed = (1..7).map { "源$it" } + "源1"
        val summary = formatOfflineFailureSummary(failed)
        assertTrue("省略计数按去重后总数 7", summary.contains("等 7 个"))
        assertFalse("不应按原始重复条目数 8 计数", summary.contains("等 8 个"))
    }

    @Test
    fun longFailureNameIsTruncatedWithEllipsis() {
        val long = "abcdefghijklmnopqrstuvwxyz012345" // 32 字符，远超 24 阈值
        val summary = formatOfflineFailureSummary(listOf(long))
        val head = long.take(OFFLINE_FAILURE_NAME_MAX - 1)
        assertTrue("长名截到 23 字符并加省略号", summary.contains(head + "…"))
        assertFalse("截断后后半段不应出现", summary.contains(long.substring(OFFLINE_FAILURE_NAME_MAX - 1)))
        assertTrue("尾部保留稍后再试提示", summary.contains("（稍后再试）"))
    }

    // ============ 导入批次重复判定（确定性 key 命中）============

    @Test
    fun classifySplitsFreshAndExisting() {
        val existing = setOf("key-a", "key-c")
        val candidates = listOf("a" to "key-a", "b" to "key-b", "c" to "key-c")
        val classified = classifyImportCandidates(existing, candidates) { it.second }
        assertEquals("只保留未入库的新候选", listOf("b"), classified.fresh.map { it.first })
        assertEquals("已存在候选计为 2 个重复", 2, classified.duplicates)
    }

    @Test
    fun classifyWithNoExistingKeepsAllFresh() {
        val classified = classifyImportCandidates(emptySet(), listOf("x", "y")) { it }
        assertEquals(2, classified.fresh.size)
        assertEquals(0, classified.duplicates)
    }

    @Test
    fun classifyPreservesFreshOrder() {
        val classified = classifyImportCandidates(setOf("k2"), listOf("k1", "k2", "k3")) { it }
        assertEquals(listOf("k1", "k3"), classified.fresh)
    }

    @Test
    fun duplicateSuffixEmptyWhenNone() {
        assertEquals("", existingDuplicateSuffix(0))
        assertEquals("（1 本已存在）", existingDuplicateSuffix(1))
        assertEquals("（2 本已存在）", existingDuplicateSuffix(2))
    }

    @Test
    fun noNewSummaryAllDuplicates() {
        assertEquals("没有新导入（3 本都已存在）", importNoNewSummary(3, 3))
    }

    @Test
    fun noNewSummaryPartialDuplicates() {
        assertEquals("没有新导入（2 本已存在）", importNoNewSummary(5, 2))
    }

    @Test
    fun noNewSummaryNoDuplicates() {
        assertEquals("没有新导入", importNoNewSummary(0, 0))
        assertEquals("没有新导入", importNoNewSummary(4, 0))
    }

    // ============ 导入失败原因归一化 ============

    @Test
    fun failureReasonFallsBackWhenNull() {
        assertEquals("请求失败", normalizeFailureReason(null))
    }

    @Test
    fun failureReasonUsesMessageWhenPresent() {
        assertEquals("损坏的压缩包", normalizeFailureReason(RuntimeException("损坏的压缩包")))
    }

    @Test
    fun failureReasonTrimsMessage() {
        assertEquals("缺页", normalizeFailureReason(RuntimeException("  缺页  ")))
    }

    @Test
    fun failureReasonFallsBackToClassNameOnBlankMessage() {
        assertEquals("IllegalStateException", normalizeFailureReason(IllegalStateException("   ")))
    }

    @Test
    fun failureItemKeepsTitleAndReason() {
        val item = ImportFailure("本子甲", "文件不可读")
        assertEquals("本子甲", item.title)
        assertEquals("文件不可读", item.reason)
    }

    // ============ 导入失败清单（v0.13.459） ============

    @Test
    fun failureLinesEmptyListIsEmpty() {
        assertEquals("", formatImportFailureLines(emptyList()))
        assertEquals("", formatImportFailureCopy(emptyList()))
    }

    @Test
    fun failureLinesIncludeTitleAndReasonPerLine() {
        val list = listOf(
            ImportFailure("vol01.cbz", "压缩包损坏"),
            ImportFailure("vol02.cbz", "文件不可读"),
        )
        assertEquals("vol01.cbz：压缩包损坏\nvol02.cbz：文件不可读", formatImportFailureLines(list))
        assertEquals("vol01.cbz：压缩包损坏\nvol02.cbz：文件不可读", formatImportFailureCopy(list))
    }

    @Test
    fun failureLinesTruncateAtLimitWithOverflowHint() {
        val list = (1..25).map { ImportFailure("卷$it.cbz", "不可读") }
        val shown = formatImportFailureLines(list)
        assertTrue("前 20 条应列出", shown.contains("卷20.cbz：不可读"))
        assertFalse("第 21 条不在弹窗摘要里", shown.contains("卷21.cbz"))
        assertTrue("提示剩余 5 条", shown.contains("…另有 5 本失败"))
        assertTrue("提示可以复制全部", shown.contains("复制清单"))
    }

    @Test
    fun failureCopyIsNeverTruncated() {
        val list = (1..25).map { ImportFailure("卷$it.cbz", "不可读") }
        val copy = formatImportFailureCopy(list)
        assertEquals("完整清单 25 行", 25, copy.split("\n").size)
        assertTrue("最后一条也在复制清单里", copy.contains("卷25.cbz：不可读"))
        assertFalse("复制文本不带省略提示", copy.contains("另有"))
    }

    @Test
    fun failureLinesAtExactLimitHaveNoOverflowHint() {
        val list = (1..IMPORT_FAILURE_SHOW_LIMIT).map { ImportFailure("卷$it.cbz", "不可读") }
        val shown = formatImportFailureLines(list)
        assertEquals(IMPORT_FAILURE_SHOW_LIMIT, shown.split("\n").size)
        assertFalse(shown.contains("另有"))
    }

    @Test
    fun importFailureReasonFallsBackWhenUnderlyingSwallowsException() {
        assertEquals("文件不可读或已损坏", importFailureReason(null))
        assertEquals("压缩包损坏", importFailureReason(RuntimeException("压缩包损坏")))
    }
}
