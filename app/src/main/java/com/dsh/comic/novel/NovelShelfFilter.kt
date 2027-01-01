package com.dsh.comic.novel

import java.util.Locale

/**
 * 小说书架阅读状态筛选与自然排序纯逻辑（R96 / v0.14.59）。
 *
 * 参考 Kototoro「漫画+小说统一书架」按阅读状态组织与浏览书目的信息架构思路（只借交互思路，
 * 不引入依赖、不复制代码），独立实现与小说卡片角标一致的三档状态筛选、关键词过滤与稳定排序。
 */
object NovelShelfFilter {

    const val FILTER_ALL = 0
    const val FILTER_UNREAD = 1
    const val FILTER_READING = 2
    const val FILTER_FINISHED = 3

    const val SORT_ADDED = 0
    const val SORT_TITLE = 1
    const val SORT_RECENT = 2
    const val SORT_PROGRESS = 3

    fun coerceFilter(v: Int): Int = v.coerceIn(FILTER_ALL, FILTER_FINISHED)

    /**
     * 状态筛选口径与书架卡片角标完全一致：
     * 进度 <= 0 为未读（角标隐藏）、1..99 为在读（百分比角标）、>= 100 为已读完（「已读」角标）。
     */
    fun matchesStatus(filter: Int, percent: Int): Boolean {
        val p = percent.coerceIn(0, 100)
        return when (coerceFilter(filter)) {
            FILTER_UNREAD -> p <= 0
            FILTER_READING -> p in 1..99
            FILTER_FINISHED -> p >= 100
            else -> true
        }
    }

    /** 书名 / 作者关键词匹配：去首尾空白、忽略大小写；空关键词匹配全部。 */
    fun matchesQuery(title: String, author: String, query: String): Boolean {
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) return true
        return title.lowercase(Locale.ROOT).contains(q) || author.lowercase(Locale.ROOT).contains(q)
    }

    /**
     * 自然顺序比较：连续数字段按数值大小比较，其余段忽略大小写比较。
     * 因此「第2卷」排在「第10卷」前；数值相同但前导零或大小写不同的用原文兜底保证全序稳定。
     */
    fun compareNatural(a: String, b: String): Int {
        val sa = a.trim()
        val sb = b.trim()
        var i = 0
        var j = 0
        while (i < sa.length && j < sb.length) {
            val endA = segmentEnd(sa, i)
            val endB = segmentEnd(sb, j)
            if (sa[i].isDigit() && sb[j].isDigit()) {
                val numA = sa.substring(i, endA).trimStart('0')
                val numB = sb.substring(j, endB).trimStart('0')
                if (numA.length != numB.length) return numA.length.compareTo(numB.length)
                val cmpNum = numA.compareTo(numB)
                if (cmpNum != 0) return cmpNum
            } else {
                val segA = sa.substring(i, endA).lowercase(Locale.ROOT)
                val segB = sb.substring(j, endB).lowercase(Locale.ROOT)
                val cmpSeg = segA.compareTo(segB)
                if (cmpSeg != 0) return cmpSeg
            }
            i = endA
            j = endB
        }
        if (i < sa.length) return 1
        if (j < sb.length) return -1
        val ci = sa.lowercase(Locale.ROOT).compareTo(sb.lowercase(Locale.ROOT))
        return if (ci != 0) ci else sa.compareTo(sb)
    }

    private fun segmentEnd(s: String, start: Int): Int {
        val digit = s[start].isDigit()
        var k = start + 1
        while (k < s.length && s[k].isDigit() == digit) k++
        return k
    }

    private fun compareAdded(a: Novel, b: Novel): Int {
        val byAdded = b.addedAt.compareTo(a.addedAt)
        if (byAdded != 0) return byAdded
        return compareNatural(a.title, b.title).takeIf { it != 0 } ?: a.id.compareTo(b.id)
    }

    /**
     * 关键词 + 阅读状态筛选后再按 [sortMode] 排序；各排序维度均有确定性的并列决胜键，避免刷新时顺序跳动。
     */
    fun filterAndSort(
        items: List<Novel>,
        progressOf: (String) -> Int,
        openedAtOf: (String) -> Long,
        query: String,
        filter: Int,
        sortMode: Int,
    ): List<Novel> {
        val filtered = items.filter { n ->
            matchesStatus(filter, progressOf(n.id)) && matchesQuery(n.title, n.author, query)
        }
        return when (sortMode) {
            SORT_TITLE -> filtered.sortedWith { a, b ->
                compareNatural(a.title, b.title).takeIf { it != 0 } ?: compareAdded(a, b)
            }
            SORT_RECENT -> filtered.sortedWith { a, b ->
                val byRecent = openedAtOf(b.id).compareTo(openedAtOf(a.id))
                if (byRecent != 0) byRecent else {
                    compareNatural(a.title, b.title).takeIf { it != 0 } ?: compareAdded(a, b)
                }
            }
            SORT_PROGRESS -> filtered.sortedWith { a, b ->
                val byProg = progressOf(b.id).compareTo(progressOf(a.id))
                if (byProg != 0) byProg else {
                    val byRecent = openedAtOf(b.id).compareTo(openedAtOf(a.id))
                    if (byRecent != 0) byRecent else compareAdded(a, b)
                }
            }
            else -> filtered.sortedWith(::compareAdded)
        }
    }
}
