package com.dsh.comic

import com.dsh.comic.source.Chapter
import com.dsh.comic.source.ComicSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 全局下载队列的**记账逻辑**（P1-⑪）。
 *
 * 这里不联网、不下载：`DownloadQueue.attach()` 没被调用，`pump()` 会直接返回，
 * 所以测的是「入队去重 / 计数 / 取消 / 清理」这些真正容易写错的状态迁移。
 * 真实下载链路由设备集成验证覆盖。
 */
class DownloadQueueTest {

    private fun source(id: String) = ComicSource.fromJson(
        mapOf("id" to id, "name" to "源$id", "rules" to mapOf("searchUrl" to "/s"))
    )

    private fun chapters(vararg urls: String) = urls.map { Chapter(title = "第${it.last()}话", url = it) }

    @Before
    fun clean() {
        DownloadQueue.cancelAll()
        DownloadQueue.clearFinished()
        DownloadQueue.snapshot().forEach { DownloadQueue.cancel(it.id) }
        DownloadQueue.clearFinished()
    }

    @After
    fun tearDown() = clean()

    @Test
    fun enqueueCountsTasks() {
        val s = source("a")
        val n = DownloadQueue.enqueue(s, "书A", chapters("/c1", "/c2", "/c3"))
        assertEquals(3, n)
        assertEquals(3, DownloadQueue.snapshot().size)
    }

    @Test
    fun sameSourceChapterIsNotQueuedTwice() {
        val s = source("a")
        DownloadQueue.enqueue(s, "书A", chapters("/c1", "/c2"))
        val again = DownloadQueue.enqueue(s, "书A", chapters("/c1", "/c2"))
        assertEquals("重复入队要被挡掉", 0, again)
        assertEquals(2, DownloadQueue.snapshot().size)
    }

    @Test
    fun differentSourcesCanShareChapterUrl() {
        // 同一个 url 在不同源里是不同资源，不能因为 url 相同就当成重复
        DownloadQueue.enqueue(source("a"), "书A", chapters("/c1"))
        DownloadQueue.enqueue(source("b"), "书B", chapters("/c1"))
        assertEquals(2, DownloadQueue.snapshot().size)
    }

    @Test
    fun cancelMarksTaskCanceled() {
        val n = DownloadQueue.enqueue(source("a"), "书A", chapters("/c1"))
        assertEquals(1, n)
        val id = DownloadQueue.snapshot().first().id
        DownloadQueue.cancel(id)
        val t = DownloadQueue.snapshot().first { it.id == id }
        assertEquals(DownloadQueue.State.CANCELED, t.state)
    }

    @Test
    fun clearFinishedKeepsPendingOnes() {
        DownloadQueue.enqueue(source("a"), "书A", chapters("/c1", "/c2"))
        val first = DownloadQueue.snapshot().first().id
        DownloadQueue.cancel(first)
        DownloadQueue.clearFinished()
        val left = DownloadQueue.snapshot()
        assertEquals("被取消的应该被清掉", 1, left.size)
        assertTrue(left.none { it.id == first })
    }

    @Test
    fun cancelAllCancelsEveryPendingTask() {
        DownloadQueue.enqueue(source("a"), "书A", chapters("/c1", "/c2"))
        DownloadQueue.enqueue(source("b"), "书B", chapters("/c1"))
        DownloadQueue.cancelAll()
        assertTrue(
            "全部取消后不应再有排队/进行中的任务",
            DownloadQueue.snapshot().none {
                it.state == DownloadQueue.State.QUEUED || it.state == DownloadQueue.State.RUNNING
            }
        )
    }

    @Test
    fun countsMatchStates() {
        DownloadQueue.enqueue(source("a"), "书A", chapters("/c1", "/c2"))
        val ids = DownloadQueue.snapshot().map { it.id }
        DownloadQueue.cancel(ids.first())
        val c = DownloadQueue.counts()
        assertEquals("被取消的计入 CANCELED 槽", 1, c[DownloadQueue.State.CANCELED.ordinal])
        assertEquals("另一个仍是排队", 1, c[DownloadQueue.State.QUEUED.ordinal])
    }

    @Test
    fun describeIsNeverBlank() {
        DownloadQueue.enqueue(source("a"), "书A", chapters("/c1"))
        for (t in DownloadQueue.snapshot()) {
            assertTrue("每种状态的文案都不能为空", DownloadQueue.describe(t).isNotBlank())
        }
    }
}
