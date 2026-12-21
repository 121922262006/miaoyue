package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WebDAV 响应解析（P2-⑯）。
 *
 * 各家网盘的 multistatus 响应差异不小（命名空间前缀、URL 编码、目录自身那条、
 * 中文文件名），这些都用真实形态的样例钉住——否则"列目录"会莫名其妙多出或少掉文件。
 */
class WebDavTest {

    @Test
    fun parsesHrefsWithNamespacePrefix() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:multistatus xmlns:d="DAV:">
              <d:response>
                <d:href>/dav/miaoyue/</d:href>
                <d:propstat><d:prop><d:displayname>miaoyue</d:displayname></d:prop></d:propstat>
              </d:response>
              <d:response>
                <d:href>/dav/miaoyue/progress-abc.json</d:href>
              </d:response>
              <d:response>
                <d:href>/dav/miaoyue/progress-def.json</d:href>
              </d:response>
            </d:multistatus>
        """.trimIndent()
        val hrefs = WebDav.parseMultiStatus(xml)
        assertEquals(3, hrefs.size)
        assertEquals("miaoyue", hrefs[0])   // 目录自身那条
        assertTrue(hrefs.contains("progress-abc.json"))
    }

    @Test
    fun handlesUppercasePrefixAndNoPrefix() {
        val upper = """<D:multistatus xmlns:D="DAV:"><D:response><D:href>/dav/a.json</D:href></D:response></D:multistatus>"""
        assertEquals(listOf("a.json"), WebDav.parseMultiStatus(upper))
        val plain = """<multistatus><response><href>/dav/b.json</href></response></multistatus>"""
        assertEquals(listOf("b.json"), WebDav.parseMultiStatus(plain))
    }

    @Test
    fun decodesUrlEncodedAndChineseNames() {
        // 设备名可能是中文 → 文件名会被 URL 编码
        val xml = """<d:multistatus xmlns:d="DAV:">
            <d:response><d:href>/dav/miaoyue/progress-%E5%B0%8F%E7%B1%B3.json</d:href></d:response>
        </d:multistatus>"""
        assertEquals(listOf("progress-小米.json"), WebDav.parseMultiStatus(xml))
    }

    @Test
    fun ignoresJunkAndEmptyInput() {
        assertTrue(WebDav.parseMultiStatus(null).isEmpty())
        assertTrue(WebDav.parseMultiStatus("").isEmpty())
        assertTrue(WebDav.parseMultiStatus("<html>不是 DAV</html>").isEmpty())
        assertTrue(WebDav.parseMultiStatus("<d:href></d:href>").isEmpty())
    }

    // ---------------- 地址拼接 ----------------

    @Test
    fun dirUrlNormalisesSlashes() {
        assertEquals(
            "https://dav.jianguoyun.com/dav/miaoyue/",
            WebDav.Config("https://dav.jianguoyun.com/dav", "u", "p", "miaoyue").dirUrl
        )
        assertEquals(
            "https://x.com/dav/",
            WebDav.Config("https://x.com/dav/", "u", "p", "").dirUrl
        )
        assertEquals(
            "http://192.168.1.9:5244/dav/sub/",
            WebDav.Config("http://192.168.1.9:5244/dav/", "u", "p", "/sub/").dirUrl
        )
    }

    @Test
    fun fileUrlAppendsName() {
        val cfg = WebDav.Config("https://x.com/dav", "u", "p", "miaoyue")
        assertEquals("https://x.com/dav/miaoyue/progress-1.json", cfg.fileUrl("progress-1.json"))
    }

    // ---------------- 地址形态校验 ----------------

    private fun validate(url: String) = WebDav.Config(url, "u", "p").validate()

    @Test
    fun validate_rejectsBlankUrl() {
        assertNotNull(validate(""))
        assertNotNull(validate("   "))
    }

    @Test
    fun validate_rejectsMissingScheme() {
        assertNotNull(validate("example.com/dav"))
        assertNotNull(validate("ftp://example.com/dav/"))
    }

    @Test
    fun validate_rejectsMissingHost() {
        assertNotNull(validate("http://"))
        assertNotNull(validate("https:///dav/"))
    }

    @Test
    fun validate_acceptsValidUrls() {
        assertNull(validate("https://dav.example.com/dav/"))
        assertNull(validate("https://host/dav"))
        assertNull(validate("http://192.168.1.9:5244/dav/"))
    }

    // ---------------- 探活成功摘要 ----------------

    @Test
    fun probeOkMessageEmptyDirSaysEmpty() {
        assertEquals("连接成功，目录是空的", WebDav.probeOkMessage(0))
    }

    @Test
    fun probeOkMessageCountsFiles() {
        assertEquals("连接成功，目录里有 2 个文件", WebDav.probeOkMessage(2))
    }
}
