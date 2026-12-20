package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [OnlineUpdateSummary.compose] 纯 JVM 测试：四档摘要口径 + 无失败两档文案不回归。
 */
class OnlineUpdateSummaryTest {

    private val stamp = "01-01 12:00"

    @Test
    fun emptyBatchKeepsOriginalEmptyListText() {
        assertEquals(
            "$stamp 按更新规律，暂无到期的书",
            OnlineUpdateSummary.compose(checked = 0, failed = 0, fresh = 0, stamp, batchEmpty = true),
        )
    }

    @Test
    fun nonEmptyBatchButAllSkippedKeepsOriginalNoNewChapterText() {
        // 源缺失/被禁用而全部跳过：旧行为是「检查 0 部 · 暂无新章」，不落到"暂无到期"。
        assertEquals(
            "$stamp 检查 0 部 · 暂无新章",
            OnlineUpdateSummary.compose(checked = 0, failed = 0, fresh = 0, stamp, batchEmpty = false),
        )
    }

    @Test
    fun allFailedReportsFailureWithoutFreshPhrase() {
        assertEquals(
            "$stamp 检查 0 部 · 3 部失败（稍后重试）",
            OnlineUpdateSummary.compose(checked = 0, failed = 3, fresh = 0, stamp, batchEmpty = false),
        )
    }

    @Test
    fun successNoFailureNoFreshKeepsOriginalNoNewChapterText() {
        assertEquals(
            "$stamp 检查 5 部 · 暂无新章",
            OnlineUpdateSummary.compose(checked = 5, failed = 0, fresh = 0, stamp, batchEmpty = false),
        )
    }

    @Test
    fun successWithFailureNoFreshAppendsFailurePart() {
        assertEquals(
            "$stamp 检查 5 部 · 暂无新章 · 2 部失败（稍后重试）",
            OnlineUpdateSummary.compose(checked = 5, failed = 2, fresh = 0, stamp, batchEmpty = false),
        )
    }

    @Test
    fun successWithFreshNoFailureKeepsOriginalFreshText() {
        assertEquals(
            "$stamp 检查 5 部 · 2 部有新章",
            OnlineUpdateSummary.compose(checked = 5, failed = 0, fresh = 2, stamp, batchEmpty = false),
        )
    }

    @Test
    fun successWithFreshAndFailureAppendsFailurePart() {
        assertEquals(
            "$stamp 检查 5 部 · 2 部有新章 · 2 部失败（稍后重试）",
            OnlineUpdateSummary.compose(checked = 5, failed = 2, fresh = 2, stamp, batchEmpty = false),
        )
    }

    @Test
    fun negativeCountsAreTreatedAsZero() {
        assertEquals(
            "$stamp 检查 0 部 · 暂无新章",
            OnlineUpdateSummary.compose(checked = -2, failed = -1, fresh = -3, stamp, batchEmpty = false),
        )
    }

    @Test
    fun checkedZeroWithFreshDoesNotReportFreshChapter() {
        assertEquals(
            "$stamp 检查 0 部 · 暂无新章",
            OnlineUpdateSummary.compose(checked = 0, failed = 0, fresh = 3, stamp, batchEmpty = false),
        )
    }

    @Test
    fun freshAboveCheckedConvergesToChecked() {
        assertEquals(
            "$stamp 检查 2 部 · 2 部有新章",
            OnlineUpdateSummary.compose(checked = 2, failed = 0, fresh = 5, stamp, batchEmpty = false),
        )
    }

    @Test
    fun negativeFailureCountIsTreatedAsZero() {
        assertEquals(
            "$stamp 检查 3 部 · 1 部有新章",
            OnlineUpdateSummary.compose(checked = 3, failed = -2, fresh = 1, stamp, batchEmpty = false),
        )
    }
}
