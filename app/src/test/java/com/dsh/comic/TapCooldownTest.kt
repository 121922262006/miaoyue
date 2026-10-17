package com.dsh.comic

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「滑动刚落停时别马上响应唤菜单」的窗口判定。
 *
 * 依据用户调研原话（venera#680）：『阅读中手指滑动结束会很容易触发操作栏弹出』。
 * 这里把窗口边界、未滚动、时钟异常三种情形钉住。
 */
class TapCooldownTest {

    @Test
    fun neverScrolledNeverBlocks() {
        // 还没滚动过（进阅读器后第一次点击就要能唤菜单）
        assertFalse(TapCooldown.shouldIgnoreMenu(0L, 10_000L))
        assertFalse(TapCooldown.shouldIgnoreMenu(-1L, 10_000L))
    }

    @Test
    fun clickRightAfterScrollStopIsBlocked() {
        val stop = 5_000L
        assertTrue("刚停就点，尾巴那一下会被吞", TapCooldown.shouldIgnoreMenu(stop, stop))
        assertTrue(TapCooldown.shouldIgnoreMenu(stop, stop + 249L))
    }

    @Test
    fun boundaryIsExclusive() {
        val stop = 5_000L
        // 恰好 250ms：窗口是左闭右开 → 已放行
        assertFalse(TapCooldown.shouldIgnoreMenu(stop, stop + TapCooldown.MENU_WINDOW_MS))
        assertFalse(TapCooldown.shouldIgnoreMenu(stop, stop + 1_000L))
    }

    @Test
    fun clockAnomalyDoesNotSwallowClicks() {
        // 时间倒流（uptimeMillis 重置等）：宁可多弹一次工具栏，也别"点了没反应"
        assertFalse(TapCooldown.shouldIgnoreMenu(9_000L, 5_000L))
    }
}
