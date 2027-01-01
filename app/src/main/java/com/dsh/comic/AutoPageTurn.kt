package com.dsh.comic

/**
 * R104：分页模式下的定时自动翻页（参考 Tachiyomi 系阅读器「自动翻页」的交互思路，独立实现）。
 *
 * 与「自动滚动」([AutoScroll]) 的分工：自动滚动只服务连续滚动（条漫躺着看），
 * 传统页漫的左右翻页没有对应的定时翻页入口 —— 手捧着看时每隔几秒点一下屏幕。
 * 这里把「间隔档位 / 启动前置校验 / 下一页目标 / 是否继续计时」抽成纯逻辑，
 * 方便单测；真正的计时与翻页动作在 `ReaderActivity`。
 *
 * 约定：
 * - 档位 0 = 关闭（默认关）；1~4 对应 3/5/8/12 秒一页（慢到快）。
 * - 只在「左右翻页」模式生效；连续滚动有自己的自动滚动，不混用。
 * - 到本章最后一页自动停止，不自动跨章（跨章由用户控制，避免翻着翻着跑远）。
 *
 * 纯 JVM：不碰 Android SDK，可直接单测。
 */
object AutoPageTurn {

    /** 档位 → 秒数；0 = 关闭 */
    val INTERVALS_SEC = intArrayOf(0, 3, 5, 8, 12)

    val LABELS = arrayOf("关闭", "3 秒/页", "5 秒/页", "8 秒/页", "12 秒/页")

    /** 合法档位（1 ~ 4）；0 表示关闭，越界视为无效。 */
    fun isValidLevel(level: Int): Boolean = level in 1 until INTERVALS_SEC.size

    /** 档位对应定时间隔（毫秒）；关闭或越界返回 0。 */
    fun intervalMs(level: Int): Long =
        if (isValidLevel(level)) INTERVALS_SEC[level] * 1000L else 0L

    fun labelOf(level: Int): String = LABELS.getOrElse(level) { LABELS[0] }

    /**
     * 启动自动翻页前的校验。
     * @return null 表示可以启动；否则返回给用户看的原因。
     */
    fun blockReason(level: Int, continuous: Boolean, total: Int, current: Int): String? = when {
        !isValidLevel(level) -> "先在「阅读设置 → 自动翻页间隔」里选一个间隔"
        continuous -> "自动翻页只在「左右翻页」模式下可用"
        total <= 0 -> "页面还没加载好，稍后再试"
        current >= total - 1 -> "已经在最后一页，无需自动翻页"
        else -> null
    }

    /**
     * 当前页的下一页页号（0-based）。
     * 已在最后一页、页数无效时返回 -1（调用方据此停止自动翻页）。
     */
    fun nextTarget(current: Int, total: Int): Int {
        if (total <= 0) return -1
        val cur = current.coerceIn(0, total - 1)
        return if (cur >= total - 1) -1 else cur + 1
    }

    /** 翻页 / 切回前台后是否继续下一轮计时：开着、档位合法、且仍在左右翻页模式。 */
    fun shouldKeepRunning(enabled: Boolean, level: Int, continuous: Boolean): Boolean =
        enabled && isValidLevel(level) && !continuous
}
