package com.dsh.comic

import java.util.Locale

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
        val hay = text.lowercase(Locale.ROOT)
        val needle = q.lowercase(Locale.ROOT)
        if (needle.isEmpty()) return emptyList()
        val out = ArrayList<Range>()
        var i = hay.indexOf(needle)
        while (i >= 0) {
            out.add(Range(i, i + needle.length))
            i = hay.indexOf(needle, i + needle.length)
        }
        return out
    }
}
