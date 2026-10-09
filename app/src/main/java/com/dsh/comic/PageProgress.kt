package com.dsh.comic

/**
 * 页内进度（页号 + 页内偏移比例）——条漫必需，页漫无害。
 *
 * 背景：进度原来只记「第几页」。页漫一页就是一屏，够用；但条漫一页 800×6000 等于 8 屏，
 * 看到第 5 屏退出、再打开会**回到页首**，等于丢掉阅读位置。
 *
 * 存**比例**而不是像素：同一本书在 1080p 和 2K 手机上像素偏移完全不同，
 * 比例才是跨设备/跨分辨率都成立的东西（也和跨设备进度同步的设计一致）。
 *
 * 纯逻辑，可单测：比例↔像素的换算、边界夹取、退化输入。
 */
object PageProgress {

    /** 有效比例范围；1.0 表示"已经读到底"，没有意义（等于下一页），所以夹在 0.98 */
    const val MAX_RATIO = 0.98f

    /**
     * 恢复到第 [page] 页、页内 [ratio] 处时，`scrollToPositionWithOffset` 要传的偏移。
     *
     * 注意约定：`scrollToPositionWithOffset(pos, offset)` 里的 offset 是**该 item 顶部相对
     * 列表顶部的像素**，所以"往下读了 ratio"对应的是**负**偏移。
     */
    fun offsetPxFor(ratio: Float, itemHeight: Int): Int {
        if (itemHeight <= 0) return 0
        val r = ratio.coerceIn(0f, MAX_RATIO)
        return -(r * itemHeight).toInt()
    }

    /**
     * 从当前可见状态反推出页内比例（保存时用）。
     *
     * @param topPx 当前 item 顶部相对列表顶部的像素（通常是负数，表示已经滚进去了）
     * @param itemHeight 该 item 的高度
     */
    fun ratioFor(topPx: Int, itemHeight: Int): Float {
        if (itemHeight <= 0) return 0f
        val scrolled = -topPx
        if (scrolled <= 0) return 0f
        return (scrolled.toFloat() / itemHeight).coerceIn(0f, MAX_RATIO)
    }

    /** 只有"长条页"才值得记页内偏移；普通页一屏一项，比例永远是 0 */
    fun isMeaningful(itemHeight: Int, screenHeight: Int): Boolean =
        screenHeight > 0 && itemHeight > screenHeight * 1.2f
}
