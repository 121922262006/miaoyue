package com.dsh.comic

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [Backup.downloadQueueJson] / [Backup.downloadQueueRecords] 的纯 JVM 测试：
 * 编解码往返、脏记录（缺字段 / 未知状态 / 非在途）过滤。
 *
 * 老备份缺 `downloadQueue` 段的容错在 [Backup.importJson] 的 `optJSONArray(...)?.let`
 * 空安全分支上，需要 Context 走设备集成验证；这里只覆盖不依赖文件的解析与拼装。
 */
class BackupDownloadQueueTest {

    private fun record(
        sourceId: String = "src-a",
        bookTitle: String = "书A",
        chapterUrl: String = "/c1",
        chapterTitle: String = "第1话",
        state: DownloadQueue.State = DownloadQueue.State.QUEUED,
    ) = DownloadQueuePersist.Record(sourceId, bookTitle, chapterUrl, chapterTitle, state)

    @Test
    fun encodeDecode_roundTrip() {
        val src = listOf(
            record(),
            record(sourceId = "src-b", chapterUrl = "/c2", chapterTitle = "第2话", state = DownloadQueue.State.RUNNING),
        )
        val back = Backup.downloadQueueRecords(Backup.downloadQueueJson(src))
        assertEquals(src, back)
    }

    @Test
    fun decode_dropsDirtyAndNonPending() {
        val arr = JSONArray(
            """[
            {"sourceId":"src-a","chapterUrl":"/c1","bookTitle":"书A","chapterTitle":"第1话","state":"QUEUED"},
            {"chapterUrl":"/c2","state":"QUEUED"},
            {"sourceId":"src-b","state":"QUEUED"},
            {"sourceId":"src-c","chapterUrl":"/c4","state":"DONE"},
            {"sourceId":"src-d","chapterUrl":"/c5","state":"ZZZ"},
            "not-an-object"
        ]"""
        )
        val out = Backup.downloadQueueRecords(arr)
        assertEquals(1, out.size)
        assertEquals("src-a", out[0].sourceId)
        assertEquals("/c1", out[0].chapterUrl)
    }

    @Test
    fun decode_emptyArrayIsEmpty() {
        assertTrue(Backup.downloadQueueRecords(JSONArray("[]")).isEmpty())
    }

    @Test
    fun encode_emptyListIsEmpty() {
        assertTrue(Backup.downloadQueueJson(emptyList()).length() == 0)
    }

    @Test
    fun filterPresentSources_emptySourceIds_filtersAll() {
        val src = listOf(record(), record(sourceId = "src-b", chapterUrl = "/c2"))
        assertTrue(Backup.filterPresentSources(src, emptySet()).isEmpty())
    }

    @Test
    fun filterPresentSources_partialHit_keepsPresentAndOrder() {
        val src = listOf(
            record(sourceId = "src-a", chapterUrl = "/c1"),
            record(sourceId = "src-b", chapterUrl = "/c2"),
            record(sourceId = "src-a", chapterUrl = "/c3"),
        )
        val out = Backup.filterPresentSources(src, setOf("src-a"))
        assertEquals(2, out.size)
        assertEquals("/c1", out[0].chapterUrl)
        assertEquals("/c3", out[1].chapterUrl)
    }

    @Test
    fun filterPresentSources_allPresent_keepsOrder() {
        val src = listOf(
            record(sourceId = "src-a", chapterUrl = "/c1"),
            record(sourceId = "src-b", chapterUrl = "/c2"),
        )
        val out = Backup.filterPresentSources(src, setOf("src-a", "src-b"))
        assertEquals(src, out)
    }
}
