package com.dsh.comic

/**
 * 页面切段判定（纯逻辑，方便单测）。
 *
 * 两种切段：
 * - **纵切**（用户手动设 2~4 段）：给超长条漫用，把一页按高度切开分别显示；
 * - **宽页拆分**（自动）：双页扫描图（一张图里并排两页）宽高比很大，
 *   按宽度拆成左右两半，阅读时先左后右（右→左阅读则先右后左）。
 *
 * 复用同一套「段位」机制，不改 adapter 的 itemCount —— 这样不会牵动
 * ViewPager2/RecyclerView 的索引、进度记录与预加载。
 */
object PageSlicing {

    /** 宽高比达到这个值就认定是「双页扫描图」。 */
    const val WIDE_RATIO = 1.25f

    /** 宽页固定拆 2 段（左半 / 右半）。 */
    const val WIDE_SEGMENTS = 2

    /** 这一页要不要自动横拆。 */
    fun isWidePage(width: Int, height: Int, enabled: Boolean): Boolean =
        enabled && height > 0 && width > 0 && width >= height * WIDE_RATIO

    /** 当前页的总段数（含用户设的纵切）。 */
    fun segments(wide: Boolean, sliceCount: Int): Int = when {
        wide -> WIDE_SEGMENTS
        sliceCount > 1 -> sliceCount
        else -> 1
    }

    /**
     * 实际绘制第几段。
     *
     * 右→左阅读时宽页要**先看右半**，所以把段序反转（sliceIndex 仍按阅读顺序递增）。
     */
    fun drawSegment(wide: Boolean, sliceIndex: Int, reversed: Boolean, segments: Int): Int =
        if (wide && reversed) (segments - 1 - sliceIndex).coerceAtLeast(0) else sliceIndex
}
