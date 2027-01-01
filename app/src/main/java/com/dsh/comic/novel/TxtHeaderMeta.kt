package com.dsh.comic.novel

/**
 * TXT 前言区「书名 / 作者」显式标注行提取（R102 / v0.14.65）。
 *
 * 很多 TXT 电子书在正文前会写 `书名：xxx` / `作者：xxx`；TXT 解析器不产出元数据时，
 * 导入后只能拿文件名当书名、作者为空。这里只认**带显式标签与冒号**的行（半角/全角冒号），
 * 且调用方只喂前言区有限行（[MAX_SCAN_LINES]），避免正文里的「作者：」误判。
 */
object TxtHeaderMeta {
    data class Meta(val title: String = "", val author: String = "")

    /** 前言区最多扫描的行数（含空行）；超过即停，避免无标题大书扫整本。 */
    const val MAX_SCAN_LINES = 40

    private const val MAX_TITLE_LEN = 80
    private const val MAX_AUTHOR_LEN = 60

    private val TITLE = Regex(
        "^(?:书\\s*名|书籍名|书籍名称|小说名|小说名称|作品名称|title)\\s*[:：]\\s*(.+)$",
        RegexOption.IGNORE_CASE,
    )
    private val AUTHOR = Regex(
        "^(?:作\\s*者|著\\s*者|author)\\s*[:：]\\s*(.+)$",
        RegexOption.IGNORE_CASE,
    )

    fun parse(lines: List<String>): Meta {
        var title = ""
        var author = ""
        var scanned = 0
        for (raw in lines) {
            if (scanned >= MAX_SCAN_LINES) break
            scanned++
            val line = raw.trim().removePrefix("\uFEFF").trim()
            if (line.isEmpty()) continue
            if (title.isEmpty()) {
                TITLE.find(line)?.groupValues?.getOrNull(1)?.let { v ->
                    clean(v, MAX_TITLE_LEN)?.trim('《', '》', '「', '」', '“', '”', ' ', '\t')?.let { title = it }
                }
            }
            if (author.isEmpty()) {
                AUTHOR.find(line)?.groupValues?.getOrNull(1)?.let { v ->
                    clean(v, MAX_AUTHOR_LEN)?.removeSuffix(" 著")?.trim()?.let { author = it }
                }
            }
            if (title.isNotEmpty() && author.isNotEmpty()) break
        }
        return Meta(title = title, author = author)
    }

    private fun clean(value: String, maxLen: Int): String? {
        val t = value.trim()
        if (t.isEmpty() || t.length > maxLen) return null
        if (t.indexOf('\u0000') >= 0) return null
        return t
    }
}
