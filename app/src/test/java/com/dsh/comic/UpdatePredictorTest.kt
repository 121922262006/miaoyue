package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 智能更新调度（P1-4）的纯逻辑测试。
 *
 * 预测这种东西"错一点点"的代价很具体：算早了 → 每次检查都白请求（功能失去意义还费流量）；
 * 算晚了 → 有新章不提醒（比死间隔还差）；没有兜底 → 停更的书永远不再检查。
 * 所以这里把三个方向的错法都钉死。
 */
class UpdatePredictorTest {

    private val h = 3_600_000L
    private val d = 24 * h

    @Test
    fun appendSortsAndCapsLog() {
        assertEquals(listOf(1_000L, 3_000L, 5_000L), UpdatePredictor.append(listOf(5_000L, 1_000L), 3_000L))
        val many = (1..30).map { it * 1_000L }
        val capped = UpdatePredictor.append(many, 99_000L)
        assertEquals(UpdatePredictor.MAX_LOG, capped.size)
        assertEquals(99_000L, capped.last())
    }

    @Test
    fun medianNeedsTwoDistinctPoints() {
        assertNull(UpdatePredictor.medianInterval(emptyList()))
        assertNull("一个时间点算不出间隔", UpdatePredictor.medianInterval(listOf(1_000L)))
        assertNull("同一时刻的两条记录不算间隔", UpdatePredictor.medianInterval(listOf(1_000L, 1_000L)))
    }

    @Test
    fun medianIsMiddleInterval() {
        // 间隔 2d / 4d / 6d → 中位数 4d
        val log = listOf(0L, 2 * d, 6 * d, 12 * d)
        assertEquals(4 * d, UpdatePredictor.medianInterval(log))
        // 偶数个间隔取中间两个的平均：间隔 2d / 4d → 3d
        assertEquals(3 * d, UpdatePredictor.medianInterval(listOf(0L, 2 * d, 6 * d)))
    }

    @Test
    fun medianClampsBothEnds() {
        // 一次放好几章：相邻时间戳只差 1 小时 → 按地板 12 小时算（防退化成高频轮询）
        assertEquals(
            UpdatePredictor.MIN_INTERVAL_MS,
            UpdatePredictor.medianInterval(listOf(0L, 1 * h, 2 * h))
        )
        // 停更很久：90 天 → 按上限 30 天算
        assertEquals(UpdatePredictor.MAX_INTERVAL_MS, UpdatePredictor.medianInterval(listOf(0L, 90 * d)))
    }

    @Test
    fun nextExpectedIsLastLogPlusMedian() {
        assertEquals(21 * d, UpdatePredictor.nextExpected(listOf(0L, 7 * d, 14 * d)))
        assertNull(UpdatePredictor.nextExpected(listOf(7 * d)))
    }

    @Test
    fun neverCheckedIsAlwaysDue() {
        assertTrue(UpdatePredictor.shouldCheck(10 * d, 0L, listOf(0L, 7 * d), 6 * h))
    }

    @Test
    fun floorBlocksJustChecked() {
        // 日志间隔 1h → 地板后预测 = 1h + 12h = 13h
        val log = listOf(0L, 1 * h)
        // now=14h 已过预测，但 10h 前刚查过（地板 6h）→ 不查
        assertFalse(UpdatePredictor.shouldCheck(14 * h, 10 * h, log, 6 * h))
        // 同样的时间点，上次检查在 5h 前 → 地板已过且预测到点 → 查
        assertTrue(UpdatePredictor.shouldCheck(14 * h, 5 * h, log, 6 * h))
    }

    @Test
    fun waitsForPrediction() {
        val log = listOf(0L, 7 * d, 14 * d) // 周更 → 预测 21d
        assertTrue("过了预测时间：查", UpdatePredictor.shouldCheck(21 * d + 1, 20 * d, log, 12 * h))
        assertFalse("预测在 3 天后：不白跑源站", UpdatePredictor.shouldCheck(18 * d, 14 * d, log, 12 * h))
    }

    @Test
    fun overdueEscapeHatch() {
        // 预测在 60d，但已经 31 天没查过 → 兜底必须查（书突然改节奏时的安全网）
        val log = listOf(0L, 30 * d)
        assertTrue(UpdatePredictor.shouldCheck(40 * d, 9 * d, log, 12 * h))
    }

    @Test
    fun noHistoryFallsBackToPlainCheck() {
        assertTrue(UpdatePredictor.shouldCheck(10 * d, 9 * d, emptyList(), 12 * h))
    }

    @Test
    fun labelReadsNaturally() {
        val log = listOf(0L, 7 * d, 14 * d) // 预测 21d
        assertNull("没有历史就不显示预测", UpdatePredictor.label(emptyList(), 0L))
        assertEquals("约 3 天后", UpdatePredictor.label(log, 18 * d))
        assertEquals("约 5 小时后", UpdatePredictor.label(log, 21 * d - 5 * h))
        assertEquals("预计已有新章", UpdatePredictor.label(log, 22 * d))
    }

    @Test
    fun labelSubHourUsesMinutes() {
        val log = listOf(0L, 12 * h) // 节奏 12h，下次预计在 24h
        val next = 24 * h
        assertEquals("半小时内用分钟", "约 30 分钟后", UpdatePredictor.label(log, next - 30 * 60_000L))
        assertEquals("不足一分钟向上取整", "约 1 分钟后", UpdatePredictor.label(log, next - 30_000L))
    }
}
