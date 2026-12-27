package com.dsh.comic.source

/**
 * 分级超时 + 有界退避重试策略（B-02）。
 *
 * 纯函数，便于单测钉死口径：
 * - 三档用途 [Purpose]：API（搜索/详情/目录）、HTML（网页/订阅/RSS 页面）、IMAGE（图片字节），
 *   各自映射连接 / 读取 / 整通超时；
 * - 可重试状态码只有 429 与 5xx；400/401/403/404 等客户端错误绝不重试；
 * - 非幂等请求（POST）只在**建立连接前**失败（DNS / 连接 / 连接超时）时才重试，
 *   响应阶段失败不重放；
 * - 退避间隔 `320ms × 尝试序号`，封顶 [MAX_BACKOFF_MS]；总尝试次数封顶 [MAX_ATTEMPTS]。
 */
object RetryPolicy {

    enum class Purpose { API, HTML, IMAGE }

    data class Timeouts(val connectMs: Long, val readMs: Long, val callMs: Long)

    /** 已发起并失败过的请求形态。 */
    enum class Failure {
        /** 建连前失败：DNS 解析 / 连接拒绝 / 连接超时 */
        CONNECT,
        /** 建连后、读响应阶段失败：读超时 / 连接被重置 / 中断 */
        IO,
        /** 收到 HTTP 响应但状态码非 2xx */
        HTTP,
    }

    const val MAX_ATTEMPTS: Int = 3
    const val BASE_BACKOFF_MS: Long = 320L
    const val MAX_BACKOFF_MS: Long = 2_000L

    /** 用途 → 超时三档。 */
    fun timeouts(purpose: Purpose): Timeouts = when (purpose) {
        Purpose.API -> Timeouts(connectMs = 10_000L, readMs = 20_000L, callMs = 30_000L)
        Purpose.HTML -> Timeouts(connectMs = 15_000L, readMs = 25_000L, callMs = 40_000L)
        Purpose.IMAGE -> Timeouts(connectMs = 15_000L, readMs = 30_000L, callMs = 60_000L)
    }

    /** HTTP 状态码是否值得重试：仅 429 与 5xx。 */
    fun isRetryableStatus(code: Int): Boolean = code == 429 || code in 500..599

    /**
     * 第 `attemptsDone + 1` 次尝试失败后是否还应该重试。
     *
     * @param isIdempotent GET 等幂等方法为 true；POST 为 false
     * @param attemptsDone 已经用完的尝试次数（首次请求失败时为 1）
     * @param failure 失败所处阶段
     * @param status 失败为 [Failure.HTTP] 时的状态码
     */
    fun shouldRetry(
        isIdempotent: Boolean,
        attemptsDone: Int,
        failure: Failure,
        status: Int? = null,
    ): Boolean {
        if (attemptsDone >= MAX_ATTEMPTS) return false
        if (!isIdempotent) return failure == Failure.CONNECT
        return when (failure) {
            Failure.HTTP -> status != null && isRetryableStatus(status)
            Failure.CONNECT, Failure.IO -> true
        }
    }

    /** 第 `failedAttempt`（1 起）次失败后的等待毫秒数。 */
    fun backoffMs(failedAttempt: Int): Long {
        val k = failedAttempt.coerceAtLeast(1).toLong()
        return (BASE_BACKOFF_MS * k).coerceAtMost(MAX_BACKOFF_MS)
    }
}