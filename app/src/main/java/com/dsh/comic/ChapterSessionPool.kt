package com.dsh.comic

/**
 * 跨章阅读时「哪些章的 session 该活着」（P0-9 S2，纯逻辑、无 Android 依赖）。
 *
 * ## 为什么需要单独的池
 * 一章一个 `ComicSession`，而每个 session 都握着文件句柄、页尺寸缓存与解码器状态。
 * 跨章滚动时"当前章 + 前后各一章"要同时可用，但不能无限开下去（100 章的长篇会 OOM）。
 * 于是需要一个明确的容量上限与淘汰策略 —— 这部分判断全是纯逻辑，抽出来就能单测。
 *
 * ## 设计取舍
 * - **池只管"谁活着"，不负责打开/关闭**。真正的 `ComicSession.open/close` 是 IO + 要 Context，
 *   由宿主执行；池只回答"该关谁"（[evictCandidates]），宿主拿到结果再关。
 *   这样池可以完全脱离 Android 测试，也不会出现"池以为关了、实际没关"的假一致。
 * - **当前章与预取目标受保护**（[evictCandidates] 时传 `keep`）：容量不够时宁可暂时超编，
 *   也不关用户正在看的那一章 —— 关掉它等于让画面黑一下再重开，比多占一点内存糟得多。
 * - 淘汰顺序按**最近一次使用**（LRU）：用户往回翻时上一章刚被 touch 过，不会立刻被淘汰。
 */
class ChapterSessionPool(private val capacity: Int) {

    init {
        require(capacity >= 1) { "容量至少为 1：$capacity" }
    }

    /** chIndex → 最近一次使用的逻辑时钟（越大越新）。用 LinkedHashMap 保持插入序便于测试断言。 */
    private val alive = LinkedHashMap<Int, Long>()
    private var clock = 0L

    fun size(): Int = alive.size

    fun isOpen(chIndex: Int): Boolean = alive.containsKey(chIndex)

    fun openChapters(): List<Int> = alive.keys.toList()

    /** 登记"这一章已经打开了"。重复登记只更新时间，不报错（宿主重开同一章是合法路径）。 */
    fun markOpen(chIndex: Int) {
        alive[chIndex] = ++clock
    }

    /** 登记"这一章已关闭"。 */
    fun markClosed(chIndex: Int) {
        alive.remove(chIndex)
    }

    /**
     * 标记这一章刚被用到（用户滚到它 / 解码它 / 预取它）。
     * 只对已打开的章有效 —— 没开的章 touch 不该凭空"复活"它。
     */
    fun touch(chIndex: Int) {
        if (alive.containsKey(chIndex)) alive[chIndex] = ++clock
    }

    /**
     * 超出容量时，返回**应当关闭**的章（按最久未用优先），直到回到容量内。
     *
     * @param keep 必须保留的章（当前章 + 预取目标）。`keep` 里的章**永远不会**出现在返回值里，
     *   哪怕它是最久未用的那个。若 `keep` 本身就超过容量，则只淘汰 keep 之外的章
     *   （宁可超编，也不关用户正在看的那一章）。
     */
    fun evictCandidates(keep: Set<Int> = emptySet()): List<Int> {
        val excess = alive.size - capacity
        if (excess <= 0) return emptyList()
        val candidates = alive.entries
            .filter { it.key !in keep }
            .sortedBy { it.value }          // 最久未用在前
            .map { it.key }
            .take(excess)
        return candidates
    }

    /**
     * 淘汰并直接记入池状态，返回被淘汰的章（宿主据此 close）。
     * 与 [evictCandidates] 分开：宿主可能因为"关不掉"而失败，那就不该先从池里抹掉。
     */
    fun evict(keep: Set<Int> = emptySet()): List<Int> {
        val out = evictCandidates(keep)
        out.forEach { alive.remove(it) }
        return out
    }

    /** 全部清空（退出阅读器时）。返回原本活着的章，宿主逐个 close。 */
    fun clear(): List<Int> {
        val all = alive.keys.toList()
        alive.clear()
        return all
    }

    /** 低内存机与普通机的默认窗口：只预取下一章 vs 前后各一章。 */
    companion object {
        fun forDevice(lowRam: Boolean): ChapterSessionPool =
            ChapterSessionPool(if (lowRam) 2 else 3)
    }
}
