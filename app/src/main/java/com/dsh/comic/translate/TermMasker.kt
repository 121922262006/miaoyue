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
     * 处理后的残骸。`unmask` 自然一个都匹配不上，术语不但没锁定，还污染了译文。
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
        if (usable.isEmpty() || lines.isEmpty()) return lines to emptyMap()

        // ★【只扫本批真正出现的词】。
        //
        //   内置表 2000+ 条，而原来对**每一行**都跑整张表（一次 contains + 一次
        //   replace）。一页 10 行 = 2 万次子串搜索，其中真正出现的通常不到 10 条
        //   —— 批量翻译里每页都要付这笔账。
        //
        //   先用「整批文本」筛一遍（2000 次，与行数无关），再逐行只在命中的那几条上
        //   替换。两者**完全等价**：术语只可能出现在某一行内部，不可能跨越换行符，
        //   所以"整批 contains"是"某行 contains"的必要条件。
        //
        //   编号仍在筛完之后按长度降序重排（长词优先，避免「佐藤さん」被
        //   「佐藤」先切碎）—— token 换了一套数字，但 legend 与之一一对应，
        //   unmask 只认 legend，语义不变。
        val batch = if (lines.size == 1) lines[0] else lines.joinToString("\n")
        val relevant = usable.filter { batch.contains(it.ja) }
            .sortedByDescending { it.ja.length }
        if (relevant.isEmpty()) return lines to emptyMap()

        val legend = LinkedHashMap<String, String>()
        val out = ArrayList<String>(lines.size)
        for (raw in lines) {
            var s = raw
            relevant.forEachIndexed { i, e ->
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
            // 少了 `(?<![0-9])` / `(?![0-9])`，`T1` 的容错正则会先命中 `__T10__` 里的
            // "T1"，把它替换成译法，剩下 "0__" 污染译文（单测 `unmask 不吃掉 T10` 钉住）。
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
    fun entriesUsed(lines: List<String>, glossary: List<GlossaryEntry>): List<GlossaryEntry> {
        if (lines.isEmpty() || glossary.isEmpty()) return emptyList()
        // ★ 先拼一次再看，别对每行各跑一遍整张表（同 [mask] 的说明）。
        //   join 必须提到 filter 外面 —— 写进条件里就变成"每条术语都重新拼一次整批"。
        val batch = if (lines.size == 1) lines[0] else lines.joinToString("\n")
        return glossary.filter { e ->
            e.ja.isNotBlank() && e.zh.isNotBlank() && e.ja in batch
        }
    }

    /**
     * 敬称剥离：把「田中さん」「佐藤くん」里的敬称去掉，只留名字。
     *
     * ## 为什么不用术语表做
     * 术语表是**固定词条**，而敬称跟在任意名字后面（每本书的人名都不一样）。
     * 交给模型直译，十有八九会译出「田中桑」「佐藤君」这种半日半中的怪句 ——
     * 这是读者一眼能看出来的问题，比个别词译错更显眼。
     *
     * ## 规则
     * - 只剥 `さん/さま/様/くん/君/殿/氏`（`ちゃん` 不剥：`ちゃんと`（好好地）在口语里
     * 出现频率极高，剥了会把「ご飯ちゃんと食べた？」切成「ご飯と食べた？」）。
     * - 名字部分只认**汉字/片假名**：平假名开头会把 `その様子` 里的 `の様` 当成名字，
     * 剥完变成 `その子`（灾难级误伤）。代价是平假名名字的敬称剥不掉，可接受。
     * - 敬称后面**不能紧跟汉字**：否则 `様子`→`子`、`氏名`→`名`、`君臨`→`臨`。
     *
     * ## 必须排在 [mask] 之后
     * `奥さん`/`神様`/`王様`/`彼氏`/`皆さん` 这类**已经词汇化**的词条在术语表里，
     * 先掩码成占位符就不会被剥（`__T0__` 的末字符是 `_`，名字部分匹配不上）。
     * 顺序反了会得到「奥」「神」「王」「彼」「皆」这种残字。
     */
    fun stripHonorifics(lines: List<String>): List<String> {
        if (lines.isEmpty()) return lines
        var changed = false
        val out = lines.map { line ->
            val s = HONORIFIC.replace(line, "$1")
            if (s != line) changed = true
            s
        }
        return if (changed) out else lines
    }

    private val HONORIFIC = Regex(
        "([\\u4E00-\\u9FFF\\u30A0-\\u30FF]{1,6})(さん|さま|様|くん|君|殿|氏)(?![\\u4E00-\\u9FFF])"
    )
}
