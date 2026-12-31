package com.dsh.comic

/**
 * R64：章节多选/整本下载的纯逻辑（可单测）。
 *
 * 两条线共用：Mihon 扩展章节弹窗 + 在线规则书源详情页「选章下载」。
 * 负责：勾选状态、全选 / 全不选 / 反选 / 只选未下载 / 最新 N 章 / 选择区间，
 * 以及入队前按 key 去重、剔除已在队列中的章节、按展示上限截取。
 */
object ChapterSelect {

    /** 列表里的一章：key 用于去重（通常取章节 url），downloaded 用于「只选未下载」。 */
    data class Item(
        val key: String,
        val title: String,
        val subtitle: String = "",
        val downloaded: Boolean = false,
    )

    /** 展示截取结果：实际展示的前 [shown] 条 + 被折叠的条数（全选仍覆盖全部 [total] 条）。 */
    data class Window(val shown: List<Item>, val hidden: Int, val total: Int)

    fun window(items: List<Item>, limit: Int): Window {
        val lim = limit.coerceAtLeast(0)
        val shown = if (items.size <= lim) items else items.take(lim)
        return Window(shown, (items.size - shown.size).coerceAtLeast(0), items.size)
    }

    /** 按 key 去重（保留首次出现的顺序）；空 key 原样保留但按出现位置各算一条。 */
    fun dedupe(items: List<Item>): List<Item> {
        val seen = HashSet<String>()
        val out = ArrayList<Item>(items.size)
        for (it in items) {
            if (it.key.isEmpty() || seen.add(it.key)) out.add(it)
        }
        return out
    }

    /**
     * 计算批量入队清单：取勾选下标 → 按列表顺序映射 → 按 key 去重 → 剔除 [alreadyQueued]。
     * 越界下标与非法项忽略；重复勾选不会重复入队。
     */
    fun enqueuePlan(items: List<Item>, selected: Set<Int>, alreadyQueued: Set<String> = emptySet()): List<Item> {
        val picked = ArrayList<Item>(selected.size)
        for (i in items.indices) if (i in selected) picked.add(items[i])
        return dedupe(picked).filter { it.key.isEmpty() || it.key !in alreadyQueued }
    }

    /** 勾选状态容器：下标对应完整章节列表（不受展示上限影响）。 */
    class State(val items: List<Item>) {
        private val selected = HashSet<Int>()

        val total: Int get() = items.size
        val selectedCount: Int get() = selected.size
        fun isSelected(index: Int): Boolean = index in selected

        fun toggle(index: Int) {
            if (index !in items.indices) return
            if (!selected.add(index)) selected.remove(index)
        }

        fun selectAll() {
            selected.clear()
            for (i in items.indices) selected.add(i)
        }

        fun clear() = selected.clear()

        /** 反选：已选的取消、未选的选中。 */
        fun invert() {
            val next = HashSet<Int>(items.size)
            for (i in items.indices) if (i !in selected) next.add(i)
            selected.clear()
            selected.addAll(next)
        }

        /** 只选未下载章节（已缓存的不选）。 */
        fun selectOnlyUnseen() {
            selected.clear()
            for (i in items.indices) if (!items[i].downloaded) selected.add(i)
        }

        /** 选最新 [n] 章：列表按「新→旧」排列，取前 n 条。 */
        fun selectFirst(n: Int) {
            selected.clear()
            val end = n.coerceIn(0, items.size)
            for (i in 0 until end) selected.add(i)
        }

        /** 选择下标区间 `[from, to)`（自动裁剪到合法范围）。 */
        fun selectRange(from: Int, to: Int) {
            selected.clear()
            val lo = from.coerceIn(0, items.size)
            val hi = to.coerceIn(0, items.size)
            for (i in lo until hi) selected.add(i)
        }

        /** 当前勾选的下标（升序）。 */
        fun selectedIndices(): List<Int> = selected.sorted()

        fun selectedItems(): List<Item> = selectedIndices().map { items[it] }

        /** 顶部计数文案：已选 N/M 章。 */
        fun summary(): String = "已选 $selectedCount/$total 章"
    }
}
