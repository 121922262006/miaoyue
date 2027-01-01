package com.dsh.comic.translate

/**
 * 译文校对面板的行状态、汇总计数与连续校对导航（纯 Kotlin，无 Android 依赖）。
 *
 * 参考 dmMaze/BallonsTranslator 的校对交互思路（GPL-3.0，只看行为与流程、不复制代码）：
 * 把「未译出」和「译了但建议人工复核」分开标记，面板顶部给实时进度计数，
 * 编辑一句后可直接跳到下一处待处理块，不必关弹窗再逐条找。
 *
 * 注意：本类只做**提示**，不拦截、不修改任何已保存译文；用户手动改译文允许保留
 * 少量假名或长度反差，不会被判失败。假名统计沿用 [JapaneseText.kanaCount]，
 * 避免把中文间隔号「・」误判为假名残留。
 */
object ProofreadReview {

    const val STATUS_OK = 0
    const val STATUS_SUSPECT = 1
    const val STATUS_MISSING = 2

    data class Summary(val total: Int, val missing: Int, val suspect: Int) {
        val needsReview: Int get() = missing + suspect
        val ok: Int get() = total - needsReview
    }

    fun statusOf(ja: String, zh: String): Int {
        val t = zh.trim()
        if (t.isEmpty()) return STATUS_MISSING
        return if (reasonsForNonBlank(ja, t).isEmpty()) STATUS_OK else STATUS_SUSPECT
    }

    /** 行级提示原因：OK 返回空列表；MISSING 返回「未译出」；SUSPECT 返回全部命中原因。 */
    fun reasons(ja: String, zh: String): List<String> {
        if (zh.isBlank()) return listOf("未译出")
        return reasonsForNonBlank(ja, zh.trim())
    }

    private fun reasonsForNonBlank(ja: String, t: String): List<String> {
        val out = ArrayList<String>(3)
        if (JapaneseText.kanaCount(t) > 0) out += "疑似残留假名"
        val src = ja.trim()
        if (src.isNotEmpty() && src.any { it.isLetter() } && t == src) out += "与原文相同"
        if (src.isNotEmpty() && t.length > src.length * 3 + 12) out += "译文异常偏长"
        return out
    }

    fun summary(pairs: List<Pair<String, String>>): Summary {
        var missing = 0
        var suspect = 0
        for ((ja, zh) in pairs) {
            when (statusOf(ja, zh)) {
                STATUS_MISSING -> missing++
                STATUS_SUSPECT -> suspect++
            }
        }
        return Summary(pairs.size, missing, suspect)
    }

    /** 弹窗标题：无待处理时保持原「本页译文 · N 条」，有则实时列出未译/待复核数。 */
    fun titleText(pairs: List<Pair<String, String>>): String {
        val s = summary(pairs)
        val parts = ArrayList<String>(2)
        if (s.missing > 0) parts += "${s.missing} 条没译出"
        if (s.suspect > 0) parts += "${s.suspect} 条待复核"
        val suffix = if (parts.isEmpty()) "" else "（${parts.joinToString("、")}）"
        return "本页译文 · ${s.total} 条$suffix"
    }

    /** 顶部说明行：实时计数 + 操作提示。 */
    fun hintText(pairs: List<Pair<String, String>>): String {
        val s = summary(pairs)
        return "待译 ${s.missing} · 待复核 ${s.suspect} · 共 ${s.total} 条（点击译文修改，长按复制）"
    }

    /**
     * 从 [fromIndex] 之后找**另一处**仍需校对的行（循环回绕，不含 [fromIndex] 本身）。
     * 没有其它待校对行返回 -1。找不到自身以外的项时不原地打转，便于「存并跳下一条」终止。
     */
    fun nextReviewIndex(pairs: List<Pair<String, String>>, fromIndex: Int): Int {
        val n = pairs.size
        if (n <= 1) return -1
        val start = floorMod(fromIndex, n)
        for (step in 1 until n) {
            val idx = (start + step) % n
            val (ja, zh) = pairs[idx]
            if (statusOf(ja, zh) != STATUS_OK) return idx
        }
        return -1
    }

    /** 首个待校对行下标；全部已就绪时返回 0；空列表返回 -1。 */
    fun firstReviewIndex(pairs: List<Pair<String, String>>): Int {
        if (pairs.isEmpty()) return -1
        for (i in pairs.indices) {
            if (statusOf(pairs[i].first, pairs[i].second) != STATUS_OK) return i
        }
        return 0
    }

    /** 顺序翻一条（循环）；空集返回 -1。 */
    fun nextIndex(size: Int, fromIndex: Int): Int =
        if (size <= 0) -1 else floorMod(fromIndex + 1, size)

    /** 逆序翻一条（循环）；空集返回 -1。 */
    fun prevIndex(size: Int, fromIndex: Int): Int =
        if (size <= 0) -1 else floorMod(fromIndex - 1, size)

    /** 去掉首尾空白后与当前译文一致：UI 据此跳过落盘与重渲。 */
    fun isUnchanged(oldZh: String, newZh: String): Boolean = oldZh.trim() == newZh.trim()

    private fun floorMod(x: Int, m: Int): Int = ((x % m) + m) % m
}
