package com.dsh.comic

/**
 * 阅读设置圆角分组卡纯视觉规格（R129 / v0.14.92「UI 画的好看点」延续）。
 *
 * 零 Android 依赖（纯常量与纯函数），供纯 JVM 单测 [ReaderVisualSpecTest] 直接验证：
 * 连续「设置行」标记切分为分组区间、组内分隔线判定与卡片 / 分隔线尺寸 token。
 */
object ReaderVisualSpec {

    /** 圆角分组卡左右外边距（dp）：listBox 自身无左右内边距，12dp 在 bg_page 页面上勾出独立卡片边界。 */
    const val GROUP_CARD_MARGIN_H_DP: Int = 12

    /** 圆角分组卡底部呼吸间距（dp）。 */
    const val GROUP_CARD_BOTTOM_MARGIN_DP: Int = 8

    /** 小节标题左右内边距（dp）= 卡片左 margin + 行左内边距 18dp，使标题文字与卡内行标题左对齐。 */
    const val SECTION_HEADER_H_PAD_DP: Int = GROUP_CARD_MARGIN_H_DP + 18

    /** 组内分隔线高度（dp）、左缩进（dp，对齐无图标行标题起点 18dp）与右缩进（dp，对齐行右内边距 14dp）。 */
    const val GROUP_DIVIDER_H_DP: Int = 1
    const val GROUP_DIVIDER_MARGIN_START_DP: Int = 18
    const val GROUP_DIVIDER_MARGIN_END_DP: Int = 14

    /** 行最小高度（dp，对齐设置页 row_height）与右侧当前值左侧最小间距（dp）。 */
    const val ROW_MIN_H_DP: Int = 56
    const val ROW_VALUE_MARGIN_START_DP: Int = 12

    /**
     * 从 [flags] 中切出连续 true（设置行）的闭区间下标段（按原顺序、互不重叠）。
     * false 代表小节标题、说明小字或尾部占位等非设置行，一律作为分组边界原样留在卡片外；
     * 空列表或全 false 返回空列表。
     */
    fun groupRuns(flags: List<Boolean>): List<IntRange> {
        val out = ArrayList<IntRange>()
        var start = -1
        for (i in flags.indices) {
            if (flags[i]) {
                if (start < 0) start = i
            } else if (start >= 0) {
                out.add(start..(i - 1))
                start = -1
            }
        }
        if (start >= 0) out.add(start..flags.lastIndex)
        return out
    }

    /**
     * 组内第 [rowIndexInGroup] 行之后（共 [groupSize] 行）是否画 1dp divider：
     * 只在相邻两行之间画，组内最后一行不画，避免与圆角卡底部描边叠出双线。
     */
    fun hasDividerAfter(rowIndexInGroup: Int, groupSize: Int): Boolean =
        groupSize > 0 && rowIndexInGroup >= 0 && rowIndexInGroup < groupSize - 1
}
