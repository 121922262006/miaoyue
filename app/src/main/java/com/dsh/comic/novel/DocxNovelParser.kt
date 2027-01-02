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
 * 元数据：R115 起读取 `docProps/core.xml` 的 `dc:title` / `dc:creator`（见 [DocxMeta]），缺失保持空串。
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

            // R54 / D-01：关系表 rId → zip 内媒体路径（内嵌插图）
            val rels = parseRels(z)

            // 段落：按文档顺序；排除文本框/兼容回退里的嵌套段落
            val paras = ArrayList<Para>()
            for (p in NovelXml.allByLocal(doc, "p")) {
                if (insideTextBox(p)) continue
                val imgs = ArrayList<String>()
                val text = NovelText.normalizeText(paragraphText(p, imgs))
                if (text.isEmpty()) continue
                paras.add(Para(text, headingLevel(p) != null, imgs))
            }
            if (paras.isEmpty()) throw NovelParseException(FAIL_EMPTY)

            val drafts: List<ChapterDraft> = if (paras.any { it.heading }) {
                splitByHeading(paras)
            } else {
                chunkByParagraphs(paras, CHUNK_PARAGRAPHS)
            }
            if (drafts.isEmpty() || drafts.all { it.text.isBlank() }) throw NovelParseException(FAIL_EMPTY)

            val chapters = ArrayList<ChapterToc>()
            var cursor = 0
            val mediaCache = HashMap<String, ByteArray?>()
            for (d in drafts) {
                val chars = NovelText.countChars(d.text)
                val idx = chapters.size
                sink.write(idx, d.text)
                // 插图序号 = 正文 `[图片]` 占位出现顺序；rId 缺失 / 媒体缺失只跳过该张，序号不错位
                val max = minOf(d.ids.size, NovelImages.MAX_IMAGES_PER_CHAPTER)
                for (ord in 0 until max) {
                    val rid = d.ids[ord]
                    if (rid.isEmpty()) continue
                    val path = rels[rid] ?: continue
                    val entry = z.find(path) ?: continue
                    val bytes = if (mediaCache.containsKey(path)) mediaCache[path]
                    else runCatching { z.read(entry) }.getOrNull().also { mediaCache[path] = it }
                    if (bytes != null && NovelImages.isSupported(bytes)) sink.image(idx, ord, bytes)
                }
                chapters.add(ChapterToc(idx, d.title, chars, ChapterRef.InlineRange(cursor, cursor + chars)))
                cursor += chars
            }

            val cover = findCover(z)
            // R115：文档属性（docProps/core.xml）里的书名 / 作者，缺失或损坏时保持空串（导入器再退回文件名）
            val coreMeta = DocxMeta.parse(z.read(DocxMeta.CORE_PATH))
            val total = chapters.sumOf { it.charCount }
            return NovelParseResult(
                meta = NovelMeta(
                    title = coreMeta.title,
                    author = coreMeta.author,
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

    /** 段落草稿：正文 + 是否标题 + 内嵌插图 rId（按 `[图片]` 占位顺序）。 */
    private class Para(val text: String, val heading: Boolean, val ids: List<String>)

    /** 章节草稿：标题 + 正文 + 内嵌插图 rId（按 `[图片]` 占位顺序）。 */
    private class ChapterDraft(val title: String, val text: String, val ids: List<String>)

    /**
     * DOCX 关系表：`word/_rels/document.xml.rels` 里 image 类型关系的 `Id → zip 媒体路径`。
     * 目标路径相对 `word/`（常见写法 `media/image1.png`）；非 image 关系（样式 / 超链接等）忽略。
     */
    private fun parseRels(z: NovelZip): Map<String, String> {
        val bytes = z.read("word/_rels/document.xml.rels") ?: return emptyMap()
        val relDoc = runCatching { NovelXml.parse(NovelXml.decode(bytes)) }.getOrNull() ?: return emptyMap()
        val out = HashMap<String, String>()
        for (rel in NovelXml.allByLocal(relDoc, "relationship")) {
            val id = NovelXml.attr(rel, "id") ?: continue
            val target = NovelXml.attr(rel, "target") ?: continue
            val type = NovelXml.attr(rel, "type").orEmpty()
            if (type.isNotEmpty() && !type.endsWith("/image", ignoreCase = true)) continue
            // 外链图（TargetMode="External" 的 http 目标）不进正文插图
            if (target.startsWith("http://", ignoreCase = true) || target.startsWith("https://", ignoreCase = true)) continue
            val path = NovelXml.resolvePath("word", target)
            if (path.isNotEmpty()) out[id] = path
        }
        return out
    }

    /** 元素内第一个图片关系 id（`r:embed` / `r:id` / `r:link`，值形如 `rId12`） */
    private fun firstRelId(el: Element): String {
        for (e in el.allElements) {
            for (a in e.attributes()) {
                val local = a.key.substringAfterLast(':').lowercase()
                val v = a.value.trim()
                if ((local == "embed" || local == "id" || local == "link") && v.startsWith("rId")) return v
            }
        }
        return ""
    }

    private fun splitByHeading(paras: List<Para>): List<ChapterDraft> {
        val out = ArrayList<ChapterDraft>()
        val pre = StringBuilder()
        val preImgs = ArrayList<String>()
        var title: String? = null
        val body = StringBuilder()
        val bodyImgs = ArrayList<String>()
        fun flush() {
            val t = title ?: return
            val text = NovelText.normalizeText(body.toString())
            val imgs = bodyImgs.toList()
            body.setLength(0)
            bodyImgs.clear()
            // 相邻标题（标题下没有正文）不产出空章节
            if (text.isNotEmpty()) out.add(ChapterDraft(t, text, imgs))
        }
        for (p in paras) {
            if (p.heading) {
                if (title != null) flush()
                title = p.text.lineSequence().first().trim().take(60)
            } else if (title == null) {
                if (pre.isNotEmpty()) pre.append('\n')
                pre.append(p.text)
                preImgs.addAll(p.ids)
            } else {
                if (body.isNotEmpty()) body.append('\n')
                body.append(p.text)
                bodyImgs.addAll(p.ids)
            }
        }
        flush()
        val preText = NovelText.normalizeText(pre.toString())
        if (preText.isNotEmpty()) out.add(0, ChapterDraft("前言", preText, preImgs))
        return out
    }

    /** 无标题降级：按段落数切块（每块约 [chunkParagraphs] 段），标题「第 N 章」；低于阈值整本单章「正文」。 */
    private fun chunkByParagraphs(paras: List<Para>, chunkParagraphs: Int): List<ChapterDraft> {
        val clean = paras.filter { it.text.isNotBlank() }
        if (clean.isEmpty()) return emptyList()
        if (clean.size < chunkParagraphs) {
            return listOf(
                ChapterDraft(
                    "正文",
                    NovelText.normalizeText(clean.joinToString("\n") { it.text }),
                    clean.flatMap { it.ids },
                )
            )
        }
        val out = ArrayList<ChapterDraft>()
        var i = 0
        var idx = 1
        while (i < clean.size) {
            val end = minOf(i + chunkParagraphs, clean.size)
            val part = clean.subList(i, end)
            out.add(
                ChapterDraft(
                    "第 $idx 章",
                    NovelText.normalizeText(part.joinToString("\n") { it.text }),
                    part.flatMap { it.ids },
                )
            )
            i = end
            idx++
        }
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

    private fun paragraphText(p: Element, imgs: MutableList<String>): String {
        val sb = StringBuilder()
        appendInline(p, sb, imgs)
        return sb.toString()
    }

    private fun appendInline(el: Element, sb: StringBuilder, imgs: MutableList<String>) {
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
                "drawing", "pict", "object" -> {
                    sb.append("[图片]")
                    imgs.add(firstRelId(c))
                }
                "del", "instrtext", "deltext", "ppr", "rpr", "fldchar", "sectpr", "lastrenderedpagebreak" -> {}
                "p" -> {} // 嵌套段落由外层段落独立收录
                else -> appendInline(c, sb, imgs)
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
