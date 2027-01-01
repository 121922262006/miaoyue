package com.dsh.comic

/**
 * R77 / C-06：页面布局维度（单页 / 双页并排 / 自动）。
 *
 * 把「一屏几页」（布局）从「怎么翻」（阅读模式：左右翻页 / 上下连续 / 左右连续）里拆出来，
 * 两个维度正交：
 * - 阅读模式（[ReaderSettings.MODE_PAGE] / `continuous`）决定用手势翻页还是列表滚动；
 * - 页面布局（本类）决定连续网格里每行排一页还是两页。
 *
 * 兼容旧模型：旧版「横向连续」= 连续 + 双页并排（`dual` 布尔）。读侧仍按旧值迁移一次
 * （见 [Prefs.pageLayout]）；写侧保持 `dual` 与新键同步，旧代码（预设匹配 / 快捷循环）照常工作。
 *
 * 翻页模式恒单页：左右翻页用的是 ViewPager2（一屏一页），双页并排只在连续网格里成立 ——
 * 所以 [dualInMode] 在 `continuous == false` 时一律返回 false，而不是悄悄改变翻页行为。
 */
object PageLayout {

    const val SINGLE = 0
    const val DOUBLE = 1
    const val AUTO = 2
    const val COUNT = 3

    /**
     * AUTO 判定的屏宽阈值（dp）。≥ 600dp（Material 的「宽屏」分界）视为可以并排两页：
     * 平板、展开的折叠屏、手机横屏都够宽；普通手机竖屏不到阈值 → 单页。
     */
    const val WIDE_DP = 600

    val LABELS = arrayOf("单页", "双页并排", "自动（宽屏双页）")

    /** 非法 / 越界值归「单页」（旧数据或手改脏值不能让设置页崩）。 */
    fun sanitize(v: Int): Int = if (v in 0 until COUNT) v else SINGLE

    fun label(v: Int): String = LABELS[sanitize(v)]

    /** AUTO 的判定：只依当前屏宽（旋转 / 折叠屏展开由宿主在配置变化时重新调用）。 */
    fun autoDouble(widthDp: Int): Boolean = widthDp >= WIDE_DP

    /** 不考虑模式时，给定屏宽下该布局是不是双页。 */
    fun effective(layout: Int, widthDp: Int): Boolean = when (sanitize(layout)) {
        DOUBLE -> true
        AUTO -> autoDouble(widthDp)
        else -> false
    }

    /**
     * 当前阅读模式下是否真的并排：
     * 左右翻页（[continuous] = false）恒单页；连续滚动时按 [effective] 判定。
     */
    fun dualInMode(layout: Int, continuous: Boolean, widthDp: Int): Boolean =
        continuous && effective(layout, widthDp)

    /** 连续网格列数（1 = 单列，2 = 双页并排；翻页模式不用它）。 */
    fun columns(layout: Int, continuous: Boolean, widthDp: Int): Int =
        if (dualInMode(layout, continuous, widthDp)) 2 else 1

    /** 设置页副文案：说明当前选择的含义与生效条件。 */
    fun hint(layout: Int, continuous: Boolean): String = when (sanitize(layout)) {
        SINGLE -> "连续滚动时每行一页"
        DOUBLE -> if (continuous) {
            "每行并排两页（封面独占 / 左右交换 / 配对边界照常生效）"
        } else {
            "左右翻页恒为单页：双页并排只在上下连续滚动时生效"
        }
        else -> "屏宽 ≥ ${WIDE_DP}dp（平板 / 展开的折叠屏 / 手机横屏）自动并排两页，其余单页"
    }

    /** 纯判定：新的屏宽是否改变并排结果（配置变化时决定要不要重排）。 */
    fun dualChanged(layout: Int, continuous: Boolean, oldWidthDp: Int, newWidthDp: Int): Boolean =
        dualInMode(layout, continuous, oldWidthDp) != dualInMode(layout, continuous, newWidthDp)
}
