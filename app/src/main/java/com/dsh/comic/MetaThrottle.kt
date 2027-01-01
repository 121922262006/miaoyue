package com.dsh.comic

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 元数据 / 标签远程接口的**节流调度器**（R79 / 清单 B-07）。
 *
 * 为什么需要它：书架刮削（Bangumi / AniList）与封面抓取都是「对第三方公开接口的突发请求」——
 * 批量刮 20 本时每本还要试多个关键词变体，几秒内就会发几十个请求，最容易触发限流或临时封禁；
 * 而且同类作品重复点「重试」时还会并发重复刷新同一关键词。
 *
 * 这里统一收口四条规则（参考 CMP `ThemeRequestScheduler` 与元数据仓库的退避口径，独立实现）：
 * 1. **同 key 互斥**：`path|归一化关键词` 相同的请求串行执行（复用 [KeyedLimiter]），同一作品不会并发重刷；
 * 2. **全局并发上限 + 相邻请求最小间隔**：上限与间隔都可在设置页「性能」组调整、即时生效（[configure]）；
 * 3. **路径级失败退避**：某个接口（域名）失败一次后 15 分钟内不再向它发请求（直接返回 [Result.Blocked]）；
 * 4. **连续失败熔断**：同一路径连续失败 3 次 → 熔断 15 分钟，并有明确文案与手动重试入口（[reset]）；任何一次成功清零失败计数。
 *
 * 纯逻辑、不依赖 Android：时钟与等待函数可注入，单测用虚拟时间即可覆盖退避 / 熔断 / 间隔。
 *
 * @param clock 当前时间（毫秒），默认系统时钟
 * @param sleeper 等待 [Long] 毫秒，默认 `delay`（可取消）
 * @param breakerThreshold 连续失败多少次触发熔断，默认 [BREAKER_THRESHOLD]
 */
class MetaThrottle(
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val sleeper: suspend (Long) -> Unit = { ms -> if (ms > 0) delay(ms) },
    private val breakerThreshold: Int = BREAKER_THRESHOLD,
) {
    /** 请求被拦下的原因。 */
    enum class BlockKind { NONE, BACKOFF, BREAKER }

    /** [run] 的结果：成功 / 被节流拦下（未执行） / 执行了但失败（已计入退避）。 */
    sealed class Result<out T> {
        data class Ok<T>(val value: T) : Result<T>()
        data class Blocked(val kind: BlockKind, val path: String, val retryAfterMs: Long, val message: String) : Result<Nothing>()
        data class Failed(val path: String, val error: Throwable) : Result<Nothing>()
    }

    /** 某个路径此刻的状态快照（诊断 / 测试 / 文案用）。 */
    data class Status(val path: String, val failures: Int, val kind: BlockKind, val retryAfterMs: Long)

    private class PathState {
        var failures = 0
        var backoffUntil = 0L
        var breakerUntil = 0L
    }

    private val limiter = KeyedLimiter(DEFAULT_CONCURRENCY)
    private val states = ConcurrentHashMap<String, PathState>()
    private val pacer = Mutex()
    private var lastStartAt: Long? = null

    @Volatile
    private var concurrency: Int = DEFAULT_CONCURRENCY

    @Volatile
    private var intervalMs: Long = DEFAULT_INTERVAL_MS

    /**
     * 应用最新配置（设置页改并发 / 间隔后调用，也可在批量任务开始前兜底调用一次）。
     * 越界值按 [sanitizeConcurrency] / [sanitizeIntervalMs] 钳制；对已经排队的请求同样生效（只影响尚未发出的那一步）。
     */
    fun configure(concurrency: Int, intervalMs: Long) {
        val c = sanitizeConcurrency(concurrency)
        val i = sanitizeIntervalMs(intervalMs)
        if (c != this.concurrency) {
            this.concurrency = c
            limiter.setMaxParallel(c)
        }
        this.intervalMs = i
    }

    fun currentConcurrency(): Int = concurrency

    fun currentIntervalMs(): Long = intervalMs

    /**
     * 在节流约束下执行一次远程请求。
     *
     * @param path 接口归属（域名或逻辑路径），退避 / 熔断按它分组
     * @param query 关键词（会经 [queryKey] 归一后作为同 key 互斥的键）
     * @param block 真正的请求；**失败必须抛异常**（HTTP 非 2xx / 空响应 / 网络异常都算失败）
     */
    suspend fun <T> run(path: String, query: String, block: suspend () -> T): Result<T> {
        val safePath = path.trim().ifEmpty { "unknown" }
        val key = safePath + "|" + queryKey(query)
        return limiter.withKey(key) {
            val st = stateOf(safePath)
            val blocked = blockedVerdict(safePath, st, clock())
            if (blocked != null) {
                return@withKey blocked
            }
            pace()
            try {
                val v = block()
                onSuccess(st)
                Result.Ok(v)
            } catch (e: CancellationException) {
                dropIfIdle(safePath, st)
                throw e
            } catch (e: Throwable) {
                onFailure(st, clock())
                Result.Failed(safePath, e)
            }
        }
    }

    /** 所有已记录路径的当前状态（按路径名排序）。 */
    fun status(): List<Status> {
        val now = clock()
        return states.entries.map { (p, st) ->
            synchronized(st) {
                val kind = when {
                    now < st.breakerUntil -> BlockKind.BREAKER
                    now < st.backoffUntil -> BlockKind.BACKOFF
                    else -> BlockKind.NONE
                }
                val left = when (kind) {
                    BlockKind.BREAKER -> st.breakerUntil - now
                    BlockKind.BACKOFF -> st.backoffUntil - now
                    BlockKind.NONE -> 0L
                }
                Status(p, st.failures, kind, left)
            }
        }.sortedBy { it.path }
    }

    /** 此刻处于退避或熔断中的路径。 */
    fun blockedStatuses(): List<Status> = status().filter { it.kind != BlockKind.NONE }

    /** 此刻是否有任何接口被退避 / 熔断拦住（UI 用它在「没搜到」时区分「源里真没有」与「被节流」）。 */
    fun isBlocked(): Boolean = blockedStatuses().isNotEmpty()

    /** 被拦路径的一句话汇总（给对话框正文用；没有则返回空串）。 */
    fun blockedSummary(): String = blockedStatuses().joinToString("；\n") { s ->
        when (s.kind) {
            BlockKind.BREAKER -> describeBreaker(s.path, s.failures, s.retryAfterMs)
            BlockKind.BACKOFF -> describeBackoff(s.path, s.retryAfterMs)
            BlockKind.NONE -> ""
        }
    }

    /** 手动重试：清空某条路径的退避 / 熔断记录。 */
    fun reset(path: String) {
        states.remove(path)
    }

    /** 手动重试：清空全部路径的退避 / 熔断记录。 */
    fun reset() {
        states.clear()
    }

    private fun stateOf(path: String): PathState = states.computeIfAbsent(path) { PathState() }

    private fun blockedVerdict(path: String, st: PathState, now: Long): Result.Blocked? {
        synchronized(st) {
            if (now < st.breakerUntil) {
                val left = st.breakerUntil - now
                return Result.Blocked(
                    BlockKind.BREAKER, path, left,
                    describeBreaker(path, st.failures.coerceAtLeast(breakerThreshold), left),
                )
            }
            if (now < st.backoffUntil) {
                val left = st.backoffUntil - now
                return Result.Blocked(BlockKind.BACKOFF, path, left, describeBackoff(path, left))
            }
        }
        return null
    }

    /** 相邻请求最小间隔：锁内只做「占位」（下一步最早能发的时刻），真正等待在锁外，不阻塞其它路径。 */
    private suspend fun pace() {
        val wait = pacer.withLock {
            val now = clock()
            val prev = lastStartAt
            val gap = intervalMs
            val w = if (prev == null) 0L else (gap - (now - prev)).coerceAtLeast(0L)
            lastStartAt = now + w
            w
        }
        if (wait > 0) sleeper(wait)
    }

    /** 取消不算失败：若这条路径还没留下任何失败记录，把临时建的状态去掉（不污染 status）。 */
    private fun dropIfIdle(path: String, st: PathState) {
        synchronized(st) {
            if (st.failures == 0 && st.backoffUntil == 0L && st.breakerUntil == 0L) {
                states.remove(path, st)
            }
        }
    }

    private fun onSuccess(st: PathState) {
        synchronized(st) {
            st.failures = 0
            st.backoffUntil = 0L
            st.breakerUntil = 0L
        }
    }

    private fun onFailure(st: PathState, now: Long) {
        synchronized(st) {
            st.failures += 1
            if (st.failures >= breakerThreshold) {
                st.breakerUntil = maxOf(st.breakerUntil, now + BREAKER_MS)
            }
            st.backoffUntil = maxOf(st.backoffUntil, now + PATH_BACKOFF_MS)
        }
    }

    companion object {
        const val DEFAULT_CONCURRENCY = 2
        const val MIN_CONCURRENCY = 1
        const val MAX_CONCURRENCY = 4
        const val DEFAULT_INTERVAL_MS = 600L
        const val MIN_INTERVAL_MS = 0L
        const val MAX_INTERVAL_MS = 5000L

        /** 路径失败后的退避时长（15 分钟）。 */
        const val PATH_BACKOFF_MS = 15 * 60 * 1000L

        /** 同一路径连续失败多少次触发熔断。 */
        const val BREAKER_THRESHOLD = 3

        /** 熔断时长（15 分钟）。 */
        const val BREAKER_MS = 15 * 60 * 1000L

        /** 设置页「元数据请求间隔」的可选档位（毫秒；0 = 不限）。 */
        val INTERVAL_CHOICES: LongArray = longArrayOf(0L, 300L, 600L, 1000L, 2000L)

        /** 设置页「元数据并发」的可选档位。 */
        val CONCURRENCY_CHOICES: IntArray = intArrayOf(1, 2, 3, 4)

        fun sanitizeConcurrency(n: Int): Int = n.coerceIn(MIN_CONCURRENCY, MAX_CONCURRENCY)

        fun sanitizeIntervalMs(ms: Long): Long = ms.coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)

        /** 关键词归一：去首尾空白、连续空白压成一个、转小写（用于同 key 互斥与节流文案）。 */
        fun queryKey(q: String): String = q.trim().replace(WHITESPACE, " ").lowercase(Locale.ROOT)

        /** 从 URL 取小写域名作为路径键；不是合法 URL 时回落为去空白小写原文。 */
        fun hostKey(url: String): String {
            val m = HOST_RE.find(url.trim())
            return m?.groupValues?.get(1)?.lowercase(Locale.ROOT) ?: url.trim().lowercase(Locale.ROOT)
        }

        /** 剩余毫秒折算成「N 分钟」（向上取整，至少 1）。 */
        fun minutesText(ms: Long): String = "${((ms.coerceAtLeast(0L) + 59_999L) / 60_000L).coerceAtLeast(1L)} 分钟"

        fun describeBackoff(path: String, leftMs: Long): String =
            "「$path」刚才请求失败，进入退避，约 ${minutesText(leftMs)} 后可自动重试"

        fun describeBreaker(path: String, failures: Int, leftMs: Long): String =
            "「$path」连续失败 $failures 次，已熔断，约 ${minutesText(leftMs)} 后可自动重试（也可立即手动重试）"

        private val WHITESPACE = Regex("\\s+")
        private val HOST_RE = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://([^/:?#]+)")
    }
}
