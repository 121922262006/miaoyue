package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * [Backup.restoreIndexEntries] 的纯 JVM 测试：备份索引条目按本机文件是否存在分拣，
 * 找不到文件的计入 missing，不再静默跳过。
 */
class BackupRestoreIndexTest {

    private fun entry(id: String) = ComicCache.Entry(
        id = id,
        title = "书 $id",
        kind = "ZIP",
        pageCount = 10,
        bytes = 0L,
        isDir = false,
        addedAt = 0L,
        originUri = "",
    )

    @Test
    fun mixedExistingAndMissing_countsMissing() {
        val existing = File.createTempFile("miaoyue-exists", ".cbz").apply { deleteOnExit() }
        val missing = File(System.getProperty("java.io.tmpdir"), "miaoyue-absent-${System.nanoTime()}.cbz")
        val records = listOf(
            Backup.IndexRecord(entry("e1"), existing),
            Backup.IndexRecord(entry("e2"), missing),
        )

        val restored = Backup.restoreIndexEntries(records)

        assertEquals("文件还在的条目被恢复", 1, restored.restored.size)
        assertEquals("找不到文件的条目计入 missing", 1, restored.missing)
        assertEquals("e1", restored.restored.single().id)
    }

    @Test
    fun allExisting_haveZeroMissing() {
        val a = File.createTempFile("miaoyue-a", ".cbz").apply { deleteOnExit() }
        val b = File.createTempFile("miaoyue-b", ".cbz").apply { deleteOnExit() }
        val restored = Backup.restoreIndexEntries(
            listOf(Backup.IndexRecord(entry("e1"), a), Backup.IndexRecord(entry("e2"), b)),
        )

        assertEquals(2, restored.restored.size)
        assertEquals(0, restored.missing)
    }

    @Test
    fun allMissing_restoredIsEmpty() {
        val m1 = File(System.getProperty("java.io.tmpdir"), "miaoyue-absent-1-${System.nanoTime()}.cbz")
        val m2 = File(System.getProperty("java.io.tmpdir"), "miaoyue-absent-2-${System.nanoTime()}.cbz")
        val restored = Backup.restoreIndexEntries(
            listOf(Backup.IndexRecord(entry("e1"), m1), Backup.IndexRecord(entry("e2"), m2)),
        )

        assertEquals(0, restored.restored.size)
        assertEquals(2, restored.missing)
    }

    @Test
    fun emptyRecordsAreZero() {
        val restored = Backup.restoreIndexEntries(emptyList())
        assertEquals(0, restored.restored.size)
        assertEquals(0, restored.missing)
    }
}
