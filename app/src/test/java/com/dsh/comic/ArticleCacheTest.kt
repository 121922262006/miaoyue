package com.dsh.comic

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * [ArticleCache] 离线缓存保存/清理边界契约测试（纯 JVM，不碰 Android Context）。
 *
 * 覆盖两层：
 * ① 纯函数：保存前置判定（空 guid / 空白正文不写）、已存在非空不算新写入、
 *    清理截止毫秒（`days <= 0` 不清理、`days` 天前截止点、边界相等）；
 * ② 落盘链路：用临时目录桩走 `saveIn/loadIn/deleteOlderThanIn`，覆盖空 guid/空白不写、
 *    覆盖已存在非空文件返 false、超龄条目删除、空文件读取返 null、缺失目录不崩。
 */
class ArticleCacheTest {

    private val dayMs = 86_400_000L
    private val now = 1_700_000_000_000L
    private lateinit var cacheDir: File

    @Before
    fun setUpCacheDir() {
        cacheDir = Files.createTempDirectory("article-cache-test").toFile()
    }

    @After
    fun tearDownCacheDir() {
        cacheDir.listFiles()?.forEach { it.delete() }
        cacheDir.delete()
    }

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

    // ============ 落盘链路（临时目录桩） ============

    @Test
    fun save_emptyGuidOrBlankHtmlWritesNothing() {
        assertFalse(ArticleCache.saveIn(cacheDir, "", "正文"))
        assertFalse(ArticleCache.saveIn(cacheDir, "guid-1", ""))
        assertFalse(ArticleCache.saveIn(cacheDir, "guid-1", "   "))
        assertTrue(cacheDir.listFiles().isNullOrEmpty())
    }

    @Test
    fun save_newWriteTrueThenOverwriteExistingNonEmptyFalse() {
        assertTrue(ArticleCache.saveIn(cacheDir, "guid-1", "第一版"))
        assertEquals("第一版", ArticleCache.loadIn(cacheDir, "guid-1"))
        // 覆盖已存在非空文件：非新写入，返回 false
        assertFalse(ArticleCache.saveIn(cacheDir, "guid-1", "第二版"))
        assertEquals("第二版", ArticleCache.loadIn(cacheDir, "guid-1"))
    }

    @Test
    fun load_missingFileReturnsNull() {
        assertNull(ArticleCache.loadIn(cacheDir, "不存在"))
    }

    @Test
    fun load_emptyFileReturnsNullWithoutCrashing() {
        ArticleCache.saveIn(cacheDir, "guid-1", "占位")
        val f = cacheDir.listFiles()!!.first()
        f.writeText("") // 截断为空文件
        assertEquals(0, f.length())
        assertNull(ArticleCache.loadIn(cacheDir, "guid-1"))
    }

    @Test
    fun deleteOlderThan_removesExpiredKeepsRecent() {
        val expired = "expired"
        val recent = "recent"
        ArticleCache.saveIn(cacheDir, expired, "旧正文")
        ArticleCache.saveIn(cacheDir, recent, "新正文")
        val expiredFile = cacheDir.listFiles()!!.first { it.name == Hex.md5(expired) + ".html" }
        expiredFile.setLastModified(now - 2 * dayMs)
        val recentFile = cacheDir.listFiles()!!.first { it.name == Hex.md5(recent) + ".html" }
        recentFile.setLastModified(now)

        val removed = ArticleCache.deleteOlderThanIn(cacheDir, days = 1, now = now)
        assertEquals(1, removed)
        assertNull(ArticleCache.loadIn(cacheDir, expired))
        assertEquals("新正文", ArticleCache.loadIn(cacheDir, recent))
    }

    @Test
    fun deleteOlderThan_missingDirDoesNotCrash() {
        val missing = File(cacheDir, "nested-missing")
        assertEquals(0, ArticleCache.deleteOlderThanIn(missing, 1, now))
    }

    @Test
    fun deleteOlderThan_nonPositiveDaysKeepsAll() {
        ArticleCache.saveIn(cacheDir, "g", "正文")
        assertEquals(0, ArticleCache.deleteOlderThanIn(cacheDir, 0, now))
        assertEquals(0, ArticleCache.deleteOlderThanIn(cacheDir, -2, now))
        assertEquals("正文", ArticleCache.loadIn(cacheDir, "g"))
    }

    /** R27：写盘失败（目标是目录）不得谎报「新写入」。 */
    @Test
    fun saveIn_writeFailureDoesNotReportNewWrite() {
        val blocked = File(cacheDir, Hex.md5("blocked") + ".html")
        blocked.mkdirs()
        assertEquals(false, ArticleCache.saveIn(cacheDir, "blocked", "正文"))
    }

    /** R27：空 guid 读取不落进 md5("") 文件；过期清理不处理子目录、不虚报删除数。 */
    @Test
    fun emptyGuidLoadIsNullAndDeleteCountsOnlyRealFiles() {
        File(cacheDir, Hex.md5("") + ".html").writeText("不该被读到")
        assertNull(ArticleCache.loadIn(cacheDir, ""))

        val oldDir = File(cacheDir, "sub.html").apply { mkdirs() }
        File(oldDir, "inner.txt").writeText("x")
        oldDir.setLastModified(now - 5 * dayMs)
        assertEquals(0, ArticleCache.deleteOlderThanIn(cacheDir, days = 1, now = now))
        assertEquals(true, oldDir.exists())
    }
}
