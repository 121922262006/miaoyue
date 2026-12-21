package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/**
 * 更新包「复用已下载文件」的校验判据。
 *
 * 2026-12-20 真机实测：授权「安装未知应用」后回来点版本，旧代码把已校验的
 * 27MB 包清掉、逼用户重下。修法是不清包直接复用，但复用前必须做完整校验 ——
 * 否则旧版本包若与新包大小恰好相同，会被当成已下载装成旧版本。这里锁住
 * 「同大小但内容不同必须判否」这条边界。
 */
class UpdateDownloaderTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun sha(b: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun write(name: String, bytes: ByteArray): File =
        tmp.newFile(name).apply { writeBytes(bytes) }

    @Test
    fun matchesWhenSizeAndDigestAgree() {
        val bytes = "fake-but-correct-apk-bytes".toByteArray()
        val f = write("app-x86_64-release.apk", bytes)
        val asset = UpdateChecker.Apk(f.name, "https://example.test", bytes.size.toLong(), sha(bytes))
        assertTrue(UpdateDownloader.contentMatches(f, asset))
    }

    @Test
    fun digestIsCaseInsensitive() {
        val bytes = "abc".toByteArray()
        val f = write("app-arm64-v8a-release.apk", bytes)
        val asset = UpdateChecker.Apk(f.name, "https://example.test", 3, sha(bytes).uppercase())
        assertTrue(UpdateDownloader.contentMatches(f, asset))
    }

    @Test
    fun rejectsSameSizeButDifferentContent() {
        // 旧包与新包大小完全相同、内容不同 —— 只比大小的旧实现会误判为已下载
        val old = "AAAAAAAAAAAAAAAA".toByteArray()
        val new = "BBBBBBBBBBBBBBBB".toByteArray()
        check(old.size == new.size)
        val f = write("app-x86_64-release.apk", old)
        val asset = UpdateChecker.Apk(f.name, "https://example.test", new.size.toLong(), sha(new))
        assertFalse(UpdateDownloader.contentMatches(f, asset))
    }

    @Test
    fun rejectsWrongSize() {
        val bytes = "apk".toByteArray()
        val f = write("app-x86_64-release.apk", bytes)
        val asset = UpdateChecker.Apk(f.name, "https://example.test", 999, sha(bytes))
        assertFalse(UpdateDownloader.contentMatches(f, asset))
    }

    @Test
    fun missingFileIsNotReady() {
        val f = File(tmp.root, "missing.apk")
        val asset = UpdateChecker.Apk(f.name, "https://example.test", 0, "")
        assertFalse(UpdateDownloader.contentMatches(f, asset))
    }

    @Test
    fun fallsBackToSizeWhenNoDigestProvided() {
        // 资产没给 sha256 时退回只看大小（兼容旧 Release body）
        val bytes = "no-digest".toByteArray()
        val f = write("app-x86_64-release.apk", bytes)
        val asset = UpdateChecker.Apk(f.name, "https://example.test", bytes.size.toLong(), "")
        assertTrue(UpdateDownloader.contentMatches(f, asset))
    }

    @Test
    fun fmtBytesUsesCommonSizeFormat() {
        // 大小文案与 Fmt.bytes 全站口径一致：B / KB 整数截断 / MB 一位小数
        assertEquals("0 B", UpdateDownloader.fmtBytes(0))
        assertEquals("1023 B", UpdateDownloader.fmtBytes(1023))
        assertEquals("1 KB", UpdateDownloader.fmtBytes(1024))
        assertEquals("2 KB", UpdateDownloader.fmtBytes(2048))
        assertEquals("1.0 MB", UpdateDownloader.fmtBytes(1024L * 1024))
    }
}
