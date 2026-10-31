package com.dsh.comic

/**
 * 阅读进度写入节流（纯逻辑，不碰 Context / Handler，便于 JVM 单测）。
 *
 * ## 为什么需要
 * `ReaderActivity.onPositionChanged()` 挂在 `RecyclerView.onScrolled` 上 —— **每帧都会调**。
 * 它原来每次都写两条 SharedPreferences，而 `SharedPreferences.apply()` 每次都要把
 * **整份 prefs XML** 重写一遍。连续滚动 10 秒 ≈ 600 帧 ≈ 1200 次整文件写。
 *
 * 代价不只是耗电：离开页面时系统会 `QueuedWork.waitToFinish()` 等这些写落盘，
 * 积压多时主线程直接卡住（表现是"退出阅读器时顿一下"）。
 *
 * ## 三条规则
 * 1. **同一页**：`isRedundant` 为真，一个字节都不写（滚动时绝大多数回调落在这一条）；
 * 2. 距上次写不足 [intervalMs]：先攒成 [pending]，由调用方安排一次延迟补写；
 * 3. 其余：立即写，并 `markWritten` 记住。
 *
 * ## 不变量（单测就是盯着这个）
 * - **被节流**的那次一定进 [pending]，并且后续的 `offer` 会用**更新的页**覆盖它 ——
 *   所以"滚到第 50 页就停下不动"时，那次写一定会被 [takePending] 取到，不会丢。
 * - 翻回"上次已经写过的位置"时，[pending] 会被**丢掉**：那是个用户已经离开的中间页，
 *   再补写它就是记错位置。
 * - [takePending] 取过一次就清空，重复调用返回 null（避免重复写）。
 * - [markWritten] 会顺手清掉 pending：调用方已经写了更新的位置，旧的攒着没意义。
 *
 * 时间由调用方传入（`SystemClock.elapsedRealtime()`），不在这里取 ——
 * 这样单测能精确控制"过了多少毫秒"。
 */
internal class ProgressThrottle(private val intervalMs: Long) {

    private var savedKey: String? = null
    private var savedPage = -1
    private var savedAt = 0L

    private var pendingKey: String? = null
    private var pendingPage = -1

    /** 与上次写过的完全一致（同章同页）→ 调用方直接返回，连 pending 都不用动。 */
    fun isRedundant(key: String, page: Int): Boolean = key == savedKey && page == savedPage

    /**
     * 提交一次"现在在第 [page] 页"。
     *
     * @return `true` = 现在就该写（内部已 `markWritten`）；
     *         `false` = 被节流（已存进 pending，调用方要按 [pendingDelay] 安排补写），
     *         或者本来就不用写（同章同页 / 翻回了已写过的位置）。
     */
    fun offer(key: String, page: Int, now: Long): Boolean {
        if (isRedundant(key, page)) {
            // ★ 翻回了"上次已经写过的位置"（5→6→5）：之前攒的那次（6）**已经过期**，
            //   必须丢掉 —— 否则 500ms 后的补写会把一个用户已经离开的页写进去，
            //   而这时候如果进程被系统杀掉（来不及 onPause），下次就从第 6 页开始。
            pendingKey = null
            pendingPage = -1
            return false
        }
        if (now - savedAt < intervalMs) {
            pendingKey = key
            pendingPage = page
            return false
        }
        markWritten(key, page, now)
        return true
    }

    /**
     * 取走攒着的那次写。
     *
     * @return 该写的 `(key, page)`；没有、或攒的值已经等于写过的值 → `null`
     */
    fun takePending(now: Long): Pair<String, Int>? {
        val key = pendingKey ?: return null
        val page = pendingPage
        pendingKey = null
        pendingPage = -1
        if (isRedundant(key, page)) return null
        markWritten(key, page, now)
        return key to page
    }

    /** 调用方自己直接写了一次（例如 `onPause` 的兜底写），把内部状态同步过去。 */
    fun markWritten(key: String, page: Int, now: Long) {
        savedKey = key
        savedPage = page
        savedAt = now
        pendingKey = null
        pendingPage = -1
    }

    /** 攒着的那次还要等多久（毫秒）；没有 pending 返回 0。至少给 1ms，避免 0 延迟的忙循环。 */
    fun pendingDelay(now: Long): Long {
        if (pendingKey == null) return 0L
        return (intervalMs - (now - savedAt)).coerceAtLeast(1L)
    }

    /** 有没有攒着没写的（诊断/测试用）。 */
    fun hasPending(): Boolean = pendingKey != null
}
