package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 在线书更新检查的纯逻辑。
 *
 * 这里不碰 Context（[OnlineBooks] 的 list/save 需要文件系统），只测两件容易写错的判断：
 * ① 一轮跑哪些书（防单轮超时 + 防饿死，同 [FollowPlan] 的思路）；
 * ② 「比上次多几章」——把"第一次检查"和"有更新"分清楚，别刚登记就报"更新了全部章"。
 */
class OnlineBooksTest {

    private fun item(key: String, lastCheckAt: Long, lastCount: Int = -1) = OnlineBooks.Item(
        key = key,
        sourceId = "src",
        bookUrl = "http://x/$key",
        title = key,
        lastCount = lastCount,
        lastCheckAt = lastCheckAt,
    )

    // ---------- 单轮选谁 ----------

    @Test
    fun stalestGoFirst() {
        val items = listOf(item("新", 9000), item("最旧", 1000), item("中间", 5000))
        assertEquals(listOf("最旧", "中间", "新"), OnlineBooks.select(items, 10_000).map { it.title })
    }

    @Test
    fun neverCheckedCountsAsStalest() {
        val items = listOf(item("检查过", 9000), item("没检查过", 0))
        assertEquals(listOf("没检查过", "检查过"), OnlineBooks.select(items, 10_000).map { it.title })
    }

    @Test
    fun batchIsCapped() {
        val items = (1..100).map { item("书$it", it.toLong()) }
        val batch = OnlineBooks.select(items, 10_000)
        assertEquals(OnlineBooks.MAX_PER_RUN, batch.size)
        assertEquals("书1", batch.first().title)

        val after = items.map { if (it.title in batch.map { b -> b.title }) it.copy(lastCheckAt = 10_000) else it }
        val second = OnlineBooks.select(after, 10_000)
        assertEquals(25, second.size)
        assertEquals("书26", second.first().title)
    }

    @Test
    fun intervalSkipsJustChecked() {
        val items = listOf(item("刚查过", 9_900), item("很久没查", 1_000))
        assertEquals(listOf("很久没查"), OnlineBooks.select(items, 10_000, minIntervalMs = 5_000).map { it.title })
    }

    @Test
    fun zeroCapYieldsNothing() {
        assertTrue(OnlineBooks.select(listOf(item("a", 0)), 10_000, maxPerRun = 0).isEmpty())
    }

    @Test
    fun emptyIsFine() {
        assertTrue(OnlineBooks.select(emptyList(), 10_000).isEmpty())
    }

    @Test
    fun futureTimestampIsSkipped() {
        val now = 10_000L
        val items = listOf(item("未来", now + 1_000), item("旧", now - 5_000))
        // 距现在为负，不满足距今 >= minIntervalMs，跳过
        assertEquals(listOf("旧"), OnlineBooks.select(items, now, minIntervalMs = 5_000).map { it.title })
    }

    @Test
    fun uncheckedZeroTimestampIsPickedFirst() {
        val now = 10_000L
        val items = listOf(item("检查过", now - 5_000), item("没检查过", 0))
        // lastCheckAt=0 视为最久没检查，排在最前；距今 now >= minIntervalMs，入选
        assertEquals(listOf("没检查过", "检查过"), OnlineBooks.select(items, now, minIntervalMs = 5_000).map { it.title })
    }

    @Test
    fun intervalBoundaryIsInclusive() {
        val now = 10_000L
        // 距今恰好等于 minIntervalMs：>= 边界，入选；未到期的跳过
        val items = listOf(item("到期", now - 5_000), item("未到期", now - 1_000))
        assertEquals(listOf("到期"), OnlineBooks.select(items, now, minIntervalMs = 5_000).map { it.title })
    }

    @Test
    fun nonPositiveIntervalSelectsAll() {
        val now = 10_000L
        val items = listOf(item("新", now - 1_000), item("旧", now - 9_000), item("未来", now + 500))
        assertEquals(listOf("旧", "新", "未来"), OnlineBooks.select(items, now, minIntervalMs = 0).map { it.title })
        assertEquals(listOf("旧", "新", "未来"), OnlineBooks.select(items, now, minIntervalMs = -1).map { it.title })
    }

    // ---------- 新章判定 ----------

    @Test
    fun firstCheckIsBaselineNotAnUpdate() {
        // lastCount = -1（没检查过）：哪怕源说有 100 章，也不算"更新了 100 章"
        assertEquals(0, item("x", 0, lastCount = -1).freshCount(100))
    }

    @Test
    fun moreChaptersIsAnUpdate() {
        assertEquals(3, item("x", 0, lastCount = 10).freshCount(13))
    }

    @Test
    fun sameOrFewerIsNotAnUpdate() {
        assertEquals(0, item("x", 0, lastCount = 10).freshCount(10))
        // 源偶尔会"变少"（下架章节/改规则），不该报负数更新
        assertEquals(0, item("x", 0, lastCount = 10).freshCount(8))
    }

    @Test
    fun freshCount_negativeOrZeroNewCountYieldsZero() {
        // 源回传负数章节数 / 0：不报负更新，也不误报新章
        assertEquals(0, item("x", 0, lastCount = 10).freshCount(-5))
        assertEquals(0, item("x", 0, lastCount = 0).freshCount(0))
        // 基线为 0 时，出现 1 章仍算新章
        assertEquals(1, item("x", 0, lastCount = 0).freshCount(1))
    }

    @Test
    fun keyIsStableAcrossSourceAndUrl() {
        assertEquals("s1|http://a/b", OnlineBooks.Item.keyOf("s1", "http://a/b"))
    }

    // ---------- 智能调度 selectSmart（P1-4） ----------

    private val d = 24L * 60 * 60 * 1000
    private val hh = 60L * 60 * 1000

    @Test
    fun smartSkipsBooksNotYetDue() {
        val weekly = listOf(0L, 7 * d, 14 * d)   // 周更 → 预测 21d
        val biweekly = listOf(0L, 14 * d, 28 * d) // 双周更 → 预测 42d
        val due = item("到期", lastCheckAt = 20 * d, lastCount = 10).copy(updateLog = weekly)
        val notYet = item("没到", lastCheckAt = 15 * d, lastCount = 10).copy(updateLog = biweekly)
        val noHistory = item("没历史", lastCheckAt = 15 * d, lastCount = 10)
        val picked = OnlineBooks.selectSmart(listOf(due, notYet, noHistory), 21 * d, 12 * hh)
        // 到期 + 没历史都查；双周更的书预测在 42d、现在才 21d → 这轮不发请求
        assertEquals(listOf("没历史", "到期"), picked.map { it.title })
    }

    @Test
    fun smartStillRespectsFloorAndCap() {
        val log = listOf(0L, d, 2 * d) // 日更 → 预测 3d
        // 预测到点了，但 1 小时前刚查过 → 地板（12h）拦住
        val justChecked = item("刚查过", lastCheckAt = 3 * d - hh, lastCount = 5).copy(updateLog = log)
        assertTrue(OnlineBooks.selectSmart(listOf(justChecked), 3 * d, 12 * hh).isEmpty())

        // 单轮上限仍然生效
        val many = (1..30).map { item("书$it", 0L).copy(updateLog = log) }
        assertEquals(OnlineBooks.MAX_PER_RUN, OnlineBooks.selectSmart(many, 10 * d, 12 * hh).size)
    }

    @Test
    fun smartFallsBackWithoutHistory() {
        // 从没检查过（lastCheckAt=0）且没有历史：必查（记基线）
        val fresh = item("新书", 0L)
        assertEquals(listOf("新书"), OnlineBooks.selectSmart(listOf(fresh), 10 * d, 12 * hh).map { it.title })
    }

    // ---------- 解析容错（parseList / parseItem） ----------

    @Test
    fun parseList_badJsonReturnsEmpty() {
        assertTrue(OnlineBooks.parseList("").isEmpty())
        assertTrue(OnlineBooks.parseList("this is not json").isEmpty())
        // 根是数组而非对象：类型不符，返空
        assertTrue(OnlineBooks.parseList("[1,2,3]").isEmpty())
    }

    @Test
    fun parseList_missingOrEmptyItemsReturnsEmpty() {
        assertTrue(OnlineBooks.parseList("{}").isEmpty())
        assertTrue(OnlineBooks.parseList("""{"items":[]}""").isEmpty())
    }

    @Test
    fun parseItem_blankSidUrlSkipped() {
        assertNull(OnlineBooks.parseItem(mapOf("sourceId" to "s", "bookUrl" to "")))
        assertNull(OnlineBooks.parseItem(mapOf("sourceId" to "", "bookUrl" to "http://x")))
        assertNull(OnlineBooks.parseItem(mapOf("bookUrl" to "http://x")))
        assertNull(OnlineBooks.parseItem(mapOf("sourceId" to "s")))
    }

    @Test
    fun parseItem_typeMismatchFallsBackToDefaults() {
        val m = mapOf<String, Any?>(
            "sourceId" to "s1",
            "bookUrl" to "http://a/b",
            "lastCount" to "12",   // 计数写成字符串，按数值错配兜底
            "cachedCount" to "3",
            "lastCheckAt" to "99",
            "lastNewAt" to "77",
            "totalNew" to "5",
        )
        val parsed = OnlineBooks.parseItem(m)!!
        assertEquals("s1|http://a/b", parsed.key)
        assertEquals("", parsed.title)
        assertEquals("", parsed.coverUrl)
        assertEquals(-1, parsed.lastCount)
        assertEquals(0, parsed.cachedCount)
        assertEquals(0L, parsed.lastCheckAt)
        assertEquals(0L, parsed.lastNewAt)
        assertEquals(0, parsed.totalNew)
    }

    @Test
    fun parseList_nonObjectEntriesSkipped() {
        val json = """{"items":[null, "text", 1, {"sourceId":"s","bookUrl":""}]}"""
        assertTrue(OnlineBooks.parseList(json).isEmpty())
    }

    @Test
    fun parseList_normalItemRoundTripPreservesFields() {
        val json = """
            {"items":[{
              "key": "k1", "sourceId": "src", "bookUrl": "http://x/1",
              "title": "标题", "coverUrl": "http://x/1.jpg",
              "lastCount": 10, "cachedCount": 3,
              "lastCheckAt": 1700000000000, "lastNewAt": 1699000000000,
              "totalNew": 2, "updateLog": [300, 100, 200, "bad"]
            }]}
        """.trimIndent()
        val items = OnlineBooks.parseList(json)
        assertEquals(1, items.size)
        val it = items.first()
        assertEquals("k1", it.key)
        assertEquals("src", it.sourceId)
        assertEquals("http://x/1", it.bookUrl)
        assertEquals("标题", it.title)
        assertEquals("http://x/1.jpg", it.coverUrl)
        assertEquals(10, it.lastCount)
        assertEquals(3, it.cachedCount)
        assertEquals(1700000000000L, it.lastCheckAt)
        assertEquals(1699000000000L, it.lastNewAt)
        assertEquals(2, it.totalNew)
        // 乱序时间戳排序；非数字元素丢弃
        assertEquals(listOf(100L, 200L, 300L), it.updateLog)
    }

    @Test
    fun parseItem_missingKeyDerivesFromSidAndUrl() {
        val it = OnlineBooks.parseItem(mapOf("sourceId" to "s", "bookUrl" to "http://a"))!!
        assertEquals("s|http://a", it.key)
    }

    // ---------- 字段合并（标题/封面兜底） ----------

    @Test
    fun mergeField_nonBlankReplacesOld() {
        assertEquals("新标题", OnlineBooks.mergeField("旧标题", "新标题"))
    }

    @Test
    fun mergeField_blankOrEmptyKeepsOld() {
        assertEquals("旧标题", OnlineBooks.mergeField("旧标题", "   "))
        assertEquals("旧标题", OnlineBooks.mergeField("旧标题", ""))
    }
}
