package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 追更每轮要跑哪些条目 + 通知可用性判断。
 *
 * 两个都是"静默坏掉"的场景：
 * ① 单轮跑全部条目 → 名单一大就被 WorkManager 的 10 分钟上限掐断，后面的书永远不检查；
 * ② Android 13+ 没申请通知权限 → 新章通知被静默丢弃，"追更"看起来完全没作用。
 */
class FollowPlanTest {

    private fun item(key: String, lastCheckAt: Long, lastCount: Int = -1) = Follow.Item(
        key = key,
        sourceId = "src",
        bookUrl = "http://x/$key",
        title = key,
        coverUrl = "",
        lastCount = lastCount,
        lastCheckAt = lastCheckAt,
    )

    @Test
    fun stalestItemsGoFirst() {
        val items = listOf(item("新", 9000), item("最旧", 1000), item("中间", 5000))
        val batch = FollowPlan.select(items, now = 10_000)
        assertEquals(listOf("最旧", "中间", "新"), batch.map { it.title })
    }

    @Test
    fun neverCheckedItemsAreTreatedAsStalest() {
        // lastCheckAt = 0（还没检查过）应当排在最前，先把基线建立起来
        val items = listOf(item("检查过", 9000), item("没检查过", 0))
        assertEquals(listOf("没检查过", "检查过"), FollowPlan.select(items, 10_000).map { it.title })
    }

    @Test
    fun batchIsCappedSoTheWorkerCannotRunForever() {
        // 100 部追更 → 一轮只跑 25 部（下一轮接着跑最旧的，不会饿死任何一部）
        val items = (1..100).map { item("书$it", it.toLong()) }
        val batch = FollowPlan.select(items, now = 10_000)
        assertEquals(FollowPlan.MAX_PER_RUN, batch.size)
        assertEquals("书1", batch.first().title)

        // 第二轮：把第一轮跑过的（lastCheckAt 更新成 now）排除后，接下来的 25 部最旧者上
        val after = items.map { if (it.title in batch.map { b -> b.title }) it.copy(lastCheckAt = 10_000) else it }
        val second = FollowPlan.select(after, now = 10_000)
        assertEquals(25, second.size)
        assertEquals("书26", second.first().title)
    }

    @Test
    fun intervalSkipsJustCheckedItems() {
        val items = listOf(item("刚查过", 9_900), item("很久没查", 1_000))
        val batch = FollowPlan.select(items, now = 10_000, minIntervalMs = 5_000)
        assertEquals(listOf("很久没查"), batch.map { it.title })
    }

    /** R34：lastCheckAt 在未来（时钟回拨）时不能被间隔判断永久跳过，应视为到期可检查。 */
    @Test
    fun futureLastCheckAtIsNotStarved() {
        val items = listOf(item("未来时间", 99_999), item("很久没查", 1_000))
        val batch = FollowPlan.select(items, now = 10_000, minIntervalMs = 5_000)
        assertEquals(listOf("很久没查", "未来时间"), batch.map { it.title })
    }

    @Test
    fun zeroCapYieldsNothing() {
        assertTrue(FollowPlan.select(listOf(item("a", 0)), 10_000, maxPerRun = 0).isEmpty())
    }

    @Test
    fun emptyListIsFine() {
        assertTrue(FollowPlan.select(emptyList(), 10_000).isEmpty())
    }

    // ---------- 通知可用性 ----------

    @Test
    fun notificationsEnabledNeedsNothing() {
        assertEquals(NotifyGate.Action.NONE, NotifyGate.plan(33, enabled = true))
        assertEquals(NotifyGate.Action.NONE, NotifyGate.plan(31, enabled = true))
    }

    @Test
    fun android13WithoutPermissionAsks() {
        assertEquals(NotifyGate.Action.REQUEST, NotifyGate.plan(33, enabled = false, mayAsk = true))
        assertEquals(NotifyGate.Action.REQUEST, NotifyGate.plan(34, enabled = false, mayAsk = true))
    }

    @Test
    fun android13AfterPermanentDenialGoesToSettings() {
        // 用户点了两次"不允许"后系统不再弹窗 → 只能引导去设置
        assertEquals(NotifyGate.Action.OPEN_SETTINGS, NotifyGate.plan(33, enabled = false, mayAsk = false))
    }

    @Test
    fun preAndroid13WithoutNotificationsAlsoGoesToSettings() {
        // 12 及以下没有运行时权限，关掉通知只能在系统设置里改
        assertEquals(NotifyGate.Action.OPEN_SETTINGS, NotifyGate.plan(31, enabled = false))
    }

    @Test
    fun hintsExplainTheSituation() {
        assertTrue(NotifyGate.hint(NotifyGate.Action.REQUEST).contains("通知权限"))
        assertTrue(NotifyGate.hint(NotifyGate.Action.OPEN_SETTINGS).contains("系统"))
        assertEquals("", NotifyGate.hint(NotifyGate.Action.NONE))
    }
}
