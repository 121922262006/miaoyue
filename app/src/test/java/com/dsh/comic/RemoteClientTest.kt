package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

/**
 * [RemoteClient] URL 拼接 / 相对链接归约 / HTTP 日期解析纯函数契约测试（纯 JVM，不碰 Context / 网络）。
 *
 * 覆盖：`joinUrl` 空路径与绝对 http(s) 直通、首尾斜杠拼接；`absolutize` 绝对直通、
 * 相对路径归约、查询串与锚点、坏链接返 null；`parseHttpDate` RFC1123（GMT/UTC/
 * 数字偏移）、RFC850、asctime、ISO8601（字面 Z / 数字偏移 / 毫秒），首尾空白 trim，
 * 尾随非法字符 / 纯空白 / 坏串返 0。日期期望值用 GMT 日历构造，不依赖本机时区。
 */
class RemoteClientTest {

    private fun gmtMillis(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("GMT"))
        cal.clear()
        cal.set(year, month, day, hour, minute, 0)
        return cal.timeInMillis
    }

    // ============ joinUrl 拼接 ============

    @Test
    fun joinUrl_emptyPath_returnsBase() {
        assertEquals("https://a.com/dir/", RemoteClient.joinUrl("https://a.com/dir/", ""))
    }

    @Test
    fun joinUrl_absoluteHttpPassesThrough() {
        assertEquals("http://b.com/x/y", RemoteClient.joinUrl("https://a.com/dir/", "http://b.com/x/y"))
    }

    @Test
    fun joinUrl_absoluteHttpsPassesThrough() {
        assertEquals("https://b.com/x/y", RemoteClient.joinUrl("https://a.com/dir/", "https://b.com/x/y"))
    }

    @Test
    fun joinUrl_relativeWithTrailingBaseSlash() {
        assertEquals("https://a.com/dir/book/", RemoteClient.joinUrl("https://a.com/dir/", "book/"))
    }

    @Test
    fun joinUrl_relativeNoSlashEitherSide() {
        assertEquals("https://a.com/dir/book", RemoteClient.joinUrl("https://a.com/dir", "book"))
    }

    @Test
    fun joinUrl_trimBaseTrailingAndPathLeadingSlashes() {
        assertEquals("https://a.com/dir/book", RemoteClient.joinUrl("https://a.com/dir//", "//book"))
    }

    // ============ absolutize 相对链接归约 ============

    @Test
    fun absolutize_absoluteHrefPassesThrough() {
        assertEquals(
            "https://b.com/y",
            RemoteClient.absolutize("https://b.com/y", "https://a.com/dir/page.html")
        )
    }

    @Test
    fun absolutize_siblingRelativeResolvesUnderDir() {
        assertEquals(
            "https://a.com/dir/next.html",
            RemoteClient.absolutize("next.html", "https://a.com/dir/page.html")
        )
    }

    @Test
    fun absolutize_parentRelativeResolvesOneLevelUp() {
        assertEquals(
            "https://a.com/dir/other.html",
            RemoteClient.absolutize("../other.html", "https://a.com/dir/sub/page.html")
        )
    }

    @Test
    fun absolutize_queryReplacesRequestQuery() {
        assertEquals(
            "https://a.com/dir/?y=2",
            RemoteClient.absolutize("?y=2", "https://a.com/dir/?x=1")
        )
    }

    @Test
    fun absolutize_anchorKeepsDocumentPath() {
        assertEquals(
            "https://a.com/page.html#anchor",
            RemoteClient.absolutize("#anchor", "https://a.com/page.html")
        )
    }

    @Test
    fun absolutize_badRequestUrlReturnsNull() {
        assertNull(RemoteClient.absolutize("next.html", "not-a-url"))
    }

    // ============ parseHttpDate 日期解析 ============

    @Test
    fun parseHttpDate_rfc1123GmtParses() {
        val expected = gmtMillis(2024, Calendar.DECEMBER, 21, 8, 30)
        assertEquals(expected, RemoteClient.parseHttpDate("Sat, 21 Dec 2024 08:30:00 GMT"))
    }

    @Test
    fun parseHttpDate_iso8601UtcParses() {
        val expected = gmtMillis(2024, Calendar.DECEMBER, 21, 8, 30)
        assertEquals(expected, RemoteClient.parseHttpDate("2024-12-21T08:30:00Z"))
    }

    @Test
    fun parseHttpDate_emptyStringReturnsZero() {
        assertEquals(0L, RemoteClient.parseHttpDate(""))
    }

    @Test
    fun parseHttpDate_badStringReturnsZero() {
        assertEquals(0L, RemoteClient.parseHttpDate("not a date"))
    }

    @Test
    fun parseHttpDate_rfc1123NumericOffsetParses() {
        // RFC1123 数字时区偏移（+0800）由 zzz 识别，08:30+08:00 = 00:30 UTC
        val expected = gmtMillis(2024, Calendar.DECEMBER, 21, 0, 30)
        assertEquals(expected, RemoteClient.parseHttpDate("Sat, 21 Dec 2024 08:30:00 +0800"))
    }

    @Test
    fun parseHttpDate_rfc1123UtcTokenParsesAsUtc() {
        // 通用时区令牌 UTC 可被识别，按零时区换算
        val expected = gmtMillis(2024, Calendar.DECEMBER, 21, 8, 30)
        assertEquals(expected, RemoteClient.parseHttpDate("Sat, 21 Dec 2024 08:30:00 UTC"))
    }

    @Test
    fun parseHttpDate_iso8601PositiveOffsetParses() {
        // ISO8601 数字偏移 +08:00：本地 08:30 = UTC 00:30
        val expected = gmtMillis(2024, Calendar.DECEMBER, 21, 0, 30)
        assertEquals(expected, RemoteClient.parseHttpDate("2024-12-21T08:30:00+08:00"))
    }

    @Test
    fun parseHttpDate_iso8601OffsetWithMillisParses() {
        // 带毫秒的数字偏移：08:30:00.123+08:00 = UTC 00:30:00.123
        val expected = gmtMillis(2024, Calendar.DECEMBER, 21, 0, 30) + 123L
        assertEquals(expected, RemoteClient.parseHttpDate("2024-12-21T08:30:00.123+08:00"))
    }

    @Test
    fun parseHttpDate_iso8601NegativeOffsetParses() {
        // 负偏移 -05:00：本地 08:30 = UTC 13:30
        val expected = gmtMillis(2024, Calendar.DECEMBER, 21, 13, 30)
        assertEquals(expected, RemoteClient.parseHttpDate("2024-12-21T08:30:00-05:00"))
    }

    @Test
    fun parseHttpDate_surroundingWhitespaceParses() {
        // 首尾空白先 trim，合法日期照常解析
        val expected = gmtMillis(2024, Calendar.DECEMBER, 21, 8, 30)
        assertEquals(expected, RemoteClient.parseHttpDate("  Sat, 21 Dec 2024 08:30:00 GMT  "))
    }

    @Test
    fun parseHttpDate_trailingIllegalCharReturnsZero() {
        // 整串消费校验：尾随非法字符不吞，落 0
        assertEquals(0L, RemoteClient.parseHttpDate("Sat, 21 Dec 2024 08:30:00 GMT x"))
    }

    @Test
    fun parseHttpDate_blankStringReturnsZero() {
        assertEquals(0L, RemoteClient.parseHttpDate("   "))
    }

    @Test
    fun parseHttpDate_rfc850Parses() {
        // RFC 850：两位年 24 按默认 80 年滑动窗口归到 2024，GMT 08:30
        val expected = gmtMillis(2024, Calendar.DECEMBER, 21, 8, 30)
        assertEquals(expected, RemoteClient.parseHttpDate("Saturday, 21-Dec-24 08:30:00 GMT"))
    }

    @Test
    fun parseHttpDate_asctimeParses() {
        // asctime / ctime 输出形态：四位年，星期后无逗号
        val expected = gmtMillis(2024, Calendar.DECEMBER, 21, 8, 30)
        assertEquals(expected, RemoteClient.parseHttpDate("Sat Dec 21 08:30:00 2024"))
    }
}
