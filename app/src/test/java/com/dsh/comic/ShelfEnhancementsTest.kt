package com.dsh.comic

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * 声明式（空）合集 + 置顶 + 首见时间的数据层测试（Robolectric，真文件）。
 *
 * 这三样都是「静默失败最伤人」的数据：空合集建完就消失、置顶重命名后丢失、
 * 首见时间反复覆盖 —— 全都不崩，只是用户觉得"怎么又没了"。这里钉住：
 * 声明层与派生层的合并/重命名/解散语义、pinned 的编解码往返、首见只记一次。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShelfEnhancementsTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        File(ctx.filesDir, "shelf_meta.json").delete()
        File(ctx.filesDir, "shelf_collections.json").delete()
        File(ctx.filesDir, "shelf_seen.json").delete()
    }

    // ---------------- 声明式合集 ----------------

    @Test
    fun emptyDeclaredCollectionShowsUpAndSurvivesWithoutBooks() {
        assertTrue(ShelfMeta.declareCollection(ctx, "先建着"))
        // 没有任何书归入，collections() 也必须能看到（这就是"手动添加合集"的核心）
        assertTrue(ShelfMeta.collections(ctx).contains("先建着"))
        // 重复声明同一名字 = 无操作（幂等）
        assertFalse(ShelfMeta.declareCollection(ctx, "先建着"))
        assertEquals(1, ShelfMeta.declaredCollections(ctx).size)
    }

    @Test
    fun collectionsMergeDerivedAndDeclared() {
        ShelfMeta.assign(ctx, listOf("k1"), "有书的")
        ShelfMeta.declareCollection(ctx, "空的")
        val cols = ShelfMeta.collections(ctx)
        assertTrue(cols.contains("有书的") && cols.contains("空的"))
        assertEquals(2, cols.size)
    }

    @Test
    fun renameMovesDeclaredLayerToo() {
        ShelfMeta.declareCollection(ctx, "旧名")
        ShelfMeta.renameCollection(ctx, "旧名", "新名")
        assertFalse(ShelfMeta.collections(ctx).contains("旧名"))
        assertTrue(ShelfMeta.collections(ctx).contains("新名"))
    }

    @Test
    fun dissolveRemovesDeclaredEvenWithZeroBooks() {
        ShelfMeta.declareCollection(ctx, "临时")
        ShelfMeta.deleteCollection(ctx, "临时")
        assertFalse(ShelfMeta.collections(ctx).contains("临时"))
    }

    @Test
    fun renameWithBooksKeepsBothLayers() {
        ShelfMeta.declareCollection(ctx, "连载中")
        ShelfMeta.assign(ctx, listOf("k1", "k2"), "连载中")
        ShelfMeta.renameCollection(ctx, "连载中", "追更中")
        assertEquals(setOf("k1", "k2"), ShelfMeta.keysIn(ctx, "追更中"))
        assertTrue(ShelfMeta.declaredCollections(ctx).contains("追更中"))
    }

    // ---------------- 置顶 ----------------

    @Test
    fun pinnedRoundTripsThroughCodecAndPersistsStandalone() {
        ShelfMeta.setPinned(ctx, "k9", true)
        // 只有 pinned 一项时也必须留住（isMeaningful 收拢后的关键边界）
        assertTrue(ShelfMeta.isPinned(ctx, "k9"))
        ShelfMeta.setPinned(ctx, "k9", false)
        assertFalse(ShelfMeta.isPinned(ctx, "k9"))
    }

    @Test
    fun pinnedCodecDecodesOldFilesWithoutTheField() {
        // 旧版本文件没有 pinned 字段：解码不炸、默认 false
        val old = """{"version":1,"books":{"k1":{"collection":"C","privateBook":true}}}"""
        File(ctx.filesDir, "shelf_meta.json").writeText(old)
        val m = ShelfMeta.get(ctx, "k1")
        assertEquals("C", m.collection)
        assertTrue(m.privateBook)
        assertFalse(m.pinned)
    }

    // ---------------- 首见时间 ----------------

    @Test
    fun firstSeenRecordedOncePerKey() {
        assertEquals(3, ShelfMeta.noteFirstSeen(ctx, listOf("a", "b", "c")))
        val t1 = ShelfMeta.firstSeen(ctx)
        // 第二次（哪怕换了新的一批里混着旧 key）只记新的
        assertEquals(1, ShelfMeta.noteFirstSeen(ctx, listOf("a", "b", "c", "d")))
        val t2 = ShelfMeta.firstSeen(ctx)
        assertEquals(t1["a"], t2["a"])   // 旧 key 的时间戳不被覆盖
        assertTrue(t2.containsKey("d"))
    }
}
