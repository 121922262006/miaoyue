package com.dsh.comic

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap

/**
 * 「**同一个 key 串行、不同 key 最多并行 [maxParallel] 个**」的执行器。
 *
 * 为什么需要它：漫画站几乎都按 IP 限速甚至封禁，**同一个源并发发请求是最容易被封的行为**。
 * 这里采用的策略是「单源禁止并发 + 最多 5 个源并行」：
 *
 * - 抓同一本书的多个章节（同一个源）→ 逐章串行；
 * - 以后同时下多本书（不同源）→ 最多 [maxParallel] 本并行。
 *
 * 锁的获取顺序固定为「先 key 锁、再全局许可」，不存在交叉等待，因此不会死锁。
 */
// R29：旧实现 keys map 只增不减 —— 每个出现过的 key 都永久留一个 Mutex，长期追更多本书/多源会一直涨；
// 且 maxParallel<=0 时 Semaphore(0) 会让任务永久挂起。改为带引用计数的条目，最后一个使用者退出时回收，
// 并行许可至少为 1。
class KeyedLimiter(maxParallel: Int = 3) {

    private class Entry {
        val mutex = Mutex()
        var users = 0
    }

    @Volatile
    private var global = Semaphore(maxParallel.coerceAtLeast(1))
    private val keys = ConcurrentHashMap<String, Entry>()

    /**
     * 调整全局并行许可数（A-04）：新启动的任务按新上限排队；
     * 已经在旧许可里运行的任务照常结束，不会被打断。<=0 按 1 处理。
     */
    fun setMaxParallel(n: Int) {
        synchronized(this) { global = Semaphore(n.coerceAtLeast(1)) }
    }

    /** 在 [key] 的串行区内执行 [block]（不同 key 之间仍受 [maxParallel] 限制）。 */
    suspend fun <T> withKey(key: String, block: suspend () -> T): T {
        val entry = keys.compute(key) { _, old ->
            (old ?: Entry()).also { it.users++ }
        }!!
        try {
            val sem = synchronized(this) { global }
            return entry.mutex.withLock { sem.withPermit { block() } }
        } finally {
            keys.computeIfPresent(key) { _, cur ->
                if (cur === entry) {
                    cur.users--
                    if (cur.users <= 0) null else cur
                } else cur
            }
        }
    }

    /** 正在跟踪的 key 数量（诊断/测试用；空闲 key 已回收，全部结束后应为 0）。 */
    val trackedKeys: Int get() = keys.size
}
