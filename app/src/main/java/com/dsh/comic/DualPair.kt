package com.dsh.comic

/**
 * 双页模式的「左右交换」（调研 P0-2 的缺项「左右可交换」，2026-10-17 补）。
 *
 * 背景：横向连续 + 双页时，一「行」并排两页（RecyclerView 第 0/1 项、2/3 项……）。
 * 阅读方向（rtl）决定的是**行内哪边是先读的那页**（RTL 时第 1 页在右）；
 * 但扫描/打包顺序偶尔与阅读方向相反（日漫按左→右排版、或合集把两页拼反），
 * 此时一屏里的两页会左右颠倒，用户只能整本换阅读方向——顺带把单页模式的
 * 翻页方向也一起改坏。本开关只交换**双页配对的内容**，不动其它任何东西。
 *
 * 语义边界（写清楚，免得以后被"顺手改坏"）：
 * - 交换只发生在**成对的整对**内（0/1、2/3…；开了「封面独占」则从 1/2、3/4… 起）；
 * - 页数为奇数时落单的最后一页**不换**——半对没有"左右"可换，换了反而跳页感；
 * - 交换只影响**画面内容**，不动页号语义：进度、书签、跳页、预载仍以槽位
 *   （= position = 页号）记账。这是双页交换的通行做法：换的是摆放，不是页序。
 *
 * 纯逻辑，便于单测。
 */
object DualPair {

    /**
     * [position] 槽位该显示的页号（0-based）。
     *
     * 参数非法（越界 / 负页数）时原样返回 [position]，绝不产生越界下标——
     * 适配器会在回收/预载时拿各种边界 position 来问。
     */
    fun pageAt(position: Int, pageCount: Int, coverAlone: Boolean, swap: Boolean): Int {
        if (position < 0 || pageCount <= 0 || position >= pageCount) return position
        if (!swap) return position
        val start = if (coverAlone) 1 else 0
        // 封面独占时，第 0 页永远显示它自己（它没有配对）
        if (position < start) return position
        val base = start + ((position - start) / 2) * 2
        // 落单的最后一页（半对）保持原样
        if (base + 1 >= pageCount) return position
        // 整对内互换：base ↔ base+1
        return base + (base + 1 - position)
    }
}
