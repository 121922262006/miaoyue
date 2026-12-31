package com.dsh.comic.novel

/**
 * R62 / D-06：对白样式（引号配对高亮）纯逻辑。
 *
 * - 段落级对白标记：段内出现配对引号，或上一段留下的未闭合引号跨行延续到本段 → 本段为对白段；
 * - 嵌套引号按栈配对：内层引号只被对应闭合符关闭，不会把外层提前关掉（不串色）；
 * - 漏引号兜底：孤立闭合符忽略；未闭合的开启符延续到章末，不抛异常；
 * - 配对结果浅缓存（按引号集 + 段落内容摘要键），内容变更自动失效。
 */
object NovelDialogue {

    /** 默认引号集：日式角括号 + 双引号（按两两一组解析：开、闭）。 */
    const val DEFAULT_QUOTES: String = "「」『』“”"

    data class QuoteSpan(
        val start: Int,
        val end: Int,
        val depth: Int,
        val open: Char,
        val close: Char,
        val closed: Boolean,
    )

    /** 解析引号集：每两个字符一对（开, 闭）；长度奇数时丢弃最后一个；开闭相同视为非法丢弃。 */
    fun pairs(quotes: String): List<Pair<Char, Char>> {
        val out = ArrayList<Pair<Char, Char>>()
        val q = quotes.trim()
        var i = 0
        while (i + 1 < q.length) {
            val o = q[i]
            val c = q[i + 1]
            if (o != c && out.none { it.first == o || it.second == c }) out.add(o to c)
            i += 2
        }
        return out
    }

    /**
     * 段落级对白判定（跨行合并）：返回与 [paragraphs] 等长的布尔表。
     * 段内有任何配对/未闭合引号即标记；上一段未闭合的引号在下一段延续，下一段也标记为对白段。
     */
    fun dialogueParas(paragraphs: List<String>, quotes: String = DEFAULT_QUOTES): List<Boolean> {
        val ps = pairs(quotes)
        if (ps.isEmpty()) return List(paragraphs.size) { false }
        val opens = ps.map { it.first }.toSet()
        val closers = ps.map { it.second }.toSet()
        val out = BooleanArray(paragraphs.size)
        val stack = ArrayList<Char>() // 开启符
        for ((idx, para) in paragraphs.withIndex()) {
            val carry = stack.isNotEmpty()
            var touched = false
            for (ch in para) {
                if (ch in opens) {
                    stack.add(ch)
                    touched = true
                } else if (ch in closers) {
                    touched = true
                    // 只关掉栈顶同对的开启符；不匹配的闭合符（漏引号 / 外层错误）忽略，不串色
                    if (stack.isNotEmpty()) {
                        val top = stack.last()
                        if (ps.any { it.first == top && it.second == ch }) stack.removeAt(stack.size - 1)
                    }
                }
            }
            out[idx] = touched || carry || stack.isNotEmpty()
        }
        return out.toList()
    }

    /**
     * 全文引号配对（嵌套感知）：返回所有开启符对应的区间（未闭合的 end = text.length，closed=false）。
     * 闭合符只匹配栈顶同对开启符；不匹配则忽略（不关闭外层）。
     */
    fun pairSpans(text: String, quotes: String = DEFAULT_QUOTES): List<QuoteSpan> {
        val ps = pairs(quotes)
        if (ps.isEmpty() || text.isEmpty()) return emptyList()
        val closeOf = ps.toMap()
        val opens = closeOf.keys
        val closers = ps.map { it.second }.toSet()
        class Open(val start: Int, val ch: Char, val close: Char, val depth: Int)
        val stack = ArrayList<Open>()
        val out = ArrayList<QuoteSpan>()
        for ((i, ch) in text.withIndex()) {
            if (ch in opens) {
                stack.add(Open(i, ch, closeOf.getValue(ch), stack.size))
            } else if (ch in closers) {
                if (stack.isNotEmpty() && stack.last().close == ch) {
                    val o = stack.removeAt(stack.size - 1)
                    out.add(QuoteSpan(o.start, i + 1, o.depth, o.ch, ch, true))
                }
            }
        }
        while (stack.isNotEmpty()) {
            val o = stack.removeAt(stack.size - 1)
            out.add(QuoteSpan(o.start, text.length, o.depth, o.ch, o.close, false))
        }
        return out.sortedWith(compareBy({ it.start }, { -it.depth }))
    }

    /** 对白底色：取正文颜色加 10% 左右透明度，在浅色 / 深色主题下都只是淡一层，不会压住文字。 */
    fun tint(textColor: Int): Int = (textColor and 0x00FFFFFF) or 0x1A000000

    // ---- 浅缓存（按书 + 章由调用方给 key；内容变更 key 里带摘要） ----
    private val cache = object : LinkedHashMap<String, List<Boolean>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Boolean>>?): Boolean = size > 16
    }

    @Synchronized
    fun cachedParas(key: String, paragraphs: List<String>, quotes: String = DEFAULT_QUOTES): List<Boolean> {
        // 内容摘要 + 引号集进键：同书同章内容变了（重导入/编辑）或改了引号集，自动失效
        val full = key + "|" + quotes + "|" + paragraphs.joinToString("\u0001").hashCode()
        cache[full]?.let { if (it.size == paragraphs.size) return it }
        val v = dialogueParas(paragraphs, quotes)
        cache[full] = v
        return v
    }

    @Synchronized
    fun clearCache() {
        cache.clear()
    }
}
