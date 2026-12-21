package com.dsh.comic

import com.dsh.comic.source.Chapter
import com.dsh.comic.source.ComicSource
import com.dsh.comic.source.FetchException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException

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

    @Test
    fun removeFailedTaskRemovesItFromQueue() {
        DownloadQueue.enqueue(source("a"), "书A", chapters("/c1", "/c2"))
        val (first, second) = DownloadQueue.snapshot().let { it[0] to it[1] }
        first.state = DownloadQueue.State.FAILED

        assertTrue(DownloadQueue.remove(first.id))
        val left = DownloadQueue.snapshot()
        assertTrue("失败条目已移除", left.none { it.id == first.id })
        assertTrue("另一条不受影响", left.any { it.id == second.id })
    }

    @Test
    fun removeDoesNotTouchPendingOrFinishedTasks() {
        DownloadQueue.enqueue(source("a"), "书A", chapters("/c1", "/c2", "/c3"))
        val tasks = DownloadQueue.snapshot()
        tasks[0].state = DownloadQueue.State.RUNNING
        tasks[1].state = DownloadQueue.State.DONE
        // tasks[2] 保持 QUEUED
        assertFalse("RUNNING 不能被 remove", DownloadQueue.remove(tasks[0].id))
        assertFalse("QUEUED 不能被 remove", DownloadQueue.remove(tasks[2].id))
        assertTrue("DONE 属终态可被 remove", DownloadQueue.remove(tasks[1].id))
        assertEquals("在途两条都还在", 2, DownloadQueue.snapshot().size)
        assertTrue(DownloadQueue.snapshot().none { it.id == tasks[1].id })
        assertTrue(DownloadQueue.snapshot().any { it.id == tasks[0].id })
        assertTrue(DownloadQueue.snapshot().any { it.id == tasks[2].id })
    }

    @Test
    fun removeUnknownIdIsSafe() {
        assertFalse(DownloadQueue.remove("dq-nonexistent"))
    }

    // ============ 瞬时失败自动重试分类 ============

    @Test
    fun transientIoErrorIsRetriedOnceThenNotAgain() {
        val timeout = SocketTimeoutException("connect timed out")
        assertTrue("首次超时应自动重试", DownloadQueue.shouldAutoRetry(timeout, autoRetries = 0))
        assertFalse("第二次（已用满 1 次）不再自动重试", DownloadQueue.shouldAutoRetry(timeout, autoRetries = 1))
    }

    @Test
    fun unknownHostIsTransient() {
        assertTrue(DownloadQueue.shouldAutoRetry(UnknownHostException("dns fail"), autoRetries = 0))
    }

    @Test
    fun http5xxAnd429AreRetriedButClientErrorsAreNot() {
        assertTrue(DownloadQueue.shouldAutoRetry(FetchException("HTTP 503 for https://x/c"), autoRetries = 0))
        assertTrue(DownloadQueue.shouldAutoRetry(FetchException("HTTP 429 for https://x/c"), autoRetries = 0))
        assertFalse("404 章节被删/源失效，不重试", DownloadQueue.shouldAutoRetry(FetchException("HTTP 404 for https://x/c"), autoRetries = 0))
        assertFalse("403 鉴权/防盗链，不重试", DownloadQueue.shouldAutoRetry(FetchException("HTTP 403 for https://x/c"), autoRetries = 0))
    }

    @Test
    fun wrappedIoInsideFetchExceptionIsTransient() {
        val wrapped = FetchException("SocketTimeoutException: connect timed out (https://x/c)")
        assertTrue(DownloadQueue.shouldAutoRetry(wrapped, autoRetries = 0))
    }

    @Test
    fun ruleOrParseFailureIsNotRetried() {
        assertFalse("规则失效/没抓到图，不重试", DownloadQueue.shouldAutoRetry(IllegalStateException("这一章没抓到图片（源规则可能已失效）"), autoRetries = 0))
        assertFalse("归档/解析损坏，不重试", DownloadQueue.shouldAutoRetry(FetchException("Redirect loop for https://x/c"), autoRetries = 0))
    }

    @Test
    fun manualRetryResetsAutoRetryCount() {
        DownloadQueue.enqueue(source("a"), "书A", chapters("/c1"))
        val t = DownloadQueue.snapshot().first()
        t.state = DownloadQueue.State.FAILED
        t.autoRetries = 1

        DownloadQueue.retry(t.id)

        assertEquals("手动重试应清零自动重试计数", 0, t.autoRetries)
        assertEquals(DownloadQueue.State.QUEUED, t.state)
    }

    // ============ 异步恢复与取消交错竞态守卫 ============

    @Test
    fun shouldApplyRestore_epochUnchanged_appliesRestore() {
        assertTrue(DownloadQueue.shouldApplyRestore(epochAtRead = 0, currentEpoch = 0))
        assertTrue(DownloadQueue.shouldApplyRestore(epochAtRead = 3, currentEpoch = 3))
    }

    @Test
    fun shouldApplyRestore_epochChanged_abandonsRestore() {
        assertFalse("读盘窗口内被取消/清空：放弃按旧记录重建", DownloadQueue.shouldApplyRestore(0, 1))
        assertFalse(DownloadQueue.shouldApplyRestore(3, 4))
    }

    // ============ 永久失败留痕的书名兜底 ============

    @Test
    fun failureBookTitleFallsBackToUnnamed() {
        assertEquals("空书名兜底「未命名」", "未命名", DownloadQueue.failureBookTitle(""))
        assertEquals("纯空白书名兜底「未命名」", "未命名", DownloadQueue.failureBookTitle("   "))
        assertEquals("正常书名原样保留", "书A", DownloadQueue.failureBookTitle("书A"))
        assertEquals("首尾空白裁剪后保留", "书A", DownloadQueue.failureBookTitle("  书A "))
    }

    // ============ 永久失败留痕的章节名兜底 ============

    @Test
    fun failureChapterTitleFallsBackToPlaceholder() {
        assertEquals("空章节名兜底「第 ? 话」", "第 ? 话", DownloadQueue.failureChapterTitle(""))
        assertEquals("纯空白章节名兜底「第 ? 话」", "第 ? 话", DownloadQueue.failureChapterTitle("   "))
        assertEquals("正常章节名原样保留", "第3话", DownloadQueue.failureChapterTitle("第3话"))
        assertEquals("首尾空白裁剪后保留", "第3话", DownloadQueue.failureChapterTitle("  第3话 "))
    }
}
