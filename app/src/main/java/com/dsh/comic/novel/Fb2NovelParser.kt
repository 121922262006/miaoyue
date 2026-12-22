package com.dsh.comic.novel

import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import java.io.File
import java.io.ByteArrayOutputStream

/**
 * FB2 解析器（`.fb2` 纯 XML，或 zip 包裹的 `.fb2.zip`）。
 *
 * 元数据取 `<description><title-info>`（book-title / author 三片段拼接）；
 * 正文按 `<body>` 下每个 `<section>`（含嵌套）一章：`<subtitle>` / `<title>` 作章名，
 * `<p>`/`<v>` 成段，`<image>` → `[图片]` 占位，`<binary>` 内嵌图数据跳过。
 * 封面取 `<coverpage>` 引用的 `<binary>`（或首张图片 binary）。
 */
object Fb2NovelParser : NovelParser {

    override val format: NovelFormat = NovelFormat.FB2

    private const val FAIL_NOT_FB2 = "文件不是有效的 FB2 电子书"
    private const val FAIL_NO_BODY = "FB2 压缩包内缺少正文文件"
    private const val FAIL_BROKEN = "文件已损坏或格式不受支持"
    private const val FAIL_EMPTY = "没有找到章节内容"

    override fun probe(ext: String, head: ByteArray): Boolean {
        return when (ext) {
            "fb2" -> !isZip(head) && !isOle(head) && looksLikeXml(head)
            "fb2.zip" -> isZip(head)
            else -> false
        }
    }

    override fun parse(file: File, sink: ChapterSink): NovelParseResult {
        val head = ByteArray(minOf(file.length(), 16L).toInt())
        file.inputStream().use { it.read(head) }
        val fromZip = isZip(head)
        var entryName: String? = null
        val bytes: ByteArray = if (fromZip) {
            val z = try {
                NovelZip.open(file)
            } catch (e: Exception) {
                throw NovelParseException(FAIL_BROKEN)
            }
            z.use { zip ->
                val entry = zip.entries.firstOrNull { it.name.lowercase().endsWith(".fb2") }
                    ?: zip.entries.firstOrNull { it.name.lowercase().endsWith(".xml") }
                    ?: throw NovelParseException(FAIL_NO_BODY)
                entryName = entry.name
                zip.read(entry) ?: throw NovelParseException(FAIL_BROKEN)
            }
        } else {
            runCatching { file.readBytes() }.getOrElse { throw NovelParseException(FAIL_BROKEN) }
        }
        if (bytes.isEmpty()) throw NovelParseException(FAIL_EMPTY)
        val xml = NovelXml.stripBom(String(bytes, Charsets.UTF_8))
        val doc = NovelXml.parse(xml)
        if (NovelXml.firstByLocal(doc, "FictionBook") == null) throw NovelParseException(FAIL_NOT_FB2)

        val desc = NovelXml.firstByLocal(doc, "description")
        val ti = desc?.let { NovelXml.firstByLocal(it, "title-info") }
        val title = ti?.let { NovelXml.firstByLocal(it, "book-title")?.text()?.trim() }.orEmpty()
        val author = buildAuthor(ti)

        val body = NovelXml.firstByLocal(doc, "body")
        val pairs = ArrayList<Pair<String, String>>()
        if (body != null) {
            val pre = StringBuilder()
            for (c in body.children()) {
                if (NovelXml.local(c) == "section") continue
                if (NovelXml.local(c) == "title") continue
                walkSection(c, pre)
            }
            val preText = NovelText.normalizeText(pre.toString())
            val sections = body.children().filter { NovelXml.local(it) == "section" }
            if (sections.isEmpty()) {
                if (preText.isNotEmpty()) pairs.add("正文" to preText)
            } else {
                if (preText.isNotEmpty()) pairs.add("前言" to preText)
                for (s in sections) collectSection(s, pairs)
            }
        }
        if (pairs.isEmpty()) throw NovelParseException(FAIL_EMPTY)

        val chapters = ArrayList<ChapterToc>()
        var charCursor = 0
        for ((t, text) in pairs) {
            val chars = NovelText.countChars(text)
            val ref: ChapterRef = if (fromZip) {
                ChapterRef.ZipEntry(entryName ?: "book.fb2")
            } else {
                ChapterRef.InlineRange(charCursor, charCursor + chars)
            }
            sink.write(chapters.size, text)
            chapters.add(ChapterToc(chapters.size, t, chars, ref))
            charCursor += chars
        }

        val cover = extractCover(doc)
        val total = chapters.sumOf { it.charCount }
        return NovelParseResult(
            meta = NovelMeta(
                title = title,
                author = author,
                format = NovelFormat.FB2,
                sizeBytes = file.length(),
                chapterCount = chapters.size,
                totalChars = total,
                encoding = null,
            ),
            chapters = chapters,
            coverBytes = cover,
        )
    }

    private fun buildAuthor(ti: Element?): String {
        val authorEl = ti?.let { NovelXml.allByLocal(it, "author").firstOrNull() } ?: return ""
        val parts = ArrayList<String>()
        for (c in authorEl.children()) {
            val v = c.text().trim()
            if (v.isNotEmpty()) parts.add(v)
        }
        return parts.joinToString(" ")
    }

    private fun collectSection(section: Element, out: MutableList<Pair<String, String>>) {
        var title = section.children().firstOrNull { NovelXml.local(it) == "title" }?.text()?.trim().orEmpty()
        if (title.isEmpty()) {
            title = NovelXml.firstByLocal(section, "subtitle")?.text()?.trim().orEmpty()
        }
        val sb = StringBuilder()
        walkSection(section, sb)
        val text = NovelText.normalizeText(sb.toString())
        if (text.isNotEmpty()) {
            val name = title.takeIf { it.isNotEmpty() && it.length <= 60 } ?: "第 ${out.size + 1} 章"
            out.add(name to text)
        }
        for (c in section.children()) {
            if (NovelXml.local(c) == "section") collectSection(c, out)
        }
    }

    private val LEAF_TAGS = setOf("p", "v", "subtitle", "text-author", "td", "th")

    private fun walkSection(el: Element, sb: StringBuilder) {
        for (c in el.childNodes()) {
            if (c is TextNode) {
                sb.append(c.wholeText)
                continue
            }
            if (c !is Element) continue
            when (NovelXml.local(c)) {
                "title", "section", "binary" -> {}
                "image" -> sb.append("[图片]\n")
                "empty-line" -> sb.append('\n')
                in LEAF_TAGS -> {
                    val t = inlineText(c)
                    if (t.isNotEmpty()) {
                        sb.append(t)
                        sb.append('\n')
                    }
                }
                else -> walkSection(c, sb)
            }
        }
    }

    private fun inlineText(el: Element): String {
        val sb = StringBuilder()
        for (c in el.childNodes()) {
            if (c is TextNode) sb.append(c.wholeText)
            else if (c is Element) {
                when (NovelXml.local(c)) {
                    "image" -> sb.append("[图片]")
                    "binary" -> {}
                    else -> sb.append(inlineText(c))
                }
            }
        }
        return sb.toString().trim()
    }

    private fun extractCover(doc: Element): ByteArray? {
        val binaries = NovelXml.allByLocal(doc, "binary")
        if (binaries.isEmpty()) return null
        val byId = HashMap<String, Element>()
        for (b in binaries) NovelXml.attr(b, "id")?.let { byId[it] = b }

        val candidates = ArrayList<Element>()
        // 1) coverpage 引用
        NovelXml.firstByLocal(doc, "coverpage")?.let { cp ->
            for (img in NovelXml.allByLocal(cp, "image")) {
                val href = NovelXml.attr(img, "href").orEmpty().removePrefix("#")
                byId[href]?.let { candidates.add(it) }
            }
        }
        // 2) 其余 binary 按顺序兜底
        candidates.addAll(binaries)

        for (b in candidates) {
            val b64 = b.text().replace(Regex("\\s+"), "")
            if (b64.isEmpty()) continue
            val bytes = decodeBase64(b64) ?: continue
            if (isImage(bytes)) return bytes
        }
        return null
    }

    /**
     * 纯 Kotlin 的 Base64 解码（标准字母表 + URL 安全变体，忽略末尾 `=`）：
     * 不用 `java.util.Base64`（API 26，minSdk 24 会崩），也不用 `android.util.Base64`
     * （纯 JVM 单测里是未 mock 的桩）。非法字符返回 null。
     */
    internal fun decodeBase64(s: String): ByteArray? {
        if (s.isEmpty()) return null
        val out = ByteArrayOutputStream(s.length * 3 / 4)
        var buf = 0
        var bits = 0
        for (c in s) {
            val v = when (c) {
                in 'A'..'Z' -> c - 'A'
                in 'a'..'z' -> c - 'a' + 26
                in '0'..'9' -> c - '0' + 52
                '+', '-' -> 62
                '/', '_' -> 63
                '=' -> break
                else -> return null
            }
            buf = (buf shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buf shr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }

    private fun isImage(b: ByteArray): Boolean {
        if (b.size < 8) return false
        val png = b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte()
        val jpg = b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte()
        val gif = b[0] == 'G'.code.toByte() && b[1] == 'I'.code.toByte() && b[2] == 'F'.code.toByte()
        val webp = b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() && b[2] == 'F'.code.toByte()
        return png || jpg || gif || webp
    }

    private fun isZip(h: ByteArray) =
        h.size >= 4 && h[0] == 'P'.code.toByte() && h[1] == 'K'.code.toByte() && h[2] == 3.toByte() && h[3] == 4.toByte()

    private fun isOle(h: ByteArray) =
        h.size >= 8 && h[0] == 0xD0.toByte() && h[1] == 0xCF.toByte() && h[2] == 0x11.toByte() && h[3] == 0xE0.toByte()

    private fun looksLikeXml(h: ByteArray): Boolean {
        // 跳过 BOM 与空白，看有没有 '<'
        var i = 0
        if (h.size >= 3 && h[0] == 0xEF.toByte() && h[1] == 0xBB.toByte() && h[2] == 0xBF.toByte()) i = 3
        for (j in i until minOf(h.size, i + 32)) {
            val c = h[j].toInt().toChar()
            if (c == '<') return true
            if (!c.isWhitespace()) return false
        }
        return false
    }
}
