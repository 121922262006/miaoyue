package com.dsh.comic

/**
 * 跨章连续滚动的**槽位空间**（P0-9 S1，纯逻辑、无 Android 依赖）。
 *
 * ## 要解决的问题
 * 阅读器现在是「一章一个 Activity」（`ReaderActivity.reopenChapter` 的注释解释了原因），
 * 读到章末只能点过渡卡换章 —— 每章都要断一次。跨章连续滚动要把相邻章拼成一条长列表，
 * 于是 RecyclerView 需要一个**扁平槽位序号**，而进度、书签、跳页都还在用「章内页号」。
 * 两者之间的换算就是本类的全部职责。
 *
 * ## 槽位布局
 * ```
 * [0] 分隔条(第 i 章)  [1..N] 第 i 章的页  [N+1] 分隔条(第 i+1 章)  [N+2..] ...
 * ```
 * 分隔条**也占一个槽位**：① 让用户看见"换章了"；② 双页模式下它独占一行（spanSize=2），
 * 天然阻止上一章最后一页与下一章第一页被拼在一起。
 *
 * ## 三条硬规则（实现跨章时不要违反，理由见 docs/design/P0-9 文档 §3.3）
 * 1. **只增不减**：章一旦进窗口，槽位数固定，即使 session 被关掉也不移除
 *    （RecyclerView 的滚动位置就是槽位序号，收缩会让用户眼前的画面跳走）；
 * 2. **绝不预留"页数未知"的占位**：只追加页数已知的章，否则页数揭晓时要删占位、位置会跳；
 * 3. 追加只能往**末尾**（[append]，章索引递增）或**开头**（[prepend]，章索引递减）。
 *    前插会让所有旧槽位平移，宿主必须用 `notifyItemRangeInserted(0, n)` 让列表补偿。
 *
 * 乱序调用一律抛 [IllegalArgumentException] —— 这类错误静默吞掉就会变成"翻页串了"，
 * 宁可当场崩在测试里。
 */
class ChapterWindow {

    /** 一章在扁平空间里的占位：1 个分隔条 + [pages] 页。 */
    data class Seg(val chIndex: Int, val key: String, val pages: Int) {
        init {
            require(chIndex >= 0) { "chIndex 不能为负：$chIndex" }
            require(pages >= 0) { "pages 不能为负：$pages（零页章只占分隔条）" }
        }

        /** 本章占用的槽位数 */
        val slots: Int get() = pages + 1
    }

    /** 槽位反解结果：[pageIndex] = [HEADER] 表示这是该章的分隔条。 */
    data class Slot(val chIndex: Int, val pageIndex: Int)

    private val segs = ArrayList<Seg>()

    /** 与 [segs] 对齐的起始槽位前缀和（每次改动后重算，段数很少，O(n) 足够）。 */
    private val starts = ArrayList<Int>()

    companion object {
        /** [Slot.pageIndex] 的哨兵值：这个槽位是章节分隔条，不是页。 */
        const val HEADER = -1
    }

    val size: Int get() = segs.size

    fun isEmpty(): Boolean = segs.isEmpty()

    /** 槽位总数（= 所有章的 1+页数 之和）。 */
    fun totalSlots(): Int = if (segs.isEmpty()) 0 else starts.last() + segs.last().slots

    fun segments(): List<Seg> = segs.toList()

    fun contains(chIndex: Int): Boolean = indexOf(chIndex) >= 0

    fun pagesOf(chIndex: Int): Int {
        val i = indexOf(chIndex)
        require(i >= 0) { "第 $chIndex 章不在窗口内" }
        return segs[i].pages
    }

    fun keyOf(chIndex: Int): String? {
        val i = indexOf(chIndex)
        return if (i < 0) null else segs[i].key
    }

    /** 窗口里最小的章索引（空窗口返回 -1）。 */
    fun minCh(): Int = if (segs.isEmpty()) -1 else segs.first().chIndex

    /** 窗口里最大的章索引（空窗口返回 -1）。 */
    fun maxCh(): Int = if (segs.isEmpty()) -1 else segs.last().chIndex

    /** 追加到末尾。要求 [Seg.chIndex] 大于当前最大章索引（空窗口任意）。 */
    fun append(seg: Seg) {
        if (segs.isNotEmpty()) {
            require(seg.chIndex > segs.last().chIndex) {
                "append 只允许往末尾追加：新章 ${seg.chIndex} 必须大于现有最大 ${segs.last().chIndex}"
            }
        }
        segs.add(seg)
        recompute()
    }

    /**
     * 前插到开头，返回**新增的槽位数**（宿主据此 `notifyItemRangeInserted(0, n)`）。
     * 要求 [Seg.chIndex] 小于当前最小章索引。
     */
    fun prepend(seg: Seg): Int {
        if (segs.isNotEmpty()) {
            require(seg.chIndex < segs.first().chIndex) {
                "prepend 只允许往开头插：新章 ${seg.chIndex} 必须小于现有最小 ${segs.first().chIndex}"
            }
        }
        segs.add(0, seg)
        recompute()
        return seg.slots
    }

    /** 第 [chIndex] 章的起始槽位；不在窗口内返回 -1。 */
    fun startOf(chIndex: Int): Int {
        val i = indexOf(chIndex)
        return if (i < 0) -1 else starts[i]
    }

    /**
     * 槽位 → (章索引, 页索引)。越界返回 null。
     * 分隔条槽位返回 [HEADER]。
     */
    fun locate(slot: Int): Slot? {
        if (slot < 0 || slot >= totalSlots()) return null
        val i = segIndexOfSlot(slot)
        if (i < 0) return null
        val local = slot - starts[i]
        return if (local == 0) Slot(segs[i].chIndex, HEADER)
        else Slot(segs[i].chIndex, local - 1)
    }

    /**
     * (章索引, 页索引) → 槽位。章不在窗口内或页号越界返回 -1。
     * 传 [HEADER] 得到该章分隔条的槽位。
     */
    fun slotOf(chIndex: Int, pageIndex: Int): Int {
        val i = indexOf(chIndex)
        if (i < 0) return -1
        val seg = segs[i]
        if (pageIndex == HEADER) return starts[i]
        if (pageIndex < 0 || pageIndex >= seg.pages) return -1
        return starts[i] + 1 + pageIndex
    }

    /** 窗口内紧邻 [chIndex] 的下一章（没有则 null）。 */
    fun nextCh(chIndex: Int): Int? {
        val i = indexOf(chIndex)
        return if (i < 0 || i + 1 >= segs.size) null else segs[i + 1].chIndex
    }

    /** 窗口内紧邻 [chIndex] 的上一章（没有则 null）。 */
    fun prevCh(chIndex: Int): Int? {
        val i = indexOf(chIndex)
        return if (i < 0 || i - 1 < 0) null else segs[i - 1].chIndex
    }

    /** 该章分隔条槽位（章节标题带的插入点）。 */
    fun headerSlotOf(chIndex: Int): Int = slotOf(chIndex, HEADER)

    // ================= 内部 =================

    private fun indexOf(chIndex: Int): Int {
        // 段数通常 2~3，线性扫比二分更省事也不会错
        for (i in segs.indices) if (segs[i].chIndex == chIndex) return i
        return -1
    }

    private fun segIndexOfSlot(slot: Int): Int {
        for (i in starts.indices) {
            val end = starts[i] + segs[i].slots
            if (slot < end) return i
        }
        return -1
    }

    private fun recompute() {
        starts.clear()
        var acc = 0
        for (s in segs) {
            starts.add(acc)
            acc += s.slots
        }
    }
}
