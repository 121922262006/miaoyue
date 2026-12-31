package com.dsh.comic

/**
 * 跨章连续滚动的**预取决策**（的纯逻辑部分）。
 *
 * ## 为什么单独抽出来
 * 跨章能不能"无感"，全看**什么时候去开下一章**：
 * - 太晚（快到底才去抓）：用户滑到底看到空白，等一次网络/解压；
 * - 太早（一进章就抓）：白耗流量与内存，用户可能读完这章就退出；
 * - 重复触发（每滚一页都发一次）：并发抓同一章，甚至把刚关掉的会话又打开。
 *
 * 这三件事全是纯判断，抽出来就能单测 —— 而"在真机上滑到章末看看会不会卡"
 * 只能验证个例，验证不了边界。
 *
 * ## 与 [ChapterWindow] 的关系
 * 窗口负责"已加载的章怎么排槽位"，这里负责"该不该再去加载一章"。
 * 两者都不碰 Android，可以放心在 JVM 里跑。
 */
object ChapterPrefetch {

    /**
     * 距章界多少页时开始预取。
     *
     * 取 5 的依据：一屏通常 1~2 页（连续滚动），快速滑动约 3~5 页/秒，
     * 5 页 ≈ 1~2 秒的余量；而抓一章（有缓存则解压，无缓存则下载）通常也在这个量级。
     * 太小会来不及，太大等于"整章都在预取"。
     */
    const val EDGE_PAGES = 5

    /**
     * 预取判断结果。
     *
     * @param needNext 需要往后预取（加载下一章并追加到槽位空间末尾）
     * @param needPrev 需要往前预取（加载上一章并前插，宿主必须 `notifyItemRangeInserted(0, n)`）
     * @param reason 仅用于日志/调试：为什么（或为什么不）触发
     */
    data class Decision(val needNext: Boolean, val needPrev: Boolean, val reason: String) {
        val any: Boolean get() = needNext || needPrev
    }

    private val NONE_IDLE = Decision(false, false, "不在边界区")

    /**
     * R71 / C-08：预取失败后的冷却时长（毫秒）。
     *
     * 抓不到时不能每滚一帧就重试一次（打爆网络 / 日志）；冷却期内 [decide] 的 `busy` 为真。
     */
    const val FAIL_COOLDOWN_MS: Long = 30_000L

    /**
     * R71 / C-08：预取失败后的处理口径（参考 CMP `automaticAdjacentPaused` / `adjacentFailed`）。
     *
     * 相邻接续章与远端预取章要分开：
     * - 相邻「下一章」失败 → [PAUSE_AUTO_NEXT]：**暂停自动续章**（滚到章末不再自动抓下一章）+
     *   提示 + 留手动「下一章」，避免一直空抓；
     * - 相邻「上一章」/ 远端预取失败 → [COOLDOWN]：只走冷却，不影响当前阅读与向后续章。
     *
     * @param forward true = 往后（下一章）；false = 往前（上一章）
     * @param adjacent true = 紧邻当前章的接续章；false = 远端预取章
     */
    enum class FailAction { PAUSE_AUTO_NEXT, COOLDOWN }

    fun failAction(forward: Boolean, adjacent: Boolean = true): FailAction =
        if (adjacent && forward) FailAction.PAUSE_AUTO_NEXT else FailAction.COOLDOWN

    /**
     * 该不该预取。
     *
     * @param pageIndex 当前槽位落在本章的第几页（0 基）
     * @param pageCount 本章页数（0 = 零页章，不做任何预取）
     * @param hasNext 目录里还有下一章（不是"窗口里有"，是**书里还有**）
     * @param hasPrev 目录里还有上一章
     * @param busy 已经有预取任务在跑 —— 一律不重复触发（并发抓章是最容易把内存打爆的写法）
     * @param nextPaused R71 / C-08：相邻下一章刚失败、已暂停自动续章 —— 章末不再自动抓下一章，
     *        但上一章（单页章两边都算边界区）仍可预取；手动「下一章」成功后会复位
     */
    fun decide(
        pageIndex: Int,
        pageCount: Int,
        hasNext: Boolean,
        hasPrev: Boolean,
        busy: Boolean,
        nextPaused: Boolean = false,
    ): Decision {
        if (busy) return Decision(false, false, "已有预取任务在跑")
        if (pageCount <= 0) return Decision(false, false, "本章没有页")
        if (pageIndex < 0) return Decision(false, false, "槽位不在任何页上（分隔条）")

        // 章末区：往后预取优先于往前（用户大概率是往下读）
        val nearEnd = pageIndex >= pageCount - EDGE_PAGES
        val nearStart = pageIndex < EDGE_PAGES
        if (nearEnd && hasNext) {
            if (nextPaused) {
                // 下一章已暂停自动续章：不自动空抓，但上一章（若有）仍可预取（单页章两边都挨着）
                if (nearStart && hasPrev) {
                    return Decision(false, true, "接近章首（第 ${pageIndex + 1}/$pageCount 页）")
                }
                return Decision(false, false, "下一章加载失败，已暂停自动续章")
            }
            return Decision(true, false, "接近章末（第 ${pageIndex + 1}/$pageCount 页）")
        }

        if (nearStart && hasPrev) return Decision(false, true, "接近章首（第 ${pageIndex + 1}/$pageCount 页）")

        return NONE_IDLE
    }

    /**
     * 窗口里该保留哪些章的会话（交给 [ChapterSessionPool.evictCandidates] 的 `keep`）。
     *
     * 当前章必留；预取目标也留（否则刚打开就被自己淘汰，来回抖动）。
     * 其余交给池按 LRU 处理。
     */
    fun keepSet(chIndex: Int, hasNext: Boolean, hasPrev: Boolean): Set<Int> {
        val s = LinkedHashSet<Int>()
        s.add(chIndex)
        if (hasNext) s.add(chIndex + 1)
        if (hasPrev) s.add(chIndex - 1)
        return s
    }
}
