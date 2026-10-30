package com.dsh.comic

/**
 * 章节目录面板的**纯逻辑**（2026-10-30 抽出）。
 *
 * ## 为什么抽出来
 * `docs/交接-20261025-远程目录与阅读器工具栏.md` §7 记着：这个面板能开、结构对，
 * 但**搜索过滤、方向切换、「最新」跳转**三个交互只有代码审查、没有实测 ——
 * 当时是因为模拟器上 adb 坐标和 uiautomator 的 bounds 差 50px，点不中，放弃了。
 *
 * 而这三个交互的判定全挤在 `ReaderActivity.showChapterList()` 里的一个局部
 * `fun render()` 里，**没法测**：要测就得起一个真的 Dialog、塞进 128 章、再模拟输入。
 * 抽成纯函数之后，它们变成 `List<Int>` 的进进出出，单测直接钉住。
 *
 * ## 口径（与面板上的文案必须一致）
 * - [FILTER_CACHED] / [FILTER_UNCACHED] 只对**在线书**有意义（本地书没有"缓存"概念，
 *   面板上那两个 chip 本来就不出现）；
 * - 方向 `desc = true` 表示「最新在上」，即索引倒序；
 * - 数字跳转按「标题里第一个数字」匹配 —— 连载标题基本是「第 128 话」/「128」，
 *   取第一个数字组就够，不猜别的。
 */
object ChapterListModel {

    const val FILTER_ALL = 0
    const val FILTER_CACHED = 1
    const val FILTER_UNCACHED = 2

    /** 标题里的第一个数字（「第 128 话」→ 128；没有数字 → null） */
    fun chapterNo(title: String): Int? =
        Regex("(\\d+)").find(title)?.groupValues?.get(1)?.toIntOrNull()

    /**
     * 算出面板上该显示哪些章（**索引列表**，顺序即显示顺序）。
     *
     * @param total     总章数
     * @param desc      true = 最新在上（倒序）
     * @param query     搜索词（空 = 不过滤）。**大小写不敏感**
     * @param filter    [FILTER_ALL] / [FILTER_CACHED] / [FILTER_UNCACHED]
     * @param cacheAware 这本书有书源吗？false 时忽略 [filter]（本地书没有缓存概念）
     * @param titleOf   取标题（外部传 `{ chList[it].title }`）
     * @param cached    这一章有离线副本吗
     */
    fun visible(
        total: Int,
        desc: Boolean,
        query: String,
        filter: Int,
        cacheAware: Boolean,
        titleOf: (Int) -> String,
        cached: (Int) -> Boolean,
    ): List<Int> {
        if (total <= 0) return emptyList()
        var base: List<Int> =
            if (desc) (total - 1 downTo 0).toList() else (0 until total).toList()

        val q = query.trim()
        if (q.isNotEmpty()) {
            base = base.filter { titleOf(it).contains(q, ignoreCase = true) }
        }
        if (cacheAware && filter != FILTER_ALL) {
            val wantCached = filter == FILTER_CACHED
            base = base.filter { cached(it) == wantCached }
        }
        return base
    }

    /**
     * 数字跳转：在 [vis] 里找「第 n 话」的位置。
     * @return 在 [vis] 中的下标；找不到返回 -1
     */
    fun jumpTarget(vis: List<Int>, titleOf: (Int) -> String, n: Int): Int =
        vis.indexOfFirst { chapterNo(titleOf(it)) == n }

    /**
     * 方向按钮上该写什么。
     *
     * 本地书原来第一次点完就从「默认顺序 ↓」跳成「最新在上 ↓」，两个标签不是一套词，
     * 用户会以为点了两个不同的东西。
     */
    fun directionLabel(desc: Boolean, cacheAware: Boolean): String = when {
        !cacheAware && desc -> "默认顺序 ↓"
        !cacheAware -> "最早在上 ↑"
        desc -> "最新在上 ↓"
        else -> "最早在上 ↑"
    }
}
