package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R75 / E-01：书架「有更新」筛选的纯判定契约。
 *
 * 重点钉住三件容易写错的事：
 * 1. 有更新的唯一口径 —— `lastCount < 0`（只记基线的首登）绝不算有更新；
 * 2. 在线登记册 → 书架键的映射 —— 只认同 `(sourceId, 书名)`；老条目无 bookTitle 时回退「书名 · 章名」前缀；
 * 3. 「未读」与「有更新」取并集，本地书（非 online: 来源）一律不算有更新。
 */
class ShelfUpdatesTest {

    private fun item(
        title: String,
        last: Int,
        cached: Int,
        src: String = "s1",
        url: String = "https://src/book/$title",
        newAt: Long = 0L,
        checkAt: Long = 0L,
    ) = OnlineBooks.Item(
        key = "$src|$url", sourceId = src, bookUrl = url, title = title,
        lastCount = last, cachedCount = cached, lastNewAt = newAt, lastCheckAt = checkAt,
    )

    // ---------------- 唯一口径 ----------------

    @Test
    fun `fresh 只在真的多出章时大于 0 未检查过的基线不算`() {
        assertEquals(3, ShelfUpdates.fresh(item("A", 10, 7)))
        assertEquals(1, ShelfUpdates.fresh(item("A", 10, 9)))
        assertEquals("章数相等 = 已追平", 0, ShelfUpdates.fresh(item("A", 10, 10)))
        assertEquals("本地比登记册多（cached 只抬不降的残留）不算更新", 0, ShelfUpdates.fresh(item("A", 10, 12)))
        assertEquals("lastCount=-1 只记基线，绝不报更新", 0, ShelfUpdates.fresh(item("A", -1, 0)))
        assertEquals(0, ShelfUpdates.fresh(item("A", -1, 5)))
        assertFalse(ShelfUpdates.hasUpdate(item("A", -1, 0)))
        assertTrue(ShelfUpdates.hasUpdate(item("A", 10, 7)))
    }

    @Test
    fun `pick 只留更新的书 按新章数降序 再按最近发现更新 再按书名`() {
        val items = listOf(
            item("同数旧", 5, 4, newAt = 100),
            item("同数新", 12, 11, newAt = 300),
            item("多章", 10, 5, newAt = 50),
            item("已追平", 10, 10, newAt = 999),
            item("没查过", -1, 0, newAt = 999),
            item("同数旧B", 5, 4, newAt = 100),
        )
        assertEquals(
            listOf("多章", "同数新", "同数旧", "同数旧B"),
            ShelfUpdates.pick(items).map { it.title },
        )
        assertEquals(emptyList<String>(), ShelfUpdates.pick(emptyList()).map { it.title })
        assertEquals(emptyList<String>(), ShelfUpdates.pick(listOf(item("平", 3, 3))).map { it.title })
    }

    @Test
    fun `count totalFresh badge rowLabel`() {
        val items = listOf(item("A", 10, 7), item("B", 4, 4), item("C", 6, 1))
        assertEquals(2, ShelfUpdates.count(items))
        assertEquals("新章总数 = 3 + 5", 8, ShelfUpdates.totalFresh(items))
        assertEquals("🌐 2 本有新章", ShelfUpdates.badge(items))
        assertEquals("没有更新不出 chip 文案", "", ShelfUpdates.badge(listOf(item("B", 4, 4))))
        assertEquals("", ShelfUpdates.badge(emptyList()))
        assertEquals("C（新 5 章）", ShelfUpdates.rowLabel(items[2]))
    }

    // ---------------- 来源 / 书名解析 ----------------

    @Test
    fun `onlineSourceId 只认 online 前缀且要能切出源 id`() {
        assertEquals("s1", ShelfUpdates.onlineSourceId("online:s1:https://src/ch/1"))
        assertEquals("src_9-x", ShelfUpdates.onlineSourceId("online:src_9-x:https://a/b?c=1:2"))
        assertEquals("本地 / 扫描 / 导入条目不算在线", "", ShelfUpdates.onlineSourceId("content://com.android.externalstorage/primary/1.cbz"))
        assertEquals("", ShelfUpdates.onlineSourceId("online:"))
        assertEquals("空源 id 不算", "", ShelfUpdates.onlineSourceId("online::https://src/1"))
        assertEquals("没有第二个冒号切不出源 id", "", ShelfUpdates.onlineSourceId("online:s1"))
        assertEquals("", ShelfUpdates.onlineSourceId(""))
    }

    @Test
    fun `onlineBookTitle 优先条目自带 bookTitle 老条目回退标题前缀`() {
        assertEquals("葬送的芙莉莲", ShelfUpdates.onlineBookTitle("葬送的芙莉莲", "随便改过的标题"))
        assertEquals("取自 bookTitle（去首尾空白）", "芙莉莲", ShelfUpdates.onlineBookTitle("  芙莉莲 ", "x"))
        assertEquals("老条目走「书名 · 章名」前缀", "芙莉莲", ShelfUpdates.onlineBookTitle("", "芙莉莲 · 第 1 话"))
        assertEquals("书名本身含「 · 」时取第一个分隔符之前", "A", ShelfUpdates.onlineBookTitle("", "A · B · 第 2 话"))
        assertEquals("没有分隔符 / 没有书名 → 空", "", ShelfUpdates.onlineBookTitle("", "芙莉莲"))
        assertEquals("", ShelfUpdates.onlineBookTitle("", " · 只有章名"))
        assertEquals("", ShelfUpdates.onlineBookTitle("", ""))
        assertEquals("bookTitle 是纯空白等同缺失", "芙莉莲", ShelfUpdates.onlineBookTitle("   ", "芙莉莲 · 第 1 话"))
    }

    // ---------------- 登记册 → 书架键 ----------------

    private fun ref(origin: String, bookTitle: String, title: String, key: String) =
        ShelfUpdates.EntryRef(origin, bookTitle, title, key)

    @Test
    fun `updatedKeys 只命中 同源且同书名 的缓存章条目`() {
        val online = listOf(
            item("A", 10, 7, src = "s1"),
            item("已追平", 5, 5, src = "s1"),
        )
        val entries = listOf(
            ref("online:s1:https://c/1", "A", "A · 第 7 话", "kA7"),
            ref("online:s1:https://c/2", "A", "A · 第 8 话", "kA8"),
            ref("online:s1:https://c/3", "已追平", "已追平 · 第 5 话", "kP5"),
            ref("online:s2:https://c/4", "A", "A · 第 1 话", "kOtherSrc"),
            ref("content://local/1.cbz", "", "本地书", "kLocal"),
        )
        assertEquals(setOf("kA7", "kA8"), ShelfUpdates.updatedKeys(online, entries))
    }

    @Test
    fun `updatedKeys 老条目没有 bookTitle 时用标题前缀归属`() {
        val online = listOf(item("芙莉莲", 9, 8, src = "s1"))
        val entries = listOf(
            ref("online:s1:https://c/1", "", "芙莉莲 · 第 9 话", "kLegacy"),
            ref("online:s1:https://c/2", "", "别的书 · 第 1 话", "kWrong"),
            ref("online:s1:https://c/3", "", "认不出书名的章", "kNoName"),
        )
        assertEquals(setOf("kLegacy"), ShelfUpdates.updatedKeys(online, entries))
        // 新条目（有 bookTitle）不受标题里分隔符影响：精确比对书名
        val entries2 = listOf(
            ref("online:s1:https://c/4", "芙莉莲", "芙莉莲 · 番外 · 特别篇", "kExact"),
        )
        assertEquals(setOf("kExact"), ShelfUpdates.updatedKeys(online, entries2))
    }

    @Test
    fun `updatedKeys 空名单 空条目 空键 都不算`() {
        assertEquals(emptySet<String>(), ShelfUpdates.updatedKeys(emptyList(), listOf(ref("online:s1:https://c/1", "A", "A · 1", "k"))))
        assertEquals(emptySet<String>(), ShelfUpdates.updatedKeys(listOf(item("A", 9, 8)), emptyList()))
        assertEquals(emptySet<String>(), ShelfUpdates.updatedKeys(listOf(item("A", 9, 8)), listOf(ref("online:s1:https://c/1", "A", "A · 1", ""))))
        assertEquals(emptySet<String>(), ShelfUpdates.updatedKeys(listOf(item("A", 9, 9)), listOf(ref("online:s1:https://c/1", "A", "A · 1", "k"))))
    }

    // ---------------- 标签命中（未读 ∪ 有更新） ----------------

    @Test
    fun `tabHit 全部恒真 最近看打开过 私密看私密 有更新只看有更新`() {
        assertTrue(ShelfUpdates.tabHit(ShelfUpdates.TAB_ALL, opened = false, unread = false, isPrivate = false, updated = false))
        assertTrue(ShelfUpdates.tabHit(ShelfUpdates.TAB_RECENT, opened = true, unread = false, isPrivate = false, updated = false))
        assertFalse(ShelfUpdates.tabHit(ShelfUpdates.TAB_RECENT, opened = false, unread = true, isPrivate = false, updated = true))
        assertTrue(ShelfUpdates.tabHit(ShelfUpdates.TAB_PRIVATE, opened = false, unread = false, isPrivate = true, updated = false))
        assertFalse(ShelfUpdates.tabHit(ShelfUpdates.TAB_PRIVATE, opened = true, unread = false, isPrivate = false, updated = true))
        assertTrue(ShelfUpdates.tabHit(ShelfUpdates.TAB_UPDATED, opened = false, unread = true, isPrivate = false, updated = true))
        assertTrue("读过旧章的新章书也算有更新", ShelfUpdates.tabHit(ShelfUpdates.TAB_UPDATED, opened = true, unread = false, isPrivate = false, updated = true))
        assertFalse(ShelfUpdates.tabHit(ShelfUpdates.TAB_UPDATED, opened = true, unread = false, isPrivate = false, updated = false))
        assertFalse("没更新也没读过的不上有更新标签", ShelfUpdates.tabHit(ShelfUpdates.TAB_UPDATED, opened = false, unread = true, isPrivate = false, updated = false))
    }

    @Test
    fun `tabHit 未读与有更新取并集`() {
        // 未读标签：读过但… 不，这里「读过 + 有更新」也算（并集），「没读过 + 没更新」也算
        assertTrue("没读过 → 未读标签命中", ShelfUpdates.tabHit(ShelfUpdates.TAB_UNREAD, opened = false, unread = true, isPrivate = false, updated = false))
        assertTrue("读过但有更新 → 并集命中", ShelfUpdates.tabHit(ShelfUpdates.TAB_UNREAD, opened = true, unread = false, isPrivate = false, updated = true))
        assertTrue("没读过且有更新 → 命中", ShelfUpdates.tabHit(ShelfUpdates.TAB_UNREAD, opened = false, unread = true, isPrivate = false, updated = true))
        assertFalse("读过且没更新 → 不命中", ShelfUpdates.tabHit(ShelfUpdates.TAB_UNREAD, opened = true, unread = false, isPrivate = false, updated = false))
    }

    @Test
    fun `未知标签编号按全部处理 标签文案与空态标题齐全`() {
        assertTrue(ShelfUpdates.tabHit(99, opened = false, unread = false, isPrivate = false, updated = false))
        assertTrue(ShelfUpdates.tabHit(-1, opened = false, unread = false, isPrivate = false, updated = false))
        assertEquals("全部", ShelfUpdates.tabLabel(ShelfUpdates.TAB_ALL))
        assertEquals("最近", ShelfUpdates.tabLabel(ShelfUpdates.TAB_RECENT))
        assertEquals("未读", ShelfUpdates.tabLabel(ShelfUpdates.TAB_UNREAD))
        assertEquals("私密", ShelfUpdates.tabLabel(ShelfUpdates.TAB_PRIVATE))
        assertEquals("有更新", ShelfUpdates.tabLabel(ShelfUpdates.TAB_UPDATED))
        assertEquals("全部", ShelfUpdates.tabLabel(77))
        assertEquals("还没有最近看过的", ShelfUpdates.emptyTitle(ShelfUpdates.TAB_RECENT))
        assertEquals("全都看过了 🎉", ShelfUpdates.emptyTitle(ShelfUpdates.TAB_UNREAD))
        assertEquals("书架上没有待续的新章", ShelfUpdates.emptyTitle(ShelfUpdates.TAB_UPDATED))
        assertEquals("这里没有漫画", ShelfUpdates.emptyTitle(ShelfUpdates.TAB_ALL))
        assertEquals(ShelfUpdates.TAB_UPDATED, ShelfUpdates.TAB_MAX)
    }

    // ---------------- 最小刷新策略 ----------------

    @Test
    fun `shouldKickRefresh 关着或不设间隔不触发 没查过或到期才触发`() {
        val hour = 3600_000L
        val now = 10_000 * hour
        assertFalse("开关关着不触发", ShelfUpdates.shouldKickRefresh(0, now, 24, enabled = false))
        assertFalse("间隔非法不触发", ShelfUpdates.shouldKickRefresh(0, now, 0, enabled = true))
        assertFalse(ShelfUpdates.shouldKickRefresh(0, now, -6, enabled = true))
        assertTrue("从没检查过 → 立刻触发", ShelfUpdates.shouldKickRefresh(0, now, 24, enabled = true))
        assertTrue(ShelfUpdates.shouldKickRefresh(-5, now, 24, enabled = true))
        assertFalse("刚查过 1 小时（间隔 24h）不触发", ShelfUpdates.shouldKickRefresh(now - hour, now, 24, enabled = true))
        assertFalse(ShelfUpdates.shouldKickRefresh(now - 23 * hour, now, 24, enabled = true))
        assertTrue("正好满 24h 触发", ShelfUpdates.shouldKickRefresh(now - 24 * hour, now, 24, enabled = true))
        assertTrue(ShelfUpdates.shouldKickRefresh(now - 30 * hour, now, 24, enabled = true))
        assertTrue("间隔 6h：过了 7h 触发", ShelfUpdates.shouldKickRefresh(now - 7 * hour, now, 6, enabled = true))
    }

    @Test
    fun `latestCheckAt 取最近一次检查时间 空名单为 0`() {
        assertEquals(0L, ShelfUpdates.latestCheckAt(emptyList()))
        assertEquals(500L, ShelfUpdates.latestCheckAt(listOf(item("A", 1, 1, checkAt = 300), item("B", 1, 1, checkAt = 500), item("C", 1, 1, checkAt = 100))))
    }
}
