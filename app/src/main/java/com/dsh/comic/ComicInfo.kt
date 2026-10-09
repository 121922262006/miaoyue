package com.dsh.comic

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser

/**
 * [ComicInfo.xml](https://github.com/anansi-project/comicinfo) 的常用子集。
 *
 * 这是本地漫画库（Komga / Kavita / Calibre 漫画插件 / CDisplayEx…）事实上的元数据标准：
 * 一个压缩包旁边放一份同名 XML，书架就能显示书名、作者、卷号、简介，而不是一串文件名。
 * 这里只收「书架要展示、排序、筛选」用得到的字段——全量 schema 有 60+ 字段，
 * 黑名单/角色/分级那些写进去只会让序列化产物变长，还得跟着 schema 升级。
 *
 * 纯 Kotlin/JVM：不碰 Android SDK，可直接在 JVM 单测里跑。
 */
data class ComicInfo(
    var title: String = "",          // <Title>
    var series: String = "",         // <Series>
    var number: String = "",         // <Number>（卷/话号）
    var volume: String = "",         // <Volume>
    var writer: String = "",         // <Writer>（作者）
    var penciller: String = "",      // <Penciller>
    var publisher: String = "",      // <Publisher>
    var summary: String = "",        // <Summary>
    var genre: String = "",          // <Genre>
    var tags: String = "",           // <Tags>
    var languageIso: String = "",    // <LanguageISO>
    var year: Int = 0, var month: Int = 0, var day: Int = 0,
    var pageCount: Int = 0,          // <PageCount>
    var manga: String = "",          // <Manga>：YesAndRightToLeft / Yes / No / Unknown
    var scanInformation: String = "",// <ScanInformation>
    var notes: String = "",          // <Notes>
    /** <Pages> 里 <Page> 的个数（有些库只写这个不写 PageCount） */
    var pageElements: Int = 0,
)

object ComicInfoFile {
    const val FILE_NAME = "ComicInfo.xml"

    /**
     * 解析；不是 ComicInfo（没有 `<ComicInfo>` 根）返回 null。
     *
     * `null` 与「解析出一堆空字段」是两种不同的结论：前者 = 这个文件不是元数据，
     * 后者 = 是元数据但作者没填。调用方要能区分，所以不合并成空对象。
     */
    fun parse(xml: String?): ComicInfo? {
        if (xml == null) return null
        // jsoup 会把 BOM 留成根节点前的一个文本节点；先剥掉，保持子节点干净
        val src = xml.removePrefix("\uFEFF")
        // 空 / 全空白（含「只剩一个 BOM」）当没有元数据，省得白跑一次解析
        // BOM 是格式字符不是空白，`"\uFEFF".isBlank()` 为 false，所以必须先剥再判
        if (src.isBlank()) return null
        val doc = try {
            // xmlParser()：不补 <html>/<body>、不改标签大小写，否则 XML 会被 HTML 规则改形
            Jsoup.parse(src, "", Parser.xmlParser())
        } catch (e: Exception) {
            // 正常畸形输入 jsoup 自己会兜；真出异常也不能让「读元数据」把调用方拖崩
            return null
        }
        // 只看根节点：ComicInfo 描述的是「一整本」，根不对就是别的 XML（HTML、OPF、svg…）
        val root = doc.children()
            .firstOrNull { localName(it.tagName()).equals("ComicInfo", ignoreCase = true) }
            ?: return null

        return ComicInfo(
            title = text(root, "Title"),
            series = text(root, "Series"),
            number = text(root, "Number"),
            volume = text(root, "Volume"),
            writer = text(root, "Writer"),
            penciller = text(root, "Penciller"),
            publisher = text(root, "Publisher"),
            summary = text(root, "Summary"),
            genre = text(root, "Genre"),
            tags = text(root, "Tags"),
            languageIso = text(root, "LanguageISO"),
            year = int(root, "Year"),
            month = int(root, "Month"),
            day = int(root, "Day"),
            pageCount = int(root, "PageCount"),
            manga = text(root, "Manga"),
            scanInformation = text(root, "ScanInformation"),
            notes = text(root, "Notes"),
            pageElements = countPages(root),
        )
    }

    /**
     * 序列化；字段为空（或只有空白）则省略该标签（保持文件干净）。
     *
     * 输出固定「声明 + 2 空格缩进」，方便把两份元数据丢进 diff 看差异；
     * 反过来说，**不要**拿它跟别人的文件做逐字节比较（属性顺序、换行风格都可能不同）。
     */
    fun toXml(info: ComicInfo): String {
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
        sb.append("<ComicInfo>\n")
        tag(sb, "Title", info.title)
        tag(sb, "Series", info.series)
        tag(sb, "Number", info.number)
        tag(sb, "Volume", info.volume)
        tag(sb, "Writer", info.writer)
        tag(sb, "Penciller", info.penciller)
        tag(sb, "Publisher", info.publisher)
        tag(sb, "Summary", info.summary)
        tag(sb, "Genre", info.genre)
        tag(sb, "Tags", info.tags)
        tag(sb, "LanguageISO", info.languageIso)
        num(sb, "Year", info.year)
        num(sb, "Month", info.month)
        num(sb, "Day", info.day)
        num(sb, "PageCount", info.pageCount)
        tag(sb, "Manga", info.manga)
        tag(sb, "ScanInformation", info.scanInformation)
        tag(sb, "Notes", info.notes)
        pages(sb, info.pageElements)
        sb.append("</ComicInfo>\n")
        return sb.toString()
    }

    // ---- 解析辅助 ----

    /**
     * 去掉命名空间前缀：`c:Title` → `Title`。
     * 有的工具会写成 `<comic:ComicInfo>`，带前缀整个字段就白读了。
     */
    private fun localName(tag: String): String = tag.substringAfterLast(':')

    /**
     * 取同名标签的文本。
     *
     * 手写逐个比较而不用 CSS 选择器：`selectFirst("Title")` 对大小写、命名空间前缀的处理
     * 依赖 jsoup 内部规则，把「`<Title>` / `<title>` / `<c:Title>` 都认」写死在这里更可控。
     * 先找直接子节点（schema 的正常形态），找不到再找后代——有工具会多包一层容器。
     *
     * `Element.text()` 已做 trim + 空白折叠（换行会变成单个空格），
     * 于是带缩进的 `<Summary>\n  a\n  b\n</Summary>` 得到 `"a b"`：
     * 元数据都是单行展示，保留缩进反而会把 XML 的排版空白读进内容里。
     */
    private fun text(root: Element, name: String): String {
        val hit = root.children().firstOrNull { sameTag(it, name) }
            ?: root.allElements.firstOrNull { it !== root && sameTag(it, name) }
            ?: return ""
        return hit.text()
    }

    /** 数字字段取 0 而不是抛异常：这些字段常被别的工具写成 `N/A`、`?`、空串甚至超长数字。 */
    private fun int(root: Element, name: String): Int = text(root, name).toIntOrNull() ?: 0

    private fun sameTag(el: Element, name: String): Boolean =
        localName(el.tagName()).equals(name, ignoreCase = true)

    /** `<Pages>` 下的 `<Page>` 个数；只数元素，不看 `Image` 属性（有库从 1 起、也有乱写的）。 */
    private fun countPages(root: Element): Int {
        val pages = root.children().firstOrNull { sameTag(it, "Pages") }
            ?: root.allElements.firstOrNull { it !== root && sameTag(it, "Pages") }
            ?: return 0
        return pages.allElements.count { it !== pages && sameTag(it, "Page") }
    }

    // ---- 序列化辅助 ----

    private fun tag(sb: StringBuilder, name: String, value: String) {
        val v = value.trim()
        if (v.isEmpty()) return
        sb.append("  <").append(name).append('>')
            .append(escape(v))
            .append("</").append(name).append(">\n")
    }

    /** Year/Month/Day/PageCount 在 schema 里是正整数；默认值 0 与负数都按「未设置」处理。 */
    private fun num(sb: StringBuilder, name: String, value: Int) {
        if (value <= 0) return
        sb.append("  <").append(name).append('>')
            .append(value)
            .append("</").append(name).append(">\n")
    }

    /** 只给了数量时补出空的 `<Page>`：这样再 parse 回来 count 不会丢。 */
    private fun pages(sb: StringBuilder, count: Int) {
        if (count <= 0) return
        sb.append("  <Pages>\n")
        for (i in 0 until count) {
            sb.append("    <Page Image=\"").append(i).append("\" />\n")
        }
        sb.append("  </Pages>\n")
    }

    /**
     * XML 里 `&` 和 `<` 必须转义；`>` `"` `'` 在文本节点里其实可省，
     * 但一起转义后，不管下游用 DOM、正则还是人工肉眼读，都不会把内容误认成标签。
     *
     * 逐字符扫一遍而不是链式 `replace`：链式写法要求 `&` 一定排第一，
     * 否则刚生成的 `&lt;` 会被再转成 `&amp;lt;`，这种顺序依赖迟早被改坏。
     */
    private fun escape(s: String): String {
        val sb = StringBuilder(s.length + 16)
        for (c in s) {
            when (c) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }
}
