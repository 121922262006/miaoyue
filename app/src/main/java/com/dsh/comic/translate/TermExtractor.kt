package com.dsh.comic.translate

/**
 * 术语自动抽取：从全书 OCR 文本里挑「翻错了最扎眼」的候选 ——
 * 人物名、地名、设定术语。
 *
 * ## 三条经验规则（都可解释、都可人工改）
 * 1. **片假名连续 ≥2** —— 日语外来语/人名最常写成片假名（`ナルト`、`サクラ`）。
 * 2. **汉字/假名 1–6 字 + 称谓后缀** —— `佐藤さん`、`マスター君`、`先生`。
 * 3. **「」里的短内容** —— 漫画里常用来标专名/招式名。
 *
 * 只保留**重复出现 ≥2 次**的候选：出现一次的多半是噪声，
 * 反复出现的才配叫「设定」。
 */
object TermExtractor {

    /** 片假名（含长音符 ー U+30FC）。 */
    private val KATAKANA = Regex("[\\u30A1-\\u30FF]{2,}")

    /**
     * 汉字/假名 1–6 字 + 称谓。
     *
     * ★ 称谓必须用**非捕获组** `(?:...)`：下面的 add() 约定「有捕获组就取组 1」，
     * 若这里写成捕获组，取到的会是称谓后缀「さん」本身，而不是「佐藤さん」整体
     * （这个 bug 是被 TranslateGlossaryTest 抓出来的）。
     */
    private val WITH_HONORIFIC = Regex(
        "[\\u4E00-\\u9FFF\\u3041-\\u309F\\u30A1-\\u30FF]{1,6}" +
            "(?:さん|くん|ちゃん|様|君|氏|先生|先輩|後輩)"
    )

    /** 「」 包裹的短内容。 */
    private val QUOTED = Regex("「([^」]{1,12})」")

    /** 太短/纯符号的不要。 */
    private fun plausible(s: String): Boolean {
        val t = s.trim()
        if (t.length < 2) return false
        // 纯数字（页码）不要
        if (t.all { it.isDigit() }) return false
        // 纯标点不要
        if (t.all { !it.isLetterOrDigit() }) return false
        return true
    }

    /**
     * 从全书 OCR 文本抽候选术语，按出现频次降序取前 [limit] 个。
     *
     * @param blocks 全书所有气泡的原文
     * @param minFreq 最低出现次数。整书抽取用 2（只出现一次的多半是噪声）；
     *                单页「疑似专名」提示用 1（一页里专名往往只说一次）。
     */
    fun extract(blocks: List<String>, limit: Int = 30, minFreq: Int = 2): List<String> {
        val freq = LinkedHashMap<String, Int>()
        val body = blocks.joinToString("\n")
        fun add(m: MatchResult) {
            val g = if (m.groupValues.size > 1) m.groupValues[1] else m.value
            val t = g.trim()
            if (!plausible(t)) return
            freq[t] = (freq[t] ?: 0) + 1
        }
        KATAKANA.findAll(body).forEach(::add)
        WITH_HONORIFIC.findAll(body).forEach(::add)
        QUOTED.findAll(body).forEach(::add)

        return freq.entries
            .filter { it.value >= minFreq }
            .sortedByDescending { it.value }
            .take(limit)
            .map { it.key }
    }

    /** 称谓后缀，长的排前面（`先生` 要在 `生` 类之前剥）。 */
    private val SUFFIXES = listOf("先生", "先輩", "後輩", "ちゃん", "さん", "くん", "様", "君", "氏")

    private fun stripSuffix(s: String): String {
        for (suf in SUFFIXES) {
            if (s.endsWith(suf) && s.length > suf.length) return s.dropLast(suf.length)
        }
        return s
    }

    /**
     * 单页「疑似专名但没进术语表」的候选，给译文对照面板提示用。
     *
     * 与 [extract] 的差别：
     * - `minFreq` 默认 1：一页里人名往往只出现一次，按整书的 ≥2 次筛就永远看不到；
     * - **剥掉称谓后缀**：`佐藤さん` → `佐藤`（用户要锁的是名字，不是"名字+さん"）；
     * - 剔除已入表、以及被已入表词条包含的候选 —— 否则提示里全是"已经锁好的词"，
     *   用户反而以为术语表没生效。
     */
    fun unmatched(
        blocks: List<String>,
        known: Set<String>,
        limit: Int = 8,
        minFreq: Int = 1,
    ): List<String> = extract(blocks, limit = limit * 4, minFreq = minFreq)
        .map { stripSuffix(it) }
        .filter { c -> c.length >= 2 && known.none { it == c || it.contains(c) } }
        .distinct()
        .take(limit)
}
