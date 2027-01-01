package com.dsh.comic

/**
 * R84 / C-10：跨章窗口的**保留策略与稳定锚点**（纯逻辑、无 Android 依赖）。
 *
 * ## 为什么不直接裁剪窗口槽位
 * [ChapterWindow] 的「只增不减」约束是为了保护 RecyclerView 的滚动位置：
 * 槽位序号就是列表位置，删掉当前视口之前的段会让用户眼前的画面整体平移/跳走。
 * 因此本策略只回答「哪些章的**重资源**（session / loader）该留」「谁需要按需重载」，
 * 以及对「章 key + 页号 + 页内比例」的稳定锚点做编码 / 解析 / 回位
 * （前插、重建窗口、回翻到已释放章的旧槽位时，位置不因章序号变化而错位）。
 *
 * ## 半径与容量
 * - 当前章必留，前后各 [radius] 章内的已开章留（普通机与低内存机都是 ±1，
 *   与 [ChapterSessionPool.forDevice] 的容量 3 / 2 配合：低内存机只额外留 1 个，
 *   普通机可留前后各 1）；
 * - 更远的章即使槽位还在窗口里，也释放 session/loader；用户回翻到该槽位时由
 *   [needsReload] 识别并触发按需重载（槽位不动，只重新绑定 session/loader）。
 */
object ReaderWindowPolicy {

    /** 窗口最多常驻的会话章数（参考 CMP `MAX_RESIDENT_CHAPTERS`；槽位仍按 [ChapterWindow] 保留）。 */
    const val MAX_RESIDENT_CHAPTERS = 5

    /** 普通机 / 低内存机统一的当前章邻域半径。 */
    const val RADIUS = 1

    fun radius(lowRam: Boolean): Int = RADIUS

    /**
     * 会话池应保留的章集合：当前章 + 窗口内距当前章不超过 [radius] 的章。
     * 窗口可能含很多历史段（只增不减），这里只保留邻域，远端交给池按 LRU 释放。
     */
    fun keepSet(currentCh: Int, segments: List<ChapterWindow.Seg>, lowRam: Boolean): Set<Int> {
        val r = radius(lowRam)
        val out = LinkedHashSet<Int>()
        out.add(currentCh)
        for (seg in segments) {
            val d = seg.chIndex - currentCh
            if (d in -r..r) out.add(seg.chIndex)
        }
        return out
    }

    /** 当前章在窗口里但 session 已被释放 → 需要按需重载（不增删槽位）。 */
    fun needsReload(window: ChapterWindow, chIndex: Int, openChapters: Collection<Int>): Boolean =
        window.contains(chIndex) && chIndex !in openChapters

    /** 窗口里距当前章超过半径、且 session 仍活着的章（日志/诊断用，释放由会话池执行）。 */
    fun farOpenChapters(
        currentCh: Int,
        segments: List<ChapterWindow.Seg>,
        openChapters: Collection<Int>,
        lowRam: Boolean,
    ): List<Int> {
        val r = radius(lowRam)
        return openChapters.filter { ch ->
            ch != currentCh && segments.any { it.chIndex == ch } && kotlin.math.abs(ch - currentCh) > r
        }.sorted()
    }

    /**
     * 稳定锚点：优先用「章 key + 章内页号 + 页内比例」，章序号只作旧数据兜底。
     *
     * @param fraction 页内滚动比例 0..1（条漫长页保留读到一半的位置）
     */
    data class ReaderAnchor(
        val chapterKey: String,
        val pageIndex: Int,
        val fraction: Float,
        val fallbackChIndex: Int = -1,
    ) {
        fun format(): String = "$chapterKey\u0001${fallbackChIndex}\u0001$pageIndex\u0001$fraction"

        companion object {
            fun parse(s: String?): ReaderAnchor? {
                if (s.isNullOrBlank()) return null
                val p = s.split('\u0001')
                if (p.size != 4) return null
                val key = p[0]
                if (key.isEmpty()) return null
                val fallback = p[1].trim().toIntOrNull() ?: return null
                val page = p[2].trim().toIntOrNull() ?: return null
                val f = p[3].trim().toFloatOrNull() ?: return null
                if (f.isNaN() || f.isInfinite()) return null
                if (page < 0) return null
                return ReaderAnchor(key, page, f.coerceIn(0f, 1f), fallback)
            }
        }
    }

    /** 用当前窗口构造锚点；章不在窗口内返回 null。 */
    fun anchorOf(window: ChapterWindow, chIndex: Int, pageIndex: Int, fraction: Float): ReaderAnchor? {
        val key = window.keyOf(chIndex) ?: return null
        val slot = window.slotOf(chIndex, pageIndex)
        val safePage = if (slot < 0) 0 else pageIndex
        val safeFraction = if (fraction.isNaN() || fraction.isInfinite()) 0f else fraction.coerceIn(0f, 1f)
        return ReaderAnchor(key, safePage, safeFraction, chIndex)
    }

    /**
     * 按锚点回位到槽位：先按章 key 在窗口里找段（即使前插/章序号变化也能找回），
     * key 找不到时退回 [ReaderAnchor.fallbackChIndex]；都不在返回 -1。
     */
    fun resolveSlot(window: ChapterWindow, anchor: ReaderAnchor): Int {
        var targetCh = -1
        for (seg in window.segments()) {
            if (seg.key == anchor.chapterKey) {
                targetCh = seg.chIndex
                break
            }
        }
        if (targetCh < 0) targetCh = anchor.fallbackChIndex
        if (targetCh < 0) return -1
        val slot = window.slotOf(targetCh, anchor.pageIndex)
        if (slot >= 0) return slot
        // 页号越界（章页数变化）→ 退回该章页首，至少不丢章
        return window.slotOf(targetCh, 0)
    }
}
