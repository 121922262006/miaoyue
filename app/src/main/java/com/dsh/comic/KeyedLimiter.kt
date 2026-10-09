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
 * Mihon 在这件事上的工程决策是「单源禁止并发 + 最多 5 个源并行」（见
 * <https://mihon.app/docs/faq/downloads>），我们照抄这个策略：
 *
 * - 抓同一本书的多个章节（同一个源）→ 逐章串行；
 * - 以后同时下多本书（不同源）→ 最多 [maxParallel] 本并行。
 *
 * 锁的获取顺序固定为「先 key 锁、再全局许可」，不存在交叉等待，因此不会死锁。
 */
class KeyedLimiter(private val maxParallel: Int = 3) {

    private val global = Semaphore(maxParallel)
    private val keys = ConcurrentHashMap<String, Mutex>()

    /** 在 [key] 的串行区内执行 [block]（不同 key 之间仍受 [maxParallel] 限制）。 */
    suspend fun <T> withKey(key: String, block: suspend () -> T): T {
        val mutex = keys.computeIfAbsent(key) { Mutex() }
        return mutex.withLock { global.withPermit { block() } }
    }

    /** 正在跟踪的 key 数量（诊断/测试用）。 */
    val trackedKeys: Int get() = keys.size
}
