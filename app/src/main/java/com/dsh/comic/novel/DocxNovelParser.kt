package com.dsh.comic.novel

import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import java.io.File

/**
 * DOCX 解析器（zip 内 `word/document.xml`）。
 *
 * 段落 `<w:p>` → 文本（`<w:t>` 拼接、`<w:tab/>`、`<w:br/>`、`<w:drawing>/<w:pict>/<w:object>` → `[图片]`，
 * 修订删除 `<w:del>` 不进正文）。标题识别：段落样式（Heading1/2…、标题 1、值 "1"）→ 大纲级别 `<w:outlineLvl>`。
 * 无标题时按段落数降级切块（每 300 段一章，低于阈值整本单章「正文」）。
 */
object DocxNovelParser : NovelParser {

    override val format: NovelFormat = NovelFormat.DOCX

    private const val FAIL_NO_DOC = "不是有效的 DOCX（缺少正文文档）"
    private const val FAIL_BROKEN = "DOCX 文件已损坏"
    private const val FAIL_EMPTY = "没有找到章节内容"
    private const val CHUNK_PARAGRAPHS = 300

    override fun probe(ext: String, head: ByteArray): Boolean {
        if (ext != "docx") return false
        return head.size >= 4 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() &&
            head[2] == 3.toByte() && head[3] == 4.toByte()
    }

    override fun parse(file: File, sink: ChapterSink): NovelParseResult {
        val zip = try {
            NovelZip.open(file)
        } catch (e: Exception) {
            throw NovelParseException(FAIL_BROKEN)
        }
        zip.use { z ->
            val xmlBytes = z.read("word/document.xml") ?: throw NovelParseException(FAIL_NO_DOC)
            val doc = try {
                NovelXml.parse(NovelXml.decode(xmlBytes))
            } catch (e: Exception) {
                throw NovelParseException(FAIL_BROKEN)
            }

            // 段落：按文档顺序；排除文本框/兼容回退里的嵌套段落
            val paras = ArrayList<Pair<String, Boolean>>() // text to heading
            for (p in NovelXml.allByLocal(doc, "p")) {
                if (insideTextBox(p)) continue
                val text = NovelText.normalizeText(paragraphText(p))
                if (text.isEmpty()) continue
                paras.add(text to (headingLevel(p) != null))
            }
            if (paras.isEmpty()) throw NovelParseException(FAIL_EMPTY)

            val pairs: List<Pair<String, String>> = if (paras.any { it.second }) {
                splitByHeading(paras)
            } else {
                ChapterSplit.chunkByParagraphs(paras.map { it.first }, CHUNK_PARAGRAPHS)
            }
            if (pairs.isEmpty() || pairs.all { it.second.isBlank() }) throw NovelParseException(FAIL_EMPTY)

            val chapters = ArrayList<ChapterToc>()
            var cursor = 0
            for ((t, text) in pairs) {
                val chars = NovelText.countChars(text)
                sink.write(chapters.size, text)
                chapters.add(ChapterToc(chapters.size, t, chars, ChapterRef.InlineRange(cursor, cursor + chars)))
                cursor += chars
            }

            val cover = findCover(z)
            val total = chapters.sumOf { it.charCount }
            return NovelParseResult(
                meta = NovelMeta(
                    title = "",
                    author = "",
                    format = NovelFormat.DOCX,
                    sizeBytes = file.length(),
                    chapterCount = chapters.size,
                    totalChars = total,
                    encoding = null,
                ),
                chapters = chapters,
                coverBytes = cover,
            )
        }
    }

    private fun splitByHeading(paras: List<Pair<String, Boolean>>): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        val pre = StringBuilder()
        var title: String? = null
        val body = StringBuilder()
        fun flush() {
            val t = title ?: return
            val text = NovelText.normalizeText(body.toString())
            body.setLength(0)
            // 相邻标题（标题下没有正文）不产出空章节
            if (text.isNotEmpty()) out.add(t to text)
        }
        for ((text, isHeading) in paras) {
            if (isHeading) {
                if (title != null) flush()
                title = text.lineSequence().first().trim().take(60)
            } else if (title == null) {
                if (pre.isNotEmpty()) pre.append('\n')
                pre.append(text)
            } else {
                if (body.isNotEmpty()) body.append('\n')
                body.append(text)
            }
        }
        flush()
        val preText = NovelText.normalizeText(pre.toString())
        if (preText.isNotEmpty()) out.add(0, "前言" to preText)
        return out
    }

    private fun insideTextBox(p: Element): Boolean {
        var parent = p.parent()
        while (parent != null && parent !== p) {
            val n = NovelXml.local(parent)
            if (n == "drawing" || n == "pict" || n == "object" || n == "txbxcontent" || n == "fallback") return true
            parent = parent.parent()
        }
        return false
    }

    /** 标题级别：段落样式 / 大纲级别；非标题返回 null。 */
    internal fun headingLevel(p: Element): Int? {
        val pPr = p.children().firstOrNull { NovelXml.local(it) == "ppr" }
        val style = pPr?.children()?.firstOrNull { NovelXml.local(it) == "pstyle" }?.let { NovelXml.attr(it, "val") }
        if (style != null) {
            val s = style.trim().lowercase().replace(" ", "")
            when {
                s == "title" || s == "标题" -> return 0
                s.startsWith("heading") -> s.removePrefix("heading").toIntOrNull()?.takeIf { it in 1..9 }?.let { return it }
                s.startsWith("标题") -> s.removePrefix("标题").toIntOrNull()?.takeIf { it in 1..9 }?.let { return it }
                s.length == 1 && s[0] in '1'..'9' -> return s[0] - '0'
            }
        }
        val lvl = pPr?.children()?.firstOrNull { NovelXml.local(it) == "outlinelvl" }
            ?.let { NovelXml.attr(it, "val") }?.trim()?.toIntOrNull()
        if (lvl != null && lvl in 0..8) return lvl + 1
        return null
    }

    private fun paragraphText(p: Element): String {
        val sb = StringBuilder()
        appendInline(p, sb)
        return sb.toString()
    }

    private fun appendInline(el: Element, sb: StringBuilder) {
        for (c in el.childNodes()) {
            if (c is TextNode) {
                sb.append(c.wholeText)
                continue
            }
            if (c !is Element) continue
            when (NovelXml.local(c)) {
                "t" -> sb.append(c.text())
                "tab" -> sb.append('\t')
                "br", "cr" -> sb.append('\n')
                "drawing", "pict", "object" -> sb.append("[图片]")
                "del", "instrtext", "deltext", "ppr", "rpr", "fldchar", "sectpr", "lastrenderedpagebreak" -> {}
                "p" -> {} // 嵌套段落由外层段落独立收录
                else -> appendInline(c, sb)
            }
        }
    }

    private fun findCover(z: NovelZip): ByteArray? {
        val e = z.entries.firstOrNull {
            val n = it.name.lowercase()
            n.startsWith("word/media/") && (n.endsWith(".png") || n.endsWith(".jpg") || n.endsWith(".jpeg") ||
                n.endsWith(".gif") || n.endsWith(".webp") || n.endsWith(".bmp"))
        } ?: return null
        val b = runCatching { z.read(e) }.getOrNull() ?: return null
        if (b.size < 8) return null
        val png = b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte()
        val jpg = b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte()
        val gif = b[0] == 'G'.code.toByte() && b[1] == 'I'.code.toByte() && b[2] == 'F'.code.toByte()
        return if (png || jpg || gif) b else null
    }
}
