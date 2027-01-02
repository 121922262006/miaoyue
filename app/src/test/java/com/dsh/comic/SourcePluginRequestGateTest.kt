package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R118：书源插件内页并发门控 / 增量网格切片 / Tab 居中偏移纯逻辑（纯 JVM，不用 Robolectric）。
 */
class SourcePluginRequestGateTest {

    private val cols = 3

    @Test
    fun switchTabWhileFirstPageLoadingStartsImmediatelyAndInvalidatesOld() {
        val gate = SourcePluginModel.RequestGate()
        val first = gate.requestFirstPage("tab:0")
        assertEquals(SourcePluginModel.RequestGate.Action.START, first.action)
        assertFalse(first.cancelPrevious)
        assertTrue(gate.loading)

        val second = gate.requestFirstPage("tab:1")
        assertEquals(SourcePluginModel.RequestGate.Action.START, second.action)
        assertTrue(second.cancelPrevious)
        assertTrue(second.generation > first.generation)

        // 旧 Tab 慢回调晚到：不能结算当前 inFlight，也不能影响新 Tab loading
        assertFalse(gate.complete(first.generation))
        assertTrue(gate.isCurrent(second.generation))
        assertTrue(gate.loading)
        assertTrue(gate.complete(second.generation))
        assertFalse(gate.loading)
    }

    @Test
    fun pullRefreshSameTabFirstPageInFlightCoalescesWithoutLosingFinishOwner() {
        val gate = SourcePluginModel.RequestGate()
        val initial = gate.requestFirstPage("tab:0")
        val pull = gate.requestFirstPage("tab:0")
        assertEquals(SourcePluginModel.RequestGate.Action.COALESCE, pull.action)
        assertFalse(pull.cancelPrevious)
        assertEquals(initial.generation, pull.generation)
        assertTrue(gate.loading)
        // 只有唯一在途请求负责收尾 refreshing，且只结算一次
        assertTrue(gate.complete(pull.generation))
        assertFalse(gate.loading)
        assertFalse(gate.complete(initial.generation))
    }

    @Test
    fun pullRefreshWhileAppendInFlightInterruptsAppendAndResetsFresh() {
        val gate = SourcePluginModel.RequestGate()
        val first = gate.requestFirstPage("tab:0")
        assertTrue(gate.complete(first.generation))

        val more = gate.requestAppend("tab:0")
        assertEquals(SourcePluginModel.RequestGate.Action.START, more.action)
        assertTrue(gate.loading)

        val pull = gate.requestFirstPage("tab:0")
        assertEquals(SourcePluginModel.RequestGate.Action.START, pull.action)
        assertTrue(pull.cancelPrevious)
        assertFalse(gate.complete(more.generation))
        assertTrue(gate.complete(pull.generation))
    }

    @Test
    fun searchNewKeywordInterruptsOldSearchAndStaleFailureCannotClearLoading() {
        val gate = SourcePluginModel.RequestGate()
        val s1 = gate.requestFirstPage("search:火影")
        val s2 = gate.requestFirstPage("search:海贼")
        assertEquals(SourcePluginModel.RequestGate.Action.START, s2.action)
        assertTrue(s2.cancelPrevious)
        assertFalse(gate.complete(s1.generation))
        assertTrue(gate.loading)
        assertTrue(gate.isCurrent(s2.generation))
    }

    @Test
    fun searchSameQueryInFlightCoalescesInsteadOfDroppingRefreshIndicator() {
        val gate = SourcePluginModel.RequestGate()
        val first = gate.requestFirstPage("search:abc")
        val repeat = gate.requestFirstPage("search:abc")
        assertEquals(SourcePluginModel.RequestGate.Action.COALESCE, repeat.action)
        assertEquals(first.generation, repeat.generation)
        assertTrue(gate.complete(repeat.generation))
        assertFalse(gate.loading)
    }

    @Test
    fun appendNeverRunsConcurrentlyAndReusesCurrentGeneration() {
        val gate = SourcePluginModel.RequestGate()
        val first = gate.requestFirstPage("tab:0")
        assertTrue(gate.complete(first.generation))

        val a1 = gate.requestAppend("tab:0")
        assertEquals(SourcePluginModel.RequestGate.Action.START, a1.action)
        assertEquals(first.generation, a1.generation)
        val a2 = gate.requestAppend("tab:0")
        assertEquals(SourcePluginModel.RequestGate.Action.COALESCE, a2.action)
        assertTrue(gate.loading)
        assertTrue(gate.complete(a1.generation))
    }

    @Test
    fun cancelAllInvalidatesLateCallbacksAndAllowsFreshStart() {
        val gate = SourcePluginModel.RequestGate()
        val first = gate.requestFirstPage("tab:0")
        gate.cancelAll()
        assertFalse(gate.loading)
        assertFalse(gate.isCurrent(first.generation))
        assertFalse(gate.complete(first.generation))

        val next = gate.requestFirstPage("tab:1")
        assertEquals(SourcePluginModel.RequestGate.Action.START, next.action)
        assertTrue(next.generation > first.generation)
        assertTrue(gate.complete(next.generation))
    }

    @Test
    fun gridAppendPlanKeepsFullRowsAndRebuildsOnlyPartialTail() {
        val plan = SourcePluginModel.gridAppendPlan(4, 7, cols)
        assertNotNull(plan)
        assertEquals(1, plan!!.keepRows)
        assertEquals(1, plan.rebuildFromRow)
        assertEquals(listOf(3..5, 6..6), plan.newRows)
    }

    @Test
    fun gridAppendPlanStartsCleanAtExactBoundaryAndFromEmpty() {
        val exact = SourcePluginModel.gridAppendPlan(3, 6, cols)!!
        assertEquals(1, exact.keepRows)
        assertEquals(1, exact.rebuildFromRow)
        assertEquals(listOf(3..5), exact.newRows)

        val empty = SourcePluginModel.gridAppendPlan(0, 5, cols)!!
        assertEquals(0, empty.keepRows)
        assertEquals(0, empty.rebuildFromRow)
        assertEquals(listOf(0..2, 3..4), empty.newRows)
    }

    @Test
    fun gridAppendPlanHandlesAllDuplicateAndInvalidInputs() {
        val dup = SourcePluginModel.gridAppendPlan(6, 6, cols)!!
        assertEquals(2, dup.keepRows)
        assertEquals(-1, dup.rebuildFromRow)
        assertTrue(dup.newRows.isEmpty())

        assertNull(SourcePluginModel.gridAppendPlan(5, 4, cols))
        assertNull(SourcePluginModel.gridAppendPlan(-1, 4, cols))
        assertNull(SourcePluginModel.gridAppendPlan(0, 4, 0))
    }

    @Test
    fun gridAppendPlanReconstructionAlwaysMatchesFullChunking() {
        val batches = listOf(5, 4, 3, 8, 1, 7, 2, 6, 3, 11)
        var rendered = 0
        var total = 0
        for (b in batches) {
            total += b
            val plan = SourcePluginModel.gridAppendPlan(rendered, total, cols)!!
            if (plan.rebuildFromRow >= 0) {
                // 保留的完整行恰好是前 keepRows 行
                assertEquals(rendered - (rendered % cols), plan.keepRows * cols)
                for (slice in plan.newRows) {
                    assertTrue(slice.first >= 0 && slice.last < total)
                    assertTrue(slice.count() <= cols)
                }
            }
            rendered = total
            // 用模拟 content 行列表验证增量结果与全量 chunked 完全一致
        }
        // 逐页随机模拟视图树结构（行用 item 下标列表表示）
        var viewRows = mutableListOf<List<Int>>()
        var simulatedRendered = 0
        for (b in listOf(4, 5, 2, 7, 3, 1, 9, 4)) {
            val nextTotal = simulatedRendered + b
            val plan = SourcePluginModel.gridAppendPlan(simulatedRendered, nextTotal, cols)!!
            if (plan.rebuildFromRow >= 0) {
                viewRows = viewRows.take(plan.rebuildFromRow).toMutableList()
                for (slice in plan.newRows) viewRows.add(slice.toList())
            }
            simulatedRendered = nextTotal
            val expected = (0 until nextTotal).toList().chunked(cols)
            assertEquals(expected, viewRows)
        }
        assertTrue(viewRows.isNotEmpty())
        assertEquals(viewRows.flatten(), (0 until simulatedRendered).toList())
        assertEquals(cols, 3)
    }

    @Test
    fun tabCenterScrollXClampsToEdgesAndHandlesNarrowContent() {
        assertEquals(0, SourcePluginModel.tabCenterScrollX(10, 40, 300, 800))
        assertEquals(500, SourcePluginModel.tabCenterScrollX(740, 40, 300, 800))
        // 中间胶囊：左缘 400，宽 40，可视宽 300 → 目标左缘 400 - (300-40)/2 = 270
        assertEquals(270, SourcePluginModel.tabCenterScrollX(400, 40, 300, 800))
        // 内容不足一屏：maxScroll=0
        assertEquals(0, SourcePluginModel.tabCenterScrollX(50, 40, 300, 200))
    }
}
