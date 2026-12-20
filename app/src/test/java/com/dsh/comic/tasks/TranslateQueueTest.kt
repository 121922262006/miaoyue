package com.dsh.comic.tasks

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * [TranslateQueue] 的持久化语义。
 *
 * ## 为什么这几条必须测
 *
 * 队列是「睡前排 5 本、早上起来全好」的唯一状态载体，进程随时可能被杀。
 * 状态一旦算错，用户看到的是**错的进度**或者**重复翻**：
 *
 * - 重复入队没去重 → 同一本书翻两遍，白等半小时
 * - 已完成的书不能重排 → 想「再翻一遍」时点了没反应
 * - `pending` 把终态也算进去 → UI 永远显示「还有 N 本没跑」，看着像卡住
 * - `hasRunning` 判错 → 明明在跑却显示「开始」，点一下又起一个执行器
 *
 * 这些都是纯状态逻辑，全平台可测，不需要真机。
 */
@RunWith(RobolectricTestRunner::class)
class TranslateQueueTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        TranslateQueue.clearAll(ctx)
    }

    @After
    fun tearDown() {
        TranslateQueue.clearAll(ctx)
    }

    @Test
    fun `书的 uri 类型 大小 能存能读（执行器要靠它重建 Comic）`() {
        // 书架上的书大多是 SAF 书，不在 ComicCache 里；执行器只能靠这三项重建，
        // 丢了就会「书架有书但队列一本都跑不了」。
        TranslateQueue.enqueue(
            ctx,
            listOf(
                TranslateQueue.Item(
                    bookKey = "primary:Comics/foo",
                    title = "foo",
                    total = 120,
                    uri = "content://com.android.externalstorage.documents/tree/primary%3AComics/document/primary%3AComics%2Ffoo",
                    kind = "ZIP",
                    sizeBytes = 123456789L,
                )
            ),
        )
        val it = TranslateQueue.load(ctx).single()
        assertEquals("primary:Comics/foo", it.bookKey)
        assertTrue(it.uri.startsWith("content://"))
        assertEquals("ZIP", it.kind)
        assertEquals(123456789L, it.sizeBytes)
    }

    private fun item(key: String, total: Int = 100) =
        TranslateQueue.Item(bookKey = key, title = "书 $key", total = total)

    @Test
    fun `入队后可读回，字段不丢`() {
        TranslateQueue.enqueue(ctx, listOf(item("a", 50)))
        val list = TranslateQueue.load(ctx)
        assertEquals(1, list.size)
        assertEquals("a", list[0].bookKey)
        assertEquals("书 a", list[0].title)
        assertEquals(50, list[0].total)
        assertEquals(TranslateQueue.WAITING, list[0].status)
    }

    @Test
    fun `同一本未完成时重复入队不会加两条`() {
        TranslateQueue.enqueue(ctx, listOf(item("a")))
        TranslateQueue.enqueue(ctx, listOf(item("a")))
        assertEquals(1, TranslateQueue.load(ctx).size)
    }

    @Test
    fun `已完成的书再次入队会重置为等待`() {
        TranslateQueue.enqueue(ctx, listOf(item("a")))
        TranslateQueue.update(ctx, "a") { it.copy(status = TranslateQueue.DONE, done = 100) }
        assertTrue(TranslateQueue.load(ctx)[0].isTerminal)

        TranslateQueue.enqueue(ctx, listOf(item("a")))
        val again = TranslateQueue.load(ctx)[0]
        assertEquals(TranslateQueue.WAITING, again.status)
        assertEquals(0, again.done)   // 重置 = 从头再翻
    }

    @Test
    fun `pending 只算未终态，hasRunning 只认 RUNNING`() {
        TranslateQueue.enqueue(ctx, listOf(item("a"), item("b"), item("c")))
        TranslateQueue.update(ctx, "a") { it.copy(status = TranslateQueue.DONE) }
        TranslateQueue.update(ctx, "b") { it.copy(status = TranslateQueue.RUNNING) }

        assertEquals(2, TranslateQueue.pending(ctx))   // b(运行中) + c(等待)
        assertTrue(TranslateQueue.hasRunning(ctx))
    }

    @Test
    fun `clearFinished 只删终态，失败项也清掉`() {
        TranslateQueue.enqueue(ctx, listOf(item("a"), item("b"), item("c")))
        TranslateQueue.update(ctx, "a") { it.copy(status = TranslateQueue.DONE) }
        TranslateQueue.update(ctx, "b") { it.copy(status = TranslateQueue.FAILED, message = "打不开") }

        TranslateQueue.clearFinished(ctx)
        val left = TranslateQueue.load(ctx)
        assertEquals(1, left.size)
        assertEquals("c", left[0].bookKey)
        assertFalse(left[0].isTerminal)
    }

    @Test
    fun `失败原因能存能读（用户要看得见为什么跳过）`() {
        TranslateQueue.enqueue(ctx, listOf(item("a")))
        TranslateQueue.update(ctx, "a") {
            it.copy(status = TranslateQueue.FAILED, message = "书上找不到这本书（可能已删除）")
        }
        assertEquals(
            "书上找不到这本书（可能已删除）",
            TranslateQueue.load(ctx)[0].message,
        )
    }

    @Test
    fun `clearAll 清空所有队列条目（含完成失败等待）`() {
        // 「清除全部译文」除了删译文目录，也要把队列 SP 里残留的 DONE/FAILED/陈旧计数清掉；
        // 否则重进设置页还能看到旧条目。这里钉住 clearAll 是整表清空，而不是只清终态。
        TranslateQueue.enqueue(ctx, listOf(item("a"), item("b"), item("c")))
        TranslateQueue.update(ctx, "a") { it.copy(status = TranslateQueue.DONE, done = 100) }
        TranslateQueue.update(ctx, "b") { it.copy(status = TranslateQueue.FAILED, message = "打不开") }
        assertEquals(3, TranslateQueue.load(ctx).size)

        TranslateQueue.clearAll(ctx)
        assertTrue(TranslateQueue.load(ctx).isEmpty())
    }

    @Test
    fun `队列清空后 update 回写不会把条目重建出来`() {
        TranslateQueue.enqueue(ctx, listOf(item("a", 50)))
        TranslateQueue.clearAll(ctx)
        // 收尾的取消/完成回写：空表防线直接返回，不保存、不重建条目
        TranslateQueue.update(ctx, "a") { it.copy(status = TranslateQueue.DONE, done = 50) }
        assertTrue(TranslateQueue.load(ctx).isEmpty())
    }

    @Test
    fun `对账把残留 running 落盘为 waiting 并保留 done`() {
        TranslateQueue.enqueue(ctx, listOf(item("a", 16)))
        TranslateQueue.update(ctx, "a") { it.copy(status = TranslateQueue.RUNNING, done = 11) }

        val reconciled = TranslateQueue.reconcile(ctx, runningNow = false)
        assertEquals(1, reconciled.size)
        assertEquals(TranslateQueue.WAITING, reconciled[0].status)
        assertEquals("已停止（可继续）", reconciled[0].message)
        assertEquals(11, reconciled[0].done)
        // 已落盘：直接读 SP 也要是 waiting
        assertEquals(TranslateQueue.WAITING, TranslateQueue.load(ctx)[0].status)
    }

    @Test
    fun `执行器在跑时对账不改写条目状态`() {
        TranslateQueue.enqueue(ctx, listOf(item("a", 16)))
        TranslateQueue.update(ctx, "a") { it.copy(status = TranslateQueue.RUNNING, done = 11) }

        val reconciled = TranslateQueue.reconcile(ctx, runningNow = true)
        assertEquals(TranslateQueue.RUNNING, reconciled[0].status)
        assertEquals(11, reconciled[0].done)
    }

    @Test
    fun `无残留 running 时对账返回等价内容 不改条目`() {
        TranslateQueue.enqueue(ctx, listOf(item("a", 50), item("b", 20)))
        TranslateQueue.update(ctx, "a") { it.copy(status = TranslateQueue.DONE, done = 50) }

        val before = TranslateQueue.load(ctx)
        val after = TranslateQueue.reconcile(ctx, runningNow = false)
        assertEquals(before, after)
        assertEquals(TranslateQueue.DONE, TranslateQueue.load(ctx)[0].status)
    }

    @Test
    @Throws(Exception::class)
    fun `并发 update 标完成 与 reconcile 不互相覆盖丢更新`() {
        // 复现主线程构建设置页（reconcile）与 IO 协程（update）同时读-改-写 SP 的窄竞态：
        // 无锁时 reconcile 读到 RUNNING 映射成 WAITING 后落盘，会把刚标成 DONE 的条目盖掉。
        repeat(30) {
            TranslateQueue.clearAll(ctx)
            TranslateQueue.enqueue(ctx, listOf(item("a", 16)))
            TranslateQueue.update(ctx, "a") { it.copy(status = TranslateQueue.RUNNING, done = 11) }

            val t1 = Thread {
                TranslateQueue.update(ctx, "a") { it.copy(status = TranslateQueue.DONE, done = 16) }
            }
            val t2 = Thread { TranslateQueue.reconcile(ctx, runningNow = false) }
            t1.start()
            t2.start()
            t1.join()
            t2.join()

            val left = TranslateQueue.load(ctx)
            assertEquals(1, left.size)
            assertEquals(TranslateQueue.DONE, left[0].status)
            assertEquals(16, left[0].done)
        }
    }

    // ---- remove 死条目 ----

    @Test
    fun `remove 存在条目 删除并落盘`() {
        TranslateQueue.enqueue(ctx, listOf(item("a", 16), item("b", 10)))
        TranslateQueue.remove(ctx, "a")
        val left = TranslateQueue.load(ctx)
        assertEquals(1, left.size)
        assertEquals("b", left[0].bookKey)
    }

    @Test
    fun `remove 不存在的条目 无变化不落盘`() {
        TranslateQueue.enqueue(ctx, listOf(item("a", 16)))
        TranslateQueue.remove(ctx, "ghost")
        val left = TranslateQueue.load(ctx)
        assertEquals(1, left.size)
        assertEquals("a", left[0].bookKey)
    }

    @Test
    fun `remove 后 update 不会把条目重建出来`() {
        TranslateQueue.enqueue(ctx, listOf(item("a", 16)))
        TranslateQueue.remove(ctx, "a")
        // 收尾回写命中已删除的条目：空表防线 / 不匹配，都不得重建
        TranslateQueue.update(ctx, "a") { it.copy(status = TranslateQueue.DONE, done = 16) }
        assertTrue(TranslateQueue.load(ctx).isEmpty())
    }
}
