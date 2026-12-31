package com.dsh.comic

import com.dsh.comic.source.RetryPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R41 / B-02：分级超时与有界退避重试策略。
 */
class RetryPolicyTest {

    @Test
    fun timeoutsAreTieredByPurpose() {
        val api = RetryPolicy.timeouts(RetryPolicy.Purpose.API)
        val html = RetryPolicy.timeouts(RetryPolicy.Purpose.HTML)
        val img = RetryPolicy.timeouts(RetryPolicy.Purpose.IMAGE)
        assertEquals(10_000L, api.connectMs)
        assertTrue("HTML 读取超时 >= API", html.readMs >= api.readMs)
        assertTrue("图片读取/整通超时最宽", img.readMs >= html.readMs && img.callMs >= html.callMs)
        for (t in listOf(api, html, img)) {
            assertTrue(t.connectMs > 0 && t.readMs > 0 && t.callMs >= t.readMs)
        }
    }

    @Test
    fun retryableStatusesAreOnly429And5xx() {
        assertTrue(RetryPolicy.isRetryableStatus(429))
        assertTrue(RetryPolicy.isRetryableStatus(500))
        assertTrue(RetryPolicy.isRetryableStatus(503))
        assertTrue(RetryPolicy.isRetryableStatus(599))
        for (c in listOf(400, 401, 403, 404, 410, 302, 200)) {
            assertFalse("HTTP $c 不应重试", RetryPolicy.isRetryableStatus(c))
        }
    }

    @Test
    fun idempotentRetriesOnTransportAndRetryableHttp() {
        assertTrue(RetryPolicy.shouldRetry(true, 1, RetryPolicy.Failure.CONNECT))
        assertTrue(RetryPolicy.shouldRetry(true, 1, RetryPolicy.Failure.IO))
        assertTrue(RetryPolicy.shouldRetry(true, 1, RetryPolicy.Failure.HTTP, 503))
        assertTrue(RetryPolicy.shouldRetry(true, 1, RetryPolicy.Failure.HTTP, 429))
        assertFalse(RetryPolicy.shouldRetry(true, 1, RetryPolicy.Failure.HTTP, 404))
        assertFalse(RetryPolicy.shouldRetry(true, 1, RetryPolicy.Failure.HTTP, 403))
    }

    @Test
    fun postOnlyRetriesBeforeConnectionEstablished() {
        assertTrue("建连前失败可重试", RetryPolicy.shouldRetry(false, 1, RetryPolicy.Failure.CONNECT))
        assertFalse("已建连后失败不重放", RetryPolicy.shouldRetry(false, 1, RetryPolicy.Failure.IO))
        assertFalse("收到响应（即使 5xx）不重放", RetryPolicy.shouldRetry(false, 1, RetryPolicy.Failure.HTTP, 503))
    }

    @Test
    fun attemptsAreBounded() {
        assertTrue(RetryPolicy.shouldRetry(true, RetryPolicy.MAX_ATTEMPTS - 1, RetryPolicy.Failure.IO))
        assertFalse(RetryPolicy.shouldRetry(true, RetryPolicy.MAX_ATTEMPTS, RetryPolicy.Failure.IO))
        assertFalse(RetryPolicy.shouldRetry(true, RetryPolicy.MAX_ATTEMPTS + 3, RetryPolicy.Failure.CONNECT))
    }

    @Test
    fun backoffGrowsLinearlyAndIsCapped() {
        assertEquals(320L, RetryPolicy.backoffMs(1))
        assertEquals(640L, RetryPolicy.backoffMs(2))
        assertEquals(960L, RetryPolicy.backoffMs(3))
        assertEquals(RetryPolicy.MAX_BACKOFF_MS, RetryPolicy.backoffMs(10))
        assertEquals("非法小值按第 1 次处理", 320L, RetryPolicy.backoffMs(0))
    }

    // ---- R70 / C-13：图片加载重试次数 / 请求超时可调 ----

    @Test
    fun imageTuningDefaultsMatchLegacyBehavior() {
        RetryPolicy.resetImageTuning()
        val img = RetryPolicy.timeouts(RetryPolicy.Purpose.IMAGE)
        assertEquals("默认连接超时 = 旧 15s", 15_000L, img.connectMs)
        assertEquals("默认读取超时 = 旧 30s", 30_000L, img.readMs)
        assertEquals("默认整通超时 = 旧 60s", 60_000L, img.callMs)
        assertEquals(2, RetryPolicy.imageRetries)
        assertEquals(15, RetryPolicy.imageTimeoutSec)
        assertEquals("默认总尝试次数 = 旧 MAX_ATTEMPTS", RetryPolicy.MAX_ATTEMPTS, RetryPolicy.imageMaxAttempts())
        assertEquals(RetryPolicy.MAX_ATTEMPTS, RetryPolicy.maxAttempts(RetryPolicy.Purpose.IMAGE))
        assertEquals(RetryPolicy.MAX_ATTEMPTS, RetryPolicy.maxAttempts(RetryPolicy.Purpose.API))
        assertEquals(RetryPolicy.MAX_ATTEMPTS, RetryPolicy.maxAttempts(RetryPolicy.Purpose.HTML))
        // 与 Prefs 默认值一致（两处口径不漂）
        assertEquals(Prefs.DEFAULT_IMAGE_RETRIES, RetryPolicy.DEFAULT_IMAGE_RETRIES)
        assertEquals(Prefs.DEFAULT_IMAGE_TIMEOUT_SEC, RetryPolicy.DEFAULT_IMAGE_TIMEOUT_SEC)
        assertEquals(Prefs.MAX_IMAGE_RETRIES, RetryPolicy.MAX_IMAGE_RETRIES)
        assertEquals(Prefs.MIN_IMAGE_TIMEOUT_SEC, RetryPolicy.MIN_IMAGE_TIMEOUT_SEC)
        assertEquals(Prefs.MAX_IMAGE_TIMEOUT_SEC, RetryPolicy.MAX_IMAGE_TIMEOUT_SEC)
    }

    @Test
    fun imageTuningScalesTimeoutsAndAttempts() {
        try {
            // 不重试 + 30 秒基准：连接 30s / 读取 60s / 整通 120s；总尝试 1 次
            RetryPolicy.applyImageTuning(retries = 0, timeoutSec = 30)
            val img = RetryPolicy.timeouts(RetryPolicy.Purpose.IMAGE)
            assertEquals(30_000L, img.connectMs)
            assertEquals(60_000L, img.readMs)
            assertEquals(120_000L, img.callMs)
            assertEquals(1, RetryPolicy.maxAttempts(RetryPolicy.Purpose.IMAGE))
            assertFalse(
                "不重试：首次失败即停",
                RetryPolicy.shouldRetry(true, 1, RetryPolicy.Failure.IO, maxAttempts = RetryPolicy.maxAttempts(RetryPolicy.Purpose.IMAGE))
            )
            // 其它档位不受影响
            assertEquals(10_000L, RetryPolicy.timeouts(RetryPolicy.Purpose.API).connectMs)
            assertEquals(15_000L, RetryPolicy.timeouts(RetryPolicy.Purpose.HTML).connectMs)
            assertEquals(RetryPolicy.MAX_ATTEMPTS, RetryPolicy.maxAttempts(RetryPolicy.Purpose.API))

            // 4 次额外重试 → 总 5 次尝试
            RetryPolicy.applyImageTuning(retries = 4, timeoutSec = 10)
            val limit = RetryPolicy.maxAttempts(RetryPolicy.Purpose.IMAGE)
            assertEquals(5, limit)
            assertTrue("第 4 次失败后还能再试", RetryPolicy.shouldRetry(true, 4, RetryPolicy.Failure.CONNECT, maxAttempts = limit))
            assertFalse("第 5 次失败后停止", RetryPolicy.shouldRetry(true, 5, RetryPolicy.Failure.CONNECT, maxAttempts = limit))
            // 不可重试状态码仍不重试（次数放宽也不重试 404）
            assertFalse(RetryPolicy.shouldRetry(true, 1, RetryPolicy.Failure.HTTP, 404, maxAttempts = limit))
        } finally {
            RetryPolicy.resetImageTuning()
        }
    }

    @Test
    fun imageTuningClampsOutOfRangeValues() {
        try {
            RetryPolicy.applyImageTuning(retries = -3, timeoutSec = 0)
            assertEquals("重试次数不能为负", 0, RetryPolicy.imageRetries)
            assertEquals(RetryPolicy.MIN_IMAGE_TIMEOUT_SEC, RetryPolicy.imageTimeoutSec)

            RetryPolicy.applyImageTuning(retries = 99, timeoutSec = 9999)
            assertEquals(RetryPolicy.MAX_IMAGE_RETRIES, RetryPolicy.imageRetries)
            assertEquals(RetryPolicy.MAX_IMAGE_TIMEOUT_SEC, RetryPolicy.imageTimeoutSec)
            val img = RetryPolicy.timeouts(RetryPolicy.Purpose.IMAGE)
            assertEquals(60_000L, img.connectMs)
            assertEquals(120_000L, img.readMs)
            assertEquals(240_000L, img.callMs)
        } finally {
            RetryPolicy.resetImageTuning()
            assertEquals(RetryPolicy.DEFAULT_IMAGE_RETRIES, RetryPolicy.imageRetries)
            assertEquals(RetryPolicy.DEFAULT_IMAGE_TIMEOUT_SEC, RetryPolicy.imageTimeoutSec)
        }
    }
}