package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 离线副本压缩的判据与账目（纯逻辑）。
 *
 * 这些断言背后都是**真踩过的坑**（见 `ComicCompress` 的注释）：
 * 把动图当静态图压会把其余帧静默删掉、已经压过的页再压一遍纯属白跑、
 * 太小的页转完反而更大。判据错了不会崩，只会静静地毁数据或白耗电 —— 所以要钉住。
 */
class ComicCompressTest {

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    private val jpegHead = bytes(0xFF, 0xD8, 0xFF, 0xE0, 0, 0x10, 'J'.code, 'F'.code, 'I'.code, 'F'.code, 0, 0)
    private val pngHead = bytes(0x89, 'P'.code, 'N'.code, 'G'.code, 0x0D, 0x0A, 0x1A, 0x0A)
    private val webpHead = bytes('R'.code, 'I'.code, 'F'.code, 'F'.code, 0, 0, 0, 0,
        'W'.code, 'E'.code, 'B'.code, 'P'.code)
    private val gifHead = bytes('G'.code, 'I'.code, 'F'.code, '8'.code, '9'.code, 'a'.code, 0, 0)
    private val bmpHead = bytes('B'.code, 'M'.code, 0, 0)
    private val xmlHead = bytes('<'.code, '?'.code, 'x'.code, 'm'.code, 'l'.code)

    // ---------- 页头识别（离线副本里可能没有扩展名，只能按内容判）----------

    @Test
    fun sniffsFormats() {
        assertTrue(ComicCompress.isJpeg(jpegHead))
        assertTrue(ComicCompress.isPng(pngHead))
        assertTrue(ComicCompress.isWebp(webpHead))
        assertTrue(ComicCompress.isGif(gifHead))
        assertTrue(ComicCompress.isBmp(bmpHead))
        assertTrue(ComicCompress.isImage(jpegHead))
        assertFalse(ComicCompress.isImage(xmlHead))
    }

    @Test
    fun shortOrEmptyHead_isNotAnImage() {
        assertFalse(ComicCompress.isImage(ByteArray(0)))
        assertFalse(ComicCompress.isWebp(bytes('R'.code, 'I'.code, 'F'.code, 'F'.code)))   // 只有 4 字节
        assertFalse(ComicCompress.isJpeg(bytes(0xFF)))
    }

    // ---------- 该不该压 ----------

    @Test
    fun normalJpegPage_isCompressed() {
        assertEquals(
            ComicCompress.Decision.COMPRESS,
            ComicCompress.decide(300_000, jpegHead, 800L * 1200)
        )
    }

    @Test
    fun normalPngPage_isCompressed() {
        assertEquals(
            ComicCompress.Decision.COMPRESS,
            ComicCompress.decide(2_000_000, pngHead, 1400L * 2000)
        )
    }

    @Test
    fun alreadyWebp_isSkipped_soRerunIsCheap() {
        // ★ 这条就是"可中断续跑"的判据：压过的页自然跳过，不需要额外进度文件
        assertEquals(ComicCompress.Decision.SKIP_WEBP, ComicCompress.decide(300_000, webpHead, 0))
    }

    @Test
    fun gif_isNeverTouched() {
        // ★ 真踩过：多帧 GIF 只取首帧 → "省 99.5%"，其实是把动画帧全删了
        assertEquals(ComicCompress.Decision.SKIP_GIF, ComicCompress.decide(5_000_000, gifHead, 0))
        assertEquals(ComicCompress.Decision.SKIP_GIF, ComicCompress.decide(9_000, gifHead, 0))
    }

    @Test
    fun tinyPage_isSkipped() {
        assertEquals(
            ComicCompress.Decision.SKIP_SMALL,
            ComicCompress.decide(ComicCompress.MIN_BYTES - 1, jpegHead, 0)
        )
        assertEquals(
            ComicCompress.Decision.COMPRESS,
            ComicCompress.decide(ComicCompress.MIN_BYTES, jpegHead, 0)
        )
    }

    @Test
    fun hugePage_isSkippedByMemoryGuard() {
        assertEquals(
            ComicCompress.Decision.SKIP_TOO_BIG,
            ComicCompress.decide(8_000_000, jpegHead, ComicCompress.MAX_PIXELS + 1)
        )
        // 未知像素数（0）= 只看体积，内存护栏交给调用方
        assertEquals(
            ComicCompress.Decision.COMPRESS,
            ComicCompress.decide(8_000_000, jpegHead, 0)
        )
    }

    @Test
    fun nonImage_isSkipped() {
        assertEquals(ComicCompress.Decision.SKIP_NOT_IMAGE, ComicCompress.decide(999_999, xmlHead, 0))
    }

    // ---------- 账目 ----------

    @Test
    fun report_computesSavingAndRatio() {
        val r = ComicCompress.Report(pages = 100, before = 1_000_000, after = 700_000)
        assertEquals(300_000, r.saved)
        assertEquals(0.3, r.ratio(), 0.001)
        assertTrue("报告要能直接念给用户：${r.text()}", r.text().contains("省"))
    }

    @Test
    fun report_emptyIsHonest() {
        val r = ComicCompress.Report()
        assertEquals(0.0, r.ratio(), 0.0)
        assertEquals("没有需要压缩的页", r.text())
    }

    @Test
    fun report_allSkippedSaysSo() {
        val r = ComicCompress.Report(skipped = 42)
        assertTrue(r.text(), r.text().contains("跳过"))
    }

    @Test
    fun report_mentionsFailures() {
        val r = ComicCompress.Report(pages = 10, before = 100_000, after = 60_000, failed = 2)
        assertTrue(r.text(), r.text().contains("失败 2"))
    }

    @Test
    fun report_allFailedDoesNotSayNothingToCompress() {
        // 可压的页全部转码失败：必须报失败，不能落到"没有需要压缩的页"把失败藏住
        val r = ComicCompress.Report(failed = 5)
        assertTrue(r.text(), r.text().contains("失败 5 页"))
        assertFalse(r.text(), r.text().contains("没有需要压缩的页"))
    }

    @Test
    fun report_skippedAndFailedBothShownWhenNoCompressed() {
        val r = ComicCompress.Report(skipped = 4, failed = 2)
        assertTrue(r.text(), r.text().contains("跳过 4 页"))
        assertTrue(r.text(), r.text().contains("失败 2 页"))
    }

    @Test
    fun report_ratioNeverNegative() {
        // 极端：理论上不该发生（转完更大就保留原文件），但账目也不能给出负数
        val r = ComicCompress.Report(pages = 1, before = 100, after = 200)
        assertEquals(0, r.saved)
        assertEquals(0.0, r.ratio(), 0.0)
    }

    @Test
    fun estimate_mentionsHowMuchAndHow() {
        val t = ComicCompress.estimateText(10L * 1024 * 1024)
        assertTrue(t, t.contains("约省"))
        assertTrue("要说清是估算：$t", t.contains("估"))
    }

    @Test
    fun fmtHumanReadable() {
        assertEquals("512 B", ComicCompress.mb(512))
        assertEquals("2 KB", ComicCompress.mb(2048))
        assertEquals("1.0 MB", ComicCompress.mb(1048576))
        assertEquals("1.50 GB", ComicCompress.mb(1610612736L))
    }

    // ---------- 开始前扫描预估（Scan 文案 / 估算值）----------

    @Test
    fun scan_emptySaysNoOfflineCopy() {
        val s = ComicCompressor.Scan(0, 0, 0, 0, 0, 0, 0)
        assertEquals(0L, s.estimatedSaving)
        assertEquals("没有离线副本", s.text())
    }

    @Test
    fun scan_noCompressibleSaysSo() {
        val s = ComicCompressor.Scan(12, 3_000_000, 0, 0, 8, 3, 1)
        assertEquals(0L, s.estimatedSaving)
        assertEquals("12 页里没有可压的（已是 WebP / 动图 / 太小）", s.text())
    }

    @Test
    fun scan_compressibleWithSkips() {
        val s = ComicCompressor.Scan(10, 2_400_000, 6, 2_000_000, 2, 1, 1)
        assertEquals(600_000L, s.estimatedSaving)
        assertEquals("可压 6 页（共 1.9 MB），预计省 586 KB；跳过 4 页", s.text())
    }

    @Test
    fun scan_compressibleWithoutSkips() {
        val s = ComicCompressor.Scan(5, 1_048_576, 5, 1_048_576, 0, 0, 0)
        assertEquals(314_572L, s.estimatedSaving)
        assertEquals("可压 5 页（共 1.0 MB），预计省 307 KB", s.text())
    }

    /** R35：容量文案固定点号小数，不随系统区域变成逗号。 */
    @Test
    fun mbUsesDotUnderCommaLocale() {
        val old = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.GERMANY)
            assertEquals("1.4 MB", ComicCompress.mb(1_500_000L))
            assertEquals("1.42 GB", ComicCompress.mb(1_530_000_000L))
        } finally {
            java.util.Locale.setDefault(old)
        }
    }
}
