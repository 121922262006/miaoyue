package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自动备份纯逻辑单测（P0-8）。
 *
 * 覆盖：文件名往返、保留策略（只删自己的/最新的几份）、"上次备份"文案边界。
 */
class AutoBackupTest {

    @Test
    fun fileName_roundTrips() {
        // 2026-10-16 23:59:59（本地时区，与 SimpleDateFormat 一致）
        val ts = java.util.Calendar.getInstance().apply {
            clear()
            set(2026, 9, 16, 23, 59, 59)
        }.timeInMillis
        val name = AutoBackup.fileName(ts)
        assertTrue(name, name.startsWith("miaoyue-auto-"))
        assertTrue(name, name.endsWith(".json"))
        assertEquals(ts, AutoBackup.tsOfName(name))
    }

    @Test
    fun tsOfName_rejectsForeignFiles() {
        // 手动导出的备份、别人的文件、空名字 —— 一律 null（保留策略绝不碰它们）
        assertNull(AutoBackup.tsOfName("miaoyue-backup-20261016.json"))
        assertNull(AutoBackup.tsOfName("some-other-file.json"))
        assertNull(AutoBackup.tsOfName("miaoyue-auto-notatime.json"))
        assertNull(AutoBackup.tsOfName(""))
    }

    @Test
    fun selectPrune_keepsNewestN() {
        fun at(h: Int) = java.util.Calendar.getInstance().apply {
            clear()
            set(2026, 9, 16, h, 0, 0)
        }.timeInMillis
        val files = (0 until 10).map { AutoBackup.fileName(at(it)) to at(it) }
        val prune = AutoBackup.selectPrune(files, keep = 7)
        assertEquals("该删 3 个最旧的", 3, prune.size)
        // 返回按"新的在前"排（sortedByDescending），最旧的三份
        assertEquals(
            listOf(AutoBackup.fileName(at(2)), AutoBackup.fileName(at(1)), AutoBackup.fileName(at(0))),
            prune
        )
        // 留下的正是最新的 7 份
        val kept = files.map { it.first } - prune.toSet()
        assertEquals(7, kept.size)
        assertFalse(kept.contains(AutoBackup.fileName(at(0))))
        assertTrue(kept.contains(AutoBackup.fileName(at(9))))
    }

    @Test
    fun selectPrune_keepsForeignFiles() {
        val mine = AutoBackup.fileName(1_000_000L)
        val files = listOf(
            mine to 1_000_000L,
            "miaoyue-backup-20261016.json" to 2_000_000L,   // 手动导出：更新也不删
            "user-notes.txt" to 3_000_000L,
        )
        assertEquals(emptyList<String>(), AutoBackup.selectPrune(files, keep = 7))
    }

    @Test
    fun selectPrune_underKeep_deletesNothing() {
        val files = (0 until 3).map { AutoBackup.fileName(it * 1000L) to it * 1000L }
        assertEquals(emptyList<String>(), AutoBackup.selectPrune(files, keep = 7))
    }

    @Test
    fun selectPrune_keepZero_deletesAll() {
        // keep=0 表示"一份不留"（管理入口备用）
        val files = (0 until 3).map { AutoBackup.fileName(it * 1000L) to it * 1000L }
        assertEquals(3, AutoBackup.selectPrune(files, keep = 0).size)
    }

    @Test
    fun describeLast_boundaries() {
        val now = 1_000_000_000_000L
        val min = 60_000L
        val hour = 3_600_000L
        val day = 86_400_000L
        assertEquals("从未备份", AutoBackup.describeLast(0L, now))
        assertEquals("刚刚", AutoBackup.describeLast(now - 30_000L, now))
        assertEquals("1 分钟前", AutoBackup.describeLast(now - min, now))
        assertEquals("59 分钟前", AutoBackup.describeLast(now - 59 * min, now))
        assertEquals("1 小时前", AutoBackup.describeLast(now - hour, now))
        assertEquals("23 小时前", AutoBackup.describeLast(now - 23 * hour, now))
        assertEquals("1 天前", AutoBackup.describeLast(now - day, now))
        // 时钟回拨（备份时间戳在未来）不许出现负数
        assertEquals("刚刚", AutoBackup.describeLast(now + 5 * min, now))
    }
}
