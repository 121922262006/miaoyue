package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R50 / C-04：超分资源预算 / 缓存裁剪 / 去抖纯函数测试。
 */
class SuperResBudgetTest {

    @Test
    fun budgetIsHeapTwelfthClampedTo6To24Mb() {
        val mb = 1024L * 1024
        assertEquals(8 * mb, SuperResBudget.budgetBytes(96 * mb))
        assertEquals(6 * mb, SuperResBudget.budgetBytes(36 * mb))
        assertEquals(24 * mb, SuperResBudget.budgetBytes(512 * mb))
        assertEquals(24 * mb, SuperResBudget.budgetBytes(4096 * mb))
        // 非法 / 未知堆大小按下限
        assertEquals(6 * mb, SuperResBudget.budgetBytes(0))
        assertEquals(6 * mb, SuperResBudget.budgetBytes(-1))
        assertEquals(SuperResBudget.budgetBytes(512 * mb).toInt(), SuperResBudget.cacheBudgetBytes(512 * mb))
    }

    @Test
    fun offLevelOrInvalidDimsEstimateZero() {
        assertEquals(0L, SuperResBudget.estimateOutputBytes(1000, 1500, 1.5f, SuperRes.LEVEL_OFF, 8_000_000))
        assertEquals(0L, SuperResBudget.estimateOutputBytes(0, 1500, 1.5f, SuperRes.LEVEL_SHARPEN, 8_000_000))
        assertEquals(0L, SuperResBudget.estimateOutputBytes(1000, -1, 1.5f, SuperRes.LEVEL_ENHANCE, 8_000_000))
    }

    @Test
    fun cpuGainBelowOneKeepsSourceSize() {
        // 倍率 ≤ 1 不放大，输出 = 源尺寸
        assertEquals(1000L * 1500L * 4L, SuperResBudget.estimateOutputBytes(1000, 1500, 1f, SuperRes.LEVEL_SHARPEN, 8_000_000))
        assertEquals(1000L * 1500L * 4L, SuperResBudget.estimateOutputBytes(1000, 1500, 0.5f, SuperRes.LEVEL_ENHANCE, 8_000_000))
    }

    @Test
    fun cpuUpscaleScalesBothSides() {
        // 500x800、2 倍、像素上限充足 → 1000x1600
        assertEquals(1000L * 1600L * 4L, SuperResBudget.estimateOutputBytes(500, 800, 2f, SuperRes.LEVEL_ENHANCE, 8_000_000))
    }

    @Test
    fun cpuUpscaleHonoursPixelCap() {
        // 1000x1000、3 倍但像素上限 2M → k = sqrt(2) ≈ 1.4142 → 1414x1414
        assertEquals(1414L * 1414L * 4L, SuperResBudget.estimateOutputBytes(1000, 1000, 3f, SuperRes.LEVEL_SHARPEN, 2_000_000))
    }

    @Test
    fun gpuLevelSimulatesTwoXRounds() {
        // 500x800、目标 2.5×：第一轮 1000x1600，第二轮 2000x3200 后收手
        val est = SuperResBudget.estimateOutputBytes(500, 800, 2.5f, SuperRes.LEVEL_GPU, 8_000_000)
        assertEquals(2000L * 3200L * 4L, est)
    }

    @Test
    fun gpuLevelWithoutAnyRoundFallsBackToCpuEstimate() {
        // 2000x2000 第一轮就超上限 → GPU 会回落 CPU；估算按 CPU 口径（不低估）
        val est = SuperResBudget.estimateOutputBytes(2000, 2000, 2f, SuperRes.LEVEL_GPU, 8_000_000)
        val cpu = SuperResBudget.estimateOutputBytes(2000, 2000, 2f, SuperRes.LEVEL_ENHANCE, 8_000_000)
        assertEquals(cpu, est)
        assertEquals(2828L * 2828L * 4L, est)
    }

    @Test
    fun fitsBudgetBoundary() {
        val heap = 512L * 1024 * 1024
        val budget = 24L * 1024 * 1024
        assertTrue(SuperResBudget.fitsBudget(budget, heap))
        assertTrue(SuperResBudget.fitsBudget(budget - 1, heap))
        assertFalse(SuperResBudget.fitsBudget(budget + 1, heap))
        assertTrue(SuperResBudget.fitsBudget(0, heap))
        // 小内存机（堆 72 MB → 预算下限 6 MB）
        assertTrue(SuperResBudget.fitsBudget(6L * 1024 * 1024, 72L * 1024 * 1024))
        assertFalse(SuperResBudget.fitsBudget(6L * 1024 * 1024 + 1, 72L * 1024 * 1024))
    }

    @Test
    fun settleRemainingCountsDownToZero() {
        assertEquals(150L, SuperResBudget.settleRemainingMs(1_000L, 1_150L))
        assertEquals(1L, SuperResBudget.settleRemainingMs(1_149L, 1_150L))
        assertEquals(0L, SuperResBudget.settleRemainingMs(1_150L, 1_150L))
        assertEquals(0L, SuperResBudget.settleRemainingMs(2_000L, 1_150L))
        assertEquals(0L, SuperResBudget.settleRemainingMs(0L, 0L))
    }

    @Test
    fun keysToEvictKeepsOnlyMatchingPagePrefixes() {
        val keys = listOf(
            "n1#3|2|110", "n1#4|2|110", "n1#10|1|100", "n1#30|2|110", "n2#3|2|110",
        )
        val evicted = SuperResBudget.keysToEvict(keys, listOf("n1#3|", "n1#4|"))
        assertEquals(listOf("n1#10|1|100", "n1#30|2|110", "n2#3|2|110"), evicted)
    }

    @Test
    fun emptyPrefixesEvictEverything() {
        val keys = listOf("n1#3|2|110", "n1#4|2|110")
        assertEquals(keys, SuperResBudget.keysToEvict(keys, emptyList()))
        assertEquals(emptyList<String>(), SuperResBudget.keysToEvict(keys, listOf("n1#3|", "n1#4|")))
        // 空串前缀不算匹配，不能误把整表当成"命中"
        assertEquals(keys, SuperResBudget.keysToEvict(keys, listOf("")))
    }
}