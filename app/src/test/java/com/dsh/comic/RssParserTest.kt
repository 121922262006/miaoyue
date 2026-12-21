package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * RSS 解析里的**纯逻辑**部分：HTML 清洗、相对时间、日期解析。
 *
 * `parse()` 本体用 `android.util.Xml`（JVM 里是桩）没法单测，但真正容易悄悄出错的是这几块：
 * 去标签的正则、多种日期格式、相对时间的边界。它们错了不会崩，只会让订阅列表显示成乱码/空白。
 *
 * `FeedCollector` 状态机脱离 XML 解析器，下面的 Atom 变体用例直接投喂事件序列，
 * 不依赖网络与落盘。
 */
class RssParserTest {

    /** 便捷驱动器：投喂扁平的 (type, name, href?, rel?) 事件序列；"t" 事件带文本。 */
    private fun collect(vararg events: Array<String>): Feed {
        val c = RssParser.FeedCollector()
        for (e in events) {
            when (e[0]) {
                "s" -> c.onStart(e[1], e.getOrNull(2), e.getOrNull(3))
                "t" -> c.onText(e[1])
                "e" -> c.onEnd(e[1])
            }
        }
        return c.finish()
    }

    // ---------------- html 清洗 ----------------

    @Test
    fun stripsTagsAndCollapsesWhitespace() {
        val s = RssParser.html("<p>hello   <b>world</b></p>")
        assertEquals("hello world", s)
    }

    @Test
    fun removesScriptAndStyleContent() {
        // 摘要里出现 <script> 的内容就是一个明显的显示 bug
        val s = RssParser.html("<div>正文<script>var a=1;<b>x</b></script>后文</div>")
        assertTrue(s.startsWith("正文"))
        assertTrue(s.endsWith("后文"))
        assertTrue("脚本内容不该出现", !s.contains("var a"))
    }

    @Test
    fun decodesCommonEntities() {
        assertEquals("a & b < c > d \"e\" 'f'", RssParser.html("a &amp; b &lt; c &gt; d &quot;e&quot; &#39;f&#39;"))
        assertEquals("x y", RssParser.html("x&nbsp;y"))
    }

    @Test
    fun decodesAposAndNumericEntities() {
        assertEquals("'", RssParser.html("&apos;"))
        assertEquals("©", RssParser.html("&#169;"))
        assertEquals("—", RssParser.html("&#x2014;"))
        assertEquals("中", RssParser.html("&#x4E2D;"))
    }

    @Test
    fun keepsInvalidNumericEntities() {
        // 零码点 / 越界码点 / 非法十六进制：保留原文，不崩、不吞字符
        assertEquals("&#0;", RssParser.html("&#0;"))
        assertEquals("&#99999999;", RssParser.html("&#99999999;"))
        assertEquals("&#xZZ;", RssParser.html("&#xZZ;"))
    }

    @Test
    fun doesNotDoubleDecodeAmpEscape() {
        // &amp;lt; 解出的 & 不能再被当成实体开头：结果应保持 &lt;，而不是变成 <
        assertEquals("&lt;", RssParser.html("&amp;lt;"))
    }

    @Test
    fun truncatesLongText() {
        val long = "字".repeat(500)
        val out = RssParser.html(long)
        assertEquals(141, out.length)          // 140 + 省略号
        assertTrue(out.endsWith("…"))
        // 短文本不该被加省略号
        assertEquals("短", RssParser.html("短"))
    }

    @Test
    fun emptyAndPlainTextAreSafe() {
        assertEquals("", RssParser.html(""))
        assertEquals("纯文本", RssParser.html("纯文本"))
        assertEquals("", RssParser.html("<p></p>"))
    }

    // ---------------- 日期解析 ----------------

    @Test
    fun parsesRssAndAtomDates() {
        // RSS 2.0 的 pubDate（RFC 822）
        assertTrue("RFC822 两种时区写法都要认", RssParser.parseDate("Tue, 10 Jun 2025 12:30:00 +0800") > 0)
        assertTrue(RssParser.parseDate("Tue, 10 Jun 2025 12:30:00 GMT") > 0)
        // Atom（RFC 3339）
        assertTrue(RssParser.parseDate("2025-06-10T12:30:00+08:00") > 0)
        assertTrue(RssParser.parseDate("2025-06-10T12:30:00Z") > 0)
        // 没有时区的裸格式
        assertTrue(RssParser.parseDate("2025-06-10 12:30:00") > 0)
    }

    @Test
    fun unparsableDateIsZeroNotCrash() {
        assertEquals(0L, RssParser.parseDate(""))
        assertEquals(0L, RssParser.parseDate("昨天"))
        assertEquals(0L, RssParser.parseDate("2025-13-45 99:99:99"))
    }

    // ---------------- 相对时间 ----------------

    @Test
    fun relTimeBoundaries() {
        val now = System.currentTimeMillis()
        assertEquals("刚刚", RssParser.relTime(now - 10_000))
        assertEquals("1 分钟前", RssParser.relTime(now - TimeUnit.MINUTES.toMillis(1)))
        assertEquals("59 分钟前", RssParser.relTime(now - TimeUnit.MINUTES.toMillis(59)))
        assertEquals("1 小时前", RssParser.relTime(now - TimeUnit.HOURS.toMillis(1)))
        assertEquals("23 小时前", RssParser.relTime(now - TimeUnit.HOURS.toMillis(23)))
        assertEquals("1 天前", RssParser.relTime(now - TimeUnit.DAYS.toMillis(1)))
        assertEquals("6 天前", RssParser.relTime(now - TimeUnit.DAYS.toMillis(6)))
    }

    @Test
    fun relTimeFallsBackToDateBeyondAWeek() {
        val old = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(30)
        val out = RssParser.relTime(old)
        assertEquals("一周以上显示具体日期", 10, out.length)   // yyyy-MM-dd
        assertTrue(out.contains("-"))
    }

    @Test
    fun relTimeHandlesZeroAndNegative() {
        // 时间解析失败是 0：不该显示成"刚刚"或"1970 年"
        assertEquals("", RssParser.relTime(0))
        assertEquals("", RssParser.relTime(-1))
    }

    // ---------------- FeedCollector：Atom 变体兜底 ----------------

    @Test
    fun atomPublishedAndUpdatedDatesAreRecognized() {
        val published = collect(
            arrayOf("s", "entry"),
            arrayOf("s", "title"), arrayOf("t", "文章"), arrayOf("e", "title"),
            arrayOf("s", "link", "https://a/1"), arrayOf("e", "link"),
            arrayOf("s", "published"), arrayOf("t", "2025-06-10T12:30:00Z"), arrayOf("e", "published"),
            arrayOf("e", "entry"),
        )
        assertTrue("Atom published 日期解析成功", published.items[0].date > 0)

        val updated = collect(
            arrayOf("s", "entry"),
            arrayOf("s", "title"), arrayOf("t", "文章"), arrayOf("e", "title"),
            arrayOf("s", "link", "https://a/2"), arrayOf("e", "link"),
            arrayOf("s", "updated"), arrayOf("t", "2025-06-10T12:30:00+08:00"), arrayOf("e", "updated"),
            arrayOf("e", "entry"),
        )
        assertTrue("Atom updated 日期解析成功", updated.items[0].date > 0)
    }

    @Test
    fun collectorDropsUnparsableDateToZero() {
        val f = collect(
            arrayOf("s", "entry"),
            arrayOf("s", "title"), arrayOf("t", "文章"), arrayOf("e", "title"),
            arrayOf("s", "pubdate"), arrayOf("t", "昨天"), arrayOf("e", "pubdate"),
            arrayOf("e", "entry"),
        )
        assertEquals("非法日期落 0，不崩", 0L, f.items[0].date)
    }

    @Test
    fun itemScopedLastBuildDateIsRecognizedAsItemDate() {
        // 口径：lastBuildDate 标准是 channel 级元数据；仅当它出现在条目作用域内时，
        // 才作为条目日期兜底。条目内 lastBuildDate 可解析出 >0 时间戳。
        val f = collect(
            arrayOf("s", "entry"),
            arrayOf("s", "title"), arrayOf("t", "文章"), arrayOf("e", "title"),
            arrayOf("s", "lastBuildDate"), arrayOf("t", "2025-06-10T12:30:00Z"), arrayOf("e", "lastBuildDate"),
            arrayOf("e", "entry"),
        )
        assertTrue("条目内 lastBuildDate 识别为条目日期", f.items[0].date > 0)
    }

    @Test
    fun channelLevelLastBuildDateDoesNotPolluteItemDate() {
        // channel 级 lastBuildDate 是 feed 元数据，不能回填条目时间参与排序：
        // feed 级同名标签落 feed 分支，条目自身缺日期时兜底 0。
        val f = collect(
            arrayOf("s", "channel"),
            arrayOf("s", "lastBuildDate"), arrayOf("t", "2025-06-10T12:30:00Z"), arrayOf("e", "lastBuildDate"),
            arrayOf("s", "entry"),
            arrayOf("s", "title"), arrayOf("t", "文章"), arrayOf("e", "title"),
            arrayOf("e", "entry"),
            arrayOf("e", "channel"),
        )
        assertEquals("channel 级时间不污染条目日期", 0L, f.items[0].date)
    }

    @Test
    fun relativeLinkResolvesAgainstFeedLink() {
        // 条目相对链接用 feed 级链接做 base 归约为绝对 URL
        val f = collect(
            arrayOf("s", "channel"),
            arrayOf("s", "link"), arrayOf("t", "https://a.com/dir/"), arrayOf("e", "link"),
            arrayOf("s", "entry"),
            arrayOf("s", "title"), arrayOf("t", "文章"), arrayOf("e", "title"),
            arrayOf("s", "link", "/post/1"), arrayOf("e", "link"),
            arrayOf("e", "entry"),
            arrayOf("e", "channel"),
        )
        assertEquals("https://a.com/post/1", f.items[0].link)
    }

    @Test
    fun atomFeedLinkHrefUsedAsBase() {
        // feed 级 Atom <link href> 作为 base：根相对路径归约到 base 域名下
        val f = collect(
            arrayOf("s", "channel"),
            arrayOf("s", "link", "https://a.com/feed/"),
            arrayOf("s", "entry"),
            arrayOf("s", "title"), arrayOf("t", "文章"), arrayOf("e", "title"),
            arrayOf("s", "link", "/post/1"), arrayOf("e", "link"),
            arrayOf("e", "entry"),
            arrayOf("e", "channel"),
        )
        assertEquals("https://a.com/post/1", f.items[0].link)
    }

    @Test
    fun selfLinkWinsOverAlternateEvenWhenLater() {
        // rel 优先级：self > alternate；alternate 排前时，后到的 self 仍胜出
        val f = collect(
            arrayOf("s", "channel"),
            arrayOf("s", "link", "https://alt.com/", "alternate"),
            arrayOf("s", "link", "https://self.com/feed/", "self"),
            arrayOf("s", "entry"),
            arrayOf("s", "title"), arrayOf("t", "文章"), arrayOf("e", "title"),
            arrayOf("s", "link", "/post/1"), arrayOf("e", "link"),
            arrayOf("e", "entry"),
            arrayOf("e", "channel"),
        )
        assertEquals("https://self.com/post/1", f.items[0].link)
    }

    @Test
    fun selfLinkIsNotOverwrittenByLaterAlternate() {
        // 已有 self 后，低优先级的 alternate 后续到达不覆盖
        val f = collect(
            arrayOf("s", "channel"),
            arrayOf("s", "link", "https://self.com/feed/", "self"),
            arrayOf("s", "link", "https://alt.com/", "alternate"),
            arrayOf("s", "entry"),
            arrayOf("s", "title"), arrayOf("t", "文章"), arrayOf("e", "title"),
            arrayOf("s", "link", "/post/1"), arrayOf("e", "link"),
            arrayOf("e", "entry"),
            arrayOf("e", "channel"),
        )
        assertEquals("https://self.com/post/1", f.items[0].link)
    }

    @Test
    fun alternateLinkUsedAsBaseWhenNoSelf() {
        // 只有 alternate（无 self）时，用它作为归约 base
        val f = collect(
            arrayOf("s", "channel"),
            arrayOf("s", "link", "https://alt.com/", "alternate"),
            arrayOf("s", "entry"),
            arrayOf("s", "title"), arrayOf("t", "文章"), arrayOf("e", "title"),
            arrayOf("s", "link", "/post/1"), arrayOf("e", "link"),
            arrayOf("e", "entry"),
            arrayOf("e", "channel"),
        )
        assertEquals("https://alt.com/post/1", f.items[0].link)
    }

    @Test
    fun relLessHrefUsedAsFallbackBase() {
        // 无 rel 的 href 作为兜底 base，优先级最低
        val f = collect(
            arrayOf("s", "channel"),
            arrayOf("s", "link", "https://plain.com/"),
            arrayOf("s", "entry"),
            arrayOf("s", "title"), arrayOf("t", "文章"), arrayOf("e", "title"),
            arrayOf("s", "link", "/post/1"), arrayOf("e", "link"),
            arrayOf("e", "entry"),
            arrayOf("e", "channel"),
        )
        assertEquals("https://plain.com/post/1", f.items[0].link)
    }

    @Test
    fun guidFallsBackToResolvedLink() {
        // 无显式 guid 时，兜底键用归约后的条目链接（与显示 link 一致）
        val f = collect(
            arrayOf("s", "channel"),
            arrayOf("s", "link", "https://a.com/dir/"),
            arrayOf("s", "entry"),
            arrayOf("s", "title"), arrayOf("t", "文章"), arrayOf("e", "title"),
            arrayOf("s", "link", "/post/1"), arrayOf("e", "link"),
            arrayOf("e", "entry"),
            arrayOf("e", "channel"),
        )
        val item = f.items[0]
        assertEquals("归约后的链接", "https://a.com/post/1", item.link)
        assertEquals("无 guid 时兜底为归约链接", "https://a.com/post/1", item.guid)
    }

    @Test
    fun explicitGuidIsNotReplacedByResolvedLink() {
        // 有显式 guid 时原样保留，不归约链接覆盖
        val f = collect(
            arrayOf("s", "channel"),
            arrayOf("s", "link", "https://a.com/dir/"),
            arrayOf("s", "entry"),
            arrayOf("s", "title"), arrayOf("t", "文章"), arrayOf("e", "title"),
            arrayOf("s", "guid"), arrayOf("t", "guid-1"), arrayOf("e", "guid"),
            arrayOf("s", "link", "/post/1"), arrayOf("e", "link"),
            arrayOf("e", "entry"),
            arrayOf("e", "channel"),
        )
        val item = f.items[0]
        assertEquals("链接仍按 base 归约", "https://a.com/post/1", item.link)
        assertEquals("显式 guid 原样保留", "guid-1", item.guid)
    }

    @Test
    fun multiTokenSelfAlternateRanksSelf() {
        // rel 可空白分隔多 token：含 self 即按 self 计，与 token 顺序无关
        assertEquals(3, RssParser.linkRelRank("self alternate"))
        assertEquals(3, RssParser.linkRelRank("alternate self"))
    }

    @Test
    fun multiTokenAlternateHubRanksAlternate() {
        // 不含 self、含 alternate 按 alternate 计
        assertEquals(2, RssParser.linkRelRank("alternate hub"))
    }

    @Test
    fun tokenCaseAndWhitespaceAreNormalized() {
        // 大小写与首尾空白归一后匹配
        assertEquals(3, RssParser.linkRelRank(" SELF "))
        assertEquals(2, RssParser.linkRelRank("Alternate"))
    }

    @Test
    fun emptyOrWhitespaceRelRanksOne() {
        // 无 rel / 仅空白落兜底 rank 1
        assertEquals(1, RssParser.linkRelRank(null))
        assertEquals(1, RssParser.linkRelRank(""))
        assertEquals(1, RssParser.linkRelRank("   "))
    }

    @Test
    fun unknownRelRanksOne() {
        // 其它 rel 值不识别，落兜底 rank 1
        assertEquals(1, RssParser.linkRelRank("hub"))
    }

    @Test
    fun relativeLinkWithoutFeedBaseStaysRaw() {
        // 缺 feed 级链接时，相对地址原样保留
        val f = collect(
            arrayOf("s", "entry"),
            arrayOf("s", "title"), arrayOf("t", "文章"), arrayOf("e", "title"),
            arrayOf("s", "link", "/post/1"), arrayOf("e", "link"),
            arrayOf("e", "entry"),
        )
        assertEquals("/post/1", f.items[0].link)
    }

    @Test
    fun malformedFeedBaseKeepsRawLink() {
        // base 非法时归约失败，保留原始链接，不崩
        val f = collect(
            arrayOf("s", "channel"),
            arrayOf("s", "link"), arrayOf("t", "not-a-url"), arrayOf("e", "link"),
            arrayOf("s", "entry"),
            arrayOf("s", "title"), arrayOf("t", "文章"), arrayOf("e", "title"),
            arrayOf("s", "link", "/post/1"), arrayOf("e", "link"),
            arrayOf("e", "entry"),
            arrayOf("e", "channel"),
        )
        assertEquals("/post/1", f.items[0].link)
    }

    @Test
    fun protocolRelativeLinkResolvesWithBaseProtocol() {
        // 协议相对 //host/path 按 base 协议归约
        val f = collect(
            arrayOf("s", "channel"),
            arrayOf("s", "link"), arrayOf("t", "https://a.com/dir/"), arrayOf("e", "link"),
            arrayOf("s", "entry"),
            arrayOf("s", "title"), arrayOf("t", "文章"), arrayOf("e", "title"),
            arrayOf("s", "link", "//b.com/p/1"), arrayOf("e", "link"),
            arrayOf("e", "entry"),
            arrayOf("e", "channel"),
        )
        assertEquals("https://b.com/p/1", f.items[0].link)
    }

    @Test
    fun absoluteLinkIsKeptAsIs() {
        val f = collect(
            arrayOf("s", "entry"),
            arrayOf("s", "title"), arrayOf("t", "文章"), arrayOf("e", "title"),
            arrayOf("s", "link", "https://a/1"), arrayOf("e", "link"),
            arrayOf("e", "entry"),
        )
        assertEquals("https://a/1", f.items[0].link)
    }

    @Test
    fun fieldAliasesMapToGuidSummaryContent() {
        val f = collect(
            arrayOf("s", "entry"),
            arrayOf("s", "title"), arrayOf("t", "标题"), arrayOf("e", "title"),
            arrayOf("s", "guid"), arrayOf("t", "guid-1"), arrayOf("e", "guid"),
            arrayOf("s", "summary"), arrayOf("t", "摘要文本"), arrayOf("e", "summary"),
            arrayOf("s", "encoded"), arrayOf("t", "正文文本"), arrayOf("e", "encoded"),
            arrayOf("e", "entry"),
        )
        val item = f.items[0]
        assertEquals("guid 别名映射", "guid-1", item.guid)
        assertEquals("summary 别名映射", "摘要文本", item.summary)
        assertEquals("encoded 别名映射正文", "正文文本", item.content)

        val atomId = collect(
            arrayOf("s", "entry"),
            arrayOf("s", "id"), arrayOf("t", "atom-id"), arrayOf("e", "id"),
            arrayOf("e", "entry"),
        )
        assertEquals("Atom id 别名映射 guid", "atom-id", atomId.items[0].guid)
    }

    @Test
    fun emptyFeedKeepsPlaceholderTitleAndNoItems() {
        val f = collect()
        assertEquals("空 feed 标题占位", "订阅源", f.title)
        assertTrue("空 feed 无条目", f.items.isEmpty())
    }

    @Test
    fun itemWithOnlyTitleGetsEmptyLinkAndZeroDate() {
        val f = collect(
            arrayOf("s", "entry"),
            arrayOf("s", "title"), arrayOf("t", "仅标题"), arrayOf("e", "title"),
            arrayOf("e", "entry"),
        )
        val item = f.items[0]
        assertEquals("仅标题", item.title)
        assertEquals("缺链接兜底空串", "", item.link)
        assertEquals("缺日期兜底 0", 0L, item.date)
    }
}
