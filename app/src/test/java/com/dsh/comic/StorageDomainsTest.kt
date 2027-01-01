package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

import com.dsh.comic.StorageDomains.Zone

/**
 * R78 / A-10：存储分域口径（[StorageDomains]）纯 JVM 测试。
 * 钉住：归类表、配额只算漫画离线副本、可清理域集合、normalize 补零合并、字节文案格式。
 */
class StorageDomainsTest {

    @Test
    fun classifyFilesRootCoversKnownDirs() {
        assertEquals(Zone.COMIC_COPIES, StorageDomains.classifyFilesRoot("comics"))
        assertEquals(Zone.NOVELS, StorageDomains.classifyFilesRoot("novels"))
        assertEquals(Zone.TRANSLATIONS, StorageDomains.classifyFilesRoot("translate"))
        assertEquals(Zone.COVERS, StorageDomains.classifyFilesRoot("covers"))
        assertEquals(Zone.BACKUPS, StorageDomains.classifyFilesRoot("backups"))
        assertEquals(Zone.EXTENSIONS, StorageDomains.classifyFilesRoot("mihon_ext"))
        assertEquals(Zone.MODELS, StorageDomains.classifyFilesRoot("llm"))
        assertEquals(Zone.UPDATE, StorageDomains.classifyFilesRoot("update"))
        // 大小写 / 空白归一
        assertEquals(Zone.COMIC_COPIES, StorageDomains.classifyFilesRoot(" Comics "))
    }

    @Test
    fun unknownFilesRootFallsBackToAppData() {
        for (name in listOf("glossary", "palette", "articles", "feeds", "sources.json", "shelf_collections.json", "future_image_cache", "")) {
            assertEquals("未知条目必须保守归 APP_DATA：$name", Zone.APP_DATA, StorageDomains.classifyFilesRoot(name))
        }
    }

    @Test
    fun classifyCacheRootOnlyExportsIsSpecial() {
        assertEquals(Zone.EXPORTS, StorageDomains.classifyCacheRoot("exports"))
        assertEquals(Zone.EXPORTS, StorageDomains.classifyCacheRoot(" Exports "))
        assertEquals(Zone.TEMP, StorageDomains.classifyCacheRoot("sidecar_123"))
        assertEquals(Zone.TEMP, StorageDomains.classifyCacheRoot("rar_x.cbr"))
        assertEquals(Zone.TEMP, StorageDomains.classifyCacheRoot("scratch"))
    }

    @Test
    fun quotaOnlyCountsComicCopies() {
        val slices = listOf(
            StorageDomains.Slice(Zone.COMIC_COPIES, 300, 3),
            StorageDomains.Slice(Zone.NOVELS, 500, 5),
            StorageDomains.Slice(Zone.TRANSLATIONS, 200, 2),
            StorageDomains.Slice(Zone.BACKUPS, 100, 1),
            StorageDomains.Slice(Zone.COVERS, 50, 9),
            StorageDomains.Slice(Zone.TEMP, 40, 4),
        )
        assertEquals("离线配额只统计漫画离线副本", 300L, StorageDomains.quotaBytes(slices))
        // 没有任何配额域 → 0
        assertEquals(0L, StorageDomains.quotaBytes(slices.filter { !it.zone.quota }))
        // 负数 / 0 不贡献
        assertEquals(0L, StorageDomains.quotaBytes(listOf(StorageDomains.Slice(Zone.COMIC_COPIES, -5, 0))))
    }

    @Test
    fun cleanableBytesOnlyRegenerableZones() {
        val slices = listOf(
            StorageDomains.Slice(Zone.COMIC_COPIES, 300, 3),
            StorageDomains.Slice(Zone.COVERS, 50, 9),
            StorageDomains.Slice(Zone.EXPORTS, 20, 2),
            StorageDomains.Slice(Zone.TEMP, 40, 4),
        )
        assertEquals("只有封面 / 分享临时包 / 临时缓存可一键清理", 110L, StorageDomains.cleanableBytes(slices))
        assertEquals(410L, StorageDomains.totalBytes(slices))
        assertEquals(0L, StorageDomains.totalBytes(listOf(StorageDomains.Slice(Zone.TEMP, -1, 0))))
    }

    @Test
    fun zoneFlagsMatchTheContract() {
        // 唯一配额域
        assertEquals(listOf(Zone.COMIC_COPIES), StorageDomains.ORDER.filter { it.quota })
        // 可清理域集合
        assertEquals(setOf(Zone.COVERS, Zone.EXPORTS, Zone.TEMP), StorageDomains.ORDER.filter { it.cleanable }.toSet())
        // 用户数据既不进配额也不提供一键清理
        for (z in listOf(Zone.NOVELS, Zone.TRANSLATIONS, Zone.BACKUPS)) {
            assertFalse("$z 不该进配额", z.quota)
            assertFalse("$z 不该提供一键清理", z.cleanable)
        }
        // ORDER 覆盖全部枚举、无重复
        assertEquals(Zone.values().toSet(), StorageDomains.ORDER.toSet())
        assertEquals(StorageDomains.ORDER.size, StorageDomains.ORDER.toSet().size)
        // note 都非空（点非清理行要靠它解释边界）
        for (z in Zone.values()) assertTrue("${z.key} 缺少说明", z.note.isNotBlank())
    }

    @Test
    fun normalizeFillsZeroSlicesInFixedOrder() {
        val out = StorageDomains.normalize(
            listOf(
                StorageDomains.Slice(Zone.TEMP, 10, 1),
                StorageDomains.Slice(Zone.COMIC_COPIES, 7, 2),
                StorageDomains.Slice(Zone.TEMP, 5, 3), // 同域重复 → 合并
                StorageDomains.Slice(Zone.COVERS, -3, -1), // 负数 → 钳 0
            )
        )
        assertEquals(StorageDomains.ORDER, out.map { it.zone })
        assertEquals(StorageDomains.ORDER.size, out.size)
        val by = out.associateBy { it.zone }
        assertEquals(7L, by.getValue(Zone.COMIC_COPIES).bytes)
        assertEquals(2, by.getValue(Zone.COMIC_COPIES).files)
        assertEquals(15L, by.getValue(Zone.TEMP).bytes)
        assertEquals(4, by.getValue(Zone.TEMP).files)
        assertEquals(0L, by.getValue(Zone.COVERS).bytes)
        assertEquals(0, by.getValue(Zone.COVERS).files)
        assertEquals(0L, by.getValue(Zone.NOVELS).bytes)
        // 空输入 → 全 0 固定序
        assertEquals(StorageDomains.ORDER.size, StorageDomains.normalize(emptyList()).size)
    }

    @Test
    fun subtitleShowsCountAndHumanSize() {
        assertEquals("3 项 · 1.0 KB", StorageDomains.subtitle(StorageDomains.Slice(Zone.COVERS, 1024, 3)))
        assertEquals("0 项 · 0 B", StorageDomains.subtitle(StorageDomains.Slice(Zone.TEMP, 0, 0)))
    }

    @Test
    fun humanFormatsIecUnits() {
        assertEquals("0 B", StorageDomains.human(0))
        assertEquals("0 B", StorageDomains.human(-99))
        assertEquals("1023 B", StorageDomains.human(1023))
        assertEquals("1.0 KB", StorageDomains.human(1024))
        assertEquals("1.5 KB", StorageDomains.human(1536))
        assertEquals("1.0 MB", StorageDomains.human(1024L * 1024))
        assertEquals("2.5 GB", StorageDomains.human((2.5 * 1024 * 1024 * 1024).toLong()))
        assertEquals("1.0 TB", StorageDomains.human(1024L * 1024 * 1024 * 1024))
        // 超过 TB 仍停在 TB
        assertTrue(StorageDomains.human(5L * 1024 * 1024 * 1024 * 1024).endsWith(" TB"))
    }

    @Test
    fun quotaNoteMentionsBoundary() {
        val n = StorageDomains.quotaNote()
        assertTrue(n.contains("漫画离线副本"))
        assertTrue(n.contains("不参与"))
    }
}
