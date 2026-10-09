package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 离线缓存超限清理的取舍。
 *
 * 这里最容易犯的错不是"算错体积"，而是**删错东西**：
 * 删的是应用私有目录里的离线副本，源不在线（网盘、SAF 授权被回收）就是永久丢失。
 * 所以规则是"最久没打开的优先 + 最近打开过的一律不动 + 正在读的更不动"。
 */
class CacheTrimTest {

    private val MB = 1024L * 1024
    private val now = 1_700_000_000_000L
    private val day = 24 * 60 * 60 * 1000L

    private fun item(key: String, mb: Long, openedDaysAgo: Long? = null, addedDaysAgo: Long = 30) = CacheTrim.Item(
        key = key,
        title = key,
        bytes = mb * MB,
        addedAt = now - addedDaysAgo * day,
        openedAt = openedDaysAgo?.let { now - it * day } ?: 0L,
    )

    @Test
    fun unlimitedNeverRemovesAnything() {
        val items = listOf(item("a", 500), item("b", 500))
        val p = CacheTrim.plan(items, limitBytes = 0, now = now)
        assertTrue(p.nothingToDo)
        assertEquals(1000 * MB, p.totalBytes)
    }

    @Test
    fun underLimitDoesNothing() {
        val items = listOf(item("a", 400), item("b", 400))
        assertTrue(CacheTrim.plan(items, 1000 * MB, now).nothingToDo)
        assertEquals(0, CacheTrim.plan(items, 1000 * MB, now).removeBytes)
    }

    @Test
    fun oldestOpenedIsRemovedFirst() {
        // 总量 1000MB，上限 600MB → 至少要腾 400MB；最久没打开的 b 先走
        val items = listOf(
            item("刚看过", 400, openedDaysAgo = 30),
            item("很久没看", 300, openedDaysAgo = 300),
            item("中等", 300, openedDaysAgo = 100),
        )
        val p = CacheTrim.plan(items, 600 * MB, now)
        assertEquals(listOf("很久没看", "中等"), p.remove.map { it.key })
        assertEquals(600 * MB, p.removeBytes)
        assertEquals(0, p.stillOverBytes)
    }

    @Test
    fun recentlyOpenedIsProtected() {
        // 唯一能腾空间的是刚看过的（在宽限期内）→ **宁可不动**，也不误删
        val items = listOf(item("昨天看的", 900, openedDaysAgo = 1), item("从没打开", 100, openedDaysAgo = null, addedDaysAgo = 300))
        val p = CacheTrim.plan(items, 200 * MB, now)
        assertEquals(listOf("从没打开"), p.remove.map { it.key })
        assertTrue("保护项挡住时应如实报告还差多少", p.stillOverBytes > 0)
    }

    @Test
    fun currentlyReadingIsNeverRemoved() {
        val items = listOf(item("正在读", 900, openedDaysAgo = 300), item("别的", 200, openedDaysAgo = 200))
        val p = CacheTrim.plan(items, 500 * MB, now, protect = setOf("正在读"))
        assertEquals(listOf("别的"), p.remove.map { it.key })
        assertTrue(p.stillOverBytes > 0)
    }

    @Test
    fun manualModeIgnoresGrace() {
        // 手动清理（graceMs = 0）：用户明确要求腾空间，就不设宽限
        val items = listOf(item("刚看过", 500, openedDaysAgo = 0), item("旧的", 500, openedDaysAgo = 300))
        val p = CacheTrim.plan(items, 500 * MB, now, graceMs = 0)
        assertEquals(listOf("旧的"), p.remove.map { it.key })
    }

    @Test
    fun neverOpenedFallsBackToAddedAt() {
        val items = listOf(
            item("新导入没看过", 300, openedDaysAgo = null, addedDaysAgo = 1),
            item("老导入没看过", 300, openedDaysAgo = null, addedDaysAgo = 200),
            item("看过", 400, openedDaysAgo = 50),
        )
        val p = CacheTrim.plan(items, 700 * MB, now, graceMs = 0)
        assertEquals(listOf("老导入没看过"), p.remove.map { it.key })
    }

    @Test
    fun removesJustEnoughToFit() {
        // 别过度删除：够用就停
        val items = listOf(
            item("最旧", 200, openedDaysAgo = 100),
            item("次旧", 200, openedDaysAgo = 90),
            item("较新", 200, openedDaysAgo = 80),
        )
        // 600MB → 上限 450MB，需要腾 150MB：删"最旧"（200MB）就够
        val p = CacheTrim.plan(items, 450 * MB, now)
        assertEquals(listOf("最旧"), p.remove.map { it.key })
        assertEquals(400 * MB, p.totalBytes - p.removeBytes)
        assertEquals(0, p.stillOverBytes)
    }

    @Test
    fun emptyInputIsSafe() {
        assertTrue(CacheTrim.plan(emptyList(), 100 * MB, now).nothingToDo)
        assertFalse(CacheTrim.plan(emptyList(), 0, now).stillOverBytes > 0)
    }
}
