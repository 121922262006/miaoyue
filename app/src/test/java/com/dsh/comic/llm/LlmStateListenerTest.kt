package com.dsh.comic.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * [LlmRuntime] 的就绪状态通知：设置页靠它把「本地翻译模型」那一行的文案改对。
 *
 * ## 为什么这几条必须存在
 * 这组回调会在 **`onTrimMemory` 里**被触发（`releaseIfIdle` → `close` → 通知）。
 * `onTrimMemory` 是系统在任意线程、任意时刻回调的，里面抛一个异常就是整个进程崩。
 * 所以「一个订阅方抛异常不能连累别人、也不能把异常抛回调用方」不是洁癖，是底线。
 *
 * 另一条底线是**不该喊的时候别喊**：`close()` 在"本来就没加载"时也会被调用
 * （删除模型、`reload()` 的前半段），这时候发通知只会让 UI 白刷新一次。
 */
class LlmStateListenerTest {

    /** 每个测试自己清理，别让监听器漏到下一个测试里（LlmRuntime 是进程级 object）。 */
    private val added = ArrayList<() -> Unit>()

    private fun listen(l: () -> Unit) {
        LlmRuntime.addStateListener(l)
        added += l
    }

    @org.junit.After
    fun tearDown() {
        added.forEach { LlmRuntime.removeStateListener(it) }
        added.clear()
    }

    @Test
    fun `通知会打到所有订阅者`() {
        val a = AtomicInteger(0)
        val b = AtomicInteger(0)
        listen { a.incrementAndGet() }
        listen { b.incrementAndGet() }

        LlmRuntime.notifyStateChanged()

        assertEquals("第一个订阅者没收到", 1, a.get())
        assertEquals("第二个订阅者没收到", 1, b.get())
    }

    @Test
    fun `退订后不再收到`() {
        val n = AtomicInteger(0)
        val l: () -> Unit = { n.incrementAndGet() }
        LlmRuntime.addStateListener(l)
        LlmRuntime.notifyStateChanged()
        assertEquals(1, n.get())

        LlmRuntime.removeStateListener(l)
        LlmRuntime.notifyStateChanged()
        assertEquals("退订之后不该再被回调（否则旧 Activity 会被一直改）", 1, n.get())
    }

    @Test
    fun `一个订阅者抛异常不影响其他人，也不把异常抛回调用方`() {
        val good = AtomicInteger(0)
        listen { throw IllegalStateException("模拟订阅方炸了") }
        listen { good.incrementAndGet() }

        // 不包 assertThrows：这里要的正是"不抛"
        LlmRuntime.notifyStateChanged()

        assertEquals("前面的订阅方抛异常，后面的必须照常收到", 1, good.get())
    }

    @Test
    fun `没有订阅者时通知是安全的`() {
        // 绝大多数用户从没打开过设置页，订阅表是空的
        LlmRuntime.notifyStateChanged()
    }

    @Test
    fun `本来就没加载时 close 不发通知`() {
        val n = AtomicInteger(0)
        listen { n.incrementAndGet() }

        // JVM 单测里 native 库从没 load 过，ready 恒为 false
        LlamaCppTranslator.close()

        assertEquals("空 close 不该惊动 UI", 0, n.get())
    }

    @Test
    fun `releaseIfIdle 没释放成功时不发通知`() {
        val n = AtomicInteger(0)
        listen { n.incrementAndGet() }

        assertFalse(LlamaCppTranslator.releaseIfIdle())

        assertEquals("没释放就别说状态变了", 0, n.get())
    }
}
