package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [Backup.restoreSummaryText] 的纯 JVM 测试：下载待办行的出现 / 条数口径，
 * 以及锁定态不报具体数字、0 条整行省略。
 */
class BackupRestoreSummaryTest {

    private fun result(
        sources: Int = 2,
        subs: Int = 1,
        index: Int = 4,
        prefs: Int = 10,
        missing: Int = 0,
        downloadQueue: Int = 0,
    ) = Backup.Result(sources, subs, index, prefs, missing = missing, downloadQueue = downloadQueue)

    @Test
    fun noDownloadQueue_doesNotShowLine() {
        val text = Backup.restoreSummaryText(result(), unlocked = true)
        assertFalse("无待办时不出现下载待办行", text.contains("下载待办"))
    }

    @Test
    fun unlocked_showsDownloadQueueCount() {
        val text = Backup.restoreSummaryText(result(downloadQueue = 3), unlocked = true)
        assertTrue("有待办时上屏条数", text.contains("下载待办 3 条已恢复"))
    }

    @Test
    fun locked_doesNotRevealDownloadQueueCount() {
        val text = Backup.restoreSummaryText(result(downloadQueue = 3), unlocked = false)
        assertTrue("锁定态仍提示待办已恢复", text.contains("下载待办已恢复"))
        assertFalse("锁定态不报待办条数", text.contains("3 条"))
    }

    @Test
    fun missingZero_doesNotShowMissingLine() {
        val text = Backup.restoreSummaryText(result(), unlocked = true)
        assertFalse("0 条缺失副本不显示提示", text.contains("另有"))
    }

    @Test
    fun locked_indexLineOmitsCount() {
        val unlocked = Backup.restoreSummaryText(result(index = 4), unlocked = true)
        val locked = Backup.restoreSummaryText(result(index = 4), unlocked = false)
        assertTrue("解锁态报离线副本条数", unlocked.contains("离线副本 4 本"))
        assertTrue("锁定态用笼统措辞", locked.contains("离线副本：已恢复"))
        assertFalse("锁定态不报离线副本条数", locked.contains("4 本"))
    }

    // ---------- 备份保存成功提示（体积分级）----------

    @Test
    fun savedMessage_underOneKbShowsBytes() {
        assertEquals("备份已保存（512 B）", Backup.savedMessage(512L))
    }

    @Test
    fun savedMessageShowsKbAndMb() {
        assertEquals("备份已保存（2 KB）", Backup.savedMessage(2048L))
        assertEquals("备份已保存（1.0 MB）", Backup.savedMessage(1048576L))
    }
}
