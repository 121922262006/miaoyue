package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

/**
 * 备份文件读取的大小上限（恢复入口的自我保护）。
 *
 * 用户是从系统文件选择器里挑文件的，挑错是常态（视频/大图/APK）。
 * 没有上限的话，几百 MB 的文件会被整个读进内存。
 */
class BackupReadTest {

    @Test
    fun readsNormalBackup() {
        val json = """{"version":1,"prefs":{}}"""
        assertEquals(json, Backup.readBackupText(ByteArrayInputStream(json.toByteArray())))
    }

    @Test
    fun readsEmptyStreamAsEmptyString() {
        assertEquals("", Backup.readBackupText(ByteArrayInputStream(ByteArray(0))))
    }

    @Test
    fun rejectsFilesOverTheLimit() {
        val big = ByteArray(3000) { 'x'.code.toByte() }
        assertNull("超过上限必须拒绝，而不是读进内存", Backup.readBackupText(ByteArrayInputStream(big), maxBytes = 2000))
    }

    @Test
    fun acceptsExactlyAtTheLimit() {
        val exact = ByteArray(2000) { 'y'.code.toByte() }
        assertEquals(2000, Backup.readBackupText(ByteArrayInputStream(exact), maxBytes = 2000)?.length)
    }

    @Test
    fun handlesUtf8MultibyteContent() {
        val s = """{"title":"漫画 备份"}"""
        assertEquals(s, Backup.readBackupText(ByteArrayInputStream(s.toByteArray(Charsets.UTF_8))))
    }

    @Test
    fun propagatesIoErrorsSoCallerCanReport() {
        val broken = object : InputStream() {
            override fun read(): Int = throw IOException("磁盘读失败")
        }
        val threw = runCatching { Backup.readBackupText(broken) }.isFailure
        org.junit.Assert.assertTrue("IO 错误应当抛给调用方处理", threw)
    }
}
