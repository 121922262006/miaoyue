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
     */
    fun extract(blocks: List<String>, limit: Int = 30): List<String> {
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
            .filter { it.value >= 2 }
            .sortedByDescending { it.value }
            .take(limit)
            .map { it.key }
    }
}
