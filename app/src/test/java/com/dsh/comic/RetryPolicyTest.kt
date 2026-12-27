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
}