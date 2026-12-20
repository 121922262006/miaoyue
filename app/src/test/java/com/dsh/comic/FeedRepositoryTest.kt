package com.dsh.comic

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FeedRepository 缓存新鲜度判定纯函数钉子（不碰 Context / 网络 / 文件 IO）。
 */
class FeedRepositoryTest {

    private val ttl = 15 * 60 * 1000L
    private val now = 1_700_000_000_000L

    @Test
    fun noTimestampIsStale() {
        assertFalse(FeedRepository.isFresh(0, now, ttl))
        assertFalse(FeedRepository.isFresh(-5, now, ttl))
    }

    @Test
    fun withinWindowIsFresh() {
        assertTrue(FeedRepository.isFresh(now - 1000, now, ttl))
    }

    @Test
    fun ttlBoundaryIsStale() {
        // 边界按 `<`：刚好一个 TTL 之前不算新鲜
        assertFalse(FeedRepository.isFresh(now - ttl, now, ttl))
    }

    @Test
    fun expiredIsStale() {
        assertFalse(FeedRepository.isFresh(now - ttl - 1, now, ttl))
    }

    @Test
    fun futureTimestampIsStale() {
        assertFalse(FeedRepository.isFresh(now + 100, now, ttl))
    }

    @Test
    fun maxValueTimestampIsStale() {
        assertFalse(FeedRepository.isFresh(Long.MAX_VALUE, now, ttl))
    }

    @Test
    fun minValueTimestampIsStale() {
        assertFalse(FeedRepository.isFresh(Long.MIN_VALUE, now, ttl))
    }

    @Test
    fun farPastTimestampIsStale() {
        assertFalse(FeedRepository.isFresh(1, Long.MAX_VALUE, ttl))
    }

    @Test
    fun nowAtMinValueIsStale() {
        assertFalse(FeedRepository.isFresh(1, Long.MIN_VALUE, ttl))
    }

    @Test
    fun sameTimestampIsFresh() {
        // 时间戳相等：年龄 0，在 TTL 窗口内
        assertTrue(FeedRepository.isFresh(now, now, ttl))
    }
}
