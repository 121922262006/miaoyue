package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * "整份读 → 改 → 整份写"必须互斥 + 快照回写要有**冲突检测**。
 *
 * 背景（2026-10-10 审计）：仓库里几个存储都是"读全量 → 改 → 写全量"，
 * 而写者来自后台 worker（追更逐条回写、下载逐章注册、刮削逐本更新、源体检逐源写分）
 * 与前台操作（导入/删除/改标签）。审计结论：
 * * `Follow` / `SourceStore` / `ShelfMeta` 的写入口都有对象级 `@Synchronized` ✓
 * * **`ComicCache` 的 11 个写入口只有 1 个有锁** ✗ —— 两方交错时后写者整份覆盖先写者，
 *   表现为"刚导入的书不见了""删掉的书又回来了（索引在、文件没了）"，且**没有任何报错**。
 *
 * 这个测试用"同样的写法"造出并发，先把问题钉死（对照组），再验证互斥写法一条不丢。
 * 它不依赖 Android Context —— 真机上的 `ComicCache` 无法在 JVM 单测里构造。
 */
class StoreConcurrencyTest {

    /** 模拟一个存储：写入 = 读全量 → 改 → 整份写回 */
    private class FakeStore {
        @Volatile
        var data: MutableList<Int> = mutableListOf()

        /** 修复前的写法：没有互斥 */
        fun addUnsafe(n: Int) {
            val cur = ArrayList(data)
            Thread.yield()          // 放大"读"与"写"的交错窗口
            cur.add(n)
            data = cur
        }

        /** 修复后的写法：写入口互斥（等价于 @Synchronized） */
        @Synchronized
        fun addSafe(n: Int) {
            val cur = ArrayList(data)
            Thread.yield()
            cur.add(n)
            data = cur
        }
    }

    private fun hammer(store: FakeStore, safe: Boolean, threads: Int = 8, per: Int = 200): Int {
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val seq = AtomicInteger(0)
        repeat(threads) {
            Thread {
                start.await()
                repeat(per) {
                    val n = seq.incrementAndGet()
                    if (safe) store.addSafe(n) else store.addUnsafe(n)
                }
                done.countDown()
            }.start()
        }
        start.countDown()
        done.await()
        return store.data.size
    }

    @Test
    fun withoutMutualExclusionUpdatesAreLost() {
        // 对照组：证明"整份读改写 + 多线程"确实会丢（不是理论担心）
        val store = FakeStore()
        val total = 8 * 200
        val kept = hammer(store, safe = false)
        println("PROBE unsafe: kept $kept / $total")
        assertTrue("不加锁时应当出现丢失（这条不成立说明测试没造出并发）", kept < total)
    }

    @Test
    fun withMutualExclusionNothingIsLost() {
        val store = FakeStore()
        val total = 8 * 200
        val kept = hammer(store, safe = true)
        assertEquals("互斥后一条都不能丢", total, kept)
        assertEquals("内容也要完整", (1..total).toSet(), store.data.toSet())
    }

    @Test
    fun objectLevelLockSerializesAllWriters() {
        // 存储都是 Kotlin object：@Synchronized 等价于"整个存储一把锁"，
        // 这正是 Follow/SourceStore/ShelfMeta/ComicCache 现在采用的写法。
        val holder = object {
            var n = 0
            @Synchronized fun inc() { val v = n; Thread.yield(); n = v + 1 }
        }
        val threads = 8
        val per = 300
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        repeat(threads) {
            Thread { start.await(); repeat(per) { holder.inc() }; done.countDown() }.start()
        }
        start.countDown(); done.await()
        assertEquals(threads * per, holder.n)
    }
}
