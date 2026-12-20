package com.dsh.comic.tasks

import com.dsh.comic.TranslateKeepAliveService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 执行器终态 → 队列条目状态的映射。
 *
 * 起因是一个真机上很难察觉的语义错误：`TranslateQueueRunner` 跑完一本后无条件把条目
 * 写成 `DONE`，**包括用户点「停止」的情况**。而队列只跑 `!isTerminal` 的条目 ——
 * 于是「停止」等于把这本书剩下的页永久作废（界面上还显示「完成 37/158」），
 * 用户唯一的补救是重新加一遍队列、从头再来。
 */
class TranslateQueueStatusTest {

    @Test
    fun cancelledGoesBackToWaiting_notDone() {
        assertEquals(
            "取消必须退回等待：task.json 断点还在，点开始就能接着跑",
            TranslateQueue.WAITING,
            TranslateQueueRunner.statusFor(TaskStatus.CANCELLED),
        )
    }

    @Test
    fun failedStaysFailed() {
        assertEquals(
            TranslateQueue.FAILED,
            TranslateQueueRunner.statusFor(TaskStatus.FAILED),
        )
    }

    @Test
    fun doneStaysDone() {
        assertEquals(TranslateQueue.DONE, TranslateQueueRunner.statusFor(TaskStatus.DONE))
    }

    @Test
    fun runningFallbackIsDone() {
        // run() 正常返回时一定是终态；万一将来改了返回契约，非终态按「跑完」处理，
        // 至少不会让队列在这一本上死循环。
        assertEquals(TranslateQueue.DONE, TranslateQueueRunner.statusFor(TaskStatus.RUNNING))
        assertEquals(TranslateQueue.DONE, TranslateQueueRunner.statusFor(TaskStatus.QUEUED))
        assertEquals(TranslateQueue.DONE, TranslateQueueRunner.statusFor(TaskStatus.PAUSED))
    }

    @Test
    fun cancellationExceptionGoesBackToWaiting_notFailed() {
        // 外部作用域取消不是这本书的错：退回等待可续，断点还在，不能标成失败。
        assertEquals(
            TranslateQueue.WAITING,
            TranslateQueueRunner.statusForError(CancellationException("cancel"), stopRequested = false),
        )
    }

    @Test
    fun stopRequestedGoesBackToWaiting() {
        assertEquals(
            TranslateQueue.WAITING,
            TranslateQueueRunner.statusForError(RuntimeException("boom"), stopRequested = true),
        )
    }

    @Test
    fun otherExceptionStaysFailed() {
        assertEquals(
            TranslateQueue.FAILED,
            TranslateQueueRunner.statusForError(RuntimeException("boom"), stopRequested = false),
        )
    }

    // ---- 队列条目记的累计已翻页数（queueDoneFor）----

    private fun task(
        cursor: Int,
        status: TaskStatus,
        done: Int = 0,
        total: Int = 16,
        message: String? = null,
    ) = TranslateTask(
        id = "t", bookKey = "k", start = 0, end = total - 1,
        status = status, cursor = cursor, done = done, message = message,
    )

    @Test
    fun `首次跑完 done 等于总页数`() {
        // 从零跑完整本：cursor 推到 end+1 == total
        assertEquals(16, TranslateQueueRunner.queueDoneFor(task(16, TaskStatus.DONE, done = 16)))
    }

    @Test
    fun `首次中途停止 done 等于已翻页数`() {
        // 跑到 11/16 停止：cursor=11，done 应记 11
        assertEquals(11, TranslateQueueRunner.queueDoneFor(task(11, TaskStatus.CANCELLED, done = 11)))
    }

    @Test
    fun `续跑完成 done 是全书累计而非本轮 processed`() {
        // 断点 11 续跑，本轮只新翻 5 页（done=5）；cursor 已推到 16，完成后 done 必须是 16，
        // 不能缩成本轮的 5（真机实测事故）。
        val resumed = task(16, TaskStatus.DONE, done = 5)
        assertEquals(16, TranslateQueueRunner.queueDoneFor(resumed))
    }

    @Test
    fun `续跑后再停止 done 等于快进页加本轮处理页`() {
        // 快进 11 页 + 本轮 2 页 → cursor=13，停止后 done 记 13（不是本轮的 2）
        assertEquals(13, TranslateQueueRunner.queueDoneFor(task(13, TaskStatus.CANCELLED, done = 2)))
    }

    @Test
    fun `脏档 cursor 越界被夹在 0 到 total`() {
        assertEquals(16, TranslateQueueRunner.queueDoneFor(task(99, TaskStatus.DONE, total = 16)))
        assertEquals(0, TranslateQueueRunner.queueDoneFor(task(-3, TaskStatus.CANCELLED)))
    }

    // ---- 队列条目状态副标题（statusTail）----

    @Test
    fun `DONE 条目显示完成进度`() {
        assertEquals("完成 16/16", TranslateQueue.statusTail(
            TranslateQueue.Item("k", "a", total = 16, done = 16, status = TranslateQueue.DONE)))
    }

    @Test
    fun `FAILED 条目显示失败原因`() {
        assertEquals("失败：打不开", TranslateQueue.statusTail(
            TranslateQueue.Item("k", "a", total = 16, status = TranslateQueue.FAILED, message = "打不开")))
    }

    @Test
    fun `RUNNING 条目显示运行进度`() {
        assertEquals("运行中 11/16", TranslateQueue.statusTail(
            TranslateQueue.Item("k", "a", total = 16, done = 11, status = TranslateQueue.RUNNING)))
    }

    @Test
    fun `WAITING 带 message 且已翻进度非零 显示人话加进度`() {
        assertEquals(
            "已停止（可继续） · 已翻 11/16 页",
            TranslateQueue.statusTail(TranslateQueue.Item(
                "k", "a", total = 16, done = 11,
                status = TranslateQueue.WAITING, message = "已停止（可继续）")),
        )
    }

    @Test
    fun `WAITING 带 message 但还没翻过 只显示人话`() {
        assertEquals(
            "已停止（可继续）",
            TranslateQueue.statusTail(TranslateQueue.Item(
                "k", "a", total = 16, done = 0,
                status = TranslateQueue.WAITING, message = "已停止（可继续）")),
        )
    }

    @Test
    fun `WAITING 无 message 退回等待中文案`() {
        assertEquals("等待中 · 16 页", TranslateQueue.statusTail(
            TranslateQueue.Item("k", "a", total = 16, status = TranslateQueue.WAITING)))
    }

    // ---- 残留 running 对账（reconcileStaleRunning）----

    @Test
    fun `进程重启后残留 running 条目回落 waiting 并保留已翻进度`() {
        val running = TranslateQueue.Item("k", "a", total = 16, done = 11, status = TranslateQueue.RUNNING)
        val out = TranslateQueue.reconcileStaleRunning(listOf(running), runningNow = false)
        assertEquals(TranslateQueue.WAITING, out[0].status)
        assertEquals("已停止（可继续）", out[0].message)
        assertEquals(11, out[0].done)
    }

    @Test
    fun `对账时非 running 条目保持不变`() {
        val items = listOf(
            TranslateQueue.Item("a", "甲", total = 10, status = TranslateQueue.WAITING),
            TranslateQueue.Item("b", "乙", total = 12, done = 12, status = TranslateQueue.DONE),
            TranslateQueue.Item("c", "丙", total = 8, status = TranslateQueue.FAILED, message = "打不开"),
        )
        assertEquals(items, TranslateQueue.reconcileStaleRunning(items, runningNow = false))
    }

    @Test
    fun `执行器在跑时对账原样返回 不闪成已停止`() {
        val running = TranslateQueue.Item("k", "a", total = 16, done = 11, status = TranslateQueue.RUNNING)
        assertEquals(listOf(running), TranslateQueue.reconcileStaleRunning(listOf(running), runningNow = true))
    }

    // ---- 收尾通知判据（shouldAnnounceFinish）----

    @Test
    fun `队列已清空时收尾不补发完成通知`() {
        assertFalse(TranslateQueueRunner.shouldAnnounceFinish(emptyList()))
    }

    @Test
    fun `队列非空时收尾补发完成通知`() {
        assertTrue(TranslateQueueRunner.shouldAnnounceFinish(
            listOf(TranslateQueue.Item("k", "a", total = 16, status = TranslateQueue.DONE))))
    }

    // ---- finally 引用归属（shouldFinalizeJob）----

    @Test
    fun `同一 Job 引用才允许 finally 收尾`() {
        val j1 = Job()
        val j2 = Job()
        assertTrue(TranslateQueueRunner.shouldFinalizeJob(j1, j1))
        // 新 start 已把 job 换成别的任务：旧协程 finally 不得收尾
        assertFalse(TranslateQueueRunner.shouldFinalizeJob(j1, j2))
        // abort 已把 job 置空且没有新任务接管：保活服务只能由本次收尾停掉
        assertTrue(TranslateQueueRunner.shouldFinalizeJob(null, j1))
        assertFalse(TranslateQueueRunner.shouldFinalizeJob(j1, null))
    }

    // ---- 收尾写回基线（mayWriteBackFrom）----

    @Test
    fun `写回只认 RUNNING 基线 不覆盖终态条目`() {
        assertTrue(TranslateQueueRunner.mayWriteBackFrom(TranslateQueue.RUNNING))
        assertFalse(TranslateQueueRunner.mayWriteBackFrom(TranslateQueue.WAITING))
        assertFalse(TranslateQueueRunner.mayWriteBackFrom(TranslateQueue.DONE))
        assertFalse(TranslateQueueRunner.mayWriteBackFrom(TranslateQueue.FAILED))
    }

    // ---- 剩余页数（remainPagesFor）----

    @Test
    fun `remainPagesFor 空表为 0`() {
        assertEquals(0, TranslateQueueRunner.remainPagesFor(emptyList()))
    }

    @Test
    fun `remainPagesFor 全未完成按 total 求和`() {
        val items = listOf(
            TranslateQueue.Item("a", "甲", total = 16, done = 0, status = TranslateQueue.WAITING),
            TranslateQueue.Item("b", "乙", total = 10, done = 0, status = TranslateQueue.WAITING),
        )
        assertEquals(26, TranslateQueueRunner.remainPagesFor(items))
    }

    @Test
    fun `remainPagesFor 续跑条目已翻页不计入剩余`() {
        val items = listOf(
            TranslateQueue.Item("a", "甲", total = 16, done = 11, status = TranslateQueue.WAITING),
            TranslateQueue.Item("b", "乙", total = 10, done = 0, status = TranslateQueue.WAITING),
        )
        assertEquals(15, TranslateQueueRunner.remainPagesFor(items))
    }

    @Test
    fun `remainPagesFor 终态条目不占剩余`() {
        val items = listOf(
            TranslateQueue.Item("a", "甲", total = 16, done = 16, status = TranslateQueue.DONE),
            TranslateQueue.Item("b", "乙", total = 8, done = 3, status = TranslateQueue.FAILED, message = "打不开"),
            TranslateQueue.Item("c", "丙", total = 10, done = 4, status = TranslateQueue.WAITING),
        )
        assertEquals(6, TranslateQueueRunner.remainPagesFor(items))
    }

    @Test
    fun `remainPagesFor done 超过 total 的脏档不产生负数`() {
        val items = listOf(
            TranslateQueue.Item("a", "甲", total = 16, done = 20, status = TranslateQueue.WAITING),
        )
        assertEquals(0, TranslateQueueRunner.remainPagesFor(items))
    }

    // ---- 跨入口同书互斥（章节翻译 ↔ 队列 Runner）----

    @Test
    fun `章节翻译仅当队列在跑同一本书才拦截`() {
        assertTrue(TranslateQueueRunner.shouldBlockChapterTranslate("x", "x"))
        // 队列没在跑 / 章节 bookKey 为空 / 两本不同：都放行，不互相饿死
        assertFalse(TranslateQueueRunner.shouldBlockChapterTranslate(null, "x"))
        assertFalse(TranslateQueueRunner.shouldBlockChapterTranslate("x", null))
        assertFalse(TranslateQueueRunner.shouldBlockChapterTranslate("x", "y"))
    }

    @Test
    fun `队列跳过条目仅当章节翻译在跑同一本书`() {
        assertTrue(TranslateQueueRunner.shouldSkipQueueItem("x", "x"))
        assertFalse(TranslateQueueRunner.shouldSkipQueueItem("x", "y"))
        assertFalse(TranslateQueueRunner.shouldSkipQueueItem(null, "x"))
        assertFalse(TranslateQueueRunner.shouldSkipQueueItem("x", null))
    }

    @Test
    fun `章节通知页数取 cursor 累计而非本轮 processed`() {
        // 续跑任务：cursor=11（全书累计），本轮只处理 5 页（done=4 + failed=1）。
        val t = TranslateTask(
            id = "ch", bookKey = "x", start = 0, end = 15,
            status = TaskStatus.RUNNING, cursor = 11, done = 4, skipped = 0, failed = 1,
        )
        assertEquals(11, TranslateQueueRunner.queueDoneFor(t))
        assertEquals(5, t.processed)
    }

    // ---- 保活引用计数 ----

    @Test
    fun `保活引用计数 acquire 递增 release 递减且夹到非负`() {
        assertEquals(1, TranslateKeepAliveService.nextKeepAliveCount(0, acquire = true))
        assertEquals(2, TranslateKeepAliveService.nextKeepAliveCount(1, acquire = true))
        assertEquals(1, TranslateKeepAliveService.nextKeepAliveCount(2, acquire = false))
        assertEquals(0, TranslateKeepAliveService.nextKeepAliveCount(1, acquire = false))
        // 已在 0 再 release 不变负
        assertEquals(0, TranslateKeepAliveService.nextKeepAliveCount(0, acquire = false))
    }
}
