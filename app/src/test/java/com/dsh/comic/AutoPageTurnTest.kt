package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** R104：分页定时自动翻页纯逻辑单测（无 Robolectric）。 */
class AutoPageTurnTest {

    @Test
    fun labelsAndIntervalsDefaultOff() {
        assertEquals("关闭", AutoPageTurn.labelOf(0))
        assertEquals(0L, AutoPageTurn.intervalMs(0))
        assertFalse("档位 0（默认值）视为关闭", AutoPageTurn.isValidLevel(0))
        assertEquals("关闭", AutoPageTurn.LABELS[0])
    }

    @Test
    fun validLevelsMapToSeconds() {
        assertEquals(3000L, AutoPageTurn.intervalMs(1))
        assertEquals(5000L, AutoPageTurn.intervalMs(2))
        assertEquals(8000L, AutoPageTurn.intervalMs(3))
        assertEquals(12000L, AutoPageTurn.intervalMs(4))
        assertTrue(AutoPageTurn.isValidLevel(1))
        assertTrue(AutoPageTurn.isValidLevel(4))
        assertEquals("12 秒/页", AutoPageTurn.labelOf(4))
    }

    @Test
    fun outOfRangeLevelsAreRejectedDefensively() {
        assertFalse(AutoPageTurn.isValidLevel(-1))
        assertFalse(AutoPageTurn.isValidLevel(5))
        assertEquals(0L, AutoPageTurn.intervalMs(-1))
        assertEquals(0L, AutoPageTurn.intervalMs(99))
        // 标签越界回退到「关闭」，不抛异常
        assertEquals("关闭", AutoPageTurn.labelOf(-3))
        assertEquals("关闭", AutoPageTurn.labelOf(9))
    }

    @Test
    fun intervalsStrictlyIncreaseAndMatchLabels() {
        assertEquals(AutoPageTurn.INTERVALS_SEC.size, AutoPageTurn.LABELS.size)
        for (i in 1 until AutoPageTurn.INTERVALS_SEC.size) {
            assertTrue(
                "档位越高间隔越长",
                AutoPageTurn.INTERVALS_SEC[i] > AutoPageTurn.INTERVALS_SEC[i - 1]
            )
        }
    }

    @Test
    fun blockReasonChecksIntervalFirst() {
        // 档位关闭时优先提示去设置，即使同时在连续滚动模式
        val msg = AutoPageTurn.blockReason(level = 0, continuous = true, total = 10, current = 0)
        assertNotNull(msg)
        assertTrue(msg!!.contains("自动翻页间隔"))
    }

    @Test
    fun blockReasonRejectsContinuousModeAndLastPage() {
        val continuousMsg = AutoPageTurn.blockReason(level = 2, continuous = true, total = 10, current = 0)
        assertNotNull(continuousMsg)
        assertTrue(continuousMsg!!.contains("左右翻页"))

        val lastPageMsg = AutoPageTurn.blockReason(level = 2, continuous = false, total = 10, current = 9)
        assertNotNull(lastPageMsg)
        assertTrue(lastPageMsg!!.contains("最后一页"))

        val notReadyMsg = AutoPageTurn.blockReason(level = 2, continuous = false, total = 0, current = 0)
        assertNotNull(notReadyMsg)
    }

    @Test
    fun blockReasonAllowsValidStart() {
        assertNull(AutoPageTurn.blockReason(level = 1, continuous = false, total = 10, current = 0))
        assertNull(AutoPageTurn.blockReason(level = 4, continuous = false, total = 2, current = 0))
    }

    @Test
    fun nextTargetWalksToLastPageThenStops() {
        assertEquals(1, AutoPageTurn.nextTarget(0, 5))
        assertEquals(4, AutoPageTurn.nextTarget(3, 5))
        assertEquals("最后一页无下一页", -1, AutoPageTurn.nextTarget(4, 5))
        assertEquals("单页章节无可翻", -1, AutoPageTurn.nextTarget(0, 1))
        assertEquals("页数无效返回 -1", -1, AutoPageTurn.nextTarget(0, 0))
        // 越界页号按末页处理
        assertEquals(-1, AutoPageTurn.nextTarget(99, 5))
        // 负页号按第 0 页钳位后翻到第 1 页
        assertEquals(1, AutoPageTurn.nextTarget(-3, 5))
    }

    @Test
    fun shouldKeepRunningMatrix() {
        assertFalse(AutoPageTurn.shouldKeepRunning(enabled = false, level = 2, continuous = false))
        assertFalse(AutoPageTurn.shouldKeepRunning(enabled = true, level = 0, continuous = false))
        assertFalse(AutoPageTurn.shouldKeepRunning(enabled = true, level = 2, continuous = true))
        assertTrue(AutoPageTurn.shouldKeepRunning(enabled = true, level = 2, continuous = false))
    }

    @Test
    fun nextStepPausesWithoutFlippingWhenWindowUnfocused() {
        // 对话框 / 长按菜单抢走焦点：即使本页后面还有页，也不能在弹窗背后偷翻
        val step = AutoPageTurn.nextStep(true, 2, false, windowFocused = false, current = 3, total = 10)
        assertEquals(AutoPageTurn.TickAct.PAUSE_UNFOCUSED, step.act)
        assertEquals(-1, step.target)
        assertNull(step.stopReason)
        // 末页在失焦时同样先暂停（恢复焦点后下一轮 tick 再收尾停止）
        assertEquals(
            AutoPageTurn.TickAct.PAUSE_UNFOCUSED,
            AutoPageTurn.nextStep(true, 2, false, false, current = 9, total = 10).act,
        )
    }

    @Test
    fun nextStepAdvancesNormallyWhenFocused() {
        val step = AutoPageTurn.nextStep(true, 2, false, windowFocused = true, current = 3, total = 10)
        assertEquals(AutoPageTurn.TickAct.ADVANCE, step.act)
        assertEquals(4, step.target)
        assertNull(step.stopReason)
    }

    @Test
    fun nextStepStopsAtLastPageOrInvalidMode() {
        val last = AutoPageTurn.nextStep(true, 2, false, windowFocused = true, current = 9, total = 10)
        assertEquals(AutoPageTurn.TickAct.STOP, last.act)
        assertEquals("已到本章末页", last.stopReason)

        val continuous = AutoPageTurn.nextStep(true, 2, continuous = true, windowFocused = true, current = 0, total = 10)
        assertEquals(AutoPageTurn.TickAct.STOP, continuous.act)
        assertEquals("当前模式不支持自动翻页", continuous.stopReason)

        val off = AutoPageTurn.nextStep(enabled = false, level = 2, continuous = false, windowFocused = true, current = 0, total = 10)
        assertEquals(AutoPageTurn.TickAct.STOP, off.act)
    }

    @Test
    fun shouldResumeOnFocusRequiresFocusAndRunningState() {
        assertTrue(AutoPageTurn.shouldResumeOnFocus(true, 2, false, windowFocused = true))
        assertFalse(AutoPageTurn.shouldResumeOnFocus(true, 2, false, windowFocused = false))
        assertFalse(AutoPageTurn.shouldResumeOnFocus(false, 2, false, windowFocused = true))
        assertFalse(AutoPageTurn.shouldResumeOnFocus(true, 0, false, windowFocused = true))
        assertFalse(AutoPageTurn.shouldResumeOnFocus(true, 2, true, windowFocused = true))
    }
}
