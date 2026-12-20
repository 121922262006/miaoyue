package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 下载队列待办持久化的纯逻辑单测：编解码往返、坏数据容错、状态归一、去重。
 *
 * 不碰 Android 上下文：[DownloadQueuePersist.load] / [DownloadQueuePersist.save]
 * 走 filesDir，这里只测不依赖文件的 encode/decode/restoreState/dedupe。
 */
class DownloadQueuePersistTest {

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
            record(state = DownloadQueue.State.QUEUED),
            record(sourceId = "src-b", chapterUrl = "/c2", chapterTitle = "第2话", state = DownloadQueue.State.RUNNING),
        )
        assertEquals(src, DownloadQueuePersist.decode(DownloadQueuePersist.encode(src)))
    }

    @Test
    fun decode_emptyAndGarbageIsSafe() {
        assertTrue("空串返回空", DownloadQueuePersist.decode("").isEmpty())
        assertTrue("坏 JSON 返回空", DownloadQueuePersist.decode("not json").isEmpty())
        assertTrue("空对象返回空", DownloadQueuePersist.decode("{}").isEmpty())
    }

    @Test
    fun decode_dropsUnknownState() {
        val json = """{"version":1,"items":[
            {"sourceId":"src-a","bookTitle":"书A","chapterUrl":"/c1","chapterTitle":"第1话","state":"ZZZ"}
        ]}"""
        assertTrue("未知状态直接丢弃", DownloadQueuePersist.decode(json).isEmpty())
    }

    @Test
    fun decode_dropsMissingRequiredFields() {
        val json = """{"version":1,"items":[
            {"bookTitle":"书A","chapterUrl":"/c1","state":"QUEUED"},
            {"sourceId":"src-a","chapterTitle":"第1话","state":"QUEUED"}
        ]}"""
        val out = DownloadQueuePersist.decode(json)
        assertTrue("缺 sourceId / chapterUrl 都丢弃", out.isEmpty())
    }

    @Test
    fun decode_toleratesMissingOptionalFields() {
        val json = """{"version":1,"items":[
            {"sourceId":"src-a","chapterUrl":"/c1","state":"QUEUED"}
        ]}"""
        val out = DownloadQueuePersist.decode(json)
        assertEquals(1, out.size)
        assertTrue("缺书名按空串容错", out[0].bookTitle.isEmpty())
        assertTrue("缺章节标题按空串容错", out[0].chapterTitle.isEmpty())
    }

    @Test
    fun decode_keepsPendingOnly() {
        val json = """{"version":1,"items":[
            {"sourceId":"src-a","chapterUrl":"/c1","chapterTitle":"第1话","state":"QUEUED"},
            {"sourceId":"src-a","chapterUrl":"/c2","chapterTitle":"第2话","state":"FAILED"},
            {"sourceId":"src-a","chapterUrl":"/c3","chapterTitle":"第3话","state":"DONE"},
            {"sourceId":"src-a","chapterUrl":"/c4","chapterTitle":"第4话","state":"CANCELED"}
        ]}"""
        val out = DownloadQueuePersist.decode(json)
        assertEquals("只有 QUEUED 进入待办", 1, out.size)
        assertEquals("/c1", out[0].chapterUrl)
    }

    @Test
    fun restoreState_runningResetsToQueued() {
        assertEquals(
            DownloadQueue.State.QUEUED,
            DownloadQueuePersist.restoreState(DownloadQueue.State.RUNNING)
        )
        assertEquals(
            DownloadQueue.State.QUEUED,
            DownloadQueuePersist.restoreState(DownloadQueue.State.QUEUED)
        )
    }

    @Test
    fun dedupe_keepsFirstBySourceAndChapterUrl() {
        val src = listOf(
            record(chapterUrl = "/c1"),
            record(chapterUrl = "/c1"),
            record(sourceId = "src-b", chapterUrl = "/c1"),
            record(chapterUrl = "/c2"),
        )
        val out = DownloadQueuePersist.dedupe(src)
        assertEquals(3, out.size)
        assertEquals("/c1", out[0].chapterUrl)
        assertEquals("src-b", out[1].sourceId)
        assertEquals("/c2", out[2].chapterUrl)
    }

    @Test
    fun merge_localWinsOnDuplicateKey() {
        val local = record(sourceId = "src-a", chapterUrl = "/c1", bookTitle = "本机书名")
        val incoming = record(sourceId = "src-a", chapterUrl = "/c1", bookTitle = "备份书名")
        val out = DownloadQueuePersist.merge(listOf(local), listOf(incoming))
        assertEquals(1, out.size)
        assertEquals("本机书名", out[0].bookTitle)
    }

    @Test
    fun merge_appendsNewIncoming() {
        val local = record(sourceId = "src-a", chapterUrl = "/c1")
        val incoming = record(sourceId = "src-b", chapterUrl = "/c2")
        val out = DownloadQueuePersist.merge(listOf(local), listOf(incoming))
        assertEquals(2, out.size)
    }

    @Test
    fun merge_filtersDirtyIncoming() {
        val dirtyUrl = record(sourceId = "src-a", chapterUrl = "")
        val dirtyState = record(sourceId = "src-b", chapterUrl = "/c2", state = DownloadQueue.State.DONE)
        val out = DownloadQueuePersist.merge(emptyList(), listOf(dirtyUrl, dirtyState))
        assertTrue("缺章 url / 非在途状态的脏记录都丢弃", out.isEmpty())
    }

    @Test
    fun merge_dedupesLocalDuplicates() {
        val local = listOf(record(chapterUrl = "/c1"), record(chapterUrl = "/c1"))
        val out = DownloadQueuePersist.merge(local, emptyList())
        assertEquals(1, out.size)
    }
}
