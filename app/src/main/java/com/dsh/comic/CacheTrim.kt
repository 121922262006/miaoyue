package com.dsh.comic

/**
 * 离线缓存超限时该删哪些。
 *
 * ★ 2026-10-10（钉子）：离线副本**没有上限**，看久了只会一直涨（大库用户迟早撞上）。
 *   但"自动删"本身是危险动作（删掉的是应用私有目录里的副本，源不在线就永久没了），
 *   所以这里的设计原则是：
 *
 * 1. **默认不自动删**：超限只在设置页提示 + 给一键清理；自动清理要用户自己打开开关；
 * 2. 真要删时，**最久没打开的优先**（`openedAt` 小的先走，没打开过按 `addedAt` 算）；
 * 3. **保护**：正在读的、以及最近 [GRACE_MS] 内打开过的**一律不动** ——
 *    哪怕因此暂时没降到位（宁可少删，不可错删）；
 * 4. 每本删多少、删完剩多少都算清楚，给用户看明白再动手。
 *
 * 纯逻辑，便于单测。
 */
object CacheTrim {

    /** 宽限期：最近这段时间打开过的副本，自动清理时一律不动（默认 7 天） */
    const val GRACE_MS = 7L * 24 * 60 * 60 * 1000

    /** 一个候选（离线副本条目 + 它的"最后打开时间"；0 = 从没打开过） */
    data class Item(
        val key: String,
        val title: String,
        val bytes: Long,
        val addedAt: Long,
        val openedAt: Long,
    ) {
        /** 排序用的"新鲜度"：优先用打开时间，没有就退回到导入时间 */
        val freshness: Long get() = if (openedAt > 0) openedAt else addedAt
    }

    data class Plan(
        /** 建议删除的（按"该先删"的顺序） */
        val remove: List<Item>,
        /** 删除后仍超出多少（保护项挡住时可能不为 0） */
        val stillOverBytes: Long,
        val totalBytes: Long,
        val removeBytes: Long,
    ) {
        val nothingToDo: Boolean get() = remove.isEmpty()
    }

    /**
     * @param items 全部离线副本
     * @param limitBytes 上限（<= 0 表示不限制）
     * @param now 当前时间
     * @param protect 绝对不动的 key（例如正在阅读的那本）
     * @param graceMs 宽限期；[Double.NaN] 之类非法值按 [GRACE_MS] 处理。传 0 表示不设宽限（手动清理时用）
     */
    fun plan(
        items: List<Item>,
        limitBytes: Long,
        now: Long,
        protect: Set<String> = emptySet(),
        graceMs: Long = GRACE_MS,
    ): Plan {
        val total = items.sumOf { it.bytes }
        if (limitBytes <= 0 || total <= limitBytes) {
            return Plan(emptyList(), 0, total, 0)
        }
        val grace = if (graceMs > 0) now - graceMs else Long.MAX_VALUE
        // 候选：不在保护名单里，且（没设宽限，或确实够旧）
        val candidates = items
            .filter { it.key !in protect }
            .filter { graceMs <= 0 || it.freshness < grace }
            .sortedWith(compareBy({ it.freshness }, { it.addedAt }, { it.key }))

        val remove = ArrayList<Item>()
        var freed = 0L
        for (c in candidates) {
            if (total - freed <= limitBytes) break
            remove.add(c)
            freed += c.bytes
        }
        return Plan(remove, (total - freed - limitBytes).coerceAtLeast(0), total, freed)
    }
}
