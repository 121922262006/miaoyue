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

    /**
     * 占位符格式：`__T0__`。
     *
     * **为什么放弃了原来的私用区字符（U+E000…U+E001）**：真机实测发现彩云小译会改写
     * PUA 字符 —— 「佐藤さんに勝てる気がしない。」掩码后送出去，回来变成
     * 「我不觉得自己能赢过 piz 0 ∗。」：`piz` 和 `∗` 就是 U+E000/U+E001 被当成符号
     * 处理后的残骸。`unmask()` 自然一个都匹配不上，术语不但没锁定，还污染了译文。
     *
     * 换成下划线包裹的 ASCII 标识符：这种形式在机器翻译里通常被当作变量名/占位符
     * 原样搬运，不会被当成待翻译的自然语言。
     */
    private fun tokenFor(i: Int) = "__T${i}__"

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
                val token = tokenFor(i)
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
            if (s.contains(token)) {
                s = s.replace(token, zh)
                continue
            }
            // 引擎可能吃掉或增加下划线（`__T0__` → `T0` / `_T0_` / `__T0`），
            // 精确匹配失败时用容错正则再兜一次。宁可多兜，也不要让占位符残留在译文里。
            //
            // ★ 序号边界必须卡死：内置表有数百条，占位符会同时出现 `__T1__` 和 `__T10__`，
            //   少了 `(?<![0-9])` / `(?![0-9])`，`T1` 的容错正则会先命中 `__T10__` 里的
            //   "T1"，把它替换成译法，剩下 "0__" 污染译文（单测 `unmask 不吃掉 T10` 钉住）。
            val core = token.trim('_')
            val re = Regex(
                "(?<![0-9])_{0,3}\\s*" + Regex.escape(core) + "\\s*_{0,3}(?![0-9])",
                RegexOption.IGNORE_CASE,
            )
            if (re.containsMatchIn(s)) s = re.replace(s, zh)
        }
        return s
    }

    /**
     * 本批**实际用到**的术语条目。
     *
     * 用途：喂给 LLM 的 prompt 只该带这几条 —— 内置表有几百条，
     * 整表塞进 prompt 会把刚压到 150 token 的提示词直接顶爆（`LlmPrompt.build`）。
     * 掩码仍然用整张表（机械替换，不吃 token）。
     */
    fun entriesUsed(lines: List<String>, glossary: List<GlossaryEntry>): List<GlossaryEntry> =
        glossary.filter { e ->
            e.ja.isNotBlank() && e.zh.isNotBlank() && lines.any { it.contains(e.ja) }
        }
}
