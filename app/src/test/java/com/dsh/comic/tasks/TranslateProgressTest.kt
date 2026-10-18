package com.dsh.comic.tasks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [TranslateProgress] 状态机纯逻辑测试。
 *
 * ★ 为什么是纯 JVM 而不是 Robolectric：状态机刻意不依赖 Android / 协程
 * （任务卡 §4.3），测试就能直接跑、毫秒级反馈。执行器（TranslateRunner）的
 * 编排逻辑依赖 Context / Bitmap，归仪器测试管，这里不碰。
 *
 * 覆盖点：五类计数推进、暂停/恢复往返、取消的终态不可逆、
 * cursor 越界即完成、进度比例、终态后一切操作无效。
 */
class TranslateProgressTest {

    /** 3 页（0..2）的 QUEUED 任务。 */
    private fun task(start: Int = 0, end: Int = 2) = TranslateTask(
        id = "t", bookKey = "b", start = start, end = end,
    )

    // ---------- 计数与 cursor 推进 ----------

    @Test
    fun `初始为 QUEUED_start 后变 RUNNING`() {
        val t = task()
        assertEquals(TaskStatus.QUEUED, t.status)
        assertEquals(TaskStatus.RUNNING, TranslateProgress(t).start().status)
    }

    @Test
    fun `onPageDone 计入 done 且 cursor 前进`() {
        val p = TranslateProgress(task())
        p.onPageDone()
        assertEquals(1, p.state.done)
        assertEquals(0, p.state.skipped)
        assertEquals(0, p.state.failed)
        assertEquals(1, p.state.cursor)
        assertEquals(1, p.state.processed)
    }

    @Test
    fun `onPageSkipped 计入 skipped 不混入 done`() {
        val p = TranslateProgress(task())
        p.onPageSkipped()
        assertEquals(1, p.state.skipped)
        assertEquals(0, p.state.done)
        assertEquals(1, p.state.cursor)
    }

    @Test
    fun `onPageFailed 计入 failed 并记录 message`() {
        val p = TranslateProgress(task())
        p.onPageFailed("第 1 页读取失败")
        assertEquals(1, p.state.failed)
        assertEquals("第 1 页读取失败", p.state.message)
        assertEquals(1, p.state.cursor)
    }

    @Test
    fun `成功页会清掉上一页的失败 message`() {
        val p = TranslateProgress(task())
        p.onPageFailed("网络超时")
        p.onPageDone()
        assertNull(p.state.message)
    }

    @Test
    fun `混合计数后 progress 比例正确`() {
        // 4 页：1 done + 1 skipped + 1 failed = 3/4
        val p = TranslateProgress(task(0, 3))
        p.onPageDone()
        p.onPageSkipped()
        p.onPageFailed(null)
        assertEquals(0.75f, p.state.progress, 0.0001f)
    }

    // ---------- 暂停 / 恢复 ----------

    @Test
    fun `pause_resume 状态往返`() {
        val p = TranslateProgress(task())
        p.start()
        assertEquals(TaskStatus.PAUSED, p.pause().status)
        // 暂停不动 cursor、不计数
        assertEquals(0, p.state.cursor)
        assertEquals(TaskStatus.RUNNING, p.resume().status)
    }

    @Test
    fun `QUEUED 状态下 pause 不生效`() {
        // 还没开跑就"暂停"是无效转换，保持 QUEUED —— 否则恢复入口分不清从哪来的
        val p = TranslateProgress(task())
        assertEquals(TaskStatus.QUEUED, p.pause().status)
    }

    // ---------- 完成 ----------

    @Test
    fun `全部页处理完 cursor 越界 isFinished 为真`() {
        val p = TranslateProgress(task(0, 2))
        p.onPageDone()
        p.onPageSkipped()
        p.onPageFailed("x")
        assertTrue("cursor=3 > end=2 即完成，不必等状态切 DONE", p.isFinished())
    }

    @Test
    fun `finish 后为 DONE`() {
        val p = TranslateProgress(task(0, 0))
        p.onPageDone()
        assertEquals(TaskStatus.DONE, p.finish().status)
    }

    @Test
    fun `没跑完时 finish 不生效`() {
        val p = TranslateProgress(task(0, 2))
        p.onPageDone()
        assertEquals("还有页没处理，不该 DONE", TaskStatus.RUNNING, p.finish().status)
    }

    // ---------- 取消与终态不可逆 ----------

    @Test
    fun `cancel 置 CANCELLED 且不动 cursor`() {
        val p = TranslateProgress(task())
        p.onPageDone()
        p.cancel()
        assertEquals(TaskStatus.CANCELLED, p.state.status)
        assertEquals(1, p.state.cursor)
    }

    @Test
    fun `终态后所有推进操作无效`() {
        val p = TranslateProgress(task())
        p.cancel()
        val before = p.state
        // 终态档必须原样保住：任何残留回调都不能把它"复活"出脏数据
        assertEquals(before, p.onPageDone())
        assertEquals(before, p.onPageSkipped())
        assertEquals(before, p.onPageFailed("late"))
        assertEquals(before, p.finish())
        assertEquals(before, p.pause())
        assertEquals(before, p.resume())
    }

    @Test
    fun `cancel 后再次 cancel 幂等`() {
        val p = TranslateProgress(task())
        val c1 = p.cancel()
        assertEquals(c1, p.cancel())
    }

    // ---------- 断点快进 ----------

    @Test
    fun `fastForward 只推 cursor 不改计数`() {
        val p = TranslateProgress(task(0, 9))
        p.start()
        p.fastForward(5)
        assertEquals(5, p.state.cursor)
        assertEquals(0, p.state.processed)
    }

    @Test
    fun `fastForward 不接受倒退或越界`() {
        val p = TranslateProgress(task(0, 9))
        p.start()
        p.onPageDone()               // cursor=1
        assertEquals("倒退无效", 1, p.fastForward(0).cursor)
        assertEquals("越过 end+1 无效", 1, p.fastForward(11).cursor)
        assertEquals("推到 end+1（全部完成）合法", 10, p.fastForward(10).cursor)
    }
}
