package com.dsh.comic.novel

/**
 * 小说朗读纯逻辑（R58 / D-05）：把章正文切成可朗读的片段（段落 → 句子），
 * 剔除 `[图片]` 占位与多余空白，片段带原文 `[start, end)` 下标（与阅读进度 / 光标同一口径）。
 *
 * - 段落：按 `\n` 切；空段、只含占位/空白的段跳过（不产生片段，但段号仍按原段落顺序递增）；
 * - 句子：按句末标点 `。！？!?；;…`（英文 `.` 仅在后接空白或段末时算）切，紧跟的引号 / 括号并入本句；
 * - 超长句（> [MAX_SEGMENT_CHARS]）优先在逗号 / 顿号 / 分号 / 空格处再切，仍超长则硬切；
 * - 纯函数无 Android 依赖，JVM 可直接单测。
 */
object NovelTts {

    /** 语速（百分比）：50–200，默认 100（1.0x） */
    const val SPEED_MIN = 50
    const val SPEED_MAX = 200
    const val SPEED_DEFAULT = 100

    /** 睡眠定时档位：0 关闭 / 15 / 30 / 60 分钟 / -1 本章结束 */
    const val SLEEP_OFF = 0
    const val SLEEP_15 = 15
    const val SLEEP_30 = 30
    const val SLEEP_60 = 60
    const val SLEEP_CHAPTER_END = -1

    /** 单片段最大字符数（超过则按标点再切，兜底硬切） */
    const val MAX_SEGMENT_CHARS = 160

    /** 一个可朗读片段：所属段落序号 + 章内原文区间 `[start, end)` + 朗读文本。 */
    data class Segment(val para: Int, val start: Int, val end: Int, val text: String)

    /** 语速归一：<=0 取默认；其余钳到 `[SPEED_MIN, SPEED_MAX]`。 */
    fun normalizeSpeed(v: Int): Int = if (v <= 0) SPEED_DEFAULT else v.coerceIn(SPEED_MIN, SPEED_MAX)

    /** 睡眠档位归一：非法值一律按「关闭」处理。 */
    fun normalizeSleep(v: Int): Int =
        when (v) {
            SLEEP_15, SLEEP_30, SLEEP_60, SLEEP_CHAPTER_END -> v
            else -> SLEEP_OFF
        }

    /** 把语速百分比格式化成显示串（如 100 → "1.0x"、75 → "0.75x"）。 */
    fun speedLabel(percent: Int): String {
        val p = normalizeSpeed(percent)
        val s = if (p % 100 == 0) "${p / 100}.0" else if (p % 10 == 0) "${p / 100}.${(p % 100) / 10}" else "${p / 100}.${p % 100}"
        return "${s}x"
    }

    /**
     * 切分整章为可朗读片段。返回按原文顺序排列的 [Segment] 列表；无内容返回空表。
     */
    fun segments(chapterText: String): List<Segment> {
        if (chapterText.isEmpty()) return emptyList()
        val out = ArrayList<Segment>()
        var para = 0
        var i = 0
        val n = chapterText.length
        while (i < n) {
            var j = chapterText.indexOf('\n', i)
            if (j < 0) j = n
            addParagraph(out, para, chapterText, i, j)
            para++
            i = j + 1
        }
        return out
    }

    /**
     * 按「章内原文偏移」找应从哪一段开始读：取第一个 `end > offset` 的片段（即覆盖 offset 或在其后的第一段）；
     * 没有则取最后一段；空表返回 -1。
     */
    fun indexAtOffset(segments: List<Segment>, offset: Int): Int {
        if (segments.isEmpty()) return -1
        for (i in segments.indices) {
            if (segments[i].end > offset) return i
        }
        return segments.lastIndex
    }

    /** 朗读文本清洗：剔除 `[图片]` 占位，连续空白（含全角空格 / NBSP）压单空格，去首尾空白。 */
    fun cleanSpeech(raw: String): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        var lastSpace = true
        val n = raw.length
        while (i < n) {
            if (raw.startsWith(NovelText.IMAGE_PLACEHOLDER, i)) {
                i += NovelText.IMAGE_PLACEHOLDER.length
                continue
            }
            val c = raw[i]
            if (isSpace(c)) {
                if (!lastSpace) {
                    sb.append(' ')
                    lastSpace = true
                }
            } else {
                sb.append(c)
                lastSpace = false
            }
            i++
        }
        var end = sb.length
        while (end > 0 && sb[end - 1] == ' ') end--
        return sb.substring(0, end)
    }

    private fun isSpace(c: Char): Boolean =
        c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u3000' || c == '\u00A0' || c.isWhitespace()

    private fun isTerminator(c: Char): Boolean =
        c == '。' || c == '！' || c == '？' || c == '!' || c == '?' || c == '；' || c == ';' || c == '…' || c == '～' || c == '~'

    private fun isClosing(c: Char): Boolean =
        c == '”' || c == '’' || c == '」' || c == '』' || c == '）' || c == ')' || c == ']' || c == '】' || c == '》' || c == '"' || c == '\''

    /** 清洗后的段落（字符 → 原文下标映射）。 */
    private class Cleaned(val s: String, val map: IntArray)

    private fun cleanWithMap(text: String, from: Int, to: Int): Cleaned {
        val sb = StringBuilder(to - from)
        val map = ArrayList<Int>(to - from)
        var i = from
        var lastSpace = true
        while (i < to) {
            if (i + NovelText.IMAGE_PLACEHOLDER.length <= to && text.startsWith(NovelText.IMAGE_PLACEHOLDER, i)) {
                i += NovelText.IMAGE_PLACEHOLDER.length
                continue
            }
            val c = text[i]
            if (isSpace(c)) {
                if (!lastSpace) {
                    sb.append(' ')
                    map.add(i)
                    lastSpace = true
                }
            } else {
                sb.append(c)
                map.add(i)
                lastSpace = false
            }
            i++
        }
        var end = sb.length
        while (end > 0 && sb[end - 1] == ' ') end--
        return Cleaned(sb.substring(0, end), map.subList(0, end).toIntArray())
    }

    /** 在清洗后的文本里按句末标点切句，返回 `[start, end)` 半开区间（保留标点与随后的引号 / 括号）。 */
    fun splitSentences(s: String): List<Pair<Int, Int>> {
        if (s.isEmpty()) return emptyList()
        val out = ArrayList<Pair<Int, Int>>()
        val n = s.length
        var start = 0
        var i = 0
        while (i < n) {
            val c = s[i]
            var term = isTerminator(c)
            if (c == '.' && (i + 1 >= n || isSpace(s[i + 1]) || isClosing(s[i + 1]))) term = true
            if (!term) {
                i++
                continue
            }
            // 连续标点（如「……」「!?」）与随后的引号 / 括号并入本句
            var j = i + 1
            while (j < n && (isTerminator(s[j]) || s[j] == '.')) j++
            while (j < n && isClosing(s[j])) j++
            out.add(start to j)
            start = j
            i = j
        }
        if (start < n) out.add(start to n)
        return out
    }

    private fun addParagraph(out: MutableList<Segment>, para: Int, text: String, from: Int, to: Int) {
        if (from >= to) return
        val c = cleanWithMap(text, from, to)
        if (c.s.isEmpty()) return
        for ((a0, b0) in splitSentences(c.s)) {
            var a = a0
            var b = b0
            while (a < b && c.s[a] == ' ') a++
            while (b > a && c.s[b - 1] == ' ') b--
            if (a >= b) continue
            if (b - a <= MAX_SEGMENT_CHARS) {
                addSegment(out, para, c, a, b)
            } else {
                addChunked(out, para, c, a, b)
            }
        }
    }

    private fun addSegment(out: MutableList<Segment>, para: Int, c: Cleaned, a: Int, b: Int) {
        if (a >= b) return
        val s = c.map[a]
        val e = c.map[b - 1] + 1
        out.add(Segment(para, s, e, c.s.substring(a, b)))
    }

    /** 超长句再切：优先在 `，,、：:` 或空格处断，找不到合适断点则硬切 [MAX_SEGMENT_CHARS]。 */
    private fun addChunked(out: MutableList<Segment>, para: Int, c: Cleaned, from: Int, to: Int) {
        var a = from
        while (a < to) {
            var b = minOf(a + MAX_SEGMENT_CHARS, to)
            if (b < to) {
                var cut = -1
                for (k in b - 1 downTo a + MAX_SEGMENT_CHARS / 3) {
                    val ch = c.s[k]
                    if (ch == '，' || ch == ',' || ch == '、' || ch == '：' || ch == ':' || ch == ' ') {
                        cut = k + 1
                        break
                    }
                }
                if (cut > a) b = cut
            }
            var aa = a
            while (aa < b && c.s[aa] == ' ') aa++
            var bb = b
            while (bb > aa && c.s[bb - 1] == ' ') bb--
            addSegment(out, para, c, aa, bb)
            a = b
        }
    }
}
