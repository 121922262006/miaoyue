package com.dsh.comic

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * `SyncEngine` 进度总量（total）采集与写回的 Context 路径测试（Robolectric）。
 *
 * 覆盖：
 * - 本机快照从书架索引条目 [ComicCache.Entry.pageCount] 带上 total；条目缺失时退回 SP 上次写回值；
 * - 合并写回只在 total>0 时落盘 `total_pages_<key>`，未知（0）不清本机已有总量；
 * - 本机未知时快照 total=0，编码省略 0，不反过来盖远端有效值。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SyncEngineTotalTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences("comic_reader", Context.MODE_PRIVATE).edit().clear().commit()
        ComicCache.dir(ctx).listFiles()?.forEach { it.deleteRecursively() }
    }

    private fun comic(path: String, title: String = "测试书", pages: Int) = Comic(
        uri = Uri.parse("content://com.android.externalstorage.documents/document/primary%3A$path"),
        title = title,
        kind = Comic.Kind.FOLDER,
        pageCount = pages,
        sizeBytes = 0L,
    )

    private fun seedEntry(comic: Comic) {
        ComicCache.replaceIndex(
            ctx,
            listOf(
                ComicCache.Entry(
                    id = ComicCache.idOf(comic),
                    title = comic.title,
                    kind = "FOLDER",
                    pageCount = comic.pageCount,
                    bytes = 0L,
                    isDir = true,
                    addedAt = 0L,
                    originUri = comic.uri.toString(),
                )
            )
        )
    }

    private fun sp() = ctx.getSharedPreferences("comic_reader", Context.MODE_PRIVATE)

    @Test
    fun localSnapshotCarriesTotalFromCacheEntry() {
        val c = comic("Comics/书A", pages = 42)
        seedEntry(c)
        val key = ComicCache.keyOfEntry(ComicCache.list(ctx).single())
        sp().edit().putInt("last_page_$key", 5).putLong("opened_at_$key", 1000L).commit()

        val books = SyncEngine.localSnapshot(ctx).books
        assertEquals(1, books.size)
        assertEquals(42, books.single().total)
    }

    @Test
    fun localSnapshotFallsBackToPersistedTotalWhenEntryMissing() {
        val key = "some.oldbook.cbz"
        sp().edit()
            .putInt("last_page_$key", 2)
            .putLong("opened_at_$key", 1000L)
            .putInt("total_pages_$key", 30)
            .commit()

        val books = SyncEngine.localSnapshot(ctx).books
        assertEquals(30, books.single().total)
    }

    @Test
    fun unknownTotalDoesNotClearPersistedLocalTotal() {
        val key = "k.cbz"
        sp().edit()
            .putInt("last_page_$key", 2)
            .putLong("opened_at_$key", 1000L)
            .putInt("total_pages_$key", 30)
            .commit()

        // 远端/合并结果 total=0（未知），时间更新 → 页码与时间戳写回，但已有总量不能被清成 0
        SyncEngine.applyLocal(
            ctx,
            listOf(ProgressSync.BookProgress(key = key, page = 5, total = 0, at = 2000L)),
        )

        val out = sp()
        assertEquals(5, out.getInt("last_page_$key", 0))
        assertEquals(2000L, out.getLong("opened_at_$key", 0L))
        assertEquals("未知总量不该覆盖本机已有总量", 30, out.getInt("total_pages_$key", 0))
    }

    @Test
    fun applyLocalPersistsEffectiveTotal() {
        val key = "k.cbz"
        sp().edit().putLong("opened_at_$key", 1000L).commit()

        SyncEngine.applyLocal(
            ctx,
            listOf(ProgressSync.BookProgress(key = key, page = 7, total = 68, at = 2000L)),
        )

        assertEquals(68, sp().getInt("total_pages_$key", 0))
    }

    @Test
    fun applyLocalBackfillsTotalForLocalKeptEntryWithoutTouchingProgress() {
        // R107：合并时本地进度更新，但本机缺总量、远端总量有效 → 只补 total_pages_，页码/时间不动
        val key = "k.cbz"
        sp().edit()
            .putInt("last_page_$key", 5)
            .putLong("opened_at_$key", 2000L)
            .commit()

        SyncEngine.applyLocal(
            ctx,
            listOf(ProgressSync.BookProgress(key = key, page = 5, total = 68, at = 2000L)),
        )

        val out = sp()
        assertEquals(68, out.getInt("total_pages_$key", 0))
        assertEquals(5, out.getInt("last_page_$key", 0))
        assertEquals(2000L, out.getLong("opened_at_$key", 0L))
    }

    @Test
    fun applyLocalBackfillDoesNotOverwriteExistingTotal() {
        val key = "k2.cbz"
        sp().edit()
            .putInt("last_page_$key", 5)
            .putLong("opened_at_$key", 2000L)
            .putInt("total_pages_$key", 30)
            .commit()

        SyncEngine.applyLocal(
            ctx,
            listOf(ProgressSync.BookProgress(key = key, page = 5, total = 68, at = 2000L)),
        )

        assertEquals("本机已有总量不被同时间回填补写覆盖", 30, sp().getInt("total_pages_$key", 0))
    }

    @Test
    fun unknownTotalIsOmittedFromEncodedSnapshot() {
        val key = "k.cbz"
        sp().edit().putInt("last_page_$key", 1).putLong("opened_at_$key", 1000L).commit()

        val encoded = ProgressSync.encode(SyncEngine.localSnapshot(ctx))
        assertTrue("本机未知总量应记 0，编码里省略 total", "\"total\"" !in encoded)
    }
}
