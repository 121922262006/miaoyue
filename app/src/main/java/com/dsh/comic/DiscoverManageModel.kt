package com.dsh.comic

/**
 * R121：发现页「我的订阅源」管理区纯逻辑（零 Android 依赖，便于 JVM 单测）。
 *
 * 参考 mihon / komikku 书源管理的交互口径（只借思路、独立实现）：
 * - 展开/收起行的副标题必须跟随真实展开状态；
 * - 筛选无结果的空态要点名当前生效的筛选条件，并给出与条件匹配的一键复位出口；
 * - 横向分类 chip 只在未完整露出时滚入可视区（尽量居中并夹紧边界）。
 */
object DiscoverManageModel {

    const val ALL_CATEGORY: String = "全部"

    data class EmptyState(
        val message: String,
        val actionLabel: String?,
    )

    /** 展开/收起副标题文案：`N 个 · 点击展开` / `N 个 · 点击收起`。 */
    fun headerValue(sourceCount: Int, expanded: Boolean): String {
        val n = sourceCount.coerceAtLeast(0)
        return if (expanded) "$n 个 · 点击收起" else "$n 个 · 点击展开"
    }

    /**
     * 空态文案与动作按钮文案；列表非空（[shownCount] > 0）时返回 null。
     *
     * - 一个订阅源都没有：引导去「+ 添加订阅 / 导入 OPML」，不给无意义的「清空筛选」按钮；
     * - 有源但被分类/搜索过滤光：逐项列出实际生效条件，按钮文案与复位范围一致
     *   （仅搜索→「清空搜索」；仅分类→「查看全部来源」；两者都有→「清空搜索并看全部」）。
     */
    fun emptyState(allCount: Int, shownCount: Int, category: String, rawQuery: String): EmptyState? {
        if (shownCount > 0) return null
        if (allCount <= 0) {
            return EmptyState(
                message = "还没有订阅源。点上方「+ 添加订阅」或「导入 OPML」添加。",
                actionLabel = null,
            )
        }
        val q = rawQuery.trim()
        val cat = category.trim()
        val hasQuery = q.isNotEmpty()
        val hasCat = cat.isNotEmpty() && cat != ALL_CATEGORY
        if (!hasQuery && !hasCat) {
            return EmptyState(
                message = "暂时没有可显示的订阅源。",
                actionLabel = "查看全部",
            )
        }
        val parts = ArrayList<String>(2)
        if (hasCat) parts.add("分类「${shorten(cat, MAX_CAT_LABEL)}」")
        if (hasQuery) parts.add("搜索「${shorten(q, MAX_QUERY_LABEL)}」")
        val actionLabel = when {
            hasQuery && hasCat -> "清空搜索并看全部"
            hasQuery -> "清空搜索"
            else -> "查看全部来源"
        }
        return EmptyState(
            message = "没有匹配的订阅源（当前" + parts.joinToString(" + ") + "）。",
            actionLabel = actionLabel,
        )
    }

    /** 一键复位的目标筛选状态：分类「全部」+ 空搜索词。 */
    fun resetFilter(): Pair<String, String> = ALL_CATEGORY to ""

    /**
     * 选中分类 chip 的目标横向滚动偏移。
     *
     * - 已完整落在可视区（含两侧 [horizontalPadding] 留白）内时保持 [currentScrollX] 不动；
     * - 否则向 chip 居中位置滚动，并夹紧到 `[0, maxScroll]`；
     * - 内容不足一屏宽（[contentWidth] <= [viewportWidth]）时目标恒为 0。
     */
    fun chipScrollTarget(
        currentScrollX: Int,
        itemLeft: Int,
        itemRight: Int,
        viewportWidth: Int,
        contentWidth: Int,
        horizontalPadding: Int,
    ): Int {
        val maxScroll = (contentWidth - viewportWidth).coerceAtLeast(0)
        if (viewportWidth <= 0 || itemRight <= itemLeft) return currentScrollX.coerceIn(0, maxScroll)
        val pad = horizontalPadding.coerceAtLeast(0)
        val visLeft = currentScrollX + pad
        val visRight = currentScrollX + viewportWidth - pad
        if (itemLeft >= visLeft && itemRight <= visRight) {
            return currentScrollX.coerceIn(0, maxScroll)
        }
        val center = itemLeft + (itemRight - itemLeft) / 2
        return (center - viewportWidth / 2).coerceIn(0, maxScroll)
    }

    private const val MAX_QUERY_LABEL = 24
    private const val MAX_CAT_LABEL = 16

    private fun shorten(s: String, max: Int): String =
        if (s.length > max) s.take(max) + "…" else s
}
