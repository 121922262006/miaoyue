package com.dsh.comic

/**
 * 章末「本章读完」判定（纯逻辑，可 JVM 单测）。R51 / C-02。
 *
 * ## 为什么要单独判定
 * 以前只要**视口第一可见页 = 本章末页**就弹「已读完」过渡卡：条漫里一页就是好几屏，
 * 刚滑到末页顶部、画面才看到这一页的 1/5，就被告知"读完了"；快速甩动惯性还没停稳时
 * 也会反复触发。这里把口径收紧成「**停稳** + 连续模式**末图底部已进入视口**」，翻页模式
 * 仍按整页（末页 + 停稳）判定 —— 翻页模式一屏就是整页，不存在"只看到一半"。
 */
object ChapterCompletionPolicy {

    /** 末图底边与视口底边的取整容差（px）：滚动停稳时两者常差 1~2px。 */
    const val BOTTOM_TOLERANCE_PX = 2

    /**
     * @param page 视口所在页下标（0-based；页内偏移由 [lastBottomVisible] 另行表达）
     * @param pageCount 当前章总页数
     * @param settled 滚动是否已停稳（拖动 / 惯性中为 false）
     * @param lastBottomVisible 连续模式下末图底部是否已进入视口；翻页模式忽略
     * @param continuous 是否连续滚动模式
     */
    fun completed(
        page: Int,
        pageCount: Int,
        settled: Boolean,
        lastBottomVisible: Boolean,
        continuous: Boolean,
    ): Boolean {
        if (pageCount <= 0 || page < 0) return false
        if (!settled) return false
        if (continuous) return lastBottomVisible
        return page == pageCount - 1
    }

    /**
     * 连续模式下末图底边是否已经进入视口（itemBottom 与 viewportBottom 同坐标系，单位 px）。
     * viewportBottom <= 0（还没完成布局）一律视为不可见。
     */
    fun lastBottomVisible(
        itemBottom: Int,
        viewportBottom: Int,
        tolerancePx: Int = BOTTOM_TOLERANCE_PX,
    ): Boolean {
        if (viewportBottom <= 0) return false
        return itemBottom <= viewportBottom + tolerancePx.coerceAtLeast(0)
    }
}