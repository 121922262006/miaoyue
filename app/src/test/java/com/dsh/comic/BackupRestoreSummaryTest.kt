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

    @Test
    fun zeroCountLinesAreOmitted() {
        val text = Backup.restoreSummaryText(
            result(sources = 0, subs = 0, index = 0, prefs = 0),
            unlocked = true,
        )
        assertFalse("0 个书源行省略", text.contains("书源 0"))
        assertFalse("0 条订阅行省略", text.contains("订阅 0"))
        assertFalse("0 本离线副本行省略", text.contains("离线副本 0"))
        assertFalse("0 项偏好行省略", text.contains("偏好 0"))
        assertTrue("保留重启提示", text.contains("重启一次 App"))
    }

    @Test
    fun partialZeroCountOnlyOmitsZeroLines() {
        val text = Backup.restoreSummaryText(
            result(sources = 2, subs = 0, index = 0, prefs = 10),
            unlocked = true,
        )
        assertTrue("非零书源上屏", text.contains("书源 2 个"))
        assertTrue("非零偏好上屏", text.contains("偏好 10 项"))
        assertFalse("零订阅行省略", text.contains("订阅"))
        assertFalse("零离线副本行省略", text.contains("离线副本"))
    }

    @Test
    fun locked_emptyIndexOmitsOfflineCopyLine() {
        val text = Backup.restoreSummaryText(
            result(sources = 1, subs = 1, index = 0),
            unlocked = false,
        )
        assertFalse("锁定态且无副本时不显示离线副本行", text.contains("离线副本"))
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
