package com.dsh.comic.translate

/**
 * 中文（CJK）断行规则 —— 标点禁则 + 拉丁词不拆。
 *
 * ## 为什么单独抽出来
 * 原来 [BubbleRenderer.wrap] 是「一个字一个字量宽度，超了就断」，三处都错：
 *
 * 1. **没有行首禁则** —— 断点落在「，」「。」「！」前面，下一行开头是个孤零零的标点。
 * 中文排版里这是硬错误，一眼就能看出是机器排的。
 * 2. **没有行尾禁则** —— 「（」「「」这类开括号被留在行尾，内容却跑到下一行。
 * 3. **拉丁词被拆** —— `wrap` 逐字符走，`Story` 会被断成 `Sto` / `ry`。
 *
 * ## 做法
 * 经典的「可断点 + 贪心 + 追い出し」：
 * - 先算出文本里**哪些位置允许断行**（[canBreak]）；
 * - 贪心装行，装不下时退回到**本行最后一个合法断点**；
 * - 没有合法断点时才硬断（超长 URL / 单词），保证不丢字。
 *
 * 这比「断完再修」稳：修法要么让行溢出、要么要回溯，都会引入新的边界问题。
 *
 * 纯逻辑、无 Android 依赖，单测直接跑。
 */
object CjkWrap {

    /**
     * 字符宽度（em）：CJK 全角记 1，其它记 0.55。
     *
     * 与 [BubbleRenderer.measure] 同一个口径 —— 两处不一致会让「量出来的宽度」
     * 和「排出来的宽度」打架，二分找字号时会来回抖。
     */
    fun charWidth(c: Char, size: Float): Float = if (c.code < 0x2E80) size * 0.55f else size

    fun measure(s: String, size: Float): Float {
        var w = 0f
        for (c in s) w += charWidth(c, size)
        return w
    }

    /** 不能出现在**行首**的字符（行首禁则）。 */
    fun isNoLineStart(c: Char): Boolean = c in NO_LINE_START

    /** 不能出现在**行尾**的字符（行尾禁则）。 */
    fun isNoLineEnd(c: Char): Boolean = c in NO_LINE_END

    /**
     * 断行。
     *
     * @param maxWidth 行宽上限（px）。传 [Float.MAX_VALUE] 表示不换行（只按 `\n` 切）。
     * @return 至少一行；`text` 为空时返回 `[""]`
     */
    fun wrap(text: String, maxWidth: Float, size: Float): List<String> {
        val out = ArrayList<String>()
        for (para in text.split('\n')) {
            if (para.isEmpty()) {
                out += ""
                continue
            }
            wrapParagraph(para, maxWidth, size, out)
        }
        return if (out.isEmpty()) listOf(text) else out
    }

    private fun wrapParagraph(para: String, maxWidth: Float, size: Float, out: MutableList<String>) {
        var start = 0
        var emitted = false
        while (start < para.length) {
            // 跳过行首空格（续行不该以空格开头）
            while (start < para.length && para[start] == ' ') start++
            if (start >= para.length) break

            var i = start
            var w = 0f
            var lastBreak = -1
            while (i < para.length) {
                val cw = charWidth(para[i], size)
                if (i > start && w + cw > maxWidth) break
                w += cw
                i++
                if (i < para.length && canBreak(para, i)) lastBreak = i
            }
            if (i >= para.length) {
                out += para.substring(start).trimEnd()
                // 这里直接 return，下面的兜底分支读不到 emitted，无需再置位。
                return
            }
            // 退回本行最后一个合法断点；一个都没有就硬断（超长单词/URL）
            val cut = if (lastBreak > start) lastBreak else i
            out += para.substring(start, cut).trimEnd()
            emitted = true
            start = cut
        }
        // 整段都是空格的极端情况：至少留一行，别把这一段弄丢
        if (!emitted) out += ""
    }

    /**
     * 位置 [i] 处（即 `para[i-1]` 与 `para[i]` 之间）能不能断行。
     */
    fun canBreak(para: String, i: Int): Boolean {
        if (i <= 0 || i >= para.length) return false
        val prev = para[i - 1]
        val next = para[i]
        // v0.13.483（R18-4）：禁则优先于空格。
        // OCR 译文里常见「你好 ， 啊」「「 你好」这类带空白的混排；
        // 旧顺序先判空格可断，会在行尾留开括号、或让逗号站到行首。
        // 开括号/开引号不许留在行尾
        if (isNoLineEnd(prev)) return false
        // 句末标点/收括号不许出现在行首
        if (isNoLineStart(next)) return false
        if (prev == ' ' || next == ' ') return true
        // 拉丁词不拆：两侧都是字母数字就不许断
        if (isWordChar(prev) && isWordChar(next)) return false
        return true
    }

    /** 拉丁"词内"字符：字母、数字、以及词内常见的连字符/撇号/下划线。 */
    private fun isWordChar(c: Char): Boolean =
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '\'' || c == '_' || c == '-'

    /**
     * 行首禁则表。中日文共用（漫画译文里两者混排很常见）。
     *
     * 分四类，缺一类就会在真机上看到那一类标点站在行首：
     * 1. 句末标点 `。，、；：！？` 及半角版本
     * 2. 收尾括号/引号 `）〕］｝〉》」』】〙〛”’`
     * 3. 间隔符与长音 `…‥・ー～〜`
     * 4. 日文小假名（拗音/促音）—— 日语禁则里它们也不能起行
     */
    private const val NO_LINE_START =
        "。，、．；：！？,.;:!?" +
            "）〕］｝〉》」』】〗〙〛”’\u2019" +
            "…‥・ー～〜" +
            "ぁぃぅぇぉっゃゅょゎゕゖァィゥェォッャュョヮヵヶ"

    /** 行尾禁则表：开括号/开引号。 */
    private const val NO_LINE_END =
        "（〔［｛〈《「『【〖〘〚“‘\u2018"
}
