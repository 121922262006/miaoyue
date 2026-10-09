package com.dsh.comic

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 后台任务作用域（下载队列用它）。
 *
 * 这条性质是**实测踩出来的**：队列原来挂在 Activity 的 `lifecycleScope` 上，
 * 用户按返回键退出书架（Activity 销毁）→ 正在下载的章节**一起被取消**，
 * 表现是"我的下载怎么全变成已取消了"。
 *
 * 单测没法真的销毁 Activity，但可以钉住两条关键性质：
 * 1. 队列作用域**不受任何调用方作用域取消的影响**；
 * 2. 它是**同一个进程级实例**（不会每次 attach 都换一个新的）。
 */
class QueueScopeTest {

    @Test
    fun appScopeSurvivesCallerCancellation() = runBlocking {
        val caller = CoroutineScope(SupervisorJob())
        // 模拟：Activity 被销毁 → 它的 lifecycleScope 被取消
        caller.cancel()

        assertTrue("调用方作用域取消了，队列作用域必须还活着", QueueScope.app.isActive)

        // 而且它真的还能跑任务（不是"看起来 isActive 但调度器死了"）
        var ran = false
        QueueScope.app.launch { ran = true }.join()
        assertTrue("队列作用域应当能继续执行任务", ran)
    }

    @Test
    fun appScopeIsASingleProcessWideInstance() {
        assertSame(QueueScope.app, QueueScope.app)
    }

    @Test
    fun oneTaskFailureDoesNotCancelSiblings() = runBlocking {
        // 这是 DownloadQueue.pump() 依赖的性质：每个下载任务都是**直接挂在队列作用域上**的，
        // 所以一个章节失败不会把别的任务连锁取消。
        // ⚠ SupervisorJob 只保护"直接子任务"——如果哪天改成在子协程里再套一层 launch，
        //   这条就会失效，这个用例就是那道防线。
        var siblingFinished = false
        val failing = QueueScope.app.launch(
            kotlinx.coroutines.CoroutineExceptionHandler { _, _ -> /* 吞掉未捕获异常日志 */ }
        ) { throw IllegalStateException("模拟某个下载任务失败") }
        val sibling = QueueScope.app.launch { delay(80); siblingFinished = true }
        runCatching { failing.join() }
        sibling.join()
        assertTrue("一个任务失败不该影响兄弟任务", siblingFinished)
    }

    @Test
    fun queueScopeStillUsableAfterATaskFailure() = runBlocking {
        // 一个任务失败后，队列作用域仍然可以继续跑新任务
        val bad = QueueScope.app.launch { throw IllegalStateException("模拟下载失败") }
        runCatching { bad.join() }
        var ran = false
        QueueScope.app.launch { ran = true }.join()
        assertTrue("失败之后还要能继续排队", ran)
    }
}
