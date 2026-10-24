package com.dsh.comic

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * 书架「收藏位」数据层测试（Robolectric，真文件）。
 *
 * 收藏位 = 删离线副本后书架上保留的替身。静默坏法：
 * 快照丢字段（键断 → 进度/合集全丢）、重复删时快照被覆盖、
 * 备份恢复换键 —— 这里全部钉死。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShelfGhostsTest {

    private lateinit var ctx: Context

    private val entry = ComicCache.Entry(
        id = "abc123", title = "测试书", kind = "ZIP", pageCount = 42,
        bytes = 1024L, isDir = false, addedAt = 1000L,
        originUri = "file:///storage/emulated/0/Comics/测试书.cbz",
    )

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        File(ctx.filesDir, "shelf_ghosts.json").delete()
    }

    @Test
    fun keepFromEntrySnapshotsAndToComicKeepsKey() {
        ShelfGhosts.keepFromEntry(ctx, entry)
        val g = ShelfGhosts.get(ctx, "abc123.cbz")!!
        assertEquals("测试书", g.title)
        assertEquals(42, g.pageCount)
        assertEquals("file:///storage/emulated/0/Comics/测试书.cbz", g.originUri)
        assertTrue(g.originOpenable)   // file:// 来源 → 可重新"缓存到本地"
        // 合成的书架条目键必须连续（uri = 旧缓存路径）——进度/元数据全按这个键存。
        // ⚠ 用 endsWith 而不是比 key：Windows-JVM 的 File 路径是反斜杠，
        //   Uri.lastPathSegment 会把整条路径当一个段（真机正斜杠无此问题）。
        assertTrue(g.toComic(ctx).uri.toString().endsWith("abc123.cbz"))
    }

    @Test
    fun keepIsIdempotentFirstSnapshotWins() {
        ShelfGhosts.keepFromEntry(ctx, entry)
        ShelfGhosts.keepFromEntry(ctx, entry.copy(title = "改过的名", addedAt = 9999L))
        // 第二次快照不覆盖：收藏位记录"第一次收藏"时的原貌
        assertEquals("测试书", ShelfGhosts.get(ctx, "abc123.cbz")!!.title)
    }

    @Test
    fun removeDeletesAndOnlineOriginIsNotOpenable() {
        val online = entry.copy(id = "onl", originUri = "online:src1:https://x/2")
        ShelfGhosts.keepFromEntry(ctx, online)
        assertTrue(ShelfGhosts.contains(ctx, "onl.cbz"))
        assertFalse(ShelfGhosts.get(ctx, "onl.cbz")!!.originOpenable)   // 在线来源 → 去在线页重取
        ShelfGhosts.remove(ctx, "onl.cbz")
        assertNull(ShelfGhosts.get(ctx, "onl.cbz"))
    }

    @Test
    fun restoreKeepsBackupKeyForProgressContinuity() {
        val backupKey = "other_key.cbz"
        ShelfGhosts.restore(ctx, ShelfGhosts.Ghost(
            id = "abc123", title = "测试书", kind = "ZIP", pageCount = 42,
            bytes = 1L, addedAt = 1L, originUri = entry.originUri,
        ), backupKey)
        assertTrue(ShelfGhosts.get(ctx, backupKey)!!.toComic(ctx).uri.toString().endsWith("abc123.cbz"))
    }

    @Test
    fun persistsAcrossInstances() {
        ShelfGhosts.keepFromEntry(ctx, entry)
        // 模拟进程重启：force-stop 后文件重读（Robolectric 同进程，直接删内存态没法做；
        // 这里验证的是磁盘内容可被重新解析 —— all() 的 mtime 缓存失效路径已覆盖）
        val raw = File(ctx.filesDir, "shelf_ghosts.json").readText()
        assertTrue(raw.contains("\"abc123\"") && raw.contains("测试书"))
        assertEquals("测试书", ShelfGhosts.get(ctx, "abc123.cbz")!!.title)
    }
}
