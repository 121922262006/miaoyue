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

    /**
     * 日期格式表。
     *
     * ★ 2026-10-10（钉子）：`SimpleDateFormat` **默认是宽松的（lenient）**，
     * 于是 `2025-13-45 99:99:99` 这种明显非法的串会被"顺延"成 2026-02-14 —— 不报错、
     * 但订阅列表里就是一个悄悄错掉的日期（还会影响排序）。
     * 所以 ISO / 裸格式一律**严格**解析。
     *
     * 反过来，RFC 822 的两个格式保持宽松：很多源的 `pubDate` 星期几是写错的
     * （"Mon" 配上周二的日期），严格模式下会因为星期不匹配而整条解析失败、
     * 列表里直接没有时间 —— 那种损失比"日期写错一天"更严重。
     */
    private class Fmt(val pattern: String, val lenient: Boolean = false)

    private val DATE_FORMATS = arrayOf(
        Fmt("EEE, dd MMM yyyy HH:mm:ss Z", lenient = true),    // RSS pubDate
        Fmt("EEE, dd MMM yyyy HH:mm:ss zzz", lenient = true),
        Fmt("yyyy-MM-dd'T'HH:mm:ssXXX"),                       // Atom（严格）
        Fmt("yyyy-MM-dd'T'HH:mm:ss'Z'"),
        Fmt("yyyy-MM-dd HH:mm:ss"),
        Fmt("yyyy-MM-dd")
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

    /** 内部可见：日期格式是"静默出错"的高危点，单测直接打它 */
    internal fun parseDate(s: String): Long {
        if (s.isEmpty()) return 0L
        for (f in DATE_FORMATS) {
            runCatching {
                val fmt = SimpleDateFormat(f.pattern, Locale.US)
                fmt.isLenient = f.lenient
                val t = fmt.parse(s)?.time ?: 0L
                // 严格模式下解析成功即可信；这里再挡一道明显不合理的年份
                if (t > 0L) return t
            }
        }
        return 0L
    }
}
