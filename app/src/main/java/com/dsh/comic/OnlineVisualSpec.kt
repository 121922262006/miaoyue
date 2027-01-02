package com.dsh.comic

/**
 * 在线页 `OnlineActivity` 纯视觉规格（R124 / v0.14.87「UI 画的好看点」）。
 *
 * 零 Android 依赖（纯数值与纯函数），供纯 JVM 单测 `OnlineVisualSpecTest` 直接验证：
 * - 封面圆角 8dp（`UiKit.roundedOutline` 裁剪，`bg_cover_ph` 占位底保留）；
 * - 文字按钮统一胶囊化（`accent_soft` 底 + `accent_deep` 字色，圆角 16dp，最小高 34dp）；
 * - 详情工具排 6 个胶囊的相邻间距与横向滚动判定、禁用态透明度；
 * - 「加载下一页」居中描边胶囊与行内文字层次参数。
 */
object OnlineVisualSpec {

    /** 书籍行封面圆角（dp）。 */
    const val COVER_RADIUS_DP: Int = 8

    /** 通用文字胶囊圆角（dp）。 */
    const val BUTTON_RADIUS_DP: Int = 16

    /** 通用文字胶囊最小高度（dp）。 */
    const val BUTTON_MIN_H_DP: Int = 34

    /** 通用文字胶囊左右内边距（dp）。 */
    const val BUTTON_H_PAD_DP: Int = 12

    /** 通用文字胶囊上下内边距（dp）。 */
    const val BUTTON_V_PAD_DP: Int = 6

    /** 顶栏紧凑胶囊左右内边距（dp）：顶栏胶囊多，收窄内边距给标题让位。 */
    const val TOP_BAR_BUTTON_H_PAD_DP: Int = 8

    /** 顶栏相邻胶囊右间距（dp）。 */
    const val TOP_BAR_SPACING_DP: Int = 4

    /** 详情工具排相邻胶囊间距（dp）。 */
    const val TOOL_SPACING_DP: Int = 8

    /** 「加载下一页」描边胶囊圆角（dp，真胶囊形）。 */
    const val MORE_CORNER_DP: Int = 999

    /** 「加载下一页」胶囊左右 / 上下内边距（dp）与最小宽度（dp）。 */
    const val MORE_H_PAD_DP: Int = 12
    const val MORE_V_PAD_DP: Int = 10
    const val MORE_MIN_W_DP: Int = 132

    /** 「加载下一页」细描边宽度（dp，取 1dp hairline）。 */
    const val MORE_STROKE_W_DP: Int = 1

    /** 分组行卡片上下内边距（dp，原 12dp 微调到 13dp 更透气，直角 `bg_row` 不变）。 */
    const val ROW_V_PAD_DP: Int = 13

    /** 副标题相对标题的上间距（dp，原 2dp 改为 4dp 不贴脸）。 */
    const val SUB_TOP_PAD_DP: Int = 4

    /** 标题/副标题行距附加量（dp）与倍率。 */
    const val LINE_SPACING_EXTRA_DP: Int = 1
    const val LINE_SPACING_MULT: Float = 1.12f

    /** 胶囊禁用态透明度（下载全部/未读/停止在不可点时的弱化反馈）。 */
    const val DISABLED_ALPHA: Float = 0.42f

    /**
     * 工具排第 [index] 个按钮的 `marginEnd`（dp）：共 [count] 个按钮时最后一个返回 0，
     * 其余返回 [TOOL_SPACING_DP]；越界 / 非正总数安全返回 0，不会给末尾多出一段尾巴间距。
     */
    fun toolSpacingEndDp(index: Int, count: Int): Int =
        if (count <= 1 || index < 0 || index >= count - 1) 0 else TOOL_SPACING_DP

    /** 一组胶囊按 [TOOL_SPACING_DP] 相邻排列时的内容总宽（dp，不含容器自身 padding，不计末尾间距）。 */
    fun toolButtonsWidthDp(buttonWidthsDp: List<Int>): Int {
        if (buttonWidthsDp.isEmpty()) return 0
        val widths = buttonWidthsDp.sumOf { it.coerceAtLeast(0) }
        return widths + TOOL_SPACING_DP * (buttonWidthsDp.size - 1)
    }

    /**
     * 工具排是否需要横向滚动兜底：[availableWidthDp] 为可用宽（扣卡片左右 padding 后），
     * [containerHPaddingDp] 为按钮排容器自身左右 padding 之和。可用宽不足以并排放置时返回 true。
     */
    fun needsHorizontalScroll(
        availableWidthDp: Int,
        buttonWidthsDp: List<Int>,
        containerHPaddingDp: Int = 0,
    ): Boolean {
        if (buttonWidthsDp.isEmpty()) return false
        val needed = toolButtonsWidthDp(buttonWidthsDp) + containerHPaddingDp.coerceAtLeast(0)
        return availableWidthDp < needed
    }

    /** 启用/禁用态对应的透明度。 */
    fun enabledAlpha(enabled: Boolean): Float = if (enabled) 1f else DISABLED_ALPHA
}
