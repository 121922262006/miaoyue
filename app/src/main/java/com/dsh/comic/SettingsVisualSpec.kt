package com.dsh.comic

/**
 * 设置分组圆角卡与书架排序弹窗纯视觉规格（R125 / v0.14.88「UI 画的好看点」延续）。
 *
 * 零 Android 依赖（纯常量与纯函数），供纯 JVM 单测 [SettingsVisualSpecTest] 直接验证：
 * - 设置页圆角分组容器：卡片左右外边距、组内 1dp divider 数与对齐标题的左缩进；
 * - 分组行连续段切分：输入每块是否为设置行（[KIND_ROW] / [KIND_OTHER]），输出连续行下标区间；
 * - 排序弹窗：选中项相邻分隔线抑制、读屏描述与「每行本数」值文案。
 */
object SettingsVisualSpec {

    const val KIND_OTHER: Int = 0
    const val KIND_ROW: Int = 1

    /** 圆角分组卡左右外边距（dp）：在 bg_page 暖米白页面上勾出独立卡片边界。 */
    const val GROUP_CARD_MARGIN_H_DP: Int = 12

    /** 组内分隔线高度（dp，1dp divider）与右侧缩进（dp，对齐 UiKit.baseRow 右内边距）。 */
    const val GROUP_DIVIDER_H_DP: Int = 1
    const val GROUP_DIVIDER_MARGIN_END_DP: Int = 14

    /** 与 UiKit.baseRow 对齐的左内边距、图标宽、标题左间距（dp），决定分隔线起始位置。 */
    const val ROW_START_PAD_DP: Int = 18
    const val ROW_ICON_DP: Int = 22
    const val ROW_TITLE_MARGIN_DP: Int = 16

    /** 排序弹窗根容器留白与上下两张圆角卡之间的间距（dp）。 */
    const val SORT_ROOT_H_PAD_DP: Int = 8
    const val SORT_ROOT_TOP_PAD_DP: Int = 2
    const val SORT_ROOT_BOTTOM_PAD_DP: Int = 4
    const val SORT_CARD_GAP_DP: Int = 10

    /** 排序选项行最小高度与左右 / 上下内边距（dp）。 */
    const val SORT_OPTION_MIN_H_DP: Int = 48
    const val SORT_OPTION_H_PAD_DP: Int = 16
    const val SORT_OPTION_V_PAD_DP: Int = 8

    /** 「每行本数」右侧值胶囊最小高度、内边距与左间距（dp）。 */
    const val SORT_VALUE_PILL_MIN_H_DP: Int = 34
    const val SORT_VALUE_PILL_H_PAD_DP: Int = 12
    const val SORT_VALUE_PILL_V_PAD_DP: Int = 6
    const val SORT_VALUE_PILL_MARGIN_START_DP: Int = 8

    /**
     * 从 [kinds] 中切出连续 [KIND_ROW] 段（闭区间下标，按原顺序、互不重叠）。
     * 空列表或没有行时返回空列表；非 [KIND_ROW] 元素一律视为分段边界（标题 / 组间距 / 页头）。
     */
    fun groupRuns(kinds: List<Int>): List<IntRange> {
        val out = ArrayList<IntRange>()
        var start = -1
        for (i in kinds.indices) {
            if (kinds[i] == KIND_ROW) {
                if (start < 0) start = i
            } else if (start >= 0) {
                out.add(start..(i - 1))
                start = -1
            }
        }
        if (start >= 0) out.add(start..(kinds.lastIndex))
        return out
    }

    /**
     * 组内第 [rowIndex] 行之后（共 [rowCount] 行）是否需要画 1dp divider：
     * 只在相邻两行之间画，组内最后一行底部不画，避免与圆角卡片描边叠出双线。
     */
    fun hasDividerAfter(rowIndex: Int, rowCount: Int): Boolean =
        rowCount > 0 && rowIndex >= 0 && rowIndex < rowCount - 1

    /** 分隔线左缩进（dp）= 行左内边距 + 图标宽 + 标题左间距，使分隔线正好从标题文字起始处开始。 */
    fun dividerInsetStartDp(
        startPadDp: Int = ROW_START_PAD_DP,
        iconDp: Int = ROW_ICON_DP,
        titleMarginDp: Int = ROW_TITLE_MARGIN_DP,
    ): Int = startPadDp.coerceAtLeast(0) + iconDp.coerceAtLeast(0) + titleMarginDp.coerceAtLeast(0)

    /**
     * 排序弹窗相邻两行之间是否画分隔线：当前行或下一行是选中浅珊瑚高亮行时不画，
     * 让选中色带上下边缘干净不断开。
     */
    fun showSortDivider(currentSelected: Boolean, nextSelected: Boolean): Boolean =
        !currentSelected && !nextSelected

    /** 排序选项读屏描述：选中项明确补「已选中」（行尾 ✓ 为纯图形符号，不重复念）。 */
    fun sortOptionContentDescription(label: String, selected: Boolean): String =
        if (selected) "$label，已选中" else label

    /** 「每行本数」值文案：沿用原瀑布流 / 普通列数文案口径，一字不改。 */
    fun spanSummaryText(waterfall: Boolean, spanCount: Int): String =
        if (waterfall) "瀑布流 · 2 本" else "每行 $spanCount 本"
}
