package com.dsh.comic

/**
 * 阅读器「跳到第几页」弹窗纯视觉与输入校验规格（R133 / v0.14.96）。
 *
 * 零 Android 依赖，供纯 JVM 单测 [PageJumpVisualSpecTest] 直接验证：
 * - 顶部当前进度副标题与「/ N」单位后缀；
 * - 快捷目标胶囊（首页 / 25% / 50% / 75% / 末页）：首页与末页优先保留，
 *   百分比目标若恰为首末页（避免贴上「50%」标签却跳第 1 页）或与前面胶囊页码重复则剔除，
 *   保证结果页码落在 1..total 内且不重复；total <= 1 返回空列表（UI 隐藏快捷区）。
 * - 微调步长：从 [-10, -5, 5, 10] 中仅保留绝对值小于 total 的有意义步长，避免一步顶满全程；
 * - 输入解析与范围校验（trim、toLongOrNull 防 Int/Long 溢出）与微调钳制。
 */
object PageJumpVisualSpec {

    const val CARD_GAP_DP: Int = 14
    const val FIELD_CARD_RADIUS_DP: Int = 14
    const val PILL_RADIUS_DP: Int = 100
    const val INPUT_SP: Float = 20f

    val STEP_CANDIDATES: List<Int> = listOf(-10, -5, 5, 10)
    private val PERCENTS: List<Int> = listOf(25, 50, 75)

    data class QuickTarget(val label: String, val page: Int)

    /** 顶部副标题「当前第 X 页 · 共 N 页」，X = (currentIndex + 1) 钳制在 1..total。 */
    fun currentPageLabel(currentIndex: Int, total: Int): String {
        if (total <= 0) return "当前第 1 页 · 共 ${total.coerceAtLeast(0)} 页"
        val x = (currentIndex.toLong() + 1L).coerceIn(1L, total.toLong()).toInt()
        return "当前第 $x 页 · 共 $total 页"
    }

    /** 输入框右侧灰色单位小字「/ N」。 */
    fun totalSuffix(total: Int): String = "/ $total"

    /** 快捷胶囊目标：1-based 页码，按页码去重且过滤在 1..total 外。 */
    fun quickTargets(total: Int): List<QuickTarget> {
        if (total <= 1) return emptyList()
        val candidates = listOf(
            QuickTarget("首页", 1),
            *PERCENTS.map { pct ->
                val page = ((total.toLong() * pct + 50L) / 100L).coerceIn(1L, total.toLong()).toInt()
                QuickTarget("$pct%", page)
            }.toTypedArray(),
            QuickTarget("末页", total),
        )
        val seen = LinkedHashSet<Int>()
        val out = ArrayList<QuickTarget>()
        for (c in candidates) {
            if (c.page !in 1..total) continue
            if (c.label.endsWith("%") && (c.page == 1 || c.page == total)) continue
            if (seen.add(c.page)) out.add(c)
        }
        return out
    }

    /** 微调步长列表：total <= 1 或无「步幅小于总页数」的候选步长时返回空列表。 */
    fun stepSteps(total: Int): List<Int> {
        if (total <= 1) return emptyList()
        return STEP_CANDIDATES.filter { kotlin.math.abs(it) < total }
    }

    /** 把页码钳制在 1..total；total <= 0 防御性返回 1。 */
    fun clampPage(page: Long, total: Int): Int {
        val maxPage = total.coerceAtLeast(1).toLong()
        return page.coerceIn(1L, maxPage).toInt()
    }

    /** 解析用户输入页码：trim + toLongOrNull 防溢出 + 1..total 范围校验；非法返回 null。 */
    fun parsePage(raw: String, total: Int): Int? {
        if (total <= 0) return null
        val n = raw.trim().toLongOrNull() ?: return null
        if (n < 1L || n > total.toLong()) return null
        return n.toInt()
    }

    /**
     * 微调按钮点击后的目标页（1-based）：
     * 优先取当前输入框数值（先钳到 1..total 防加减溢出），空串/非数字/超 Long 溢出时回退当前页，
     * 加上 delta 后再钳制到 1..total。
     */
    fun stepPage(currentText: String, currentIndex: Int, delta: Int, total: Int): Int {
        val maxPage = total.coerceAtLeast(1)
        val base = currentText.trim().toLongOrNull()?.coerceIn(1L, maxPage.toLong())
            ?: (currentIndex.toLong() + 1L).coerceIn(1L, maxPage.toLong())
        return (base + delta).coerceIn(1L, maxPage.toLong()).toInt()
    }
}
