package com.dsh.comic.source

import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext

/**
 * 下载总带宽限速（A-04）。
 *
 * 所有图片字节读取共享一个「虚拟完成时刻」窗口：每读到一个分片就把额度排到队尾，
 * 到点才 sleep —— 多任务并行时总速率仍贴近上限（不超限），单任务时也平滑。
 *
 * - 限速值 KiB/s（0 = 不限，直接放行）；
 * - 只在图片用途的响应读取循环里调用；等待用协程 `delay`，可被暂停/取消立即打断。
 */
object DownloadBandwidth {

    @Volatile
    private var limitKib: Int = 0

    private var nextFreeAtMs: Long = 0L

    fun configure(kib: Int) {
        val v = kib.coerceIn(0, DownloadTuning.MAX_LIMIT_KIB)
        if (v != limitKib) {
            synchronisedReset(v)
        }
    }

    @Synchronized
    private fun synchronisedReset(v: Int) {
        limitKib = v
        nextFreeAtMs = 0L
    }

    fun currentLimitKib(): Int = limitKib

    /**
     * 纯计算：读取了 [bytes] 字节后，需要等待多少毫秒才能不超 [limitKib] 的总速率。
     *
     * @param nowMs 当前时刻
     * @param nextFreeAtMs 上一次排队的虚拟完成时刻
     * @return Pair(等待毫秒, 新的虚拟完成时刻)
     */
    internal fun schedule(bytes: Int, limitKib: Int, nowMs: Long, nextFreeAtMs: Long): Pair<Long, Long> {
        if (limitKib <= 0 || bytes <= 0) return 0L to nowMs
        val rateBytesPerSec = limitKib.toLong() * 1024L
        val costMs = (bytes.toLong() * 1000L + rateBytesPerSec - 1L) / rateBytesPerSec
        val start = maxOf(nowMs, nextFreeAtMs)
        val end = start + costMs.coerceAtLeast(1L)
        return (end - nowMs).coerceAtLeast(0L) to end
    }

    /** 消费一次读取额度（不限速时为 no-op）。 */
    suspend fun consume(bytes: Int) {
        val l = limitKib
        if (l <= 0 || bytes <= 0) return
        val waitMs: Long
        synchronized(this) {
            val now = System.currentTimeMillis()
            val (wait, end) = schedule(bytes, l, now, nextFreeAtMs)
            nextFreeAtMs = end
            waitMs = wait
        }
        if (waitMs > 0L) {
            // delay 期间可被取消；上面已预占额度，取消后窗口最多偏慢一点（保守不超速）
            delay(waitMs.coerceAtMost(30_000L))
        }
        currentCoroutineContext().ensureActive()
    }
}