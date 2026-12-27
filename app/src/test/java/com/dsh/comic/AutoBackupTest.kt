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

    /** R26：非规范/越界日期文件名一律不认，避免宽松解析误删用户文件或误认自家备份。 */
    @Test
    fun tsOfName_rejectsNonCanonicalOrOutOfRange() {
        assertNull(AutoBackup.tsOfName("miaoyue-auto-20261399-000000.json"))
        assertNull(AutoBackup.tsOfName("miaoyue-auto-20260101-250000.json"))
        assertNull(AutoBackup.tsOfName("miaoyue-auto-2026-01-01-00-00-00.json"))
        assertNull(AutoBackup.tsOfName("miaoyue-auto-20260101-000000x.json"))
        val ts = 1_700_000_000_000L
        assertEquals(ts, AutoBackup.tsOfName(AutoBackup.fileName(ts)))
    }

    /** R26：keep=0 清理全部自动备份时，也不能把目录里的非自动备份文件带进去。 */
    @Test
    fun selectPrune_keepZero_neverTouchesForeignFiles() {
        val auto = listOf(AutoBackup.fileName(1000L), AutoBackup.fileName(2000L))
        val files = auto.map { it to 0L } + ("notes.txt" to 0L) + ("miaoyue-backup-20260101.json" to 0L)
        assertEquals(auto.sorted(), AutoBackup.selectPrune(files, keep = 0).sorted())
    }

    /** R26：共享 SimpleDateFormat 改为每次新建后，多线程同时格式/解析不再互相污染。 */
    @Test
    fun fileNameAndTsOfName_threadSafe() {
        val base = 1_700_000_000_000L
        val errors = java.util.concurrent.atomic.AtomicInteger(0)
        val threads = (0 until 6).map { t ->
            Thread {
                try {
                    repeat(150) { i ->
                        val ts = base + (t * 1000L + i) * 1000L
                        val name = AutoBackup.fileName(ts)
                        if (AutoBackup.tsOfName(name) != ts) errors.incrementAndGet()
                    }
                } catch (_: Throwable) {
                    errors.incrementAndGet()
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals("并发格式化/解析不得出错", 0, errors.get())
    }
}
