package com.dsh.comic

/**
 * 「继续阅读」横幅选哪一本（纯逻辑，可单测）。
 *
 * 规则：全库里「最近打开过」、且**当前可以显示**（锁定时跳过私密书）的那一本；
 * 时间戳相同时取先遇到的那本 —— 与原来 `maxByOrNull { Prefs.openedAt(...) }` 的语义一致。
 *
 * ★ 为什么值得单独抽出来（2026-10-31）：
 * 这段逻辑原来写在 `LibraryActivity.lastRead()` 里，逐本调用 `ShelfMeta.isPrivate()` ——
 * 那是一次 `(mtime, size)` 指纹校验，也就是 **3 次 stat**；
 * 而 `Prefs.openedAt` 还被读了两遍（filter 里一遍、`maxByOrNull` 里一遍）。
 * 更要命的是 `lastRead()` 由 `applyFilter()` 调用，而 `applyFilter()` 是
 * **每敲一个字（防抖后）、每切一次标签、每换一次排序**都要跑的东西：
 * 500 本的书架 = 每次 **1500 次 stat + 1000 次 SharedPreferences 读**，
 * 全部在主线程上，只为画一张横幅。
 *
 * 抽成纯函数之后，调用方可以把**已经算好的**元数据快照与时间戳缓存传进来，
 * 一次遍历就出结果（0 次 stat、0 次额外 SP 读），而且这段"取最大值"的分支
 * 终于能被单测钉住 —— 它的错法是不崩不报错的（横幅显示的不是最近读的那本）。
 */
object ContinueRead {

    /**
     * @param candidates 候选集合，**应当是全库**而不是当前筛选结果：
     *   搜索/筛选中横幅仍显示"上次读到哪"，换成筛选结果会突然变成搜索命中的那本。
     * @param hidden     当前是否隐藏（锁定时私密书不参与，否则等于从侧面报出它的存在）
     * @param openedAt   最近打开时间戳；0（或负数）= 从没打开过，不参与
     */
    fun <T> pick(
        candidates: List<T>,
        hidden: (T) -> Boolean = { false },
        openedAt: (T) -> Long,
    ): T? {
        var best: T? = null
        var bestAt = 0L
        for (c in candidates) {
            if (hidden(c)) continue
            val at = openedAt(c)
            if (at <= 0L || at <= bestAt) continue
            best = c
            bestAt = at
        }
        return best
    }
}
