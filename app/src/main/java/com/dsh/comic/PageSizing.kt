package com.dsh.comic

import kotlin.math.roundToInt

/**
 * 连续滚动模式下的**占位高度**计算（纯逻辑，可单测）。
 *
 * 背景：连续模式的每个 item 一直是「一整屏」高，于是长条页（韩漫/条漫）只显示屏幕那一段，
 * 要一屏一屏往下滚 —— 这不是条漫用户要的阅读方式。而如果等图片解码完再让 item 长高，
 * 就会出现"图片加载时跳一下"（调研里条漫最高频的体验问题）。
 *
 * 做法：**解码前**就用页尺寸把高度定好 —— 高度 = 宽度 × 高宽比，图片来了正好填满，不跳。
 *
 * 规则（刻意保守）：
 * - 只在「连续滚动 + 适宽」时生效；翻页模式的 item 必须是一屏（否则 ViewPager 会错乱）；
 * - 只有**长条页**（高宽比 ≥ [LONG_STRIP_RATIO]）才撑高；普通页仍是一屏一页，
 *   保持"页漫快速翻"的手感（把所有页都撑高会让页漫变成一直滚动，反而难用）；
 * - **例外：`seamlessAll = true`**（用户开了「页间贴合」）时，**所有页**都按宽度撑高。
 *   原因见 [itemHeight] 的参数说明 —— 4 格漫画这类"高宽比不到 2.2"的页面，
 *   在连续滚动下若仍占一整屏，就会在页与页之间露出一大段底色（用户报的"大段黑幕"）。
 * - 尺寸未知（读不出）时返回 [MATCH_PARENT]，退回原来的行为；
 * - 高度夹在 [MAX_HEIGHT_PX] 以内，防止异常文件（比如长宽比 100 的怪图）撑出天价布局。
 */
object PageSizing {

    /** 视为"长条页"的高宽比阈值，与 [WebtoonDetector] 保持一致 */
    const val LONG_STRIP_RATIO = 2.2f

    /** 单页最大占位高度（4K 宽 × 7 倍长也够用） */
    const val MAX_HEIGHT_PX = 30_000

    /** 用这个值表示"按原行为：填满父容器"（配合 ViewGroup.LayoutParams.MATCH_PARENT） */
    const val MATCH_PARENT = -1

    /**
     * @param size 该页的像素尺寸；null 表示还没读到
     * @param viewWidth 该 item 可用的宽度（像素）
     * @param continuous 是否连续滚动模式
     * @param fitWidth 是否"适宽"（适高/整屏时不该撑高）
     */
    fun itemHeight(
        size: ImageSize.Size?,
        viewWidth: Int,
        continuous: Boolean,
        fitWidth: Boolean,
        /**
         * 「页间贴合」：连续滚动时让**所有页**按宽度撑高，而不只是长条页。
         *
         * 为什么需要：高宽比不到 [LONG_STRIP_RATIO] 的页面（4 格漫画约 1.4~1.8、单行漫画约 1.3）
         * 在连续滚动下若仍占「一整屏」，图片就会在 item 内上下居中、页与页之间露出一大段底色
         * —— 用户报的"页与页之间有大段黑幕，只有调成适宽才没有"就是这个。
         * 撑成「宽度 × 高宽比」后页页首尾相接，黑幕消失，且页面完整（可滚动看全，不裁掉对话框）。
         *
         * 默认 false = 保持原行为（普通页漫一屏一页、快速翻页手感）；由宿主按用户设置传值。
         */
        seamlessAll: Boolean = false,
    ): Int {
        if (!continuous || !fitWidth) return MATCH_PARENT
        if (size == null || size.width <= 0 || size.height <= 0) return MATCH_PARENT
        if (viewWidth <= 0) return MATCH_PARENT
        if (!seamlessAll && size.ratio < LONG_STRIP_RATIO) return MATCH_PARENT
        val h = (viewWidth.toFloat() * size.ratio).roundToInt()
        return h.coerceIn(1, MAX_HEIGHT_PX)
    }

    /** 便于调用方判断"是不是要自己设高度" */
    fun isSeamless(height: Int): Boolean = height != MATCH_PARENT

    /**
     * 一页实际可用的图片宽度（像素）。
     *
     * @param screenW 屏幕宽（或 item 所在列的整宽）
     * @param columns 双页连续模式每项占几列（1 或 2）
     * @param padPx 左右留白合计（[Prefs.longStripPadDp] 换算成像素后的 2 倍）
     *
     * 为什么抽成纯函数：连续模式的高度/缩放都按"图片占多宽"算，
     * 而**宿主算 item 高度**（`PageAdapter.onBindViewHolder` / `ReaderActivity.itemHeightOf`）
     * 与**控件自己的缩放**（ZoomImageView 拿到的宽度 = item 内容宽）必须用同一个数，
     * 否则"占位高度"和"图实际画的高"对不上，图片到达时布局会跳
     * （条漫最容易看出来：210dp 的差就是小半屏）。两处各写一遍必然写歪，单测钉死。
     */
    fun availWidth(screenW: Int, columns: Int, padPx: Int): Int {
        val perCol = screenW / columns.coerceAtLeast(1)
        return (perCol - padPx).coerceAtLeast(1)
    }
}
