package com.dsh.comic

/**
 * 「滑动刚落停时别立刻响应唤菜单」（2026-10-17 用户体验轮）。
 *
 * 用户调研原话：『阅读中手指滑动结束会很容易触发操作栏弹出，很影响全面阅读』（venera#680）。
 * 手指离开屏幕的那一瞬，尾巴上的一下轻触常被系统当成 click 派发，于是工具栏"自己弹出来"。
 * 给滚动停止后一个小冷却窗口即可。
 *
 * **只约束「唤菜单」这一种动作**：有意的翻页点击绝不能被吞掉——点了没反应是比误弹更糟的
 * 误伤。真要翻页时用户是"点"，不会正好卡在滑动落停的 250ms 里。
 *
 * 纯逻辑，方便单测锁住窗口边界。
 */
object TapCooldown {

    /**
     * 冷却窗口：滑动停止后这么久内的一次单击不唤菜单。
     * 取 250ms —— 短到用户察觉不到"点了没反应"，又能盖住滚动惯性结束时的那一下。
     */
    const val MENU_WINDOW_MS = 250L

    /**
     * @param lastScrollStopAt 最近一次滚动停止的时刻（`SystemClock.uptimeMillis()`）；<= 0 表示从未滚动
     * @param now              本次点击时刻
     * @return true = 这次「唤菜单」应当被忽略（仍在冷却窗口内）
     */
    fun shouldIgnoreMenu(lastScrollStopAt: Long, now: Long): Boolean {
        if (lastScrollStopAt <= 0L) return false
        val dt = now - lastScrollStopAt
        // 时间倒流（时钟异常 / 重置）：不吞点击 —— 宁可多弹一次工具栏，也别点了没反应
        if (dt < 0L) return false
        return dt < MENU_WINDOW_MS
    }
}
