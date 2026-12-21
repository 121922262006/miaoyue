package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 订阅批量更新结果的分组展示（纯逻辑）。
 */
class SubscriptionReportTest {

    private fun line(name: String, ok: Boolean, detail: String) =
        SubscriptionReport.Line(name, ok, detail)

    @Test
    fun mixedFailuresGoFirstAndCountCorrectly() {
        val report = listOf(
            line("源A", true, "源A：12 个源（新增 3，明文，v42）"),
            line("源B", false, "HTTP 503"),
            line("源C", true, "源C：已是最新（v7）"),
            line("源D", false, "连接超时"),
            line("源E", true, "源E：8 个源（新增 1，明文，v5）"),
        )
        val out = SubscriptionReport.format(report)
        assertTrue(out.startsWith("失败 2 个："))
        assertTrue(out.contains("· 源B：HTTP 503"))
        assertTrue(out.contains("· 源D：连接超时"))
        assertTrue(out.contains("成功 3 个："))
        // 失败段排在成功段之前
        assertTrue(out.indexOf("源B") < out.indexOf("源C"))
        // 两条成功信息都没丢
        assertTrue(out.contains("源A：12 个源（新增 3，明文，v42）"))
        assertTrue(out.contains("源E：8 个源（新增 1，明文，v5）"))
    }

    @Test
    fun allSuccessShowsNoFailureBlock() {
        val out = SubscriptionReport.format(
            listOf(line("源A", true, "源A：12 个源（新增 3，明文，v42）"))
        )
        assertFalse(out.contains("失败"))
        assertTrue(out.startsWith("成功 1 个："))
    }

    @Test
    fun allFailureListsFailures() {
        val out = SubscriptionReport.format(
            listOf(line("源B", false, "HTTP 503"), line("源D", false, "连接超时"))
        )
        assertTrue(out.startsWith("失败 2 个："))
        assertFalse(out.contains("成功"))
        assertTrue(out.contains("· 源B：HTTP 503"))
        assertTrue(out.contains("· 源D：连接超时"))
    }

    @Test
    fun emptyListIsSafe() {
        assertEquals("", SubscriptionReport.format(emptyList()))
    }

    @Test
    fun parseSplitsFailurePrefix() {
        val fail = SubscriptionReport.parse("源B", "✗HTTP 503")
        assertFalse(fail.ok)
        assertEquals("HTTP 503", fail.detail)

        val ok = SubscriptionReport.parse("源A", "源A：已是最新（v7）")
        assertTrue(ok.ok)
        assertEquals("源A：已是最新（v7）", ok.detail)
    }

    @Test
    fun parseTrimsNameAndCollapsesNewlinesInDetail() {
        val fail = SubscriptionReport.parse("  源B  ", "✗  HTTP 503\n连接被重置")
        assertEquals("源B", fail.name)
        assertEquals("首尾空白被去掉", "HTTP 503 连接被重置", fail.detail)

        val ok = SubscriptionReport.parse(" 源A ", "  源A：已是最新（v7）  ")
        assertEquals("源A", ok.name)
        assertEquals("成功行只 trim 首尾，不折叠内部空白", "源A：已是最新（v7）", ok.detail)
    }

    @Test
    fun blankFailureDetailFallsBackToReason() {
        val out = SubscriptionReport.format(listOf(line("源B", false, "   ")))
        assertTrue(out.contains("· 源B：无原因"))
    }

    @Test
    fun blankSuccessDetailFallsBackToNoDetail() {
        val out = SubscriptionReport.format(listOf(line("源A", true, "   ")))
        assertTrue(out.contains("· 无详情"))
        assertFalse("成功行不留悬空分隔符", out.contains("· \n"))
    }

    @Test
    fun blankSourceNameFallsBackToUnnamed() {
        val out = SubscriptionReport.format(listOf(line("", false, "HTTP 503")))
        assertTrue(out.contains("· 未命名源：HTTP 503"))
    }
}
