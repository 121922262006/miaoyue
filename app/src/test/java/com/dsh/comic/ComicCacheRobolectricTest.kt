package com.dsh.comic

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.dsh.comic.tasks.TranslateQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * `ComicCache` 的 Context 路径测试（Robolectric）。
 *
 * ★ 为什么需要：
 *   第二轮排查出的 P1「删除离线副本静默失效」就出在这个类——
 *   它内部同时存在两套 id 口径：
 *     - `idOf(comic)`：**来源 uri** 的 MD5（`comic.uri` 口径）
 *     - `entryFor(comic)`：能同时匹配来源 uri **和** `file://…/<hash>.cbz`
 *   用错口径就静默失效（`remove` 里 `?: return` 不报错）。
 *   纯 JVM 单测跑不了 `filesDir` / `openFileOutput`，所以这块一直零覆盖。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ComicCacheRobolectricTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        // 清掉上一轮用例留下的缓存目录与索引，保证用例独立
        ComicCache.dir(ctx).listFiles()?.forEach { it.deleteRecursively() }
        // 翻译队列 SP 与离线增强目录同样在用例间隔离，避免队列条目残留串到别的断言
        TranslateQueue.clearAll(ctx)
        java.io.File(ctx.filesDir, OfflineEnhance.DIR).listFiles()?.forEach { it.deleteRecursively() }
    }

    /** 造一本"扫描来的"书：uri 指向 SAF document */
    private fun comic(path: String, title: String = "测试书") = Comic(
        uri = Uri.parse("content://com.android.externalstorage.documents/document/primary%3A$path"),
        title = title,
        kind = Comic.Kind.FOLDER,
        pageCount = 3,
        sizeBytes = 0L,
    )

    private fun entryFor(comic: Comic, bytes: Long = 0L) = ComicCache.Entry(
        id = ComicCache.idOf(comic),
        title = comic.title,
        kind = "FOLDER",
        pageCount = comic.pageCount,
        bytes = bytes,
        isDir = true,
        addedAt = 0L,
        originUri = comic.uri.toString(),
    )

    // ---------- 两套 id 口径 ----------

    @Test
    fun idOfIsStableForSameComic() {
        val c = comic("Comics/BookA")
        assertEquals(ComicCache.idOf(c), ComicCache.idOf(c))
    }

    /**
     * `keyOfEntry` 的契约：**必须**等于 `toComic().key`。
     *
     * ★ 2026-11-17（真机推翻旧结论）：`keyOfEntry` 原来无条件拼 `<id><ext>`，
     *   而目录型条目的 `localFile()` 是 `File(dir, id)`（无扩展名）→ 实际 key 是 `<id>`。
     *   多出来的 `.bin` 让译文反解出来的章 key 与阅读器写入的 key 不是一个字符串，
     *   「清除本书译文」在在线多章书上清 0 页却提示成功。这条用例按三种真实形态钉住契约。
     */
    @Test
    fun keyOfEntryEqualsComicKeyForEveryShape() {
        val shapes = listOf(
            // 目录型：在线章缓存（fetchChapter → registerDir）
            ComicCache.Entry(
                id = "dir1", title = "书 · 第1话", kind = "FOLDER", pageCount = 2,
                bytes = 0L, isDir = true, addedAt = 0L, originUri = "online:src1:http://x/1",
            ),
            // 文件型：下载成 cbz 的离线副本
            ComicCache.Entry(
                id = "zip1", title = "书 · 第2话", kind = "ZIP", pageCount = 2,
                bytes = 0L, isDir = false, addedAt = 0L, originUri = "online:src1:http://x/2",
            ),
            // 文件型：PDF
            ComicCache.Entry(
                id = "pdf1", title = "书 · 第3话", kind = "PDF", pageCount = 2,
                bytes = 0L, isDir = false, addedAt = 0L, originUri = "online:src1:http://x/3",
            ),
        )
        for (e in shapes) {
            // Robolectric 跑在 Windows 上时 `Uri.fromFile(...).lastPathSegment` 会返回
            // 整条路径（Uri 不认反斜杠），所以这里取文件名再比 —— 真机（Linux 路径）
            // 上 lastPathSegment 本身就是文件名，两边等价。keyOfEntry 存在的理由正是绕开它。
            val actual = java.io.File(ComicCache.toComic(ctx, e).key).name
            assertEquals("$e", actual, ComicCache.keyOfEntry(e))
        }
        // 目录型不能带扩展名 —— 这正是旧实现的错处
        assertEquals("dir1", ComicCache.keyOfEntry(shapes[0]))
        assertEquals("zip1.cbz", ComicCache.keyOfEntry(shapes[1]))
    }

    @Test
    fun idOfDiffersForDifferentOrigins() {
        assertNotEquals(ComicCache.idOf(comic("Comics/BookA")), ComicCache.idOf(comic("Comics/BookB")))
    }

    // ---------- 索引读写 ----------

    @Test
    fun emptyCacheHasNoEntries() {
        assertEquals(0, ComicCache.count(ctx))
        assertTrue(ComicCache.list(ctx).isEmpty())
        assertEquals(0L, ComicCache.bytes(ctx))
    }

    @Test
    fun replaceIndexThenListRoundTrip() {
        val c = comic("Comics/书一", "书一")
        ComicCache.replaceIndex(ctx, listOf(entryFor(c, bytes = 4096)))

        val got = ComicCache.list(ctx)
        assertEquals(1, got.size)
        assertEquals(ComicCache.idOf(c), got[0].id)
        assertEquals("书一", got[0].title)
        assertEquals(3, got[0].pageCount)
        assertEquals(4096L, got[0].bytes)
        assertEquals(1, ComicCache.count(ctx))
        assertEquals(4096L, ComicCache.bytes(ctx))
    }

    @Test
    fun updateBytesReflectsInTotals() {
        val c = comic("Comics/书", "书")
        ComicCache.replaceIndex(ctx, listOf(entryFor(c, bytes = 100)))
        ComicCache.updateBytes(ctx, ComicCache.idOf(c), 999)
        assertEquals(999L, ComicCache.bytes(ctx))
    }

    @Test
    fun updateMetaOnlyChangesTargetEntry() {
        val a = comic("Comics/书一", "书一")
        val b = comic("Comics/书二", "书二")
        ComicCache.replaceIndex(ctx, listOf(entryFor(a, bytes = 10), entryFor(b, bytes = 20)))

        ComicCache.updateMeta(ctx, ComicCache.idOf(a), author = "作者甲", series = "系列乙")

        val got = ComicCache.list(ctx).associateBy { it.id }
        assertEquals("作者甲", got[ComicCache.idOf(a)]?.author)
        assertEquals("系列乙", got[ComicCache.idOf(a)]?.series)
        assertEquals("书二", got[ComicCache.idOf(b)]?.title)
        assertTrue("不该动到别的条目", (got[ComicCache.idOf(b)]?.author ?: "").isEmpty())
    }

    // ---------- entryFor：两套口径的桥 ----------

    @Test
    fun entryForMatchesByOriginUri() {
        val c = comic("Comics/书A", "书A")
        ComicCache.replaceIndex(ctx, listOf(entryFor(c)))
        val found = ComicCache.entryFor(ctx, c)
        assertEquals("按来源 uri 应能找回条目", ComicCache.idOf(c), found?.id)
    }

    @Test
    fun entryForReturnsNullForUnknownComic() {
        assertNull("库里没有的书应返回 null，而不是乱匹配", ComicCache.entryFor(ctx, comic("Comics/nope")))
    }

    @Test
    fun containsReflectsEntryFor() {
        val c = comic("Comics/书C", "书C")
        assertFalse(ComicCache.contains(ctx, c))
        ComicCache.replaceIndex(ctx, listOf(entryFor(c)))
        assertTrue(ComicCache.contains(ctx, c))
    }

    // ---------- 删除（第二轮 P1 的现场）----------

    /**
     * ★ 核心回归：**通过 `removeFor(comic)` 删除必须真的删掉**。
     * 原实现只按一个口径找 id，找不着就 `?: return` 静默返回，
     * 调用方以为删了、界面提示成功，实际文件还在。
     */
    @Test
    fun removeForActuallyRemovesByOriginUri() {
        val c = comic("Comics/要删的书", "要删的书")
        ComicCache.replaceIndex(ctx, listOf(entryFor(c)))
        assertTrue("删除应返回 true（真的删掉了）", ComicCache.removeFor(ctx, c))
        assertFalse("删完不该还在库里", ComicCache.contains(ctx, c))
        assertEquals(0, ComicCache.count(ctx))
    }

    @Test
    fun removeForReturnsFalseForUnknownComic() {
        assertFalse(
            "删不存在的书应返回 false，把失败暴露给调用方",
            ComicCache.removeFor(ctx, comic("Comics/never_added"))
        )
    }

    @Test
    fun removeByIdReturnsFalseWhenMissing() {
        assertFalse(ComicCache.remove(ctx, "不存在的id"))
    }

    /**
     * 回归：删除条目成功后必须联动清掉翻译队列条目与离线增强产物，
     * 不能让队列条目残留到下一轮 runner 自愈、增强产物留在磁盘成孤儿。
     * 别书（B）的队列条目与产物必须原样保留。
     */
    @Test
    fun removeByIdPurgesQueueEntryAndEnhanceArtifactsOfRemovedBook() {
        val a = comic("Comics/要删的书", "要删的书")
        val b = comic("Comics/要留的书", "要留的书")
        ComicCache.replaceIndex(ctx, listOf(entryFor(a), entryFor(b)))
        val entryA = ComicCache.list(ctx).first { it.id == ComicCache.idOf(a) }
        val entryB = ComicCache.list(ctx).first { it.id == ComicCache.idOf(b) }
        val keyA = ComicCache.keyOfEntry(entryA)
        val keyB = ComicCache.keyOfEntry(entryB)

        TranslateQueue.enqueue(ctx, listOf(
            TranslateQueue.Item(bookKey = keyA, title = a.title, total = 3),
            TranslateQueue.Item(bookKey = keyB, title = b.title, total = 2),
        ))
        enhanceDir(ctx, keyA).mkdirs()
        java.io.File(enhanceDir(ctx, keyA), "00000.jpg").writeBytes(ByteArray(16))
        enhanceDir(ctx, keyB).mkdirs()
        java.io.File(enhanceDir(ctx, keyB), "00000.jpg").writeBytes(ByteArray(32))

        assertTrue(ComicCache.remove(ctx, entryA.id))

        val queue = TranslateQueue.snapshot(ctx).map { it.bookKey }
        assertFalse("被删书的队列条目应被联动清掉", queue.contains(keyA))
        assertTrue("别书的队列条目必须保留", queue.contains(keyB))
        assertFalse("被删书的增强产物目录应被回收", enhanceDir(ctx, keyA).exists())
        assertTrue("别书的增强产物必须保留", enhanceDir(ctx, keyB).exists())
    }

    /** 按 origin 删单章缓存：同样走 [ComicCache.remove] 收口，清掉该章队列条目与产物。 */
    @Test
    fun removeByOriginPurgesArtifactsOfThatChapter() {
        val a = comic("Comics/第1话", "第1话")
        ComicCache.replaceIndex(ctx, listOf(entryFor(a)))
        val entryA = ComicCache.list(ctx).single()
        val keyA = ComicCache.keyOfEntry(entryA)
        TranslateQueue.enqueue(ctx, listOf(TranslateQueue.Item(bookKey = keyA, title = a.title, total = 1)))
        enhanceDir(ctx, keyA).mkdirs()
        java.io.File(enhanceDir(ctx, keyA), "00000.jpg").writeBytes(ByteArray(8))

        // 返回的是释放的字节数（测试条目没有真实文件，bytes 为 0 → 返回值只保证 ≥ 0）；
        // 「真的删掉了」看索引里是否还有这条。
        assertTrue("按 origin 删条目返回值不应为负", ComicCache.removeByOrigin(ctx, entryA.originUri) >= 0L)
        assertTrue("按 origin 应真的删掉一条", ComicCache.list(ctx).none { it.id == entryA.id })

        assertTrue(TranslateQueue.snapshot(ctx).none { it.bookKey == keyA })
        assertFalse(enhanceDir(ctx, keyA).exists())
    }

    private fun enhanceDir(c: Context, key: String) =
        java.io.File(java.io.File(c.filesDir, OfflineEnhance.DIR), OfflineEnhance.dirName(key))

    // ---------- relink（换源）----------

    @Test
    fun relinkMovesEntryToNewOrigin() {
        val old = comic("Comics/旧位置", "书")
        val newUri = "content://com.android.externalstorage.documents/document/primary%3AComics%2F新位置"
        ComicCache.replaceIndex(ctx, listOf(entryFor(old)))

        assertTrue(ComicCache.relink(ctx, old.uri.toString(), newUri))
        val got = ComicCache.list(ctx).single()
        assertEquals("originUri 应已指向新位置", newUri, got.originUri)
    }

    @Test
    fun relinkRefusesWhenTargetAlreadyExists() {
        val old = comic("Comics/旧", "书")
        val other = comic("Comics/新", "书")
        ComicCache.replaceIndex(ctx, listOf(entryFor(old), entryFor(other)))

        assertFalse(
            "新地址已有副本时不该重复搬运（否则两条指向同一处）",
            ComicCache.relink(ctx, old.uri.toString(), other.uri.toString())
        )
    }

    @Test
    fun relinkSameOriginIsNoop() {
        val c = comic("Comics/同一处", "书")
        assertFalse(ComicCache.relink(ctx, c.uri.toString(), c.uri.toString()))
    }

    // ---------- 目录与文件名 ----------

    @Test
    fun dirIsCreatedUnderFilesDir() {
        val d = ComicCache.dir(ctx)
        assertTrue("缓存目录应被自动创建", d.exists())
        assertTrue("应位于 app 私有目录下", d.absolutePath.startsWith(ctx.filesDir.absolutePath))
    }

    @Test
    fun clearEmptiesIndex() {
        ComicCache.replaceIndex(ctx, listOf(entryFor(comic("Comics/x", "书"), bytes = 500)))
        ComicCache.clear(ctx)
        assertEquals(0, ComicCache.count(ctx))
        assertTrue(ComicCache.list(ctx).isEmpty())
    }

    /**
     * 回归：bulk 清空（[ComicCache.clear]）不能绕过统一 purge —— 清完索引后，
     * 缓存里这些书的队列条目与离线增强产物都要回收；不在缓存里的外部书队列条目不受影响。
     */
    @Test
    fun clearPurgesQueueEntriesAndEnhanceArtifactsOfCachedBooks() {
        val a = comic("Comics/清掉的书甲", "清掉的书甲")
        val b = comic("Comics/清掉的书乙", "清掉的书乙")
        ComicCache.replaceIndex(ctx, listOf(entryFor(a), entryFor(b)))
        val entryA = ComicCache.list(ctx).first { it.id == ComicCache.idOf(a) }
        val entryB = ComicCache.list(ctx).first { it.id == ComicCache.idOf(b) }
        val keyA = ComicCache.keyOfEntry(entryA)
        val keyB = ComicCache.keyOfEntry(entryB)

        // 缓存内两本 + 一本不在缓存的外部书（SAF 直读，没有离线副本）
        val externalKey = "外部书-未缓存"
        TranslateQueue.enqueue(ctx, listOf(
            TranslateQueue.Item(bookKey = keyA, title = a.title, total = 3),
            TranslateQueue.Item(bookKey = keyB, title = b.title, total = 2),
            TranslateQueue.Item(bookKey = externalKey, title = "外部书", total = 1),
        ))
        enhanceDir(ctx, keyA).mkdirs()
        java.io.File(enhanceDir(ctx, keyA), "00000.jpg").writeBytes(ByteArray(16))
        enhanceDir(ctx, keyB).mkdirs()
        java.io.File(enhanceDir(ctx, keyB), "00000.jpg").writeBytes(ByteArray(32))

        ComicCache.clear(ctx)

        val queue = TranslateQueue.snapshot(ctx).map { it.bookKey }
        assertFalse("缓存内书甲的队列条目应被清掉", queue.contains(keyA))
        assertFalse("缓存内书乙的队列条目应被清掉", queue.contains(keyB))
        assertTrue("不在缓存里的外部书队列条目不受影响", queue.contains(externalKey))
        assertFalse("书甲的增强产物目录应被回收", enhanceDir(ctx, keyA).exists())
        assertFalse("书乙的增强产物目录应被回收", enhanceDir(ctx, keyB).exists())
        assertEquals(0, ComicCache.count(ctx))
    }

    // ---------- 体积账：bytes=0 的存量自愈（2026-10-25 真机抓到）----------

    /**
     * ★ 现场：真机索引里「江口家的純情魅魔」`bytes = 0`，磁盘占 155.2 MB。
     *   根因是导入的「已是最新」早退分支把 0 写死。
     *   后果不止显示难看——缓存页总数、缓存上限、LRU 清理**全按 Entry.bytes 算**，
     *   这本书在存储账上等于不存在。
     */
    @Test
    fun repairZeroBytesRecomputesFromDisk() {
        val c = comic("Comics/占位的书", "占位的书")
        val d = java.io.File(ComicCache.dir(ctx), ComicCache.idOf(c)).apply { mkdirs() }
        java.io.File(d, "00000.jpg").writeBytes(ByteArray(700))
        java.io.File(d, "00001.jpg").writeBytes(ByteArray(300))
        ComicCache.replaceIndex(ctx, listOf(entryFor(c, bytes = 0)))

        assertEquals(1, ComicCache.repairZeroBytes(ctx))
        assertEquals("应按磁盘重算成 1000 字节", 1000L, ComicCache.list(ctx).single().bytes)
        assertEquals(1000L, ComicCache.bytes(ctx))
    }

    @Test
    fun repairZeroBytesKeepsCorrectEntriesAndSkipsMissingFiles() {
        val ok = comic("Comics/正常", "正常")
        val gone = comic("Comics/文件没了", "文件没了")
        ComicCache.replaceIndex(
            ctx,
            listOf(entryFor(ok, bytes = 4096), entryFor(gone, bytes = 0))
        )
        assertEquals("文件不存在的条目无从重算，不能瞎填", 0, ComicCache.repairZeroBytes(ctx))
        assertEquals(4096L, ComicCache.bytes(ctx))
    }

    /** registerDir 的兜底：调用方漏算（传 0）也不该把 0 落盘 */
    @Test
    fun registerDirFallsBackToDiskSizeWhenBytesMissing() {
        val id = "abc123"
        val d = java.io.File(ComicCache.dir(ctx), id).apply { mkdirs() }
        java.io.File(d, "00000.jpg").writeBytes(ByteArray(256))

        val e = ComicCache.registerDir(ctx, id, "书", 1, 0, "import://x")

        assertEquals("传 0 时应按磁盘兜底", 256L, e?.bytes)
        assertEquals(256L, ComicCache.list(ctx).single().bytes)
    }

    // ---------- 体积账：宽口径对账（2026-10-30，A4）----------

    /**
     * ★ 为什么需要这一层：`bytes` 是「写入那一刻的快照」，不是实时值。
     *   [ComicCache.repairZeroBytes] 只治 `bytes == 0`，而**非零但错**的账更难发现——
     *   它看起来"有数"。任何漏了 `updateBytes` 回写的路径都会留下这种账。
     */

    /** 造一个目录副本：返回 (id, 真实字节数) */
    private fun makeDirCopy(c: Comic, size: Int): Pair<String, Long> {
        val id = ComicCache.idOf(c)
        val d = java.io.File(ComicCache.dir(ctx), id).apply { mkdirs() }
        java.io.File(d, "00000.jpg").writeBytes(ByteArray(size))
        return id to size.toLong()
    }

    @Test
    fun verifyBytesFixesLargeDeviation() {
        val c = comic("Comics/压过头的书", "压过头的书")
        val (id, real) = makeDirCopy(c, 5000)
        // 压缩之后忘了回写：索引还停在压缩前的 20000
        ComicCache.replaceIndex(ctx, listOf(entryFor(c, bytes = 20000)))

        assertEquals("偏差 75%，应回写", 1, ComicCache.verifyBytes(ctx))
        assertEquals("应按磁盘实况改成 5000", real, ComicCache.list(ctx).single().bytes)
        assertEquals(id, ComicCache.list(ctx).single().id)
    }

    @Test
    fun verifyBytesIgnoresSmallDeviation() {
        val c = comic("Comics/基本准的书", "基本准的书")
        makeDirCopy(c, 1040)
        // 4% 偏差：落在 5% 容差内，属于 du/length 的正常出入，不该来回写索引
        ComicCache.replaceIndex(ctx, listOf(entryFor(c, bytes = 1000)))

        assertEquals("容差内的偏差不动", 0, ComicCache.verifyBytes(ctx))
        assertEquals(1000L, ComicCache.list(ctx).single().bytes)
    }

    @Test
    fun verifyBytesTreatsZeroAsStale() {
        val c = comic("Comics/零账的书", "零账的书")
        val (_, real) = makeDirCopy(c, 700)
        ComicCache.replaceIndex(ctx, listOf(entryFor(c, bytes = 0)))

        assertEquals(1, ComicCache.verifyBytes(ctx))
        assertEquals(real, ComicCache.bytes(ctx))
    }

    @Test
    fun verifyBytesSkipsMissingFiles() {
        val c = comic("Comics/文件没了", "文件没了")
        ComicCache.replaceIndex(ctx, listOf(entryFor(c, bytes = 4096)))

        assertEquals(
            "文件不存在的条目归「书架体检」管，这里不能瞎填",
            0, ComicCache.verifyBytes(ctx)
        )
        assertEquals("原值必须原样保留", 4096L, ComicCache.bytes(ctx))
    }

    @Test
    fun verifyBytesOnlyLimitsScope() {
        val a = comic("Comics/甲", "甲")
        val b = comic("Comics/乙", "乙")
        val (idA, _) = makeDirCopy(a, 5000)
        makeDirCopy(b, 5000)
        ComicCache.replaceIndex(ctx, listOf(entryFor(a, bytes = 100), entryFor(b, bytes = 100)))

        assertEquals("只对账指定的那一条", 1, ComicCache.verifyBytes(ctx, only = listOf(idA)))
        val got = ComicCache.list(ctx).associateBy { it.id }
        assertEquals(5000L, got[idA]?.bytes)
        assertEquals("范围外的不该动", 100L, got[ComicCache.idOf(b)]?.bytes)
    }

    @Test
    fun verifyBytesIsIdempotent() {
        val c = comic("Comics/幂等", "幂等")
        makeDirCopy(c, 5000)
        ComicCache.replaceIndex(ctx, listOf(entryFor(c, bytes = 0)))

        assertEquals(1, ComicCache.verifyBytes(ctx))
        assertEquals("第二次跑应该认为账已经准了", 0, ComicCache.verifyBytes(ctx))
    }

    // ---------- 孤儿副本：磁盘有、索引没有 ----------

    @Test
    fun orphansFindsUntrackedFilesAndIgnoresIndex() {
        ComicCache.replaceIndex(ctx, listOf(entryFor(comic("Comics/有索引的", "书"), bytes = 10)))
        val stray = java.io.File(ComicCache.dir(ctx), "stray.cbz").apply {
            writeBytes(ByteArray(64))
            setLastModified(System.currentTimeMillis() - 60 * 60 * 1000L)
        }

        val got = ComicCache.orphans(ctx)
        assertEquals(1, got.size)
        assertEquals("stray.cbz", got[0].name)
        assertEquals(64L, got[0].bytes)
        assertTrue("索引文件本身不是孤儿", got.none { it.name == "index.json" })
        assertTrue(stray.exists())
    }

    @Test
    fun orphansSkipsRecentlyTouchedItems() {
        val importing = java.io.File(ComicCache.dir(ctx), "importing").apply {
            mkdirs()
            java.io.File(this, "00000.jpg").writeBytes(ByteArray(32))
        }
        // 默认 10 分钟护栏：刚写完的目录可能是正在进行的导入/下载
        assertTrue("刚改过的项不该被当成孤儿", ComicCache.orphans(ctx).isEmpty())

        // ★ 不能直接断言 `orphans(minAgeMs = 0)` 就有 1 条：判据是
        //   `now - lastModified > minAgeMs`（ComicCache.kt:268），目录刚写完时
        //   age 可能正好是 0，`0 > 0` 为假 → 同一毫秒内返回 0 条。
        //   2026-10-31 门禁实测踩到过（expected:<1> but was:<0>），
        //   前几轮全绿只是没撞上那一毫秒。
        //   把 mtime 往回拨 2 秒，判据就与机器快慢无关。
        assertTrue("回拨 mtime 失败", importing.setLastModified(System.currentTimeMillis() - 2_000L))
        assertEquals(1, ComicCache.orphans(ctx, minAgeMs = 0).size)
    }

    @Test
    fun purgeOrphansDeletesThemAndReportsFreedBytes() {
        val d = java.io.File(ComicCache.dir(ctx), "olddir").apply { mkdirs() }
        java.io.File(d, "a.jpg").writeBytes(ByteArray(100))
        val f = java.io.File(ComicCache.dir(ctx), "old.cbz").apply { writeBytes(ByteArray(50)) }
        d.setLastModified(System.currentTimeMillis() - 60 * 60 * 1000L)
        f.setLastModified(System.currentTimeMillis() - 60 * 60 * 1000L)

        val orphans = ComicCache.orphans(ctx)
        assertEquals(2, orphans.size)
        assertEquals(150L, ComicCache.purgeOrphans(ctx, orphans))
        assertFalse(d.exists())
        assertFalse(f.exists())
    }

    // ---------- v0.13.466：删副本的元数据迁移 / 对账回写竞态 ----------

    /**
     * 扫描态书（SAF documentId）被缓存后，书架显示的是副本 key（`<id>`），
     * 合集/标签挂在副本 key 下；删副本走 `removeFor` 要把元数据搬回来源 key，
     * 否则删副本后分组消失（批量删副本 / 缓存页删单本此前绕过了这一步）。
     */
    @Test
    fun removeForMigratesShelfMetaFromCopyKeyToOriginKey() {
        val c = comic("Comics/带标签的书", "带标签的书")
        val e = entryFor(c)
        ComicCache.replaceIndex(ctx, listOf(e))
        // 副本 key 按 removeFor 的口径取（toComic(e).key）：Android 上等于 <id>；
        // 本机 Windows 上 Robolectric 的 Uri.fromFile 不把反斜杠当分隔符，会得到完整路径 ——
        // 两种环境都按同一口径取值，测试不依赖平台路径分隔符。
        val copyKey = ComicCache.toComic(ctx, e).key
        val originKey = Uri.parse(e.originUri).lastPathSegment!!
        assertNotEquals(copyKey, originKey)
        ShelfMeta.put(ctx, copyKey, ShelfMeta.Meta(collection = "收藏夹", tags = listOf("必看")))

        assertTrue(ComicCache.removeFor(ctx, ComicCache.toComic(ctx, e)))

        val migrated = ShelfMeta.get(ctx, originKey)
        assertEquals("合集要搬到来源 key，否则删副本后分组消失", "收藏夹", migrated.collection)
        assertEquals(listOf("必看"), migrated.tags)
        assertTrue("旧副本 key 的条目应被搬走", ShelfMeta.get(ctx, copyKey).collection.isEmpty())
    }

    @Test
    fun applyByteFixesOnlyTouchesExistingEntries() {
        val a = comic("Comics/A", "A")
        val b = comic("Comics/B", "B")
        val c = comic("Comics/C", "C")
        val ea = entryFor(a, bytes = 100L)
        val eb = entryFor(b, bytes = 200L)
        val ec = entryFor(c, bytes = 300L)
        // 对账读快照时索引是 {A,B}；算 fixes 期间 B 被删、又新导入了 C
        ComicCache.replaceIndex(ctx, listOf(ea, ec))

        val fixed = ComicCache.applyByteFixes(ctx, mapOf(ea.id to 999L, eb.id to 222L, "ghost" to 1L))

        assertEquals("只修还在索引里的 A", 1, fixed)
        val after = ComicCache.list(ctx).associateBy { it.id }
        assertEquals(setOf(ea.id, ec.id), after.keys)
        assertEquals(999L, after.getValue(ea.id).bytes)
        assertEquals("新导入的 C 不能被旧快照抹掉", 300L, after.getValue(ec.id).bytes)
        assertNull("已删除的 B 不能被旧快照复活", after[eb.id])
    }

    // ---------- v0.13.467：引用式条目（refPath）索引往返 ----------

    /**
     * 引用模式条目（皮皮喵零拷贝引用 / 本机扫描目录引用）不复制任何文件，`localFile()` / `isRef()` /
     * `keyOfEntry()` 全指着 `refPath`。此前 `saveIndex` 漏写 + `list` 漏读，索引一写就把 refPath 抹掉：
     * 书架上书还在、显示 0 B、点开必然失败（旧版 0.13.365 写下的引用式条目升级后全部打不开）。
     */
    @Test
    fun refPathSurvivesReplaceIndexAndList() {
        val refDir = java.io.File(ctx.filesDir, "ref-book").apply { mkdirs() }
        val e = ComicCache.Entry(
            id = "ref-1", title = "引用书", kind = "FOLDER", pageCount = 2, bytes = 0L,
            isDir = true, addedAt = 1L, originUri = "local://ref-book",
            refPath = refDir.absolutePath,
        )
        ComicCache.replaceIndex(ctx, listOf(e))

        val raw = java.io.File(ComicCache.dir(ctx), "index.json").readText()
        assertTrue("index.json 必须落盘 refPath", raw.contains("\"refPath\""))

        val got = ComicCache.list(ctx).single()
        assertEquals("list() 必须读回 refPath", refDir.absolutePath, got.refPath)
        assertTrue(ComicCache.isRef(got))
        assertEquals(refDir, ComicCache.localFile(ctx, got))
        assertEquals(refDir.name, ComicCache.keyOfEntry(got))
    }

    /** 旧版写下的 index.json（带 refPath、没有 author 等字段）要能读回；之后任何索引重写都不能把 refPath 抹掉。 */
    @Test
    fun legacyIndexRefPathIsReadAndKeptAcrossRewrite() {
        val refDir = java.io.File(ctx.filesDir, "legacy-ref").apply { mkdirs() }
        val json = org.json.JSONArray().put(org.json.JSONObject().apply {
            put("id", "legacy-1"); put("title", "老引用"); put("kind", "FOLDER")
            put("pageCount", 3); put("bytes", 0L); put("isDir", true)
            put("addedAt", 10L); put("originUri", "file:///sdcard/Comics/legacy-ref")
            put("refPath", refDir.absolutePath)
        })
        java.io.File(ComicCache.dir(ctx), "index.json").writeText(json.toString())

        val before = ComicCache.list(ctx).single()
        assertEquals("list() 必须读回 refPath", refDir.absolutePath, before.refPath)

        ComicCache.updateMeta(ctx, "legacy-1", author = "作者")
        ComicCache.updateBytes(ctx, "legacy-1", bytes = 123L)

        val after = ComicCache.list(ctx).single()
        assertEquals("索引重写后 refPath 不能被抹掉", refDir.absolutePath, after.refPath)
        assertEquals("作者", after.author)
        assertEquals(123L, after.bytes)
        assertTrue(java.io.File(ComicCache.dir(ctx), "index.json").readText().contains("\"refPath\""))
    }

    /** 扫描目录引用登记（registerDir refPath 分支）写下的条目，再次读取仍为引用态。 */
    @Test
    fun registerDirRefEntryKeepsRefPathOnLaterWrites() {
        val refDir = java.io.File(ctx.filesDir, "scan-dir").apply { mkdirs() }
        val e = ComicCache.registerDir(
            ctx, "scan-1", "扫描书", 2, 0L, "local://scan-dir", refPath = refDir.absolutePath
        )!!
        assertEquals(refDir.absolutePath, e.refPath)
        ComicCache.updateBytes(ctx, "scan-1", bytes = 456L)
        val got = ComicCache.list(ctx).single()
        assertEquals(refDir.absolutePath, got.refPath)
        assertEquals(456L, got.bytes)
    }
}
