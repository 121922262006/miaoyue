package com.dsh.comic

/**
 * 书架长按菜单 / 合集弹窗选项行与缓存列表分组卡的纯视觉规格（R126 / v0.14.89「UI 画的好看点」延续）。
 *
 * 零 Android import（纯常量与纯函数），供纯 JVM 单测 [MenuVisualSpecTest] 直接验证：
 * - 弹窗圆角卡选项行：行高下限、图标/文字间距、分隔线左缩进、选中分隔线抑制与读屏描述；
 * - 合集选择：多本共同所在合集的判定、当前合集精确下标匹配、「新建合集」尾项判定；
 * - 缓存页逐本卡：分隔线对齐缩略图后文字起点的左缩进与封面缩略图圆角。
 */
object MenuVisualSpec {

    /** 选项行最小高度（dp）：与 `touch_min` 同为 48dp，高于 44dp 触控下限。 */
    const val MENU_OPTION_MIN_H_DP: Int = 48
    const val MENU_OPTION_H_PAD_DP: Int = 16
    const val MENU_OPTION_V_PAD_DP: Int = 8

    /** 左侧图标尺寸（dp）与图标到文字的间距（dp）。 */
    const val MENU_ICON_DP: Int = 20
    const val MENU_ICON_MARGIN_END_DP: Int = 14

    /** 选项标题字号（sp）与选中行尾勾选标记字号（sp）。 */
    const val MENU_TEXT_SP: Float = 15.5f
    const val MENU_CHECK_SP: Float = 16f

    /** 弹窗外层容器左右留白（dp）与底部留白（dp）：让内部圆角卡不贴弹窗边缘。 */
    const val MENU_CARD_H_PAD_DP: Int = 8
    const val MENU_CARD_BOTTOM_PAD_DP: Int = 2

    /** 缓存页逐本卡：行左内边距 18dp + 封面宽 40dp + 封面右间距 12dp = 70dp（分隔线对齐标题起点）。 */
    const val CACHE_BOOK_DIVIDER_INSET_DP: Int = 70

    /** 缓存页逐本封面缩略图圆角（dp）：与首字占位底图的 9dp 圆角一致。 */
    const val CACHE_THUMB_RADIUS_DP: Int = 9

    /** 「归入合集」列表尾部新建项文案（与原实现逐字一致）。 */
    const val NEW_COLLECTION_LABEL: String = "＋ 新建合集…"

    /** 选项行分隔线左缩进（dp）：从文字起始处开始，避开左侧图标。 */
    fun optionDividerInsetStartDp(hasIcon: Boolean = true): Int =
        MENU_OPTION_H_PAD_DP + if (hasIcon) MENU_ICON_DP + MENU_ICON_MARGIN_END_DP else 0

    /** 相邻选项之间是否画分隔线：任一侧为选中浅底行时不画，保持选中色带边缘完整。 */
    fun showOptionDivider(currentSelected: Boolean, nextSelected: Boolean): Boolean =
        !currentSelected && !nextSelected

    /** 选项行读屏描述：选中项补「，已选中」（行尾 ✓ 为纯图形符号不重复读屏）。 */
    fun optionContentDescription(label: String, selected: Boolean): String =
        if (selected) "$label，已选中" else label

    /**
     * 多本书共同所在合集：全部非空、不等于未分组哨兵 [noCollection] 且完全一致时返回该合集名，
     * 否则返回空串（不标选中）。空列表同样返回空串。
     */
    fun commonCollection(collections: List<String>, noCollection: String): String {
        if (collections.isEmpty()) return ""
        val first = collections.first()
        if (first.isEmpty() || first == noCollection) return ""
        return if (collections.all { it == first }) first else ""
    }

    /** 当前值在候选列表中的精确下标；空串或未命中返回 -1。 */
    fun selectedIndex(options: List<String>, current: String): Int =
        if (current.isEmpty()) -1 else options.indexOf(current)

    /** 点击下标是否指向尾部的「新建合集」项（合法下标且不在合集区间 [0, collectionCount) 内）。 */
    fun isNewCollectionOption(index: Int, collectionCount: Int): Boolean =
        collectionCount >= 0 && index == collectionCount
}
