package com.dsh.comic.novel

import java.io.File
import java.util.Locale

/**
 * 小说模式数据模型（N1 / v0.13.461）。
 *
 * 与漫画完全隔离：不进 `ComicCache` / `Comic.Kind` / `Dedup` / `CoverLoader`，
 * 自己的索引与目录落在 `files/novels/`，ID 加 `novel:` 命名空间防撞。
 */
enum class NovelFormat { TXT, EPUB, FB2, DOCX, MOBI, AZW3 }

/** 章节正文定位：懒加载引用（不持有正文文本）。 */
sealed class ChapterRef {
    /** TXT：文件内字节区间 */
    data class TextOffset(val start: Long, val end: Long) : ChapterRef()
    /** zip 系（EPUB / FB2.zip / DOCX）：entry 名 */
    data class ZipEntry(val entry: String) : ChapterRef()
    /** MOBI：record 区间 */
    data class RecordRange(val recordStart: Int, val recordEnd: Int) : ChapterRef()
    /** FB2 纯 XML / DOCX 段区间 / AZW3 section 区间 */
    data class InlineRange(val start: Int, val end: Int) : ChapterRef()
}

data class ChapterToc(
    val index: Int,
    val title: String,
    val charCount: Int,
    val ref: ChapterRef,
)

data class NovelMeta(
    val title: String,
    val author: String,
    val format: NovelFormat,
    val sizeBytes: Long,
    val chapterCount: Int,
    val totalChars: Int,
    val encoding: String? = null,
    /** R65 / D-08：EPUB / FB2 元数据解析出的系列名与卷序（空串/0 表示无系列）。 */
    val series: String = "",
    val seriesIndex: Double = 0.0,
)

data class NovelParseResult(
    val meta: NovelMeta,
    val chapters: List<ChapterToc>,
    val coverBytes: ByteArray? = null,
)

/** 书架条目（落 `files/novels/index.json`）。 */
data class Novel(
    val id: String,
    val title: String,
    val author: String,
    val format: NovelFormat,
    val localFile: String,
    val sizeBytes: Long,
    val chapterCount: Int,
    val totalChars: Int,
    val encoding: String? = null,
    val addedAt: Long = 0L,
    val originUri: String = "",
    val hasCover: Boolean = false,
    /** R65 / D-08：自动系列元数据（展示层归组用，不影响进度 / 书签）。 */
    val series: String = "",
    val seriesIndex: Double = 0.0,
)

/** 解析失败：消息直接作为失败清单里的原因（用户可读）。 */
class NovelParseException(message: String) : Exception(message)

/** 章节正文落盘口（非 TXT 格式解析时按章写入 cache/；TXT 只建偏移表、不调用）。 */
interface ChapterSink {
    fun write(index: Int, text: String)

    /**
     * 章节内嵌插图（R54 / D-01）：[ordinal] 为该章正文里第几个 `[图片]` 占位（0-based），
     * 解析器按占位出现顺序依次回调；不支持内嵌图的格式（TXT / MOBI）不调用。
     * 默认空实现，保持既有只写正文的调用方兼容。
     */
    fun image(index: Int, ordinal: Int, bytes: ByteArray) {}
}

/**
 * 统一解析接口：`probe`（扩展名 + 魔数）+ `parse`（元数据 + 目录引用）。
 *
 * 约定：正文一律懒加载 —— zip / XML 系由解析器按章写入 [ChapterSink]，
 * TXT 只产出字节偏移（读章时 seek）；任何格式都不得把整本常驻内存。
 */
interface NovelParser {
    val format: NovelFormat

    /** 只读扩展名 + 头部字节判断是否由本解析器处理 */
    fun probe(ext: String, head: ByteArray): Boolean

    /** 解析；失败抛 [NovelParseException]（文案直接给用户看） */
    fun parse(file: File, sink: ChapterSink): NovelParseResult
}

/** 文本口径与段落提取（纯函数，便于单测）。 */
object NovelText {

    const val IMAGE_PLACEHOLDER = "[图片]"

    /**
     * 正文里每个 `[图片]` 占位的起始下标（按出现顺序；列表下标即插图序号 ordinal）。
     * 阅读页据此把第 k 个占位替换为 [com.dsh.comic.novel.NovelImages] 里第 k 张插图。
     */
    fun placeholderOffsets(text: CharSequence): List<Int> {
        val out = ArrayList<Int>()
        var i = 0
        val n = text.length
        while (i <= n - IMAGE_PLACEHOLDER.length) {
            if (matchesAt(text, i)) {
                out.add(i)
                i += IMAGE_PLACEHOLDER.length
            } else {
                i++
            }
        }
        return out
    }

    private fun matchesAt(text: CharSequence, at: Int): Boolean {
        for (k in IMAGE_PLACEHOLDER.indices) {
            if (text[at + k] != IMAGE_PLACEHOLDER[k]) return false
        }
        return true
    }

    /**
     * 字数口径（全格式统一）：去掉空白（含换行）与 `[图片]` 占位符后，
     * 按 Unicode 码点计数 —— 中英文各算 1 字。
     */
    fun countChars(text: String): Int {
        if (text.isEmpty()) return 0
        var count = 0
        var i = 0
        val n = text.length
        while (i < n) {
            if (text.startsWith(IMAGE_PLACEHOLDER, i)) {
                i += IMAGE_PLACEHOLDER.length
                continue
            }
            val cp = text.codePointAt(i)
            if (!Character.isWhitespace(cp) && !Character.isSpaceChar(cp)) count++
            i += Character.charCount(cp)
        }
        return count
    }

    /**
     * 原始正文下标 → 字数口径（与 [countChars] 同规则：去空白、`[图片]` 不计）。
     *
     * 为什么要换算：阅读页保存/恢复的章内偏移是**原始文本下标**（TextView / StaticLayout 的
     * 字符下标，含换行与空白），而目录 [ChapterToc.charCount] 和进度百分比走 [countChars]（去空白）。
     * 两者混用会让进度在章节 80% 就顶到 100%、滚动时偏移被 clamp 掉、拖进度条落点偏前。
     */
    fun charsBefore(text: String, end: Int): Int = countRange(text, 0, end.coerceIn(0, text.length))

    /** 统计 `[start, end)` 内的字数（与 [charsBefore] 同一规则，`[图片]` 只有在区间内完整出现才不计）。 */
    private fun countRange(text: String, start: Int, end: Int): Int {
        var count = 0
        var i = start
        while (i < end) {
            if (i + IMAGE_PLACEHOLDER.length <= end && text.startsWith(IMAGE_PLACEHOLDER, i)) {
                i += IMAGE_PLACEHOLDER.length
                continue
            }
            val cp = text.codePointAt(i)
            if (!Character.isWhitespace(cp) && !Character.isSpaceChar(cp)) count++
            i += Character.charCount(cp)
        }
        return count
    }

    /**
     * 增量版 [charsBefore]（R21 / v0.13.486）：滚动时每帧只从上次位置继续数，避免每帧从头扫整章。
     * 换文本（引用比较）、偏移回退、上次落点位于 `[图片]` 或代理对中间时自动退回全量重算，
     * 任何调用序列的结果都与 [charsBefore] 完全一致（纯内存状态，不持有外部引用）。
     */
    class CharsCounter {
        private var text: String? = null
        private var offset = 0
        private var counted = 0

        fun charsBefore(raw: String, end: Int): Int {
            val limit = end.coerceIn(0, raw.length)
            if (text !== raw || limit < offset || unsafeBoundary(raw, offset)) {
                text = raw
                offset = limit
                counted = countRange(raw, 0, limit)
                return counted
            }
            if (limit > offset) {
                counted += countRange(raw, offset, limit)
                offset = limit
            }
            return counted
        }

        /** 上次停点落在 `[图片]` 或代理对中间时，从该点续扫会重复/漏算，必须全量重算。 */
        private fun unsafeBoundary(raw: String, pos: Int): Boolean {
            if (pos <= 0 || pos >= raw.length) return false
            if (Character.isLowSurrogate(raw[pos]) && Character.isHighSurrogate(raw[pos - 1])) return true
            val from = (pos - IMAGE_PLACEHOLDER.length + 1).coerceAtLeast(0)
            for (i in from until pos) {
                if (raw.startsWith(IMAGE_PLACEHOLDER, i) && i + IMAGE_PLACEHOLDER.length > pos) return true
            }
            return false
        }
    }

    /**
     * [charsBefore] 的逆运算：字数口径的章内偏移 → 原始文本下标（进度条跳转用）。
     * 返回最大的原始下标，使该下标之前恰好数出 targetChars 个字；超界返回 text.length。
     */
    fun rawOffsetForChars(text: String, targetChars: Int): Int {
        if (targetChars <= 0) return 0
        var count = 0
        var i = 0
        val n = text.length
        while (i < n) {
            val isImg = text.startsWith(IMAGE_PLACEHOLDER, i)
            val step = if (isImg) IMAGE_PLACEHOLDER.length else Character.charCount(text.codePointAt(i))
            val add = if (isImg) 0 else {
                val cp = text.codePointAt(i)
                if (!Character.isWhitespace(cp) && !Character.isSpaceChar(cp)) 1 else 0
            }
            if (count + add > targetChars) break
            count += add
            i += step
        }
        return i
    }

    /** 书架/详情展示字数：不足 1 万显示「N 字」，否则「X 万字」（保留一位小数，整数省略 .0）。 */
    fun formatWords(totalChars: Int): String {
        if (totalChars < 10000) return "$totalChars 字"
        val wan = totalChars / 10000.0
        val s = String.format(Locale.US, "%.1f", wan)
        val trimmed = if (s.endsWith(".0")) s.dropLast(2) else s
        return "$trimmed 万字"
    }

    /** 0..100 百分比（进度） */
    fun percentOf(done: Int, total: Int): Int {
        if (total <= 0) return 0
        return ((done.toLong() * 100) / total).toInt().coerceIn(0, 100)
    }

    /**
     * 规范化纯文本：统一换行、每行去首尾空白、压缩连续空行为一行、去掉末尾空行。
     * 各格式解析器提炼出的正文都走这里，保证字数口径一致。
     */
    fun normalizeText(raw: String): String {
        if (raw.isEmpty()) return ""
        val s = raw.replace("\r\n", "\n").replace('\r', '\n').replace('\u00A0', ' ')
        val out = ArrayList<String>()
        for (line in s.split('\n')) {
            val t = line.replace(Regex("[ \\t\\u3000]+"), " ").trim()
            if (t.isEmpty()) {
                if (out.isNotEmpty() && out.last().isNotEmpty()) out.add("")
            } else {
                out.add(t)
            }
        }
        while (out.isNotEmpty() && out.last().isEmpty()) out.removeAt(out.size - 1)
        return out.joinToString("\n")
    }

    /**
     * HTML/XHTML → 纯文本段落（EPUB 章节、KF8 正文）。
     * 块级元素之间换行；`<img>` 统一占位 `[图片]`；script/style/nav/head 不进正文。
     */
    fun htmlToText(html: String): String {
        val doc = runCatching { org.jsoup.Jsoup.parse(html) }.getOrNull() ?: return ""
        val body = doc.body() ?: doc
        val sb = StringBuilder()
        walkHtml(body, sb)
        return normalizeText(sb.toString())
    }

    private val BLOCK_TAGS = setOf(
        "p", "div", "section", "article", "blockquote", "li", "ul", "ol",
        "h1", "h2", "h3", "h4", "h5", "h6", "tr", "table", "pre", "hr", "figure", "figcaption",
    )

    private fun walkHtml(node: org.jsoup.nodes.Node, sb: StringBuilder) {
        if (node is org.jsoup.nodes.TextNode) {
            sb.append(node.wholeText)
            return
        }
        if (node !is org.jsoup.nodes.Element) return
        val tag = node.normalName()
        when (tag) {
            "script", "style", "nav", "head", "title" -> return
            // R54 / D-01：图片占位单独成行（滚动模式按行居中显示插图更整齐；字数口径不计占位与换行）
            "img" -> { sb.append('\n').append(IMAGE_PLACEHOLDER).append('\n'); return }
            "br" -> { sb.append('\n'); return }
        }
        val block = tag in BLOCK_TAGS
        if (block) sb.append('\n')
        for (c in node.childNodes()) walkHtml(c, sb)
        if (block) sb.append('\n')
    }
}

/**
 * 章节标题行判定（TXT / MOBI 纯文本共用）。
 * 只认行首关键词且整行长度 ≤ [MAX_TITLE_LEN]，防正文中出现「第三章」误判。
 */
internal object ChapterTitleRule {
    const val MAX_TITLE_LEN = 40
    private val PREFIX = Regex(
        "^(第[0-9零一二三四五六七八九十百千万两]+[章回节卷]|chapter\\s+\\d+|序章|楔子|引子|前言|后记|尾声|番外)",
        RegexOption.IGNORE_CASE,
    )

    fun isTitle(line: String): Boolean {
        val t = line.trim()
        if (t.isEmpty() || t.length > MAX_TITLE_LEN) return false
        return PREFIX.containsMatchIn(t)
    }
}

/** 章节切分辅助（FB2 / DOCX / MOBI 等把正文按标题切成章）。 */
internal object ChapterSplit {
    /**
     * 把「标题 + 正文段落」列表切成章节：
     * - 标题前有内容 → 并入首章「前言」；
     * - 每个标题开启新章；标题本身不进正文。
     */
    fun splitByTitles(paragraphs: List<String>, isTitle: (String) -> Boolean): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        var curTitle: String? = null
        val pre = StringBuilder()
        val body = StringBuilder()
        fun flush() {
            val title = curTitle ?: return
            out.add(title to NovelText.normalizeText(body.toString()))
            body.setLength(0)
        }
        for (p in paragraphs) {
            if (isTitle(p)) {
                if (curTitle != null) flush()
                curTitle = p.trim()
            } else if (curTitle == null) {
                if (pre.isNotEmpty()) pre.append('\n')
                pre.append(p)
            } else {
                if (body.isNotEmpty()) body.append('\n')
                body.append(p)
            }
        }
        flush()
        val headText = NovelText.normalizeText(pre.toString())
        if (headText.isNotEmpty()) {
            out.add(0, "前言" to headText)
        }
        return out
    }

    /** 无标题降级：按段落数切块（每块约 [chunkParagraphs] 段），标题「第 N 章」；低于阈值整本单章「正文」。 */
    fun chunkByParagraphs(paragraphs: List<String>, chunkParagraphs: Int = 300): List<Pair<String, String>> {
        val clean = paragraphs.map { it.trim() }.filter { it.isNotEmpty() }
        if (clean.isEmpty()) return emptyList()
        if (clean.size < chunkParagraphs) {
            return listOf("正文" to NovelText.normalizeText(clean.joinToString("\n")))
        }
        val out = ArrayList<Pair<String, String>>()
        var i = 0
        var idx = 1
        while (i < clean.size) {
            val end = minOf(i + chunkParagraphs, clean.size)
            out.add("第 $idx 章" to NovelText.normalizeText(clean.subList(i, end).joinToString("\n")))
            i = end
            idx++
        }
        return out
    }
}
