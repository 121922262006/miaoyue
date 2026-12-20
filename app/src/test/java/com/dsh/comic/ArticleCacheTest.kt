package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ArticleCache] 离线缓存保存/清理边界纯函数契约测试（纯 JVM，不碰 Context / 文件 IO）。
 *
 * 覆盖：保存前置判定（空 guid / 空白正文不写）、已存在非空不算新写入、
 * 清理截止毫秒（`days <= 0` 不清理、`days` 天前截止点、边界相等）。
 * 文件读写路径不在本类覆盖。
 */
class ArticleCacheTest {

    private val dayMs = 86_400_000L
    private val now = 1_700_000_000_000L

    // ============ shouldSkipSave 保存前置判定 ============

    @Test
    fun shouldSkipSave_emptyGuidSkipped() {
        assertTrue(ArticleCache.shouldSkipSave("", "正文内容"))
    }

    @Test
    fun shouldSkipSave_blankHtmlSkipped() {
        assertTrue(ArticleCache.shouldSkipSave("guid-1", ""))
        assertTrue(ArticleCache.shouldSkipSave("guid-1", "   "))
    }

    @Test
    fun shouldSkipSave_nonEmptyHtmlKept() {
        assertFalse(ArticleCache.shouldSkipSave("guid-1", "正文内容"))
    }

    // ============ isNewWrite 新落盘判定 ============

    @Test
    fun isNewWrite_existingNonEmptyIsFalse() {
        assertFalse(ArticleCache.isNewWrite(existed = true))
    }

    @Test
    fun isNewWrite_missingOrEmptyIsTrue() {
        assertTrue(ArticleCache.isNewWrite(existed = false))
    }

    // ============ cutoffMillis 清理截止点 ============

    @Test
    fun cutoffMillis_nonPositiveDaysReturnsNull() {
        assertNull(ArticleCache.cutoffMillis(0, now))
        assertNull(ArticleCache.cutoffMillis(-3, now))
    }

    @Test
    fun cutoffMillis_oneDayAgo() {
        assertEquals(now - dayMs, ArticleCache.cutoffMillis(1, now))
    }

    @Test
    fun cutoffMillis_sevenDaysAgo() {
        assertEquals(now - 7 * dayMs, ArticleCache.cutoffMillis(7, now))
    }

    @Test
    fun cutoffMillis_boundaryEqualsCutoffStrictlyBefore() {
        // 清理判定是严格小于截止点；恰好在截止点的文件不删。这里钉住截止点毫秒值。
        val cutoff = ArticleCache.cutoffMillis(1, now)!!
        assertEquals(now - dayMs, cutoff)
        assertTrue(cutoff < now)
    }
}
