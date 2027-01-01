package com.dsh.comic.novel

/**
 * 章节标题行判定（TXT / MOBI 纯文本共用，R102 / v0.14.65 扩充分章容错）。
 *
 * 参考 roxycon-dev/Ciallo-Reader（MIT）TXT 导入的分章标题识别范围（只借规则口径、不复制代码）：
 * 全角数字、汉字与序号之间的空白、繁体/异体字序号、卷首与「终章/外传」等常见标记、
 * `Chapter` / `Part` / `Vol.` 等英文序号写法。
 *
 * 只认行首且整行长度 ≤ [MAX_TITLE_LEN]，防正文里提到「第三章」被误判成标题。
 */
internal object ChapterTitleRule {
    const val MAX_TITLE_LEN = 40

    private const val NUM = "[0-9零〇一二三四五六七八九十百千万萬两兩壹贰叁肆伍陆柒捌玖拾佰仟廿卅]+"
    private const val EN_NUM = "(?:\\d+|[ivxlcdm]+)"

    private val PREFIX = Regex(
        "^(?:" +
            "第\\s*$NUM\\s*[章回节節卷篇部集话話]|" +
            "卷\\s*$NUM|" +
            "(?:chapter|part|book|volume|ch\\.|vol\\.)\\s*$EN_NUM\\b|" +
            "序章|序言|楔子|引子|前言|后记|後記|尾声|尾聲|终章|終章|番外|外传|外傳" +
            ")",
        RegexOption.IGNORE_CASE,
    )

    fun isTitle(line: String): Boolean {
        val t = normalize(line).trim()
        if (t.isEmpty() || t.length > MAX_TITLE_LEN) return false
        return PREFIX.containsMatchIn(t)
    }

    /**
     * 匹配前归一化：去行首 BOM、全角数字/英文字母转半角、全角空格与不换行空格转普通空格。
     * 只用于判定，不改调用方展示的目录标题原文。
     */
    fun normalize(line: String): String {
        val src = line.removePrefix("\uFEFF")
        val sb = StringBuilder(src.length)
        for (ch in src) {
            val c = when {
                ch in '０'..'９' -> '0' + (ch - '０')
                ch in 'Ａ'..'Ｚ' -> 'A' + (ch - 'Ａ')
                ch in 'ａ'..'ｚ' -> 'a' + (ch - 'ａ')
                ch == '\u3000' || ch == '\u00A0' -> ' '
                else -> ch
            }
            sb.append(c)
        }
        return sb.toString()
    }
}
