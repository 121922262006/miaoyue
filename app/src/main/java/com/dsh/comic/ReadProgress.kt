package com.dsh.comic

/**
 * 「这本书读完了吗」的判定（纯逻辑，可单测）。
 *
 * 用于书架角标：读完的书显示「已读」，一眼能从一堆「12/40」里分出来。
 * 口径故意**保守**：页数未知（total <= 0，比如刚扫到还没数页）时一律当作没读完——
 * 宁可少标一个「已读」，也别把没读的书误标成读完。
 */
object ReadProgress {

    /**
     * @param lastPageIndex 上次读到的页下标（0-based；-1 或更小表示没读过）
     * @param total         总页数
     */
    fun isFinished(lastPageIndex: Int, total: Int): Boolean =
        total > 0 && lastPageIndex >= total - 1
}
