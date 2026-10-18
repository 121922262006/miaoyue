package com.dsh.comic.translate

/**
 * 术语**占位符掩码**：保证全书译法统一的关键一步。
 *
 * ## 原理
 * 机器翻译引擎（彩云/Google/NLLB…）是逐句译的，**没有跨句记忆**，
 * 同一个「佐藤さん」在第一页译成"佐藤"、到第五页可能变成"佐藤先生"。
 * 与其事后用正则去"纠正"，不如**根本不让它看到这个词**：
 * 译前换成私用区占位符，引擎只会原样搬运，译完再换回我们锁定的译法。
 *
 * ## 为什么用私用区码位（U+E000 起）
 * 正常文本里不可能出现，且引擎基本不会改写这类符号 ——
 * 用「[T1]」这种括号形式反而有被当成句子成分处理掉的风险。
 *
 * ## 为什么长词优先
 * 若术语表里同时有「佐藤」和「佐藤さん」，先替换短的会把
 * 「佐藤さん」切碎成「<占位符>さん」。按长度降序即可避免。
 */
object TermMasker {

    private const val PUA_A = '\uE000'
    private const val PUA_B = '\uE001'

    /**
     * 把 [lines] 里出现的术语替换成占位符。
     *
     * @return 第一项 = 掩码后的句子；第二项 = 占位符 → 规范译法 的对照表
     */
    fun mask(
        lines: List<String>,
        glossary: List<GlossaryEntry>,
    ): Pair<List<String>, Map<String, String>> {
        // 没填译文的条目不参与掩码（填了才代表"译法已锁定"）
        val usable = glossary.filter { it.ja.isNotBlank() && it.zh.isNotBlank() }
        if (usable.isEmpty()) return lines to emptyMap()

        val legend = LinkedHashMap<String, String>()
        val sorted = usable.sortedByDescending { it.ja.length }
        val out = ArrayList<String>(lines.size)
        for (raw in lines) {
            var s = raw
            sorted.forEachIndexed { i, e ->
                val token = "$PUA_A$i$PUA_B"
                if (s.contains(e.ja)) {
                    s = s.replace(e.ja, token)
                    legend[token] = e.zh
                }
            }
            out += s
        }
        return out to legend
    }

    /** 把占位符换回规范译法。 */
    fun unmask(text: String, legend: Map<String, String>): String {
        if (legend.isEmpty() || text.isEmpty()) return text
        var s = text
        for ((token, zh) in legend) {
            if (s.contains(token)) s = s.replace(token, zh)
        }
        return s
    }
}
