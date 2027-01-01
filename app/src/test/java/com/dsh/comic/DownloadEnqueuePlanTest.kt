package com.dsh.comic

import com.dsh.comic.source.Chapter
import com.dsh.comic.source.ComicSource
import com.dsh.comic.source.RiskControl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * R99：下载队列批量入队去重、FAILED 原地复活与批量重试失败单测（纯 JVM，不联网不挂 Context）。
 */
class DownloadEnqueuePlanTest {

    private fun source(id: String) = ComicSource.fromJson(
        mapOf("id" to id, "name" to "源$id", "rules" to mapOf("searchUrl" to "/s"))
    )

    private fun chapters(vararg urls: String) = urls.map { Chapter(title = "章$it", url = it) }

    @Before
    fun clean() = resetQueue()

    @After
    fun tearDown() = resetQueue()

    private fun resetQueue() {
        DownloadQueue.cancelAll()
        DownloadQueue.snapshot().forEach { DownloadQueue.remove(it.id) }
        RiskControl.clearAll()
    }

    @Test
    fun planSkipsOnlyPendingAndDedupesIncomingBatch() {
        val existing = listOf(
            DownloadEnqueuePlan.Existing("p1", "s|k1", pending = true, failed = false),
            DownloadEnqueuePlan.Existing("p2", "s|k2", pending = true, failed = false),
            DownloadEnqueuePlan.Existing("f1", "s|k3", pending = false, failed = true),
            DownloadEnqueuePlan.Existing("d1", "s|k4", pending = false, failed = false),
        )
        val plan = DownloadEnqueuePlan.plan(existing, listOf("s|k1", "s|k2", "s|k3", "s|k4", "s|k3", "s|k4"))
        assertEquals(listOf("s|k4"), plan.newKeys)
        assertEquals(listOf("f1"), plan.reviveIds)
        assertEquals(2, plan.skippedPending)
    }

    @Test
    fun planRevivesAtMostOneFailedEntryPerKey() {
        val existing = listOf(
            DownloadEnqueuePlan.Existing("f1", "s|k", pending = false, failed = true),
            DownloadEnqueuePlan.Existing("f2", "s|k", pending = false, failed = true),
        )
        val plan = DownloadEnqueuePlan.plan(existing, listOf("s|k", "s|k"))
        assertEquals(listOf("f1"), plan.reviveIds)
        assertTrue(plan.newKeys.isEmpty())
    }

    @Test
    fun planDoesNotReviveDoneOrCanceledEntries() {
        val existing = listOf(
            DownloadEnqueuePlan.Existing("done", "s|a", pending = false, failed = false),
            DownloadEnqueuePlan.Existing("cancel", "s|b", pending = false, failed = false),
        )
        val plan = DownloadEnqueuePlan.plan(existing, listOf("s|a", "s|b"))
        assertEquals(listOf("s|a", "s|b"), plan.newKeys)
        assertTrue(plan.reviveIds.isEmpty())
    }

    @Test
    fun enqueueRevivesFailedInPlaceAndKeepsPendingSkipped() {
        val s = source("r99a")
        assertEquals(2, DownloadQueue.enqueue(s, "书A", chapters("/c1", "/c2")))
        val original = DownloadQueue.snapshot().first { it.chapter.url == "/c1" }
        original.state = DownloadQueue.State.FAILED
        original.error = "HTTP 404"
        original.autoRetries = 1
        original.nextRetryAt = 9_999_999L

        // /c1 已失败应原地复活，/c2 仍在途应跳过，/c3 为新章应新建
        val added = DownloadQueue.enqueue(s, "书A", chapters("/c1", "/c2", "/c3"))
        assertEquals(2, added)
        val all = DownloadQueue.snapshot()
        assertEquals(3, all.size)
        assertEquals(1, all.count { it.chapter.url == "/c1" })
        val revived = all.first { it.id == original.id }
        assertEquals(DownloadQueue.State.QUEUED, revived.state)
        assertEquals("", revived.error)
        assertEquals(0, revived.autoRetries)
        assertEquals(0L, revived.nextRetryAt)

        // 已在途（含暂停）仍不重复入队
        assertEquals(0, DownloadQueue.enqueue(s, "书A", chapters("/c2")))
    }

    @Test
    fun retryFailedRequeuesOnlyFailedAndClearsSourceRiskCooldown() {
        val s = source("r99b")
        DownloadQueue.enqueue(s, "书B", chapters("/x1", "/x2", "/x3"))
        val list = DownloadQueue.snapshot()
        val failed = list[0]
        failed.state = DownloadQueue.State.FAILED
        failed.error = "SocketTimeoutException: timeout"
        failed.autoRetries = 1
        failed.nextRetryAt = 123456L
        list[1].state = DownloadQueue.State.DONE
        list[2].state = DownloadQueue.State.PAUSED

        val until = RiskControl.block(s.id, 60_000L)
        assertTrue(until > System.currentTimeMillis())

        assertEquals(1, DownloadQueue.retryFailed())
        assertEquals(DownloadQueue.State.QUEUED, failed.state)
        assertEquals("", failed.error)
        assertEquals(0, failed.autoRetries)
        assertEquals(0L, failed.nextRetryAt)
        assertEquals("已完成任务不应被重试打扰", DownloadQueue.State.DONE, list[1].state)
        assertEquals("手动暂停任务不应被一键重试失败唤醒", DownloadQueue.State.PAUSED, list[2].state)
        assertEquals("重试失败应解除该源风控冷却", 0L, RiskControl.blockedUntil(s.id))

        assertEquals("没有失败项时幂等返回 0", 0, DownloadQueue.retryFailed())
    }

    @Test
    fun retryFailedOnEmptyOrNoFailedReturnsZero() {
        assertEquals(0, DownloadQueue.retryFailed())
        val s = source("r99c")
        DownloadQueue.enqueue(s, "书C", chapters("/z1"))
        assertEquals(0, DownloadQueue.retryFailed())
        assertEquals(DownloadQueue.State.QUEUED, DownloadQueue.snapshot().first().state)
    }
}
