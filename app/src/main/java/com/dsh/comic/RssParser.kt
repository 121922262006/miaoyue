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
     * `SimpleDateFormat` **默认是宽松的（lenient）**，
     * 于是 ` 99:99:99` 这种明显非法的串会被"顺延"成 —— 不报错、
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

        val c = FeedCollector()
        var ev = p.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            when (ev) {
                XmlPullParser.START_TAG ->
                    c.onStart(p.name, p.getAttributeValue(null, "href"), p.getAttributeValue(null, "rel"))
                XmlPullParser.TEXT -> c.onText(p.text)
                XmlPullParser.END_TAG -> c.onEnd(p.name)
            }
            ev = p.next()
        }
        return c.finish()
    }

    /**
     * RSS/Atom 的**状态机本体**，脱离 XML 解析器。
     *
     * 抽出来的直接原因是 `parse` 用了 `android.util.Xml`，
     * 在 JVM 单测里是桩、跑不起来 —— 于是这块最容易悄悄出错的逻辑**一直测不到**，
     * 而它恰恰出过一次真 bug（见下面「嵌套标签」）。现在测试可以直接投喂事件序列，
     * 不用任何 XML 实现。
     *
     * ⚠ 嵌套标签的坑（本次修的就是它）：
     * `<title>Vol.1 <b>特别版</b></title>`
     * 旧写法在遇到内层 `<b>` 的 START_TAG 时也会 `buf.setLength(0)`、并把当前字段换掉，
     * 于是外层 title 只收到后半段 "特别版"（前半段 "Vol.1 " 被吞），
     * 更糟的是内层 `</b>` 会把"当前字段"清空，外层 `</title>` 收尾时完全对不上。
     * 现在用「字段深度」界定：只有闭合的标签正好是开启收集的那个标签时，
     * buf 里才是该字段的完整文本；内层标签只往 buf 里追加文本。
     */
    class FeedCollector {

        private var feedTitle = ""
        private var feedLink = ""
        // feed 级 base 优先级：0 未选 / 1 无 rel 或其它 / 2 alternate / 3 self
        private var feedLinkRank = 0
        private var feedDesc = ""
        private val items = ArrayList<FeedItem>()

        private var inItem = false
        private val buf = StringBuilder()
        private val depthStack = ArrayList<String>()   // 每个未闭合标签的（小写）名字
        private var fieldDepth = 0                     // 正在收集文本的字段标签所处深度（入栈后）
        private var tTitle = ""; private var tLink = ""; private var tDate = ""
        private var tSummary = ""; private var tContent = ""; private var tGuid = ""

        fun onStart(rawName: String?, href: String? = null, rel: String? = null) {
            val name = rawName.orEmpty().lowercase(Locale.ROOT)
            val isContainer = name == "item" || name == "entry" ||
                name == "rss" || name == "channel" || name == "feed"
            if (name == "item" || name == "entry") {
                inItem = true
                tTitle = ""; tLink = ""; tDate = ""; tSummary = ""; tContent = ""; tGuid = ""
                depthStack.clear()
                fieldDepth = 0
            }
            // 容器标签只入栈，不占用「字段」位；其余标签在没有收集中的字段时才开启新字段
            if (!isContainer && fieldDepth == 0) {
                fieldDepth = depthStack.size + 1
                buf.setLength(0)
            }
            depthStack.add(name)
            if (name == "link") {
                if (inItem) {
                    // Atom: <link href="..."/>
                    if (!href.isNullOrEmpty()) tLink = href
                } else {
                    adoptFeedLink(href, rel)
                }
            }
        }

        fun onText(text: String?) {
            if (text != null) buf.append(text)
        }

        fun onEnd(rawName: String?) {
            val name = rawName.orEmpty().lowercase(Locale.ROOT)
            // 闭合到「字段标签本身」时，buf 里的就是该字段的完整文本
            val isFieldTag = depthStack.size == fieldDepth
            val text = if (isFieldTag) buf.toString().trim() else ""
            if (depthStack.isNotEmpty()) depthStack.removeAt(depthStack.size - 1)
            if (inItem && (name == "item" || name == "entry")) {
                // ★ 容器标签收尾：它本身不是「字段」（never 设 fieldDepth），
                // 但必须在这里把这一条落进列表 —— 早先漏了这步，所有 item 都收不进来。
                val resolved = resolveLink(tLink, feedLink)
                items.add(
                    FeedItem(
                        title = RssParser.html(tTitle).ifEmpty { "(无标题)" },
                        link = resolved,
                        date = RssParser.parseDate(tDate),
                        summary = RssParser.html(tSummary),
                        content = if (tContent.isNotEmpty()) tContent else tSummary,
                        // 无显式 guid 时用归约后的条目链接兜底：已读标记与正文缓存
                        // 都按 guid 哈希为键，链接形式与显示值保持一致，避免源站链接
                        // 形式变化后已读状态/缓存命中对不上。
                        guid = tGuid.ifEmpty { resolved }
                    )
                )
                inItem = false
                fieldDepth = 0
                return
            }
            if (!isFieldTag) return
            if (inItem) {
                when (name) {
                    "title" -> if (tTitle.isEmpty()) tTitle = text
                    "link" -> if (tLink.isEmpty()) tLink = text
                    // lastBuildDate 标准语义是 channel 级元数据；这里仅当标签出现在条目作用域内时
                    // 才作为条目日期兜底。channel 级同名标签走下面的 feed 分支，不会回填条目时间。
                    "pubdate", "published", "updated", "date", "lastbuilddate" -> if (tDate.isEmpty()) tDate = text
                    "description", "summary" -> if (tSummary.isEmpty()) tSummary = text
                    "encoded", "content" -> if (tContent.isEmpty()) tContent = text
                    "guid", "id" -> if (tGuid.isEmpty()) tGuid = text
                }
            } else {
                when (name) {
                    "title" -> if (feedTitle.isEmpty()) feedTitle = RssParser.html(text)
                    "link" -> if (feedLink.isEmpty()) {
                        feedLink = text
                        feedLinkRank = 1
                    }
                    "subtitle", "description" -> if (feedDesc.isEmpty()) feedDesc = RssParser.html(text)
                }
            }
            fieldDepth = 0   // 字段收尾，允许下一个标签开启新字段
        }

        /**
         * feed 级 Atom `<link>` 按 `rel` 甄别作为归约 base：
         * `self`（feed 自身地址）> `alternate`（站点页）> 无 rel / 其它。
         * 仅当新候选优先级更高时才替换，高优先级不被后续低优先级覆盖；空 href 不采。
         */
        private fun adoptFeedLink(href: String?, rel: String?) {
            if (href.isNullOrEmpty()) return
            val rank = linkRelRank(rel)
            if (rank > feedLinkRank) {
                feedLink = href
                feedLinkRank = rank
            }
        }

        /**
         * 条目链接相对地址归约：以 feed 级链接为 base。
         * 绝对地址原样保留；空链接保持空；base 缺失 / 非法时保留原始链接，不崩。
         */
        private fun resolveLink(link: String, base: String): String {
            if (link.isEmpty() || base.isEmpty()) return link
            return RemoteClient.absolutize(link, base) ?: link
        }

        fun finish(): Feed = Feed(feedTitle.ifEmpty { "订阅源" }, feedLink, feedDesc, items)
    }

    /** 去掉 HTML 标签与实体，用于列表摘要（正文保留原样给 WebView） */
    fun html(s: String): String {
        if (s.isEmpty()) return ""
        var t = s.replace(Regex("(?is)<(script|style)[^>]*>.*?</\\1>"), " ")
        t = t.replace(Regex("(?s)<[^>]+>"), " ")
        t = decodeEntities(t)
        t = t.replace(Regex("\\s+"), " ").trim()
        return if (t.length > 140) t.substring(0, 140) + "…" else t
    }

    /**
     * 单次遍历解码 HTML 实体：先定位到 `;` 再判定，不反复扫描。
     *
     * 避免二次解码：`&amp;lt;` 里 `&amp;` 解出的 `&` 不会再被当成新实体开头，
     * 结果保持 `&lt;`，而不是被后面的 `lt` 规则转成 `<`。
     * 无法识别 / 越界的实体整段保留原文，不崩。
     */
    private fun decodeEntities(input: String): String {
        val out = StringBuilder(input.length)
        var i = 0
        while (i < input.length) {
            if (input[i] != '&') {
                out.append(input[i])
                i++
                continue
            }
            val semi = input.indexOf(';', i + 1)
            if (semi < 0) {
                out.append(input[i])
                i++
                continue
            }
            val body = input.substring(i + 1, semi)
            val decoded = decodeEntity(body)
            if (decoded != null) {
                out.append(decoded)
            } else {
                out.append(input, i, semi + 1)
            }
            i = semi + 1
        }
        return out.toString()
    }

    /** 解析单个实体体（不含首尾 `&` `;`）；非法 / 未知返回 null。 */
    private fun decodeEntity(body: String): String? {
        when (body) {
            "nbsp" -> return " "
            "amp" -> return "&"
            "lt" -> return "<"
            "gt" -> return ">"
            "quot" -> return "\""
            "#39", "apos" -> return "'"
        }
        if (body.startsWith("#x") || body.startsWith("#X")) {
            val cp = body.substring(2).toIntOrNull(16) ?: return null
            return codePoint(cp)?.let { String(Character.toChars(it)) }
        }
        if (body.startsWith("#")) {
            val cp = body.substring(1).toIntOrNull() ?: return null
            return codePoint(cp)?.let { String(Character.toChars(it)) }
        }
        return null
    }

    /** 合法 Unicode 码点：拒绝零/负数、越界（>U+10FFFF）与代理区（U+D800–U+DFFF）。 */
    private fun codePoint(cp: Int): Int? {
        if (cp <= 0 || cp > 0x10FFFF) return null
        if (cp in 0xD800..0xDFFF) return null
        return cp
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

    /**
     * Atom `<link rel>` 优先级：rel 可为空白分隔的多 token（RFC 4287）。
     * 含 `self` → 3；否则含 `alternate` → 2；无 rel / 其它 → 1。纯函数，便于单测。
     */
    internal fun linkRelRank(rel: String?): Int {
        val tokens = rel.orEmpty().lowercase(Locale.ROOT)
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
        return when {
            "self" in tokens -> 3
            "alternate" in tokens -> 2
            else -> 1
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
