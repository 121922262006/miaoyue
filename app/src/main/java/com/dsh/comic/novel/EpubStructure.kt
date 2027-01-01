package com.dsh.comic.novel

import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.ByteArrayOutputStream

/**
 * R106 / v0.14.69：EPUB 资源路径解析与 EPUB3 导航目录挑选（纯逻辑，无 Android 依赖，可 JVM 单测）。
 *
 * 参考 roxycon-dev/Ciallo-Reader（MIT，只借「本地 EPUB 要能容错走通不同打包器产出」的思路，
 * 独立实现、未复制代码、未引入依赖）。
 *
 * 修两处此前会静默丢章 / 显示错章名的写法：
 * 1. 旧路径解析用 `URLDecoder` 解整个 href —— 它按表单编码语义把字面 `+` 解成空格，
 *    文件名带 `+` 的章节（如 `text/ch+1.xhtml`）解出的路径与 ZIP 条目对不上，整章被跳过；
 * 2. EPUB3 导航文档可能同时含 `<nav epub:type="toc">` 与 `<nav epub:type="landmarks">`，
 *    旧实现把所有 `nav a[href]` 都写进目录表，landmarks 的「正文开始」会覆盖真正的章节标题。
 */
object EpubPath {

    /** 按 URL path 语义做百分号解码：只解 `%XX`（UTF-8），字面 `+` 原样保留，畸形 `%` 原样保留。 */
    fun decode(s: String): String {
        if ('%' !in s) return s
        val out = StringBuilder(s.length)
        val pending = ByteArrayOutputStream()
        fun flush() {
            if (pending.size() > 0) {
                out.append(String(pending.toByteArray(), Charsets.UTF_8))
                pending.reset()
            }
        }
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%' && i + 2 < s.length) {
                val hi = hex(s[i + 1])
                val lo = hex(s[i + 2])
                if (hi >= 0 && lo >= 0) {
                    pending.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            flush()
            out.append(c)
            i++
        }
        flush()
        return out.toString()
    }

    private fun hex(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    /**
     * 解析容器内相对路径（EPUB OPF / nav / NCX href、DOCX relationship target 共用）：
     * 去 `#frag` / `?query` → 百分号解码 → 拼基准目录 → 归约 `.` / `..` → 去前导 `/`。
     * 反斜杠按 `/` 处理（Windows 打包器常见写法）。
     */
    fun resolve(baseDir: String, href: String): String {
        val h0 = href.trim().substringBefore('#').substringBefore('?')
        val h = decode(h0).replace('\\', '/')
        val base = baseDir.trim().replace('\\', '/').trim('/')
        val raw = when {
            h.startsWith("/") -> h.trimStart('/')
            base.isEmpty() -> h
            else -> "$base/$h"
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

/**
 * R106：EPUB3 导航文档（nav.xhtml）目录项挑选（纯 JVM，只用 jsoup DOM）。
 */
object EpubToc {

    private val WS = Regex("\\s+")

    /** 是否目录型 `<nav>`：`epub:type` 词表含 `toc`，或 `role` 为 `doc-toc` / `toc`。 */
    fun isTocNav(nav: Element): Boolean {
        val types = (NovelXml.attr(nav, "type") ?: "").lowercase().split(WS)
        if ("toc" in types) return true
        val role = nav.attr("role").trim().lowercase()
        return role == "doc-toc" || role == "toc"
    }

    /**
     * 取目录 nav：多个 `<nav>` 时优先目录型（忽略 landmarks / page-list / lot 等辅助导航）；
     * 没有任何目录标记时退回第一个 nav（兼容把目录直接写在首个 nav 里的不规范 EPUB3）。
     */
    fun tocNav(doc: Document): Element? {
        val navs = doc.select("nav")
        if (navs.isEmpty()) return null
        return navs.firstOrNull { isTocNav(it) } ?: navs.first()
    }

    /** 目录链接 `(href, label)`，保持文档顺序；空 href / 空标签跳过，首尾空白去掉。 */
    fun links(doc: Document): List<Pair<String, String>> {
        val nav = tocNav(doc) ?: return emptyList()
        return nav.select("a[href]").map { it.attr("href").trim() to it.text().trim() }
            .filter { it.first.isNotEmpty() && it.second.isNotEmpty() }
    }
}
