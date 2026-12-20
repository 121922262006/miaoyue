package com.dsh.comic

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * 离线预增强落盘清理（[OfflineEnhanceStore.clearFor]）的隔离测试。
 *
 * 钉住一件纯看代码容易忽略的事：按 bookKey 清理只能删这本书自己的目录，
 * 不能连带删掉别的书的产物；书不存在时是幂等空操作。删除入口（书架删副本 /
 * 去重副本）删成功后联动调用，键口径与落盘侧 `dirName(comicKey)` 一致。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OfflineEnhanceStoreTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val level = SuperRes.LEVEL_ENHANCE
    private val bookA = "comic:///book/甲"
    private val bookB = "comic:///book/乙"

    /** 在某本书的档位目录里放一个模拟落盘页 + 一个 `.rejected` 标记。 */
    private fun seedArtifact(bookKey: String, index: Int, rejected: Boolean) {
        val dir = OfflineEnhanceStore.dirFor(ctx, bookKey, level)
        check(dir.mkdirs() || dir.isDirectory)
        assertTrue(File(dir, OfflineEnhance.fileName(index)).createNewFile())
        if (rejected) OfflineEnhanceStore.markRejected(ctx, bookKey, level, index)
    }

    /** 在档位目录里放一个写一半被杀留下的 `.tmp` 残片。 */
    private fun seedTmp(bookKey: String, index: Int) {
        val dir = OfflineEnhanceStore.dirFor(ctx, bookKey, level)
        check(dir.mkdirs() || dir.isDirectory)
        assertTrue(File(dir, OfflineEnhance.fileName(index) + ".tmp").createNewFile())
    }

    @Test
    fun sweepOrphanTmp_removesOnlyTmpAndKeepsArtifacts() {
        seedArtifact(bookA, 0, rejected = true)
        seedTmp(bookA, 0)
        seedArtifact(bookB, 0, rejected = false)
        seedTmp(bookB, 0)

        val removed = OfflineEnhanceStore.sweepOrphanTmp(ctx)

        assertTrue("至少清掉两个残片", removed >= 2)
        val dirA = OfflineEnhanceStore.dirFor(ctx, bookA, level)
        val dirB = OfflineEnhanceStore.dirFor(ctx, bookB, level)
        assertFalse("A 的 `.tmp` 必须清掉", dirA.listFiles().orEmpty().any { it.name.endsWith(".tmp") })
        assertFalse("B 的 `.tmp` 必须清掉", dirB.listFiles().orEmpty().any { it.name.endsWith(".tmp") })
        assertTrue("A 的落盘页不能被误删", OfflineEnhanceStore.has(ctx, bookA, level, 0))
        assertTrue("A 的 rejected 标记不能被误删", OfflineEnhanceStore.isRejected(ctx, bookA, level, 0))
        assertTrue("B 的落盘页不能被误删", OfflineEnhanceStore.has(ctx, bookB, level, 0))
    }

    @Test
    fun sweepOrphanTmp_missingRootIsIdempotent() {
        // 还没有任何离线产物时（root 目录不存在）扫描不能抛异常。
        val removed = OfflineEnhanceStore.sweepOrphanTmp(ctx)
        assertEquals(0, removed)
    }

    @Test
    fun clearFor_removesOnlyThatBookAndKeepsOtherBooks() {
        seedArtifact(bookA, 0, rejected = true)
        seedArtifact(bookB, 0, rejected = false)
        assertTrue("前置：A 已落盘", OfflineEnhanceStore.has(ctx, bookA, level, 0))
        assertTrue("前置：A 有 rejected 标记", OfflineEnhanceStore.isRejected(ctx, bookA, level, 0))
        assertTrue("前置：B 已落盘", OfflineEnhanceStore.has(ctx, bookB, level, 0))

        val freed = OfflineEnhanceStore.clearFor(ctx, bookA)

        assertFalse("A 的落盘页必须清掉", OfflineEnhanceStore.has(ctx, bookA, level, 0))
        assertFalse("A 的 rejected 标记必须清掉", OfflineEnhanceStore.isRejected(ctx, bookA, level, 0))
        assertTrue("不能误伤 B 的产物", OfflineEnhanceStore.has(ctx, bookB, level, 0))
        assertTrue("释放字节数应 ≥ 0", freed >= 0)
    }

    @Test
    fun clearFor_missingBookIsIdempotent() {
        assertEquals("没有这本书时返回 0 且不抛异常", 0L, OfflineEnhanceStore.clearFor(ctx, "不存在的书"))
    }
}
