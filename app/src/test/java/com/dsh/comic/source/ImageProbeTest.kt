package com.dsh.comic.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R74 / B-05：网络诊断探针的纯逻辑契约（不发真实请求，只测判定 / 文案 / 头处理）。
 *
 * 为什么值得测：探针的产出是「给人看的判定」。如果判定写反了（防盗链说成可访问、
 * 网络不可达说成 403），用户会照着错误的方向去改书源 / 改网络，比没有诊断更糟。
 */
class ImageProbeTest {

    private fun img(code: Int = 200, ct: String? = "image/jpeg", hex: String = "ffd8ffe000104a46", len: Int = 12, ms: Long = 30) =
        ImageProbe.Attempt(withReferer = true, code = code, contentType = ct, headHex = hex, headLen = len, ms = ms)

    private fun err(withRef: Boolean, msg: String = "SocketTimeoutException:timeout") =
        ImageProbe.Attempt(withReferer = withRef, code = 0, error = msg, ms = 8000)

    // ---------------- hexHead ----------------

    @Test
    fun `hexHead 输出小写两位十六进制并按上限截断`() {
        val b = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x00, 0x0A, 0x7F)
        assertEquals("ffd8000a7f", ImageProbe.hexHead(b, 16))
        assertEquals("ffd8", ImageProbe.hexHead(b, 2))
        assertEquals("", ImageProbe.hexHead(b, 0))
        assertEquals("", ImageProbe.hexHead(ByteArray(0), 16))
        assertEquals("负数按无符号字节处理", "80", ImageProbe.hexHead(byteArrayOf(0x80.toByte()), 16))
    }

    // ---------------- looksLikeImage ----------------

    @Test
    fun `Content-Type 是 image 开头直接算图`() {
        assertTrue(ImageProbe.looksLikeImage("image/jpeg", ""))
        assertTrue(ImageProbe.looksLikeImage("IMAGE/WebP", ""))
        assertTrue(ImageProbe.looksLikeImage("image/png; charset=binary", ""))
    }

    @Test
    fun `Content-Type 缺失或不准时按图片魔数兜底`() {
        assertTrue(ImageProbe.looksLikeImage(null, "ffd8ffe0"))
        assertTrue(ImageProbe.looksLikeImage("application/octet-stream", "89504e470d0a1a0a"))
        assertTrue(ImageProbe.looksLikeImage("text/plain", "474946383961"))
        assertTrue(ImageProbe.looksLikeImage("", "52494646"))
        assertTrue(ImageProbe.looksLikeImage("", "424d0000"))
        assertFalse(ImageProbe.looksLikeImage("text/html; charset=utf-8", "3c68746d6c3e"))
        assertFalse(ImageProbe.looksLikeImage(null, ""))
        assertFalse(ImageProbe.looksLikeImage("application/json", "7b226572726f72"))
    }

    // ---------------- Range 口径 ----------------

    @Test
    fun `206 带 Content-Range 才算真正按 Range 返回`() {
        assertTrue(ImageProbe.rangeHonored(206, "bytes 0-31/12000"))
        assertTrue(ImageProbe.rangeHonored(206, "BYTES 0-31/12000"))
        assertFalse(ImageProbe.rangeHonored(206, null))
        assertFalse(ImageProbe.rangeHonored(200, "bytes 0-31/12000"))
        assertFalse(ImageProbe.rangeHonored(416, "bytes */12000"))
    }

    @Test
    fun `Range 退化说明覆盖 416 与 200 两种情况`() {
        assertEquals("", ImageProbe.rangeNote(206, "bytes 0-31/12000"))
        assertEquals("", ImageProbe.rangeNote(0, null))
        assertEquals("", ImageProbe.rangeNote(403, null))
        assertTrue(ImageProbe.rangeNote(416, "bytes */12000").contains("416"))
        assertTrue(ImageProbe.rangeNote(416, "bytes */12000").contains("退化"))
        assertTrue(ImageProbe.rangeNote(200, null).contains("忽略 Range"))
        assertTrue(ImageProbe.rangeNote(200, null).contains("未下载整图"))
        assertTrue(ImageProbe.rangeNote(206, null).contains("缺 Content-Range"))
    }

    // ---------------- classify ----------------

    @Test
    fun `classify 区分可访问 防盗链 404 非图片与网络错误`() {
        assertTrue(ImageProbe.classify(img()).startsWith("可访问"))
        assertTrue(ImageProbe.classify(img(code = 403, ct = "text/html", hex = "3c68746d", len = 4)).contains("403"))
        assertTrue(ImageProbe.classify(img(code = 403, ct = "text/html", hex = "3c68746d", len = 4)).contains("防盗链"))
        assertTrue(ImageProbe.classify(img(code = 404, ct = null, hex = "", len = 0)).contains("不存在"))
        assertTrue(ImageProbe.classify(img(code = 410, ct = null, hex = "", len = 0)).contains("不存在"))
        assertTrue(ImageProbe.classify(img(code = 200, ct = "text/html", hex = "3c68746d", len = 4)).contains("非图片内容"))
        assertTrue(ImageProbe.classify(img(code = 200, ct = "text/html", hex = "3c68746d", len = 4)).contains("text/html"))
        assertTrue(ImageProbe.classify(img(code = 200, hex = "", len = 0)).contains("响应为空"))
        assertTrue(ImageProbe.classify(img(code = 416, ct = null, hex = "", len = 0)).contains("416"))
        assertTrue(ImageProbe.classify(img(code = 500, ct = null, hex = "", len = 0)).contains("HTTP 500"))
        assertTrue(ImageProbe.classify(err(true)).startsWith("请求失败"))
        assertTrue(ImageProbe.classify(err(true)).contains("SocketTimeoutException"))
    }

    // ---------------- usable / verdict ----------------

    @Test
    fun `usable 要求 2xx 有字节且像图片`() {
        assertTrue(ImageProbe.usable(img()))
        assertFalse("403 不算可用", ImageProbe.usable(img(code = 403)))
        assertFalse("有状态没字节不算可用", ImageProbe.usable(img(len = 0, hex = "")))
        assertFalse("2xx 但返回 HTML 不算可用", ImageProbe.usable(img(ct = "text/html", hex = "3c68746d", len = 4)))
        assertFalse("异常不算可用", ImageProbe.usable(err(true)))
    }

    @Test
    fun `两次都可用判定 OK 没有 Referer 可对比时单次通过也 OK`() {
        assertEquals(ImageProbe.Verdict.OK, ImageProbe.verdict(img(), img(ct = "image/jpeg").copy(withReferer = false)))
        assertEquals("无 Referer 可对比：单次可用即 OK", ImageProbe.Verdict.OK, ImageProbe.verdict(img(), null))
    }

    @Test
    fun `仅带 Referer 可用判定为防盗链`() {
        val noRef = img(code = 403, ct = "text/html", hex = "3c68746d", len = 4).copy(withReferer = false)
        assertEquals(ImageProbe.Verdict.REFERER_REQUIRED, ImageProbe.verdict(img(), noRef))
        assertTrue(ImageProbe.verdictLabel(ImageProbe.Verdict.REFERER_REQUIRED).contains("防盗链"))
    }

    @Test
    fun `带 Referer 被拒而不带可用判定为 Referer 写错`() {
        val noRef = img().copy(withReferer = false)
        val withRefBad = img(code = 403, ct = "text/html", hex = "3c68746d", len = 4)
        assertEquals(ImageProbe.Verdict.NO_REFERER_ONLY, ImageProbe.verdict(withRefBad, noRef))
        assertTrue(ImageProbe.verdictLabel(ImageProbe.Verdict.NO_REFERER_ONLY).contains("不带 Referer"))
    }

    @Test
    fun `两次都不可用按是否拿到 HTTP 响应区分 BLOCKED 与 NETWORK_ERROR`() {
        val b403 = img(code = 403, ct = "text/html", hex = "3c68746d", len = 4)
        assertEquals(ImageProbe.Verdict.BLOCKED, ImageProbe.verdict(b403, b403.copy(withReferer = false)))
        assertEquals(ImageProbe.Verdict.BLOCKED, ImageProbe.verdict(err(true), b403.copy(withReferer = false)))
        assertEquals(ImageProbe.Verdict.NETWORK_ERROR, ImageProbe.verdict(err(true), err(false)))
        assertEquals(ImageProbe.Verdict.NETWORK_ERROR, ImageProbe.verdict(err(true), null))
        // 超时 + 403：拿到过响应 → 不算网络不可达
        assertEquals(ImageProbe.Verdict.BLOCKED, ImageProbe.verdict(err(true), b403.copy(withReferer = false)))
    }

    // ---------------- 头处理 ----------------

    @Test
    fun `refererOf 与 stripReferer 大小写不敏感`() {
        val h = mapOf("User-Agent" to "UA", "referer" to "https://a.example/ch/1", "Accept" to "image/*")
        assertEquals("https://a.example/ch/1", ImageProbe.refererOf(h))
        assertEquals("空 Referer 视为没有", null, ImageProbe.refererOf(mapOf("Referer" to "  ", "UA" to "x")))
        assertEquals(null, ImageProbe.refererOf(mapOf("UA" to "x")))
        val stripped = ImageProbe.stripReferer(h)
        assertFalse(stripped.keys.any { it.equals("Referer", true) })
        assertEquals("UA", stripped["User-Agent"])
        assertEquals("https://a.example/ch/1", h["referer"])
    }

    // ---------------- describe / logLine ----------------

    @Test
    fun `describe 给出判定 地址与两次探测明细`() {
        val noRef = img(code = 403, ct = "text/html", hex = "3c68746d", len = 4).copy(withReferer = false, ms = 55)
        val t = ImageProbe.describe("https://img.example/1.jpg", img(), noRef)
        assertTrue(t.contains("判定：防盗链"))
        assertTrue(t.contains("地址：https://img.example/1.jpg"))
        assertTrue(t.contains("带 Referer：可访问"))
        assertTrue(t.contains("不带 Referer：被拒"))
        assertTrue(t.contains("30ms"))
        // 没有参考头时说明未探测第二次
        val t2 = ImageProbe.describe("https://img.example/2.jpg", img(), null)
        assertTrue(t2.contains("未探测"))
        assertTrue(t2.contains("判定：可访问"))
    }

    @Test
    fun `describe 在 Range 被忽略时标注未下载整图`() {
        val a = img(code = 200, ct = "image/jpeg").copy(contentRange = null, acceptRanges = "bytes")
        val t = ImageProbe.describe("https://img.example/3.jpg", a, null)
        assertTrue(t.contains("忽略 Range"))
        assertTrue(t.contains("Accept-Ranges=bytes"))
    }

    @Test
    fun `logLine 单行留痕带判定且不超过 200 字`() {
        val noRef = img(code = 403, ct = "text/html", hex = "3c68746d", len = 4).copy(withReferer = false)
        val line = ImageProbe.logLine("https://img.example/" + "x".repeat(300) + ".jpg", img(), noRef)
        assertTrue(line.startsWith("[REFERER_REQUIRED]"))
        assertTrue(line.contains("带Ref=200"))
        assertTrue(line.contains("无Ref=403"))
        assertFalse("不能带换行", line.contains("\n"))
        assertTrue("FailureLog 单条上限 200", line.length <= 200)
        // 无第二次探测时不写 无Ref
        val l2 = ImageProbe.logLine("https://img.example/a.jpg", img(), null)
        assertTrue(l2.startsWith("[OK]"))
        assertFalse(l2.contains("无Ref"))
    }
}
