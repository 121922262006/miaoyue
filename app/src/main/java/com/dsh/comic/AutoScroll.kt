package com.dsh.comic

/**
 * 自动滚动（条漫"躺着往下看"）。
 *
 * 为什么值得做：调研清单里 Mihon 开了五年的需求（#10 仍未实现），
 * 而条漫天生适合自动往下滚 —— 用户不需要每几秒动一下手指。
 *
 * 设计：
 * - 速度用 **dp/秒**（而不是 px），这样在 1080p 和 2K 手机上"看起来一样快"；
 * - 五档够用（很慢 18 → 很快 150 dp/s，约等于每秒钟滚 1/6 屏到 1.3 屏）；
 * - 每次走多少像素由"帧间隔"决定，因此**必须把实际耗时传进来**（掉帧时不该慢下来）。
 *
 * 纯逻辑，可单测。
 */
object AutoScroll {

    /** 档位 0 = 关闭；1~5 由慢到快（dp/秒） */
    val SPEEDS_DP_PER_SEC = intArrayOf(0, 18, 34, 58, 95, 150)

    val LABELS = arrayOf("关闭", "很慢", "慢", "中", "快", "很快")

    fun isValidLevel(level: Int) = level in 1 until SPEEDS_DP_PER_SEC.size

    fun labelOf(level: Int): String = LABELS.getOrElse(level) { LABELS[0] }

    fun dpPerSec(level: Int): Int = SPEEDS_DP_PER_SEC.getOrElse(level) { 0 }

    /**
     * 这一次要滚多少像素。
     *
     * @param elapsedMs 距上次滚动的实际毫秒数（由调用方测量；掉帧时自动走得多一点，速度才稳定）
     * @return 像素数；速度档非法或时间为 0 时返回 0
     */
    fun pxFor(level: Int, density: Float, elapsedMs: Long): Int {
        if (!isValidLevel(level) || elapsedMs <= 0L || density <= 0f) return 0
        val pxPerMs = dpPerSec(level) * density / 1000.0
        return (pxPerMs * elapsedMs).toInt().coerceAtLeast(1)
    }

    /** 一屏大概要滚多久（给 UI 显示"每屏约 N 秒"，也让用户能对上直觉） */
    fun secondsPerScreen(level: Int, screenHeightPx: Int, density: Float): Int {
        if (!isValidLevel(level) || density <= 0f || screenHeightPx <= 0) return 0
        val pxPerSec = dpPerSec(level) * density
        return (screenHeightPx / pxPerSec).toInt().coerceAtLeast(1)
    }
}
