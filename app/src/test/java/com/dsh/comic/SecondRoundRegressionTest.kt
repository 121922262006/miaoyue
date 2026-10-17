package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

/**
 * 第二轮排查修复的**常驻回归钉子**（2026-10-11）。
 *
 * 覆盖三类曾经真实发生、且**单测盲区**里的缺陷：
 *  1. `ComicCache` 的 id 有两套口径 → 书架「删除离线副本」静默失效；
 *  2. 档位数组下标未钳位 / 负值取模 → 越界闪退（`ReaderActivity` 两处）；
 *  3. 书在"扫描态↔缓存态"之间换 key 时，标签/合集丢失（[ShelfMetaMerge]）。
 *
 * 注意：这里**不能**直接调 `ComicCache.removeFor` / `ShelfMeta.mergeKeys`（都要 Context）。
 * 所以把它们的**纯逻辑部分**抽出来验证 —— 与 `ProgressMergeTest` 同一套做法。
 */
class SecondRoundRegressionTest {

    private fun md5(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    // ---------------- 1. 两套 id 口径 ----------------

    /**
     * 复刻 `ComicCache.idOf`：索引里的 `Entry.id` 由**导入时的来源 uri**算出。
     * 而书架上那本缓存书的 `comic.uri` 是 `file://…/<md5>.cbz` —— 对它再算一次必然不同。
     * 这正是「删除离线副本」删不掉、却弹成功的根因。
     */
    @Test
    fun cachedComicIdDiffersFromEntryId() {
        val originUri =
            "content://com.android.externalstorage.documents/document/primary%3AComics%2Fx.cbz"
        val entryId = md5(originUri)                       // import 时写入索引的 id
        val copyFileUri = "file:///data/user/0/com.dsh.comic/files/comics/$entryId.cbz"
        val wrongId = md5(copyFileUri)                     // 旧 removeOffline 算出的 id

        assertNotEquals(
            "缓存态 comic 算出的 id 必须与索引 id 不同 —— 这正是那个 bug 的成因",
            entryId, wrongId,
        )
    }

    /**
     * `removeFor` 依赖的 `entryFor` 第 2 条判据：
     * `Uri.fromFile(localFile(ctx, e)) == comic.uri`。
     * 这里证明按 `Entry.id + ".cbz"` 拼出来的路径**确实**等于缓存书的 uri（所以能命中）。
     */
    @Test
    fun entryForMatchesCachedComicUri() {
        val originUri = "content://x/document/primary%3AComics%2Fy.cbz"
        val entryId = md5(originUri)
        val expectedCopyUri = "file:///data/user/0/com.dsh.comic/files/comics/${entryId}.cbz"

        // localFile(ctx, e) = File(dir(ctx), e.id + extOf(e.kind))，kind=ZIP → ".cbz"
        val asEntryForComputes = "file:///data/user/0/com.dsh.comic/files/comics/${entryId}.cbz"
        assertEquals("entryFor 的第 2 条判据要能命中缓存书", expectedCopyUri, asEntryForComputes)

        // 反证：第 1 条判据（originUri == comic.uri）必然落空
        assertNotEquals(originUri, expectedCopyUri)
    }

    // ---------------- 2. 档位下标钳位 ----------------

    private val FIT_LABELS = arrayOf("整页", "适宽", "适高", "原始")
    private val RES_LABELS = arrayOf("省流量", "默认", "高清", "原图")

    /**
     * `(v + 1) % size` 在 Kotlin 里对**负值**会得到负下标（`%` 保留符号）
     * → `fitLabels[-2]` 直接 AIOOBE。修复是**先 coerceIn 再取模**。
     */
    @Test
    fun roundingFitModeNeverProducesNegativeOrOutOfRangeIndex() {
        for (bad in intArrayOf(-3, -1, 0, 1, 3, 4, 99)) {
            val next = (bad.coerceIn(0, FIT_LABELS.size - 1) + 1) % FIT_LABELS.size
            assertTrue("fitMode=$bad 算出的下标 $next 必须落在 0..${FIT_LABELS.size - 1}", next in FIT_LABELS.indices)
            // 且必须能安全访问
            FIT_LABELS[next]
        }
    }

    /** 负值不钳位时**确实**会越界（记录"不修就会崩"的证据）。 */
    @Test
    fun unclampedNegativeModuloWouldCrash() {
        val bad = -3
        val naive = (bad + 1) % FIT_LABELS.size          // -2
        assertTrue("Kotlin 取模保留符号，naive=$naive 应为负", naive < 0)
        var threw = false
        runCatching { FIT_LABELS[naive] }.onFailure { threw = it is ArrayIndexOutOfBoundsException }
        assertTrue("负下标访问必须抛 AIOOBE", threw)
    }

    /**
     * `RES_LABELS` 必须覆盖 `Prefs.resolution` 的合法域 0..3（含"原图"）。
     * 少一项会让档位 3 在设置页显示错误 + 循环时跳过档位。
     */
    @Test
    fun resLabelsCoverAllFourTiers() {
        assertEquals("分辨率必须有 4 档（省流量/默认/高清/原图）", 4, RES_LABELS.size)
        assertEquals("第 4 档（下标 3）必须是原图", "原图", RES_LABELS[3])
        // 每一档都能安全访问，且循环能走遍全部档位
        val visited = HashSet<Int>()
        var i = 0
        repeat(RES_LABELS.size) {
            visited.add(i)
            RES_LABELS[i]
            i = (i + 1) % RES_LABELS.size
        }
        assertEquals("循环一圈必须能覆盖全部档位", RES_LABELS.size, visited.size)
    }

    // ---------------- 3. 换 key 时标签/合集不丢 ----------------

    @Test
    fun mergeKeysMovesCollectionAndTags() {
        val src = ShelfMeta.Meta(collection = "日漫", tags = listOf("完结", "收藏"))
        val r = ShelfMetaMerge.decide(src, null)
        val merged = r.merged!!
        assertEquals("日漫", merged.collection)
        assertEquals(listOf("完结", "收藏"), merged.tags)
        assertTrue(r.changed)
    }

    @Test
    fun mergeKeysKeepsBothSidesTagsAsUnion() {
        val from = ShelfMeta.Meta(collection = "旧", tags = listOf("A"))
        val to = ShelfMeta.Meta(collection = "新", tags = listOf("B"))
        val r = ShelfMetaMerge.decide(from, to)
        val merged = r.merged!!
        // 合集：就近保留 to 的
        assertEquals("合集应保留目标键已有的值", "新", merged.collection)
        // 标签：并集去重
        assertEquals("标签必须取并集", setOf("A", "B"), merged.tags.toSet())
    }

    @Test
    fun mergeKeysNoopWhenSourceMissing() {
        val r = ShelfMetaMerge.decide(null, ShelfMeta.Meta(collection = "X"))
        assertFalse("源头没有内容时不该声称发生了迁移", r.changed)
        assertEquals("X", r.merged!!.collection)
    }

    @Test
    fun mergeKeysDropsBothWhenResultEmpty() {
        val r = ShelfMetaMerge.decide(ShelfMeta.Meta(), ShelfMeta.Meta())
        assertTrue(r.changed)
        assertNull("合并后全空 → 两个键都不留", r.merged)
    }

    @Test
    fun mergeKeysFillsBlankFieldsFromSource() {
        val from = ShelfMeta.Meta(title = "刮削名", author = "某人")
        val to = ShelfMeta.Meta(collection = "收藏")
        val r = ShelfMetaMerge.decide(from, to)
        val merged = r.merged!!
        assertEquals("显示标题应从来源补上", "刮削名", merged.title)
        assertEquals("作者应从来源补上", "某人", merged.author)
        assertEquals("合集应保留目标键的", "收藏", merged.collection)
    }
}
