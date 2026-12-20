package com.dsh.comic.tasks

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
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
}