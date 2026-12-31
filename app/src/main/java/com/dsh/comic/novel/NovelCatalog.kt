package com.dsh.comic.novel

import java.util.TreeSet
import kotlin.math.abs

/**
 * R68 / D-09：小说目录进度条打点与位置换算（纯 JVM）。
 *
 * 进度口径与 `NovelText.countChars` / 目录 `charCount` 一致：按「去空白可见字数」累计。
 * 各章起点在 0..1000 千分比刻度上打点；章节很密时抽稀到 ≤ maxTicks，并补回最接近
 * 每 10% 的主刻度（绘制方用长刻度区分）。当前阅读位置、点按/拖动跳章都走同一套换算。
 */
object NovelCatalog {
    const val PERMILLE = 1000

    /** 字数 → 千分比（越界夹到 0..1000；totalChars ≤ 0 时为 0）。 */
    fun permilleOf(chars: Int, totalChars: Int): Int {
        if (totalChars <= 0) return 0
        return ((chars.toLong() * PERMILLE) / totalChars).toInt().coerceIn(0, PERMILLE)
    }

    /**
     * 各章起始位置的千分比刻度：升序、去重、不含 0 与 1000。
     * cumChars 为长度 = 章数 + 1 的累计字数前缀和（cumChars[i] = 第 i 章起点，末位 = 总字数）。
     */
    fun tickPositions(cumChars: IntArray, totalChars: Int, maxTicks: Int = 120): List<Int> {
        val n = cumChars.size - 1
        if (n <= 1 || totalChars <= 0 || maxTicks <= 0) return emptyList()
        val distinct = LinkedHashSet<Int>()
        for (i in 1 until n) {
            val p = permilleOf(cumChars[i], totalChars)
            if (p in 1 until PERMILLE) distinct.add(p)
        }
        val all = distinct.toList()
        if (all.size <= maxTicks) return all
        val stride = (all.size + maxTicks - 1) / maxTicks
        val keep = TreeSet<Int>()
        var i = 0
        while (i < all.size) {
            keep.add(all[i])
            i += stride
        }
        keep.addAll(majorMarks(all))
        return keep.toList()
    }

    /** 主刻度：最接近 k/divisions（默认每 10%）的那个刻度；偏离超过半格（默认 5%）不算。 */
    fun majorMarks(ticks: List<Int>, divisions: Int = 10): List<Int> {
        if (ticks.isEmpty() || divisions <= 1) return emptyList()
        val tol = PERMILLE / (divisions * 2)
        val out = ArrayList<Int>(divisions - 1)
        for (k in 1 until divisions) {
            val target = k * PERMILLE / divisions
            val best = ticks.minByOrNull { abs(it - target) } ?: continue
            if (abs(best - target) <= tol && best !in out) out.add(best)
        }
        return out
    }

    /** 当前阅读位置在整本里的千分比：chapter 章内已读 doneChars（字数口径，同目录 charCount）。 */
    fun progressPermille(cumChars: IntArray, totalChars: Int, chapter: Int, doneChars: Int): Int {
        if (totalChars <= 0 || cumChars.size < 2) return 0
        val last = cumChars.size - 2
        val base = cumChars.getOrElse(chapter.coerceIn(0, last)) { 0 }
        return permilleOf(base + doneChars.coerceAtLeast(0), totalChars)
    }

    /**
     * 千分比 → (章索引, 该章内字数口径偏移)。
     * 与旧 `seekToPercent` 同口径：落在第 i 章区间 [cumChars[i], cumChars[i+1]) 或已是末章时归第 i 章；
     * 空目录（无章节）或 totalChars ≤ 0 返回 null。
     */
    fun locate(cumChars: IntArray, totalChars: Int, permille: Int): Pair<Int, Int>? {
        val n = cumChars.size - 1
        if (n <= 0 || totalChars <= 0) return null
        val target = ((totalChars.toLong() * permille.coerceIn(0, PERMILLE)) / PERMILLE).toInt()
        for (i in 0 until n) {
            val start = cumChars[i]
            val end = cumChars[i + 1]
            if (target < end || i == n - 1) {
                return i to (target - start).coerceAtLeast(0)
            }
        }
        return (n - 1) to 0
    }
}
