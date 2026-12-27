package com.dsh.comic

/**
 * 书架搜索的**命中位置**计算（纯逻辑，可单测）。
 *
 * 场景：搜「火影」时书架上只把书名原样列出来，用户得自己在一堆字里找那两个
 * 命中的字——尤其书名很长或被刮削改过时。这里给出命中区间，交给 UI 加高亮底色。
 *
 * 大小写不敏感（用 [Locale.ROOT]，别让土耳其语 i/İ 之类的怪规则影响书名匹配）；
 * 只做**字面**匹配，与书架筛选的归一化口径不冲突——命不中就只是不高亮，不会误报。
 */
object SearchHighlight {

    /** 命中的半开区间 [start, end)。 */
    data class Range(val start: Int, val end: Int)

    /** 找出 [query] 在 [text] 中的**全部**不重叠命中区间（大小写不敏感）。 */
    fun ranges(text: String, query: String): List<Range> {
        val q = query.trim()
        if (q.isEmpty() || text.isEmpty()) return emptyList()
        // R28：旧实现先把整串 lowercase 再 indexOf，像 'İ' 这类小写后字符数会变长的字符
        // 会让命中下标相对原文整体偏移（高亮错位/越界）。改为直接在原文上忽略大小写查找。
        val out = ArrayList<Range>()
        var i = text.indexOf(q, 0, ignoreCase = true)
        while (i >= 0) {
            out.add(Range(i, i + q.length))
            i = text.indexOf(q, i + q.length, ignoreCase = true)
        }
        return out
    }
}
