package com.dsh.comic.novel

/**
 * 书内全文搜索纯逻辑（R56 / D-03）：查询归一化、不重叠匹配、片段截取 + 片段内高亮区间、按章聚合。
 *
 * - 匹配大小写不敏感（`String.indexOf(ignoreCase = true)`，不改变下标口径：偏移就是原文 UTF-16 下标，
 *   可直接交给 `NovelReaderActivity.gotoChapter(章, 偏移)` 定位）；
 * - 片段把窗口内的换行 / 连续空白压成单空格，再按原文位置映射高亮区间，保证片段高亮不错位；
 * - [searchBook] 分章遍历并带单章 / 全书上限 + 取消回调，大书也不会无限累积结果。
 */
object NovelSearch {

    /** 命中区间 `[start, end)`（原文下标）。 */
    data class Match(val start: Int, val end: Int)

    /** 片段：`text` 已压空白；`[hlStart, hlEnd)` 为命中在 `text` 中的区间；两端省略号标记被截断方向。 */
    data class Snippet(
        val text: String,
        val hlStart: Int,
        val hlEnd: Int,
        val prefixEllipsis: Boolean,
        val suffixEllipsis: Boolean,
    )

    /** 一条命中：章节索引 + 章内原文偏移 + 命中长度（原文口径）+ 展示片段。 */
    data class Hit(val chapter: Int, val offset: Int, val length: Int, val snippet: Snippet)

    /** 按章聚合的命中（`chapter` = 0-based 章索引）。 */
    data class ChapterHits(val chapter: Int, val hits: List<Hit>)

    /** 搜索结果：`shown` 为实际返回的命中数；`truncated` 表示因上限或取消未搜完 / 截断。 */
    data class Result(val groups: List<ChapterHits>, val shown: Int, val truncated: Boolean)

    /** 片段命中前 / 后各保留的原文字符数。 */
    const val SNIPPET_RADIUS = 28

    /** 单章最多保留的命中数。 */
    const val MAX_HITS_PER_CHAPTER = 30

    /** 全书最多返回的命中数。 */
    const val MAX_TOTAL_HITS = 300

    /** 查询归一化：去首尾空白，内部连续空白（含换行 / 全角空格）压成单空格；空 → ""。 */
    fun normalizeQuery(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        val sb = StringBuilder()
        var pendingSpace = false
        for (c in raw) {
            if (isSpace(c)) {
                if (sb.isNotEmpty()) pendingSpace = true
            } else {
                if (pendingSpace) {
                    sb.append(' ')
                    pendingSpace = false
                }
                sb.append(c)
            }
        }
        return sb.toString()
    }

    private fun isSpace(c: Char): Boolean =
        c == ' ' || c == '\n' || c == '\r' || c == '\t' || c == '\u3000' || c == '\u00A0'

    /**
     * 在 [text] 中查找 [query] 的全部不重叠匹配（从前到后，忽略大小写）。
     * 空查询 / 空文本返回空列表。
     */
    fun findMatches(text: String, query: String): List<Match> {
        val q = normalizeQuery(query)
        if (q.isEmpty() || text.isEmpty()) return emptyList()
        val out = ArrayList<Match>()
        var from = 0
        while (from <= text.length - q.length) {
            val idx = text.indexOf(q, from, ignoreCase = true)
            if (idx < 0) break
            out.add(Match(idx, idx + q.length))
            from = idx + q.length
        }
        return out
    }

    /**
     * 截取 [matchStart, matchEnd) 附近的片段：窗口 `[start - radius, end + radius)`，
     * 空白压成单空格，命中区间映射到片段内坐标（`hlStart <= hlEnd`，均在 `text.length` 内）。
     */
    fun snippet(text: String, matchStart: Int, matchEnd: Int, radius: Int = SNIPPET_RADIUS): Snippet {
        val s = matchStart.coerceIn(0, text.length)
        val e = matchEnd.coerceIn(s, text.length)
        val r = radius.coerceAtLeast(0)
        val from = (s - r).coerceAtLeast(0)
        val to = (e + r).coerceAtMost(text.length)
        val sb = StringBuilder()
        var hlStart = -1
        var hlEnd = -1
        var pendingSpace = false
        for (i in from until to) {
            if (i == s) hlStart = sb.length
            if (i == e) hlEnd = sb.length
            val c = text[i]
            if (isSpace(c)) {
                if (sb.isNotEmpty()) pendingSpace = true
            } else {
                if (pendingSpace) {
                    sb.append(' ')
                    pendingSpace = false
                }
                sb.append(c)
                if (hlStart < 0 && i >= s) hlStart = sb.length - 1
            }
        }
        if (hlStart < 0) hlStart = sb.length
        if (hlEnd < 0) hlEnd = sb.length
        if (hlEnd < hlStart) hlEnd = hlStart
        // 去掉片段尾部空白（循环里 pendingSpace 不会落盘，这里再保险）
        while (sb.isNotEmpty() && sb[sb.length - 1] == ' ') sb.setLength(sb.length - 1)
        hlEnd = hlEnd.coerceAtMost(sb.length)
        hlStart = hlStart.coerceAtMost(hlEnd)
        return Snippet(sb.toString(), hlStart, hlEnd, from > 0, to < text.length)
    }

    /**
     * 分章搜索：`loader(ch)` 返回该章正文（null = 读取失败 / 跳过），可传 [isCancelled] 中途取消。
     * - 单章最多 [perChapter] 条，全书最多 [totalLimit] 条；
     * - 达到上限还有未搜章节 / 单章命中被截断 → `truncated = true`。
     */
    fun searchBook(
        chapterCount: Int,
        loader: (Int) -> String?,
        query: String,
        perChapter: Int = MAX_HITS_PER_CHAPTER,
        totalLimit: Int = MAX_TOTAL_HITS,
        isCancelled: () -> Boolean = { false },
    ): Result {
        val q = normalizeQuery(query)
        if (q.isEmpty() || chapterCount <= 0 || perChapter <= 0 || totalLimit <= 0) {
            return Result(emptyList(), 0, false)
        }
        val groups = ArrayList<ChapterHits>()
        var total = 0
        var truncated = false
        for (ch in 0 until chapterCount) {
            if (isCancelled()) {
                truncated = true
                break
            }
            if (total >= totalLimit) {
                truncated = true
                break
            }
            val text = loader(ch) ?: continue
            val matches = findMatches(text, q)
            if (matches.isEmpty()) continue
            val take = minOf(matches.size, perChapter, totalLimit - total)
            if (take < matches.size) truncated = true
            val hits = ArrayList<Hit>(take)
            for (i in 0 until take) {
                val m = matches[i]
                hits.add(Hit(ch, m.start, m.end - m.start, snippet(text, m.start, m.end)))
            }
            groups.add(ChapterHits(ch, hits))
            total += take
        }
        return Result(groups, total, truncated)
    }

    /** 把「相对章号（0-based）结果」整体偏移为绝对章索引（本卷搜索：0-based 单章结果 + 起始章号）。 */
    fun shiftChapters(result: Result, delta: Int): Result {
        if (delta == 0) return result
        return Result(
            result.groups.map { g ->
                ChapterHits(g.chapter + delta, g.hits.map { Hit(it.chapter + delta, it.offset, it.length, it.snippet) })
            },
            result.shown,
            result.truncated,
        )
    }
}
