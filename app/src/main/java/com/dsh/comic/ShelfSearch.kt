package com.dsh.comic

/**
 * 书架搜索的查询解析。
 *
 * 原实现把查询按空格切开、要求**全部命中**——这有两个绕不过去的毛病：
 * 1. 没法搜「带空格的精确短语」：`"字 幕"` 会被拆成两个词，变成"都出现就行"，顺序无所谓；
 * 2. 没法排除噪音：想找「无修」永远混进一堆「无修·连载中」「无修 番外」。
 *
 * 语法刻意只加两条（再加没人记得住）：
 * - `"字 幕"` 引号 = 精确短语，必须整段连续出现（归一化空白后）；
 * - `-词` / `-"短 语"` = 排除，含有的书直接不算命中。
 *
 * 归一化（大小写、全角空格、连续空白折叠）在这里统一做：haystack 和查询词
 * 都过 [norm]，不然「字　幕」（全角空格）永远匹配不上「字 幕」。
 *
 * 纯 Kotlin/JVM：不碰 Android SDK，可直接单测。
 */
object ShelfSearch {

    /** 解析结果：必须命中的短语 + 必须不含的短语（都已归一化）。 */
    data class Spec(val include: List<String>, val exclude: List<String>) {
        val isEmpty: Boolean get() = include.isEmpty() && exclude.isEmpty()
    }

    private val SEPARATORS = charArrayOf(' ', '\u3000', '\t')

    /**
     * 归一化：小写 + 空白折叠 + 去首尾。查询词与 haystack 必须用同一套。
     *
     * ★ 空白类要**显式带上** 　(U+3000) 与 nbsp：Java 的 `\s` 只有 ASCII 空白，
     * 不写这一条时「字　幕」（全角空格）永远匹配不上「字 幕」——中文输入法下很常见。
     */
    fun norm(s: String): String = HanziFold.fold(s).lowercase().replace(Regex("[\\s\\u3000\\u00A0]+"), " ").trim()

    /**
     * 解析查询串。
     *
     * 宽容到底：引号未闭合就把剩余整段当短语（用户在输入中途也会重新过滤，
     * 这里报错只会让屏幕闪一下错误提示）。单独的 `-` 当普通字符丢弃。
     */
    fun parse(raw: String?): Spec {
        val src = raw?.trim().orEmpty()
        if (src.isEmpty()) return Spec(emptyList(), emptyList())
        val include = ArrayList<String>()
        val exclude = ArrayList<String>()
        var i = 0
        while (i < src.length) {
            if (src[i] in SEPARATORS) { i++; continue }
            var neg = false
            if (src[i] == '-' && i + 1 < src.length && src[i + 1] !in SEPARATORS) {
                neg = true
                i++
            }
            val phrase: String
            if (i < src.length && src[i] == '"') {
                val end = src.indexOf('"', i + 1)
                phrase = if (end < 0) src.substring(i + 1) else src.substring(i + 1, end)
                i = if (end < 0) src.length else end + 1
            } else {
                var j = i
                while (j < src.length && src[j] !in SEPARATORS) j++
                phrase = src.substring(i, j)
                i = j
            }
            val term = norm(phrase)
            if (term.isEmpty() || term == "-") continue
            val bucket = if (neg) exclude else include
            if (term !in bucket) bucket.add(term)
        }
        return Spec(include, exclude)
    }

    fun match(hay: String, spec: Spec): Boolean {
        if (spec.isEmpty) return true
        val h = norm(hay)
        if (spec.exclude.any { h.contains(it) }) return false
        return spec.include.all { h.contains(it) }
    }

    /** 便捷重载：直接拿原始查询串匹配。 */
    fun match(hay: String, raw: String?): Boolean = match(hay, parse(raw))

    /**
     * 书架条目搜索可匹配字段拼出的 haystack（归一化由 [match] 统一做）。
     *
     * 字段口径：书名 / 显示标题 / 作者 / 合集 / 标签 / URI 末段（本地文件名兜底）。
     * 书架绑定的字段在调用侧取，这里不读 Context，保持纯 JVM 可测。
     *
     * [entryAuthor] 兜底：`ShelfMeta.author` 为空时，退回索引条目 `Entry.author`
     * （本地 CBZ 的 ComicInfo Writer/Penciller 落在索引，未必回填 ShelfMeta）。
     */
    internal fun shelfHaystack(
        title: String,
        displayTitle: String,
        author: String,
        collection: String,
        tags: List<String>,
        uriSegment: String,
        entryAuthor: String = "",
    ): String = buildString {
        append(title).append(' ')
        append(displayTitle).append(' ')
        append(author.ifEmpty { entryAuthor }).append(' ')
        append(collection).append(' ')
        append(tags.joinToString(" "))
        append(uriSegment).append(' ')
    }

    /** 便捷匹配：拿条目字段直接走 [match]。 */
    internal fun shelfMatch(
        title: String,
        displayTitle: String,
        author: String,
        collection: String,
        tags: List<String>,
        uriSegment: String,
        spec: Spec,
        entryAuthor: String = "",
    ): Boolean = match(
        shelfHaystack(title, displayTitle, author, collection, tags, uriSegment, entryAuthor),
        spec,
    )

    /** 查询里是否用了高级语法（UI 用来决定要不要给个"已启用精确/排除"的提示）。 */
    fun hasSyntax(raw: String?): Boolean {
        val s = raw ?: return false
        return s.contains('"') || Regex("""(^|\s)-\S""").containsMatchIn(s)
    }

    /** 查询在 UI 上的短标识（chips / 管理列表里显示用）；空查询返回空串。 */
    fun label(raw: String?): String = raw?.trim().orEmpty()
}
