package com.dsh.comic

/**
 * 自动判断"这本是不是条漫（长条）"。
 *
 * 为什么值得做：韩漫/条漫用户占比高，而"每次都要手动切到连续+适应宽度"是常见抱怨
 * （实测）。
 *
 * 判定方式刻意保持简单、可解释、可单测：
 * - 抽样前若干页（默认 5 页），**用中位数而不是平均**——一页封面或一张跨页广告
 * 就能把平均值带偏，中位数不会；
 * - 中位高宽比 ≥ [LONG_STRIP_RATIO]（2.2）判定为条漫（普通页漫约 1.3~1.5，
 * 条漫通常 ≥ 3）；
 * - **样本不足不下结论**（返回 false）：宁可让用户手动切，也不要把页漫误判成条漫
 * （误判会让整本书的阅读模式被改掉，打扰更大）。
 *
 * 纯逻辑，输入是各页尺寸，因此可以完整单测。
 */
object WebtoonDetector {

    /** 中位高宽比达到这个值就认为是长条 */
    const val LONG_STRIP_RATIO = 2.2f

    /** 至少要有这么多"读得到尺寸"的样本才敢下结论 */
    const val MIN_SAMPLES = 3

    /**
     * @param sizes 各页尺寸（可含 null —— 读不到尺寸的页直接忽略）
     * @param maxPages 只看前多少页（默认 5）
     */
    fun isLongStrip(sizes: List<ImageSize.Size?>, maxPages: Int = 5): Boolean {
        // R31：take(负数) 会抛 IllegalArgumentException；非法抽样上限按“不下结论”处理
        if (maxPages <= 0) return false
        val ratios = sizes.take(maxPages)
            .filterNotNull()
            .filter { it.width > 0 && it.height > 0 }
            .map { it.ratio }
            .sorted()
        if (ratios.size < MIN_SAMPLES) return false
        val median = ratios[ratios.size / 2]
        return median >= LONG_STRIP_RATIO
    }

    /**
     * 抽样比例：整本只有 1 页时也要能判（取全部），否则按 [maxPages] 取前几页。
     * 单独抽出来是为了让"抽样到哪几页"这件事也能被断言。
     */
    fun sampleIndexes(pageCount: Int, maxPages: Int = 5): List<Int> {
        if (pageCount <= 0 || maxPages <= 0) return emptyList()
        if (pageCount <= maxPages) return (0 until pageCount).toList()
        // 前 maxPages 页：封面/前言通常也在其中，且这是"打开就要下结论"的最快路径
        return (0 until maxPages).toList()
    }
}
