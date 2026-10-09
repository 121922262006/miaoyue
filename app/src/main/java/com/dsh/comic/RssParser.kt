package com.dsh.comic

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Locale

data class FeedItem(
    val title: String,
    val link: String,
    val date: Long,
    val summary: String,
    val content: String,
    val guid: String
)

data class Feed(
    val title: String,
    val link: String,
    val desc: String,
    val items: List<FeedItem>
)

/**
 * 极简 RSS 2.0 / Atom 解析器（用系统自带 XmlPullParser，不引第三方库）。
 * 只取阅读需要的字段：标题 / 链接 / 时间 / 摘要 / 正文。
 */
object RssParser {

    private val DATE_FORMATS = arrayOf(
        "EEE, dd MMM yyyy HH:mm:ss Z",   // RSS pubDate
        "EEE, dd MMM yyyy HH:mm:ss zzz",
        "yyyy-MM-dd'T'HH:mm:ssXXX",      // Atom
        "yyyy-MM-dd'T'HH:mm:ss'Z'",
        "yyyy-MM-dd HH:mm:ss"
    )

    fun parse(input: InputStream): Feed {
        val p = Xml.newPullParser()
        p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        p.setInput(input, null)

        var feedTitle = ""
        var feedLink = ""
        var feedDesc = ""
        val items = ArrayList<FeedItem>()

        var inItem = false
        var field = ""          // 当前正在读取的字段
        val buf = StringBuilder()
        var tTitle = ""; var tLink = ""; var tDate = ""; var tSummary = ""; var tContent = ""; var tGuid = ""

        var ev = p.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            when (ev) {
                XmlPullParser.START_TAG -> {
                    val name = p.name.lowercase(Locale.ROOT)
                    if (name == "item" || name == "entry") {
                        inItem = true
                        tTitle = ""; tLink = ""; tDate = ""; tSummary = ""; tContent = ""; tGuid = ""
                    }
                    field = name
                    buf.setLength(0)
                    if (name == "link" && inItem) {
                        // Atom: <link href="..."/>
                        val href = p.getAttributeValue(null, "href")
                        if (!href.isNullOrEmpty()) tLink = href
                    }
                }
                XmlPullParser.TEXT -> buf.append(p.text ?: "")
                XmlPullParser.END_TAG -> {
                    val name = p.name.lowercase(Locale.ROOT)
                    val text = buf.toString().trim()
                    if (inItem) {
                        when (name) {
                            "title" -> if (tTitle.isEmpty()) tTitle = text
                            "link" -> if (tLink.isEmpty()) tLink = text
                            "pubdate", "published", "updated", "date" -> if (tDate.isEmpty()) tDate = text
                            "description", "summary" -> if (tSummary.isEmpty()) tSummary = text
                            "encoded", "content" -> if (tContent.isEmpty()) tContent = text
                            "guid", "id" -> if (tGuid.isEmpty()) tGuid = text
                        }
                        if (name == "item" || name == "entry") {
                            items.add(
                                FeedItem(
                                    title = html(tTitle).ifEmpty { "(无标题)" },
                                    link = tLink,
                                    date = parseDate(tDate),
                                    summary = html(tSummary),
                                    content = if (tContent.isNotEmpty()) tContent else tSummary,
                                    guid = tGuid.ifEmpty { tLink }
                                )
                            )
                            inItem = false
                        }
                    } else {
                        when (name) {
                            "title" -> if (feedTitle.isEmpty()) feedTitle = html(text)
                            "link" -> if (feedLink.isEmpty()) feedLink = text
                            "subtitle", "description" -> if (feedDesc.isEmpty()) feedDesc = html(text)
                        }
                    }
                    field = ""
                }
            }
            ev = p.next()
        }
        return Feed(feedTitle.ifEmpty { "订阅源" }, feedLink, feedDesc, items)
    }

    /** 去掉 HTML 标签与实体，用于列表摘要（正文保留原样给 WebView） */
    fun html(s: String): String {
        if (s.isEmpty()) return ""
        var t = s.replace(Regex("(?is)<(script|style)[^>]*>.*?</\\1>"), " ")
        t = t.replace(Regex("(?s)<[^>]+>"), " ")
        t = t.replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<")
            .replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'")
        t = t.replace(Regex("\\s+"), " ").trim()
        return if (t.length > 140) t.substring(0, 140) + "…" else t
    }

    /** 列表里显示的相对时间 */
    fun relTime(ts: Long): String {
        if (ts <= 0) return ""
        val d = System.currentTimeMillis() - ts
        return when {
            d < 60_000 -> "刚刚"
            d < 3_600_000 -> "${d / 60_000} 分钟前"
            d < 86_400_000L -> "${d / 3_600_000} 小时前"
            d < 7 * 86_400_000L -> "${d / 86_400_000L} 天前"
            else -> SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(java.util.Date(ts))
        }
    }

    private fun parseDate(s: String): Long {
        if (s.isEmpty()) return 0L
        for (f in DATE_FORMATS) {
            runCatching {
                val fmt = SimpleDateFormat(f, Locale.US)
                return fmt.parse(s)?.time ?: 0L
            }
        }
        return 0L
    }
}
