package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * RSS 解析里的**纯逻辑**部分：HTML 清洗、相对时间、日期解析。
 *
 * `parse()` 本体用 `android.util.Xml`（JVM 里是桩）没法单测，但真正容易悄悄出错的是这三块：
 * 去标签的正则、多种日期格式、相对时间的边界。它们错了不会崩，只会让订阅列表显示成乱码/空白。
 */
class RssParserTest {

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
}
