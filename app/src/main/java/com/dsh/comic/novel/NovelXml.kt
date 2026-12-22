package com.dsh.comic.novel

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser

/** 小说侧 XML / zip 路径小工具（FB2 / EPUB / DOCX 共用）。 */
internal object NovelXml {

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

    /** 解析 zip 内相对路径（处理 `./` `../`、URL 编码、`#frag`），返回不带前导 `/` 的条目路径。 */
    fun resolvePath(baseDir: String, href: String): String {
        val h0 = href.substringBefore('#').substringBefore('?')
        val h = runCatching { java.net.URLDecoder.decode(h0, "UTF-8") }.getOrDefault(h0)
        val raw = when {
            h.startsWith("/") -> h.trimStart('/')
            baseDir.isEmpty() -> h
            else -> "$baseDir/$h"
        }
        val parts = ArrayList<String>()
        for (seg in raw.split('/')) {
            when (seg) {
                "", "." -> {}
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
                else -> parts.add(seg)
            }
        }
        return parts.joinToString("/")
    }
}
