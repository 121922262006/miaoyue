package com.dsh.comic

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.util.Locale

/**
 * OPML 解析 / 生成。
 * OPML 是各家 RSS 阅读器通用的订阅清单格式（一个文件 = 一批订阅源），
 * 对应皮皮猫「发现」页里的「订阅仓库」那一层。
 */
object OpmlParser {

    /** 解析：把 OPML 里所有带 xmlUrl 的 outline 抽成来源 */
    fun parse(input: InputStream): List<RssSource> {
        val out = ArrayList<RssSource>()
        val seen = HashSet<String>()
        val p = Xml.newPullParser()
        p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        p.setInput(input, null)

        var ev = p.eventType
        var group = ""
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG && p.name.equals("outline", ignoreCase = true)) {
                val url = p.getAttributeValue(null, "xmlUrl")
                    ?: p.getAttributeValue(null, "xmlurl")
                val title = p.getAttributeValue(null, "title")
                    ?: p.getAttributeValue(null, "text")
                if (url.isNullOrBlank()) {
                    // 无 xmlUrl 的分组节点 → 作为后续条目的分类
                    val g = p.getAttributeValue(null, "text")
                    if (!g.isNullOrBlank()) group = g.trim()
                } else if (seen.add(url.trim())) {
                    val name = title?.trim().takeUnless { it.isNullOrEmpty() }
                        ?: runCatching { java.net.URI(url).host ?: url }.getOrDefault(url)
                    out.add(
                        RssSource(
                            name = name,
                            url = url.trim(),
                            category = group.ifEmpty { "导入" },
                            desc = "OPML 导入",
                            enabled = true,
                            builtin = false
                        )
                    )
                }
            }
            ev = p.next()
        }
        return out
    }

    /** 生成 OPML（用于导出备份） */
    fun build(list: List<RssSource>, title: String = "漫画阅读订阅源"): String {
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<opml version=\"2.0\">\n<head><title>").append(esc(title)).append("</title></head>\n<body>\n")
        list.groupBy { it.category }.forEach { (cat, items) ->
            sb.append("  <outline text=\"").append(esc(cat)).append("\">\n")
            for (s in items) {
                sb.append("    <outline type=\"rss\" text=\"").append(esc(s.name))
                    .append("\" title=\"").append(esc(s.name))
                    .append("\" xmlUrl=\"").append(esc(s.url)).append("\"/>\n")
            }
            sb.append("  </outline>\n")
        }
        sb.append("</body>\n</opml>\n")
        return sb.toString()
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("\"", "&quot;")
        .replace("<", "&lt;").replace(">", "&gt;")

    fun isOpmlName(name: String): Boolean =
        name.lowercase(Locale.ROOT).let { it.endsWith(".opml") || it.endsWith(".xml") }
}
