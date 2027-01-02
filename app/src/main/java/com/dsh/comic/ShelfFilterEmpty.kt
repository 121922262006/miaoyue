package com.dsh.comic

/**
 * R116：书架「筛选后无结果」空态文案与一键复位口径（纯 Kotlin，不碰 Android SDK，便于 JVM 单测）。
 *
 * 背景：旧空态不管空的原因是搜索词、合集 chip 还是标签筛选，主按钮一律只切「全部」标签，
 * 搜索词与合集筛选原样保留 —— 搜错词时点唯一出口毫无反应。这里把「当前是哪些条件导致为空」
 * 与「点击出口应复位到什么状态」抽成纯函数，保证文案点名的条件与复位清掉的条件完全一致。
 */
object ShelfFilterEmpty {

    /** 复位后的筛选目标：回到「全部」标签、清空搜索词与合集。 */
    data class ResetTarget(val tab: Int, val query: String, val collection: String)

    /** 空态卡片展示文案与局部刷新键（renderKey 相同才允许跳过重绘）。 */
    data class Copy(
        val title: String,
        val subtitle: String,
        val actionLabel: String,
        val renderKey: String
    )

    private const val MAX_QUERY_LABEL = 24
    private const val MAX_COLLECTION_LABEL = 16

    /** 一键清除筛选的复位目标（唯一口径，测试钉住）。 */
    fun resetTarget(): ResetTarget = ResetTarget(ShelfUpdates.TAB_ALL, "", "")

    /**
     * 筛选无结果时的卡片文案。
     *
     * - 无搜索词时沿用标签自身的情感化标题（如「未读」为空时的「全都看过了」）；
     * - 副标题逐项列出当前真正生效的条件（标签 / 合集 / 搜索），不列出未生效的「全部」；
     * - 有搜索词或合集条件时按钮叫「清除筛选」（会把搜索、合集、标签一起复位）；
     *   只有标签非「全部」时保持用户熟悉的「看全部」。
     */
    fun filteredCopy(tab: Int, rawQuery: String, collection: String): Copy {
        val q = rawQuery.trim()
        val col = collection.trim()
        val hasQuery = q.isNotEmpty()
        val hasCol = col.isNotEmpty()
        val hasTab = tab != ShelfUpdates.TAB_ALL

        val title = if (!hasQuery) ShelfUpdates.emptyTitle(tab) else "没有找到匹配的漫画"
        val parts = ArrayList<String>(3)
        if (hasTab) parts.add("标签「${ShelfUpdates.tabLabel(tab)}」")
        if (hasCol) parts.add("合集「${shorten(col, MAX_COLLECTION_LABEL)}」")
        if (hasQuery) parts.add("搜索「${shorten(q, MAX_QUERY_LABEL)}」")

        val subtitle = if (parts.isNotEmpty()) {
            "当前筛选：" + parts.joinToString(" + ") + "，没有匹配的书。"
        } else {
            "换个标签看看，或者清除筛选条件。"
        }
        val actionLabel = if (hasQuery || hasCol) "清除筛选" else "看全部"
        return Copy(
            title = title,
            subtitle = subtitle,
            actionLabel = actionLabel,
            renderKey = "filtered:$tab|$q|$col",
        )
    }

    private fun shorten(s: String, max: Int): String =
        if (s.length > max) s.take(max) + "…" else s
}
