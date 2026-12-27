package com.dsh.comic

import com.dsh.comic.source.Chapter
import com.dsh.comic.source.ComicSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * R42：下载队列暂停 / 继续 / 批量操作（A-01）、仅 Wi-Fi 判据（A-03）、重试计划持久化（A-06）。
 * 不联网、不挂 Context：只测状态迁移与纯逻辑。
 */
class DownloadQueueFlowTest {

    private fun source(id: String) = ComicSource.fromJson(
        mapOf("id" to id, "name" to "源$id", "rules" to mapOf("searchUrl" to "/s"))
    )

    private fun chapters(vararg urls: String) = urls.map { Chapter(title = "第${it.last()}话", url = it) }

    @Before
    fun clean() = reset()

    @After
    fun tearDown() = reset()

    private fun reset() {
        DownloadQueue.cancelAll()
        DownloadQueue.clearFinished()
        DownloadQueue.snapshot().forEach { DownloadQueue.cancel(it.id) }
        DownloadQueue.clearFinished()
    }

    @Test
    fun pauseThenResumeTransitions() {
        DownloadQueue.enqueue(source("a"), "书A", chapters("/c1"))
        val id = DownloadQueue.snapshot().first().id

        assertTrue(DownloadQueue.pause(id))
        assertEquals(DownloadQueue.State.PAUSED, DownloadQueue.snapshot().first().state)
        assertFalse("已暂停的任务不能重复暂停", DownloadQueue.pause(id))

        assertTrue(DownloadQueue.resume(id))
        assertEquals(DownloadQueue.State.QUEUED, DownloadQueue.snapshot().first().state)
        assertFalse("非暂停态不能继续", DownloadQueue.resume(id))
    }

    @Test
    fun pauseAllAndResumeAllCountPendingTasks() {
        DownloadQueue.enqueue(source("a"), "书A", chapters("/c1", "/c2"))
        DownloadQueue.enqueue(source("b"), "书B", chapters("/c1"))

        assertEquals(3, DownloadQueue.pauseAll())
        assertEquals(3, DownloadQueue.pausedCount())
        assertEquals("暂停后活跃在途为 0", 0, DownloadQueue.pendingCount())

        assertEquals(3, DownloadQueue.resumeAll())
        assertEquals(0, DownloadQueue.pausedCount())
        assertEquals(3, DownloadQueue.pendingCount())
    }

    @Test
    fun cancelWorksOnPausedAndWaitingTasks() {
        DownloadQueue.enqueue(source("a"), "书A", chapters("/c1", "/c2"))
        val list = DownloadQueue.snapshot()
        list[0].state = DownloadQueue.State.PAUSED
        list[1].state = DownloadQueue.State.WAITING_FOR_WIFI

        DownloadQueue.cancel(list[0].id)
        DownloadQueue.cancel(list[1].id)
        assertTrue(
            "暂停 / 等待 Wi-Fi 都应可取消",
            DownloadQueue.snapshot().none { it.state == DownloadQueue.State.PAUSED || it.state == DownloadQueue.State.WAITING_FOR_WIFI }
        )
        assertEquals(2, DownloadQueue.counts()[DownloadQueue.State.CANCELED.ordinal])
    }

    @Test
    fun removeRejectsPausedAndWaitingTasks() {
        DownloadQueue.enqueue(source("a"), "书A", chapters("/c1", "/c2"))
        val list = DownloadQueue.snapshot()
        list[0].state = DownloadQueue.State.PAUSED
        list[1].state = DownloadQueue.State.WAITING_FOR_WIFI
        assertFalse(DownloadQueue.remove(list[0].id))
        assertFalse(DownloadQueue.remove(list[1].id))
        assertEquals(2, DownloadQueue.snapshot().size)
    }

    @Test
    fun pendingCountsIncludePausedAndWaitingForSource() {
        DownloadQueue.enqueue(source("a"), "书A", chapters("/c1", "/c2"))
        val list = DownloadQueue.snapshot()
        list[0].state = DownloadQueue.State.PAUSED
        list[1].state = DownloadQueue.State.WAITING_FOR_WIFI
        assertEquals("暂停和等待 Wi-Fi 都算该源的待办任务", 2, DownloadQueue.pendingCountOfSource("a"))
    }

    @Test
    fun describeCoversEveryStateWithNonBlankText() {
        DownloadQueue.enqueue(source("a"), "书A", chapters("/c1"))
        val t = DownloadQueue.snapshot().first()
        for (s in DownloadQueue.State.values()) {
            t.state = s
            assertTrue("状态 $s 文案不能为空", DownloadQueue.describe(t).isNotBlank())
        }
    }

    @Test
    fun networkAllowsPolicyTruthTable() {
        assertTrue("未开仅 Wi-Fi：蜂窝也可下", DownloadQueue.networkAllows(wifiOnly = false, onWifi = false))
        assertTrue(DownloadQueue.networkAllows(wifiOnly = false, onWifi = true))
        assertTrue(DownloadQueue.networkAllows(wifiOnly = true, onWifi = true))
        assertFalse("仅 Wi-Fi 且不在 Wi-Fi：不启动", DownloadQueue.networkAllows(wifiOnly = true, onWifi = false))
    }

    @Test
    fun nextRetryAtUsesBackoff() {
        val now = 1_000_000L
        assertEquals(now + 320L, DownloadQueue.nextRetryAt(now, 1))
        assertEquals(now + 640L, DownloadQueue.nextRetryAt(now, 2))
        assertEquals(now + 320L, DownloadQueue.nextRetryAt(now, 0))
    }

    @Test
    fun persistEncodesNewStatesAndRetryPlan() {
        val rec = DownloadQueuePersist.Record(
            sourceId = "s", bookTitle = "书", chapterUrl = "/c", chapterTitle = "第1话",
            state = DownloadQueue.State.PAUSED, retries = 1, nextRetryAt = 123456L,
        )
        val back = DownloadQueuePersist.decode(DownloadQueuePersist.encode(listOf(rec)))
        assertEquals(listOf(rec), back)
        assertTrue(DownloadQueuePersist.isPending(DownloadQueue.State.PAUSED))
        assertTrue(DownloadQueuePersist.isPending(DownloadQueue.State.WAITING_FOR_WIFI))
        assertFalse(DownloadQueuePersist.isPending(DownloadQueue.State.DONE))
    }

    @Test
    fun persistDecodeOldRecordsDefaultsRetryFields() {
        val json = """{"version":1,"items":[{"sourceId":"s","bookTitle":"书","chapterUrl":"/c","chapterTitle":"第1话","state":"QUEUED"}]}"""
        val rec = DownloadQueuePersist.decode(json).first()
        assertEquals(0, rec.retries)
        assertEquals(0L, rec.nextRetryAt)
    }

    @Test
    fun restoreStateKeepsPausedAndRequeuesWaiting() {
        assertEquals(DownloadQueue.State.PAUSED, DownloadQueuePersist.restoreState(DownloadQueue.State.PAUSED))
        assertEquals(DownloadQueue.State.QUEUED, DownloadQueuePersist.restoreState(DownloadQueue.State.WAITING_FOR_WIFI))
        assertEquals(DownloadQueue.State.QUEUED, DownloadQueuePersist.restoreState(DownloadQueue.State.RUNNING))
        assertEquals(DownloadQueue.State.QUEUED, DownloadQueuePersist.restoreState(DownloadQueue.State.QUEUED))
    }

    @Test
    fun backupQueueRoundTripKeepsRetryPlan() {
        val rec = DownloadQueuePersist.Record(
            sourceId = "s", bookTitle = "书", chapterUrl = "/c", chapterTitle = "第1话",
            state = DownloadQueue.State.QUEUED, retries = 1, nextRetryAt = 999L,
        )
        val back = Backup.downloadQueueRecords(Backup.downloadQueueJson(listOf(rec)))
        assertEquals(listOf(rec), back)
    }
}