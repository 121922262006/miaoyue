package com.dsh.comic

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 私密库「锁定态可见性」审计的定向测试（2026-10-17 P0）。
 *
 * ★ 为什么需要：
 *   私密库的隐藏原先只有书架主列表做了，而**计数 / 合集名 / 缓存页 / 重复检测 /
 *   同步冲突**这些二级入口全都会把私密书从侧面漏出来（书名、数量、"这个合集存在"）。
 *   这类漏洞的共同点是：单看某一处代码都没问题（各写各的过滤就容易漏一处），
 *   所以修复方式是**收口到 [PrivateShelf]** —— 本文件就是把它每一条口径钉住：
 *
 *   - key 口径（书架书）：`Comic.key`
 *   - 缓存条目口径：副本 key 与来源 key **两个都要查**（标记可能只落在一个上）
 *   - 解锁后一切照常（标记不影响展示）
 *   - 清除进度时私密书要**保留**（报数口径与动作集合必须一致）
 *   - 重复组：保留项隐藏 → 整组不出现；重复项隐藏 → 逐条剔除
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PrivateShelfFilterTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        // 每个用例从空白状态开始：清元数据、清缓存索引、清进度、复位解锁态
        java.io.File(ctx.filesDir, "shelf_meta.json").delete()
        ComicCache.dir(ctx).listFiles()?.forEach { it.deleteRecursively() }
        Prefs.clearAllProgress(ctx)
        PrivateShelfLock.lock()
    }

    @After
    fun tearDown() {
        PrivateShelfLock.lock()
    }

    private fun zipEntry(path: String, title: String, bytes: Long = 1024L): Pair<Comic, ComicCache.Entry> {
        val c = Comic(
            uri = Uri.parse("content://com.android.externalstorage.documents/document/primary%3A$path"),
            title = title,
            kind = Comic.Kind.ZIP,
            pageCount = 10,
            sizeBytes = bytes,
        )
        val e = ComicCache.Entry(
            id = ComicCache.idOf(c),
            title = title,
            kind = "ZIP",
            pageCount = c.pageCount,
            bytes = bytes,
            isDir = false,
            addedAt = 0L,
            originUri = c.uri.toString(),
        )
        return c to e
    }

    // ---------- key 口径 ----------

    @Test
    fun hiddenKey_followsLockStateAndPrivateFlag() {
        ShelfMeta.put(ctx, "公开书", ShelfMeta.Meta(tags = listOf("科幻")))
        ShelfMeta.put(ctx, "私密书", ShelfMeta.Meta(privateBook = true))

        PrivateShelfLock.lock()
        assertTrue(PrivateShelf.isHidden(ctx, "私密书"))
        assertFalse(PrivateShelf.isHidden(ctx, "公开书"))
        assertFalse("没有元数据的书当然可见", PrivateShelf.isHidden(ctx, "从未存在的书"))

        PrivateShelfLock.unlockWithoutPinForSetup()
        assertFalse("解锁后私密标记不影响展示", PrivateShelf.isHidden(ctx, "私密书"))
        assertFalse(PrivateShelf.isHidden(ctx, "公开书"))
    }

    // ---------- 缓存条目口径 ----------

    @Test
    fun hiddenEntry_detectsPrivateOnCopyKey() {
        val (_, e) = zipEntry("Comics/私密卷一.cbz", "私密卷一")
        ComicCache.replaceIndex(ctx, listOf(e))
        // 先缓存、后标记私密的情形：标记落在副本 key（`<md5>.cbz`）上
        ShelfMeta.put(ctx, ComicCache.toComic(ctx, e).key, ShelfMeta.Meta(privateBook = true))

        PrivateShelfLock.lock()
        assertTrue(PrivateShelf.isHidden(ctx, e))
        assertTrue(PrivateShelf.visibleEntries(ctx).isEmpty())

        PrivateShelfLock.unlockWithoutPinForSetup()
        assertFalse(PrivateShelf.isHidden(ctx, e))
        assertEquals(1, PrivateShelf.visibleEntries(ctx).size)
    }

    @Test
    fun hiddenEntry_detectsPrivateOnOriginKey() {
        val (c, e) = zipEntry("Comics/先标私密.cbz", "先标私密")
        ComicCache.replaceIndex(ctx, listOf(e))
        // 先在书架上标私密（扫描态来源 key），之后才缓存的情形
        ShelfMeta.put(ctx, c.key, ShelfMeta.Meta(privateBook = true))

        PrivateShelfLock.lock()
        assertTrue("来源 key 上的私密标记也要生效", PrivateShelf.isHidden(ctx, e))
    }

    // ---------- 只有书名、拿不到 key 的入口（下载队列 / 通知） ----------

    @Test
    fun hiddenTitles_onlyPrivateNonEmptyTitlesWhileLocked() {
        ShelfMeta.put(ctx, "k1", ShelfMeta.Meta(title = "私密甲", privateBook = true))
        ShelfMeta.put(ctx, "k2", ShelfMeta.Meta(title = "私密乙", privateBook = true))
        ShelfMeta.put(ctx, "k3", ShelfMeta.Meta(title = "公开丙"))
        ShelfMeta.put(ctx, "k4", ShelfMeta.Meta(title = "", privateBook = true))

        PrivateShelfLock.lock()
        assertEquals(
            "锁定态只藏「私密且书名非空」的标题（空标题不该把空串当命中）",
            setOf("私密甲", "私密乙"),
            PrivateShelf.hiddenTitles(ctx)
        )

        PrivateShelfLock.unlockWithoutPinForSetup()
        assertTrue("解锁后不藏任何书名", PrivateShelf.hiddenTitles(ctx).isEmpty())
    }

    // ---------- 下载队列 key 契约（2026-10-17 补齐） ----------

    @Test
    fun remoteChapterCopyKey_isTheShelfKeyUsedByDownloadQueue() {
        // 下载队列把 Task.comicKey 记为 ComicCache.remoteId(origin)（见 SourceEngine.fetchChapter
        // → registerDir）。本用例把这条契约钉死，**且不依赖宿主路径风格**：
        // ① 目录副本的落盘名就是 id；② Comic.key 取路径末段，设备正斜杠路径下即等于 id。
        // 一旦有人改了副本落点命名，这里会红——否则队列过滤会静默失效（私密书名又能漏出来）。
        val origin = "online:src1:http://example.com/ch/1"
        val id = ComicCache.remoteId(origin)
        val e = ComicCache.Entry(
            id = id, title = "在线章节", kind = "FOLDER", pageCount = 5, bytes = 0L,
            isDir = true, addedAt = 0L, originUri = origin,
        )
        ComicCache.replaceIndex(ctx, listOf(e))

        assertEquals("目录副本的落盘名就是 remoteId(origin)", id, ComicCache.localFile(ctx, e).name)
        assertEquals(
            "设备路径（正斜杠）下 Comic.key 取路径末段 = id",
            id,
            Comic(android.net.Uri.parse("file:///data/user/0/com.dsh.comic/files/comics/$id"),
                "在线章节", Comic.Kind.FOLDER, 5, 0).key,
        )

        // 队列用这个 key 过滤：标记私密后锁定态应判为隐藏
        ShelfMeta.put(ctx, id, ShelfMeta.Meta(title = "私密在线书", privateBook = true))
        PrivateShelfLock.lock()
        assertTrue("锁定态：按该 key 能判定这个队列任务属于私密书", PrivateShelf.isHidden(ctx, id))
    }

    // ---------- 合集名与计数 ----------

    @Test
    fun collections_hidePrivateOnlyNamesAndFilterCounts() {
        ShelfMeta.put(ctx, "a", ShelfMeta.Meta(collection = "公开合集"))
        ShelfMeta.put(ctx, "b", ShelfMeta.Meta(collection = "私密合集", privateBook = true))
        ShelfMeta.put(ctx, "c", ShelfMeta.Meta(collection = "公开合集"))
        ShelfMeta.put(ctx, "d", ShelfMeta.Meta(collection = "混合", privateBook = true))
        ShelfMeta.put(ctx, "e", ShelfMeta.Meta(collection = "混合"))

        PrivateShelfLock.lock()
        assertEquals(listOf("公开合集", "混合"), PrivateShelf.visibleCollections(ctx))
        assertEquals("公开合集的可见书数量", 2, PrivateShelf.visibleCountIn(ctx, "公开合集"))
        assertEquals("混合合集只数可见的那本", 1, PrivateShelf.visibleCountIn(ctx, "混合"))

        PrivateShelfLock.unlockWithoutPinForSetup()
        assertEquals(listOf("公开合集", "混合", "私密合集"), PrivateShelf.visibleCollections(ctx))
        assertEquals(2, PrivateShelf.visibleCountIn(ctx, "公开合集"))
        assertEquals(1, PrivateShelf.visibleCountIn(ctx, "私密合集"))
        assertEquals(2, PrivateShelf.visibleCountIn(ctx, "混合"))
    }

    @Test
    fun renameCollection_keepsPrivateFlagAndVisibility() {
        ShelfMeta.put(ctx, "k1", ShelfMeta.Meta(collection = "旧名", privateBook = true))

        PrivateShelfLock.lock()
        assertTrue("锁定态：旧名里的私密书隐藏", PrivateShelf.isHidden(ctx, "k1"))

        ShelfMeta.renameCollection(ctx, "旧名", "新名")

        assertTrue("改名后私密标记保留", ShelfMeta.get(ctx, "k1").privateBook)
        assertTrue("锁定态：新名里的书仍隐藏", PrivateShelf.isHidden(ctx, "k1"))
        assertTrue("旧名不再有书", ShelfMeta.keysIn(ctx, "旧名").isEmpty())

        PrivateShelfLock.unlockWithoutPinForSetup()
        assertEquals("解锁后新名可见", listOf("新名"), PrivateShelf.visibleCollections(ctx))
    }

    @Test
    fun mixedCollection_keepsPerBookVisibility() {
        ShelfMeta.put(ctx, "pub", ShelfMeta.Meta(collection = "混合"))
        ShelfMeta.put(ctx, "priv", ShelfMeta.Meta(collection = "混合", privateBook = true))

        PrivateShelfLock.lock()
        assertEquals("混合合集含一本公开书，应出现在可见列", listOf("混合"), PrivateShelf.visibleCollections(ctx))
        assertEquals("只数可见的公开书", 1, PrivateShelf.visibleCountIn(ctx, "混合"))
        assertFalse(PrivateShelf.isHidden(ctx, "pub"))
        assertTrue(PrivateShelf.isHidden(ctx, "priv"))

        PrivateShelfLock.unlockWithoutPinForSetup()
        assertEquals(2, PrivateShelf.visibleCountIn(ctx, "混合"))
    }

    @Test
    fun declaredCollection_allPrivateMembers_hiddenLockedVisibleUnlocked() {
        ShelfMeta.declareCollection(ctx, "私密组")
        ShelfMeta.put(ctx, "priv", ShelfMeta.Meta(collection = "私密组", privateBook = true))

        PrivateShelfLock.lock()
        assertFalse("全私密成员的声明式合集，锁定态不露出合集名", PrivateShelf.visibleCollections(ctx).contains("私密组"))

        PrivateShelfLock.unlockWithoutPinForSetup()
        assertTrue("解锁态照常显示", PrivateShelf.visibleCollections(ctx).contains("私密组"))
    }

    @Test
    fun declaredEmptyCollection_staysVisibleLocked() {
        ShelfMeta.declareCollection(ctx, "空组")

        PrivateShelfLock.lock()
        assertTrue("无成员的空合集锁定态仍要显示（藏起来用户找不到）", PrivateShelf.visibleCollections(ctx).contains("空组"))
    }

    // ---------- 清除进度：报数与动作同一集合 ----------

    @Test
    fun clearAllProgress_keepsHiddenBooksWhileLocked() {
        Prefs.setLastPage(ctx, "公开书", 5)
        Prefs.setOpenedAt(ctx, "公开书", 1000L)
        Prefs.setLastPage(ctx, "私密书", 7)
        Prefs.setOpenedAt(ctx, "私密书", 2000L)
        ShelfMeta.put(ctx, "私密书", ShelfMeta.Meta(privateBook = true))

        PrivateShelfLock.lock()
        Prefs.clearAllProgress(ctx) { key -> !PrivateShelf.isHidden(ctx, key) }
        assertEquals("可见书的进度被清掉", 0, Prefs.lastPage(ctx, "公开书"))
        assertEquals(0L, Prefs.openedAt(ctx, "公开书"))
        assertEquals("私密书进度必须保留", 7, Prefs.lastPage(ctx, "私密书"))
        assertEquals(2000L, Prefs.openedAt(ctx, "私密书"))

        PrivateShelfLock.unlockWithoutPinForSetup()
        Prefs.clearAllProgress(ctx)
        assertEquals("不传过滤时照旧清全部（解锁态就是「全部」）", 0, Prefs.lastPage(ctx, "私密书"))
    }

    // ---------- 重复检测 ----------

    @Test
    fun visibleGroups_dropsHiddenKeepAndHiddenDups() {
        val (_, pubKeep) = zipEntry("Comics/公开保留.cbz", "公开保留")
        val (_, pubDup) = zipEntry("Comics/公开重复.cbz", "公开重复")
        val (_, privDup) = zipEntry("Comics/私密重复.cbz", "私密重复")
        val (_, privKeep) = zipEntry("Comics/私密保留.cbz", "私密保留")
        val (_, pubDup2) = zipEntry("Comics/公开重复2.cbz", "公开重复2")
        ShelfMeta.put(ctx, ComicCache.toComic(ctx, privDup).key, ShelfMeta.Meta(privateBook = true))
        ShelfMeta.put(ctx, ComicCache.toComic(ctx, privKeep).key, ShelfMeta.Meta(privateBook = true))

        val groups = listOf(
            Dedup.Group(pubKeep, listOf(pubDup to 1, privDup to 2)),
            Dedup.Group(privKeep, listOf(pubDup2 to 3)),
        )

        PrivateShelfLock.lock()
        val visible = PrivateShelf.visibleGroups(ctx, groups)
        assertEquals("保留项隐藏的整组丢弃（描述里会写保留书名）", 1, visible.size)
        assertEquals("公开保留", visible[0].keep.title)
        assertEquals("隐藏的重复项逐条剔除", listOf("公开重复"), visible[0].dups.map { it.first.title })

        PrivateShelfLock.unlockWithoutPinForSetup()
        assertEquals("解锁后两组都在、全量重复项都在", 2, PrivateShelf.visibleGroups(ctx, groups).size)
        assertEquals(2, PrivateShelf.visibleGroups(ctx, groups)[0].dups.size)
    }

    // ---------- 同步冲突 ----------

    @Test
    fun visibleConflicts_filtersByVisibility() {
        ShelfMeta.put(ctx, "私密书", ShelfMeta.Meta(privateBook = true))
        val all = listOf(
            ProgressSync.Conflict("公开书", "公开书", 1, 10L, 2, 20L, true),
            ProgressSync.Conflict("私密书", "私密书", 3, 30L, 4, 40L, true),
        )

        PrivateShelfLock.lock()
        assertEquals(listOf("公开书"), PrivateShelf.visibleConflicts(ctx, all).map { it.key })
        PrivateShelfLock.unlockWithoutPinForSetup()
        assertEquals(2, PrivateShelf.visibleConflicts(ctx, all).size)
    }

    // ---------- 缓存页口径（trimItems 的行数） ----------

    @Test
    fun trimItems_onlyCountsGivenSubset() {
        val (_, pub) = zipEntry("Comics/公开.cbz", "公开")
        val (_, priv) = zipEntry("Comics/私密.cbz", "私密")
        ComicCache.replaceIndex(ctx, listOf(pub, priv))
        ShelfMeta.put(ctx, ComicCache.toComic(ctx, priv).key, ShelfMeta.Meta(privateBook = true))

        PrivateShelfLock.lock()
        assertEquals(1, ComicCache.trimItems(ctx, PrivateShelf.visibleEntries(ctx)).size)
        assertEquals(2, ComicCache.trimItems(ctx).size)
    }

    // ---------- 后台自动清理（2026-10-17 审计残留①） ----------

    @Test
    fun trimSafeEntries_excludesPrivateRegardlessOfLock() {
        val (_, pub) = zipEntry("Comics/公开.cbz", "公开")
        val (_, priv) = zipEntry("Comics/私密.cbz", "私密")
        ComicCache.replaceIndex(ctx, listOf(pub, priv))
        ShelfMeta.put(ctx, ComicCache.toComic(ctx, priv).key, ShelfMeta.Meta(privateBook = true))

        PrivateShelfLock.lock()
        assertEquals(listOf("公开"), PrivateShelf.trimSafeEntries(ctx).map { it.title })

        PrivateShelfLock.unlockWithoutPinForSetup()
        assertEquals(
            "解锁也不让自动清理碰 —— 否则同一个后台任务删什么取决于当时锁没锁，用户无法预测",
            listOf("公开"),
            PrivateShelf.trimSafeEntries(ctx).map { it.title },
        )
        assertEquals("对比：解锁态「可见集」是两本（缓存页手动清理用这个口径）", 2, PrivateShelf.visibleEntries(ctx).size)
    }

    @Test
    fun autoTrim_clearsPublicOverLimitButNeverPrivateCopies() {
        val (_, pub) = zipEntry("Comics/公开.cbz", "公开", bytes = 3L * 1024 * 1024)
        val (_, priv) = zipEntry("Comics/私密.cbz", "私密", bytes = 3L * 1024 * 1024)
        ComicCache.replaceIndex(ctx, listOf(pub, priv))
        // ★ 2026-10-30：`applyTrim` 现在按**磁盘实况**算释放量（索引 bytes 是写入时的快照，
        //   压缩/漏回写之后会失真），所以这里必须真的把文件落盘，否则释放量恒为 0。
        materialize(pub, 3L * 1024 * 1024)
        materialize(priv, 3L * 1024 * 1024)
        ShelfMeta.put(ctx, ComicCache.toComic(ctx, priv).key, ShelfMeta.Meta(privateBook = true))
        Prefs.setCacheLimitMb(ctx, 1)
        Prefs.setAutoTrimCache(ctx, true)

        PrivateShelfLock.lock()
        val freed = OfflineTrim.autoTrimIfEnabled(ctx)
        assertEquals("只释放公开副本那一份", pub.bytes, freed)
        assertEquals("私密副本必须留着（静默删除连「东西少了」都看不见）", listOf("私密"), ComicCache.list(ctx).map { it.title })
    }

    /** 把索引条目真的写到磁盘上（`applyTrim` 按磁盘实况算释放量，光有索引不够）。 */
    private fun materialize(e: ComicCache.Entry, size: Long) {
        val f = ComicCache.localFile(ctx, e)
        f.parentFile?.mkdirs()
        f.writeBytes(ByteArray(size.toInt()))
    }

    /**
     * 种一个「磁盘有、索引无」的孤儿副本（mtime 回拨 1 小时，越过 10 分钟静置护栏）。
     * 返回文件与其原始字节数。
     */
    private fun seedOrphan(name: String, size: Long): Pair<java.io.File, Long> {
        val f = java.io.File(ComicCache.dir(ctx), name)
        f.parentFile?.mkdirs()
        f.writeBytes(ByteArray(size.toInt()))
        f.setLastModified(System.currentTimeMillis() - 60 * 60 * 1000L)
        return f to size
    }

    @Test
    fun autoTrim_purgesOrphanAndTrimsPublicOverLimit_keepsPrivate() {
        val (_, pub) = zipEntry("Comics/公开.cbz", "公开", bytes = 3L * 1024 * 1024)
        val (_, priv) = zipEntry("Comics/私密.cbz", "私密", bytes = 3L * 1024 * 1024)
        ComicCache.replaceIndex(ctx, listOf(pub, priv))
        materialize(pub, 3L * 1024 * 1024)
        materialize(priv, 3L * 1024 * 1024)
        val (orphan, orphanBytes) = seedOrphan("中断残留.cbz", 1L * 1024 * 1024)
        ShelfMeta.put(ctx, ComicCache.toComic(ctx, priv).key, ShelfMeta.Meta(privateBook = true))
        Prefs.setCacheLimitMb(ctx, 1)
        Prefs.setAutoTrimCache(ctx, true)

        PrivateShelfLock.lock()
        val freed = OfflineTrim.autoTrimIfEnabled(ctx)
        assertFalse("孤儿副本应被被动回收", orphan.exists())
        assertEquals("释放量 = 公开副本 + 孤儿", pub.bytes + orphanBytes, freed)
        assertEquals("私密副本必须留着（静默删除连「东西少了」都看不见）", listOf("私密"), ComicCache.list(ctx).map { it.title })
    }

    @Test
    fun autoTrim_disabled_leavesOrphanAndIndexedCopies() {
        val (_, pub) = zipEntry("Comics/公开.cbz", "公开", bytes = 1024L)
        ComicCache.replaceIndex(ctx, listOf(pub))
        materialize(pub, 1024L)
        val (orphan, _) = seedOrphan("中断残留.cbz", 1024L)
        Prefs.setCacheLimitMb(ctx, 5)
        Prefs.setAutoTrimCache(ctx, false)

        val freed = OfflineTrim.autoTrimIfEnabled(ctx)
        assertEquals("开关关着不做事", 0L, freed)
        assertTrue("孤儿不动", orphan.exists())
        assertEquals("索引条目也不动", listOf("公开"), ComicCache.list(ctx).map { it.title })
    }

    @Test
    fun autoTrim_underLimit_stillPurgesOrphan_keepsIndexed() {
        val (_, pub) = zipEntry("Comics/公开.cbz", "公开", bytes = 1024L)
        ComicCache.replaceIndex(ctx, listOf(pub))
        materialize(pub, 1024L)
        val (orphan, orphanBytes) = seedOrphan("中断残留.cbz", 1024L)
        Prefs.setCacheLimitMb(ctx, 5)
        Prefs.setAutoTrimCache(ctx, true)

        val freed = OfflineTrim.autoTrimIfEnabled(ctx)
        assertFalse("未超限也被动回收孤儿", orphan.exists())
        assertEquals("只计孤儿释放量", orphanBytes, freed)
        assertEquals("索引条目保留", listOf("公开"), ComicCache.list(ctx).map { it.title })
    }

    // ---------- 审计残留②：报数入口（指纹进度 / 封面缓存统计） ----------

    @Test
    fun ensureHashes_onlyScopesProgressAndCount() {
        val (_, pub) = zipEntry("Comics/公开.cbz", "公开")
        val (_, priv) = zipEntry("Comics/私密.cbz", "私密")
        ComicCache.replaceIndex(ctx, listOf(pub, priv))
        ShelfMeta.put(ctx, ComicCache.toComic(ctx, priv).key, ShelfMeta.Meta(privateBook = true))

        PrivateShelfLock.lock()
        var total = -1
        // 底层文件不存在（zipEntry 只建索引），指纹算出来是 0 → 不写 dhash，但"处理了几本"照数
        val n = Dedup.ensureHashes(ctx, PrivateShelf.visibleEntries(ctx)) { _, t -> total = t }
        assertEquals("锁定态只处理可见的那本（progress 与结尾报数同一集合）", 1, n)
        assertEquals(1, total)

        val nAll = Dedup.ensureHashes(ctx) { _, t -> total = t }
        assertEquals("不传 only 时是全部（解锁态口径）", 2, nAll)
        assertEquals(2, total)
    }

    @Test
    fun diskStatsFor_countsOnlyGivenKeys() {
        val pubFile = CoverLoader.fileOf(ctx, "公开bookkey", CoverLoader.GRID_COVER_SIZE)
        val privFile = CoverLoader.fileOf(ctx, "私密bookkey", CoverLoader.GRID_COVER_SIZE)
        pubFile.parentFile?.mkdirs()
        pubFile.writeBytes(ByteArray(10))
        privFile.writeBytes(ByteArray(30))

        assertEquals("全量统计会把私密封面算进去（这就是原口径的泄露点）", 2, CoverLoader.diskCount(ctx))
        val (n, b) = CoverLoader.diskStatsFor(ctx, listOf("公开bookkey"))
        assertEquals(1, n)
        assertEquals(10L, b)
        val (n2, b2) = CoverLoader.diskStatsFor(ctx, emptyList())
        assertEquals(0, n2)
        assertEquals(0L, b2)
    }
}
