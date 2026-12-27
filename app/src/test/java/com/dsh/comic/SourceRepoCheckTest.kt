package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 源订阅启动检查的纯逻辑。
 *
 * 重点只有两条容易写错的判断：
 * ① 「现在该不该跑」——别每次冷启动都去骚扰仓库（一天最多一次），但空订阅/首次要跳过；
 * ② 「什么算有更新」——远端版本更高才算；解析不到版本（0）不能算更新（否则会误报）。
 */
class SourceRepoCheckTest {

    @Test
    fun emptySubsNeverRuns() {
        assertFalse(SourceRepoCheck.shouldRun(emptyMap(), lastCheckAt = 0, now = 10_000))
        assertFalse(SourceRepoCheck.shouldRun(emptyMap(), lastCheckAt = 0, now = 10_000, force = true))
    }

    @Test
    fun firstEverCheckRuns() {
        assertTrue(SourceRepoCheck.shouldRun(mapOf("a" to 1L), lastCheckAt = 0, now = 10_000))
    }

    @Test
    fun withinOneDayIsSkipped() {
        val day = SourceRepoCheck.MIN_INTERVAL_MS
        val now = 100_000_000L
        // 刚检查过 1 小时 → 跳过
        assertFalse(SourceRepoCheck.shouldRun(mapOf("a" to 1L), now - 3_600_000, now))
        // 差一点点到 24 小时 → 仍跳过
        assertFalse(SourceRepoCheck.shouldRun(mapOf("a" to 1L), now - (day - 1), now))
        // 满 24 小时 → 跑
        assertTrue(SourceRepoCheck.shouldRun(mapOf("a" to 1L), now - day, now))
    }

    @Test
    fun forceOverridesInterval() {
        val now = 100_000_000L
        assertTrue(SourceRepoCheck.shouldRun(mapOf("a" to 1L), now, now, force = true))
    }

    @Test
    fun remoteHigherIsAnUpdate() {
        assertTrue(SourceRepoCheck.Verdict("r", local = 3, remote = 5, auto = true).hasUpdate)
    }

    @Test
    fun sameOrLowerIsNotAnUpdate() {
        assertFalse(SourceRepoCheck.Verdict("r", local = 5, remote = 5, auto = true).hasUpdate)
        assertFalse(SourceRepoCheck.Verdict("r", local = 5, remote = 4, auto = true).hasUpdate)
    }

    @Test
    fun zeroRemoteIsNotAnUpdate() {
        // 仓库解析不到版本（remote = 0）时不能报"有更新"
        assertFalse(SourceRepoCheck.Verdict("r", local = 0, remote = 0, auto = true).hasUpdate)
        assertFalse(SourceRepoCheck.Verdict("r", local = 5, remote = 0, auto = true).hasUpdate)
    }

    @Test
    fun pendingKeepsOnlyUpdates() {
        val vs = listOf(
            SourceRepoCheck.Verdict("old", 1, 2, true),
            SourceRepoCheck.Verdict("same", 2, 2, true),
            SourceRepoCheck.Verdict("newer", 3, 4, true),
        )
        assertEquals(listOf("old", "newer"), SourceRepoCheck.pending(vs).map { it.repo })
    }

    @Test
    fun ruleAutoIsCarriedThrough() {
        // ruleAuto = false 的仓库也应被发现（是否自动应用是另一回事；这里只做发现）
        val v = SourceRepoCheck.Verdict("r", 1, 2, auto = false)
        assertTrue(v.hasUpdate)
        assertFalse(v.auto)
    }

    /** R31：时钟回拨后旧实现差值恒负、检查会被卡到时钟追上；应视为旧记录失效允许检查。 */
    @Test
    fun clockRollbackDoesNotBlockChecks() {
        val subs = mapOf("repo" to 1L)
        assertTrue(SourceRepoCheck.shouldRun(subs, lastCheckAt = 10_000L, now = 5_000L))
    }
}
