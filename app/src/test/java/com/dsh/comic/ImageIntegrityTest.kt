package com.dsh.comic

import com.dsh.comic.source.DownloadReceipts
import com.dsh.comic.source.ImageIntegrity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R41 / A-05：下载图片完整性判定（尾标记 + 头部尺寸）与下载回执纯逻辑。
 */
class ImageIntegrityTest {

    private fun bytes(vararg parts: Any): ByteArray {
        val out = ArrayList<Byte>()
        for (p in parts) when (p) {
            is Int -> out.add(p.toByte())
            is ByteArray -> p.forEach { out.add(it) }
            is String -> p.toByteArray(Charsets.ISO_8859_1).forEach { out.add(it) }
            else -> error("unsupported")
        }
        return out.toByteArray()
    }

    private fun le32(v: Long) = byteArrayOf(
        (v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(),
        ((v shr 16) and 0xFF).toByte(), ((v shr 24) and 0xFF).toByte(),
    )

    private fun be16(v: Int) = byteArrayOf(((v shr 8) and 0xFF).toByte(), (v and 0xFF).toByte())

    private fun be32(v: Int) = byteArrayOf(((v shr 24) and 0xFF).toByte(), ((v shr 16) and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(), (v and 0xFF).toByte())

    private fun jpeg(): ByteArray = bytes(
        0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10,
        ByteArray(14) { 0 },
        0xFF, 0xC0, 0x00, 0x11, 0x08, 0x00, 0x10, 0x00, 0x10,
        0x03, 0x01, 0x22, 0x00, 0x02, 0x11, 0x01, 0x03, 0x11, 0x01,
        0xFF, 0xD9,
    )

    private fun png(): ByteArray = bytes(
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
        le32(13), "IHDR", be32(8), be32(8),
        ByteArray(13) { 0 }, le32(0),
        le32(0), "IEND", byteArrayOf(0xAE.toByte(), 0x42, 0x60, 0x82.toByte()),
    )

    private fun gif(): ByteArray = bytes(
        "GIF89a", byteArrayOf(1, 0, 1, 0), ByteArray(4) { 0 }, 0x3B,
    )

    private fun webp(total: Int = 40): ByteArray {
        val b = ByteArray(total)
        "RIFF".toByteArray().copyInto(b, 0)
        le32((total - 8).toLong()).copyInto(b, 4)
        "WEBP".toByteArray().copyInto(b, 8)
        "VP8 ".toByteArray().copyInto(b, 12)
        le32((total - 20).toLong()).copyInto(b, 16)
        b[23] = 0x9D.toByte(); b[24] = 0x01; b[25] = 0x2A
        b[26] = 0x10; b[27] = 0x00; b[28] = 0x10; b[29] = 0x00
        return b
    }

    private fun bmp(declared: Int = 30): ByteArray {
        val b = ByteArray(30)
        "BM".toByteArray().copyInto(b, 0)
        le32(declared.toLong()).copyInto(b, 2)
        le32(1).copyInto(b, 18)
        le32(1).copyInto(b, 22)
        return b
    }

    @Test
    fun completeJpegPngGifWebpBmpAreAccepted() {
        assertEquals(ImageIntegrity.Verdict.OK, ImageIntegrity.check(jpeg()))
        assertEquals(ImageIntegrity.Verdict.OK, ImageIntegrity.check(png()))
        assertEquals(ImageIntegrity.Verdict.OK, ImageIntegrity.check(gif()))
        assertEquals(ImageIntegrity.Verdict.OK, ImageIntegrity.check(webp()))
        assertEquals(ImageIntegrity.Verdict.OK, ImageIntegrity.check(bmp()))
        assertTrue(ImageIntegrity.isCompleteImage(jpeg()))
    }

    @Test
    fun truncatedJpegIsRejected() {
        val full = jpeg()
        val cut = full.copyOf(full.size - 2)
        assertEquals(ImageIntegrity.Verdict.TRUNCATED, ImageIntegrity.check(cut))
        assertFalse(ImageIntegrity.isCompleteImage(cut))
    }

    @Test
    fun truncatedPngGifWebpBmpAreRejected() {
        val p = png()
        assertEquals(ImageIntegrity.Verdict.TRUNCATED, ImageIntegrity.check(p.copyOf(p.size - 5)))
        val g = gif()
        assertEquals(ImageIntegrity.Verdict.TRUNCATED, ImageIntegrity.check(g.copyOf(g.size - 1)))
        assertEquals(ImageIntegrity.Verdict.TRUNCATED, ImageIntegrity.check(webp(40).copyOf(20)))
        // 声明长度比实际字节大：半截
        assertEquals(ImageIntegrity.Verdict.TRUNCATED, ImageIntegrity.check(bmp(declared = 100)))
    }

    @Test
    fun emptyAndHtmlErrorPageAreRejected() {
        assertEquals(ImageIntegrity.Verdict.EMPTY, ImageIntegrity.check(ByteArray(0)))
        assertEquals(
            ImageIntegrity.Verdict.UNKNOWN_FORMAT,
            ImageIntegrity.check("<html><body>403 Forbidden</body></html>".toByteArray()),
        )
    }

    @Test
    fun jpegTrailingZeroPaddingStillAccepted() {
        val full = jpeg()
        val padded = full + ByteArray(4) { 0 }
        assertEquals(ImageIntegrity.Verdict.OK, ImageIntegrity.check(padded))
    }

    @Test
    fun badDimensionsRejected() {
        // SOF 里宽高为 0
        val broken = bytes(
            0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10,
            ByteArray(14) { 0 },
            0xFF, 0xC0, 0x00, 0x11, 0x08, 0x00, 0x00, 0x00, 0x00,
            0xFF, 0xD9,
        )
        assertEquals(ImageIntegrity.Verdict.BAD_DIMENSIONS, ImageIntegrity.check(broken))
    }

    // - ----- ----- ----- 回执 - ----- ----- -----

    @Test
    fun receiptEncodeDecodeRoundTrip() {
        val book = DownloadReceipts.Book(
            complete = true,
            pages = listOf(
                DownloadReceipts.Page("00000.jpg", DownloadReceipts.urlHash("https://x/1.jpg"), 1234L),
                DownloadReceipts.Page("00001.jpg", DownloadReceipts.urlHash("https://x/2.jpg"), 5678L),
            ),
        )
        val back = DownloadReceipts.decode(DownloadReceipts.encode(book))
        assertEquals(book, back)
    }

    @Test
    fun receiptDecodeToleratesBadJsonAndDirtyEntries() {
        assertEquals(DownloadReceipts.Book(), DownloadReceipts.decode("not json"))
        val dirty = """{"version":1,"complete":false,"pages":[{"name":"","urlHash":"h","size":1},{"name":"00000.jpg","urlHash":"h","size":0},{"name":"00001.jpg","urlHash":"h","size":9}]}"""
        val back = DownloadReceipts.decode(dirty)
        assertEquals(1, back.pages.size)
        assertEquals("00001.jpg", back.pages[0].name)
    }

    @Test
    fun receiptsDoNotStoreRawUrl() {
        val url = "https://cdn.example.com/secret-token-abc/000.jpg?sign=xyz"
        val json = DownloadReceipts.encode(
            DownloadReceipts.Book(true, listOf(DownloadReceipts.Page("00000.jpg", DownloadReceipts.urlHash(url), 10L)))
        )
        assertFalse("回执不得明文保存原始 URL", json.contains("secret-token"))
        assertFalse(json.contains("sign=xyz"))
    }

    @Test
    fun receiptMatchesRequiresNameHashLengthAndExistingFile() {
        val tmp = File.createTempFile("receipt", ".jpg")
        try {
            tmp.writeBytes(ByteArray(10) { 1 })
            val url = "https://x/1.jpg"
            val ok = DownloadReceipts.Page(tmp.name, DownloadReceipts.urlHash(url), 10L)
            assertTrue(DownloadReceipts.matches(tmp, ok, url))
            assertFalse("URL 变了不复用", DownloadReceipts.matches(tmp, ok, "https://x/2.jpg"))
            assertFalse("长度不符不复用", DownloadReceipts.matches(tmp, ok.copy(size = 11L), url))
            assertFalse("无回执不复用", DownloadReceipts.matches(tmp, null, url))
            tmp.delete()
            assertFalse("文件不存在不复用", DownloadReceipts.matches(tmp, ok, url))
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun pageNameKeepsLegacyFiveDigitJpgFormat() {
        assertEquals("00000.jpg", SourceEngine.pageName(0))
        assertEquals("00012.jpg", SourceEngine.pageName(12))
    }
}