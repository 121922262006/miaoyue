package com.dsh.comic.novel

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.nio.charset.Charset

/** 小说侧 XML / zip 路径小工具（FB2 / EPUB / DOCX 共用）。 */
internal object NovelXml {

    private val XML_DECL = Regex("""<\?xml\b[^>]*\?>""", RegexOption.IGNORE_CASE)
    private val ENCODING_ATTR = Regex("""encoding\s*=\s*["']([A-Za-z0-9._\-]+)["']""", RegexOption.IGNORE_CASE)

    /**
     * 按字节头把 XML/XHTML 解成 String：BOM 优先 → `<?xml ... encoding="..."?>` 声明 → UTF-8。
     *
     * 为什么不能一律 `String(bytes, UTF_8)`：EPUB2 / FB2 里 CP1252、GBK、Shift-JIS、windows-1251
     * 编码的文档很常见，字节先被错误解码会永久变成替换符，后面交给 jsoup 也救不回来。
     */
    fun decode(bytes: ByteArray): String {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return stripBom(String(bytes, 3, bytes.size - 3, Charsets.UTF_8))
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        val declared = declaredEncoding(bytes)
        val charset = if (declared != null) runCatching { Charset.forName(declared) }.getOrNull() else null
        return stripBom(String(bytes, charset ?: Charsets.UTF_8))
    }

    private fun declaredEncoding(bytes: ByteArray): String? {
        // XML 声明只会出现在文档最开头（UTF-8/单字节编码下可直接按 ASCII 兼容方式扫描）
        val n = minOf(bytes.size, 512)
        if (n <= 0) return null
        val head = String(bytes, 0, n, Charsets.ISO_8859_1)
        val decl = XML_DECL.find(head) ?: return null
        return ENCODING_ATTR.find(decl.value)?.groupValues?.getOrNull(1)
    }

    fun parse(xml: String): Document = Jsoup.parse(xml, "", Parser.xmlParser())

    fun stripBom(s: String): String = s.removePrefix("\uFEFF")

    /** 标签名去掉命名空间前缀并转小写 */
    fun local(el: Element): String = el.tagName().substringAfterLast(':').lowercase()

    /** 按属性本地名取属性（兼容 `l:href` / `href` 两种写法、大小写不敏感） */
    fun attr(el: Element, name: String): String? {
        for (a in el.attributes()) {
            if (a.key.substringAfterLast(':').equals(name, ignoreCase = true)) return a.value
        }
        return null
    }

    fun allByLocal(root: Element, name: String): List<Element> {
        val low = name.lowercase()
        return root.allElements.filter { it !== root && local(it) == low }
    }

    fun firstByLocal(root: Element, name: String): Element? {
        val low = name.lowercase()
        return root.allElements.firstOrNull { it !== root && local(it) == low }
    }

    /**
     * 解析 zip 内相对路径（处理 `./` `../`、URL 编码、`#frag`），返回不带前导 `/` 的条目路径。
     * R106：实现移到 [EpubPath.resolve]（纯逻辑可单测）—— 修正字面 `+` 被 URLDecoder 误转空格。
     */
    fun resolvePath(baseDir: String, href: String): String = EpubPath.resolve(baseDir, href)
}
