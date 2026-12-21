package com.dsh.comic.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 本地 LLM 小批切分（P1）：端侧小模型整页一次给容易照抄/截断/行数漂移，
 * 统一按 LOCAL_MAX_LINES 切小批，批内坏行再单句重问。
 */
class LlmBatchPlanTest {

    @Test
    fun `十行页面切成 4 加 4 加 2`() {
        val parts = LlmBatchPlan.partitions(10)
        assertEquals(listOf(0 until 4, 4 until 8, 8 until 10), parts)
        assertEquals("切分必须覆盖全部行且不重叠", 10, parts.sumOf { it.count() })
    }

    @Test
    fun `不超过上限时保持单批`() {
        assertEquals(listOf(0 until 4), LlmBatchPlan.partitions(4))
        assertEquals(listOf(0 until 1), LlmBatchPlan.partitions(1))
    }

    @Test
    fun `空与非法输入不抛异常`() {
        assertTrue(LlmBatchPlan.partitions(0).isEmpty())
        assertTrue(LlmBatchPlan.partitions(-3).isEmpty())
        // maxLines ≤ 0 按 1 处理（防呆）
        assertEquals(3, LlmBatchPlan.partitions(3, 0).size)
        assertEquals(listOf(0 until 1, 1 until 2, 2 until 3), LlmBatchPlan.partitions(3, 0))
    }

    @Test
    fun `本地批上限在 3 到 5 行之间`() {
        assertTrue(LlmBatchPlan.LOCAL_MAX_LINES in 3..5)
    }

    @Test
    fun `旗舰档大模型放宽到整页 10 行，其余模型维持 4 行`() {
        assertEquals(10, LlmBatchPlan.LARGE_MODEL_MAX_LINES)
        assertEquals(10, LlmBatchPlan.maxLinesFor(largeModel = true))
        assertEquals(4, LlmBatchPlan.maxLinesFor(largeModel = false))
        // 10 行整页：大模型单批一次；小模型仍 4+4+2
        assertEquals(listOf(0 until 10), LlmBatchPlan.partitions(10, LlmBatchPlan.maxLinesFor(true)))
        assertEquals(listOf(0 until 4, 4 until 8, 8 until 10), LlmBatchPlan.partitions(10, LlmBatchPlan.maxLinesFor(false)))
    }
}