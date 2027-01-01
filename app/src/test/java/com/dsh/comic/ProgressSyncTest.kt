package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 跨设备进度同步的纯逻辑（P2-⑯）。
 *
 * 合并策略是这类功能唯一容易出错的地方：用「最后阅读时间」而不是「页码大小」
 * （否则在一台手机上往回翻两页，反而会被另一台手机的旧进度盖掉）。
 */
class ProgressSyncTest {

    private fun p(key: String, page: Int, at: Long, total: Int = 0, title: String = "") =
        ProgressSync.BookProgress(key, title, page, total, at)

    // ---------------- 快照编解码 ----------------

    @Test
    fun snapshotRoundTrip() {
        val s = ProgressSync.Snapshot(
            deviceId = "dev-1", deviceName = "华为",
            books = listOf(p("a", 12, 1000L, 167, "漫画A"), p("b", 0, 900L))
        )
        val back = ProgressSync.decode(ProgressSync.encode(s))
        assertEquals(s, back)
    }

    @Test
    fun decodeRejectsForeignOrBrokenPayloads() {
        assertNull(ProgressSync.decode(null))
        assertNull(ProgressSync.decode(""))
        assertNull(ProgressSync.decode("{不是 JSON"))
        assertNull("没有 version 不认", ProgressSync.decode("""{"deviceId":"x","books":[]}"""))
        assertNull("未来版本不认，避免误读", ProgressSync.decode("""{"version":99,"deviceId":"x"}"""))
        assertNull("缺 deviceId 不认", ProgressSync.decode("""{"version":1,"books":[]}"""))
    }

    @Test
    fun decodeSkipsEntriesWithoutKey() {
        val s = ProgressSync.decode("""{"version":1,"deviceId":"d","books":[{"page":3},{"key":"k","page":5}]}""")
        assertEquals(1, s!!.books.size)
        assertEquals("k", s.books[0].key)
    }

    // ---------------- 合并 ----------------

    @Test
    fun remoteWinsWhenItIsNewer() {
        val local = listOf(p("a", 5, 1000L))
        val remote = ProgressSync.Snapshot("dev-2", "小米", listOf(p("a", 30, 2000L)))
        val r = ProgressSync.merge(local, listOf(remote))
        assertEquals(1, r.remoteWon)
        assertEquals(30, r.books.first().page)
    }

    @Test
    fun localKeptWhenItIsNewer() {
        val local = listOf(p("a", 40, 5000L))
        val remote = ProgressSync.Snapshot("dev-2", "小米", listOf(p("a", 30, 2000L)))
        val r = ProgressSync.merge(local, listOf(remote))
        assertEquals(1, r.localKept)
        assertEquals("本地更新，页码不该被改回去", 40, r.books.first().page)
    }

    @Test
    fun readingBackwardsIsRespected() {
        // 关键场景：在 A 机上往回翻了 2 页（页码变小但时间更新），不能被 B 机的旧进度覆盖
        val local = listOf(p("a", 3, 9000L))
        val remote = ProgressSync.Snapshot("dev-2", "小米", listOf(p("a", 120, 1000L)))
        val r = ProgressSync.merge(local, listOf(remote))
        assertEquals(3, r.books.first().page)
        assertEquals(1, r.localKept)
    }

    @Test
    fun remoteOnlyBooksAreAdopted() {
        // 这台手机上没读过的书，另一台读过 → 采纳，这样书架能显示"继续阅读"
        val r = ProgressSync.merge(emptyList(), listOf(ProgressSync.Snapshot("d2", "B", listOf(p("new", 8, 1000L)))))
        assertEquals(1, r.remoteOnly)
        assertEquals("new", r.books.first().key)
    }

    @Test
    fun mergesMultipleDevicesTakingTheLatestEach() {
        val local = listOf(p("a", 1, 100L), p("b", 2, 100L))
        val d2 = ProgressSync.Snapshot("d2", "B", listOf(p("a", 10, 300L)))
        val d3 = ProgressSync.Snapshot("d3", "C", listOf(p("a", 9, 200L), p("c", 7, 400L)))
        val r = ProgressSync.merge(local, listOf(d2, d3))
        val byKey = r.books.associateBy { it.key }
        assertEquals("三台设备取最新那条", 10, byKey["a"]!!.page)
        assertEquals(2, byKey["b"]!!.page)
        assertEquals(7, byKey["c"]!!.page)
        assertEquals(1, r.remoteWon)   // a 被 d2 改写
        assertEquals(1, r.remoteOnly)  // c 新增
        assertEquals(1, r.localKept)   // b 保持
    }

    @Test
    fun equalTimestampsKeepLocal() {
        val local = listOf(p("a", 5, 777L))
        val remote = ProgressSync.Snapshot("d2", "B", listOf(p("a", 99, 777L)))
        val r = ProgressSync.merge(local, listOf(remote))
        assertEquals("时间戳相同不该抖动", 5, r.books.first().page)
        assertEquals(1, r.localKept)
    }

    @Test
    fun titleAndTotalAreFilledFromTheOtherSide() {
        // 本地只有 key（老数据没标题），远端有标题 → 合并后标题要补上
        val local = listOf(ProgressSync.BookProgress("a", "", 5, 0, 100L))
        val remote = ProgressSync.Snapshot("d2", "B", listOf(p("a", 6, 200L, total = 167, title = "漫画A")))
        val r = ProgressSync.merge(local, listOf(remote))
        assertEquals("漫画A", r.books.first().title)
        assertEquals(167, r.books.first().total)
    }

    @Test
    fun remoteMissingTotalKeepsLocalTotal() {
        // 远端条目没带 total（老设备 / 未知）→ 不能把本机已有总量清成 0
        val local = listOf(p("a", 5, 100L, total = 30))
        val remote = ProgressSync.Snapshot("d2", "B", listOf(p("a", 6, 200L, total = 0)))
        val r = ProgressSync.merge(local, listOf(remote))
        assertEquals(30, r.books.first().total)
    }

    @Test
    fun localNewestKeepsProgressButFillsMissingTitleAndTotal() {
        // R107：本地较新（页码/时间以本地为准），但本机没标题/没总量时从较旧的远端补齐元信息
        val local = listOf(ProgressSync.BookProgress("a", "", 40, 0, 5000L))
        val remote = ProgressSync.Snapshot("d2", "B", listOf(p("a", 30, 2000L, total = 88, title = "卷X")))
        val r = ProgressSync.merge(local, listOf(remote))
        val b = r.books.single()
        assertEquals("页码仍以本地为准", 40, b.page)
        assertEquals(5000L, b.at)
        assertEquals("卷X", b.title)
        assertEquals(88, b.total)
        assertEquals(1, r.localKept)
        assertEquals(0, r.remoteWon)
    }

    @Test
    fun localNewestKeepsOwnTotalAndTitleWhenPresent() {
        val local = listOf(ProgressSync.BookProgress("a", "本地名", 40, 30, 5000L))
        val remote = ProgressSync.Snapshot("d2", "B", listOf(p("a", 30, 2000L, total = 120, title = "远端名")))
        val r = ProgressSync.merge(local, listOf(remote))
        val b = r.books.single()
        assertEquals(40, b.page)
        assertEquals("本地名", b.title)
        assertEquals("本机已有总量不被远端旧值覆盖", 30, b.total)
    }

    @Test
    fun equalTimestampsKeepLocalPageButFillMissingMetadata() {
        val local = listOf(ProgressSync.BookProgress("a", "", 5, 0, 777L))
        val remote = ProgressSync.Snapshot("d2", "B", listOf(p("a", 99, 777L, total = 66, title = "同名书")))
        val r = ProgressSync.merge(local, listOf(remote))
        val b = r.books.single()
        assertEquals("同时间戳页码不抖动", 5, b.page)
        assertEquals(66, b.total)
        assertEquals("同名书", b.title)
        assertEquals(1, r.localKept)
    }

    @Test
    fun localNewestWithRemoteMissingTotalStaysUnknown() {
        val local = listOf(ProgressSync.BookProgress("a", "", 40, 0, 5000L))
        val remote = ProgressSync.Snapshot("d2", "B", listOf(p("a", 30, 2000L)))
        val r = ProgressSync.merge(local, listOf(remote))
        assertEquals(0, r.books.single().total)
        assertEquals(40, r.books.single().page)
    }

    @Test
    fun emptyInputsAreSafe() {
        val r = ProgressSync.merge(emptyList(), emptyList())
        assertTrue(r.books.isEmpty())
        assertEquals(0, r.remoteWon)
    }

    // ---------------- 远端是不可信数据（2026-10-10）----------------

    @Test
    fun negativeAndAbsurdPagesAreClamped() {
        // 坏快照：负数页、超大页、超大 total —— 都不能流进本地存储，
        // 否则书架会显示"上次读到 第 -4 页"
        val s = ProgressSync.decode(
            """{"version":1,"deviceId":"d","books":[
                {"key":"a","page":-5,"total":-3,"at":100},
                {"key":"b","page":2147483647,"total":99999999,"at":100}
            ]}"""
        )!!
        assertEquals(0, s.books[0].page)
        assertEquals(0, s.books[0].total)
        assertEquals(ProgressSync.MAX_PAGE, s.books[1].page)
        assertEquals(ProgressSync.MAX_PAGE, s.books[1].total)
    }

    @Test
    fun absurdlyLongTitlesAreTruncated() {
        val long = "标".repeat(5000)
        val s = ProgressSync.decode("""{"version":1,"deviceId":"d","books":[{"key":"a","page":1,"title":"$long"}]}""")!!
        assertTrue("标题要截断，避免撑爆界面/存储", s.books[0].title.length <= 200)
    }

    @Test
    fun futureTimestampsAreIgnoredSoOtherDevicesStillWin() {
        // 一台设备时钟错乱（时间戳在未来 10 年）→ 它的条目不能"永远赢"，
        // 否则其它设备的真实阅读位置再也合不进来
        val now = 1_700_000_000_000L
        val local = listOf(p("a", 10, now - 1000))
        val evil = ProgressSync.Snapshot("bad", "坏钟", listOf(p("a", 999, now + 10L * 365 * 86_400_000L)))
        val r = ProgressSync.merge(local, listOf(evil), now)
        assertEquals("本机进度必须保留", 10, r.books.first().page)
        assertEquals(1, r.skippedFuture)
        assertEquals(0, r.remoteWon)
    }

    @Test
    fun slightClockSkewIsStillAccepted() {
        // 设备间差几分钟是正常的，不能因此丢掉进度（容忍 15 分钟）
        val now = 1_700_000_000_000L
        val local = listOf(p("a", 10, now - 1000))
        val other = ProgressSync.Snapshot("d2", "B", listOf(p("a", 20, now + 5 * 60_000L)))
        val r = ProgressSync.merge(local, listOf(other), now)
        assertEquals("5 分钟的时钟偏差应当照常合并", 20, r.books.first().page)
        assertEquals(0, r.skippedFuture)
    }

    @Test
    fun mergeDefaultsToRealClockWhenNowOmitted() {
        // 默认参数走真实时钟：刚写下的进度（就是"现在"）不能被当成未来丢掉了
        val local = listOf(p("a", 10, System.currentTimeMillis() - 100))
        val other = ProgressSync.Snapshot("d2", "B", listOf(p("a", 20, System.currentTimeMillis())))
        val r = ProgressSync.merge(local, listOf(other))
        assertEquals(20, r.books.first().page)
        assertEquals(0, r.skippedFuture)
    }

    // ---------- 冲突明细（2026-10-10 新增：同步不再静默） ----------

    @Test
    fun conflictsListBothSidesWhenPagesDiffer() {
        val local = listOf(p("k1", 12, 1000L), p("k2", 5, 1000L))
        val remote = ProgressSync.Snapshot(
            deviceId = "b", deviceName = "另一台",
            books = listOf(p("k1", 40, 2000L), p("k2", 5, 3000L))
        )
        val r = ProgressSync.merge(local, listOf(remote), now = 10_000L)
        // k1：远端更新且页码不同 → 记一条"采用远端"
        // k2：远端更新但页码相同 → 不算冲突（读数一样没什么好提醒的）
        assertEquals(1, r.conflicts.size)
        val c = r.conflicts[0]
        assertEquals("k1", c.key)
        assertEquals(12, c.localPage)
        assertEquals(40, c.remotePage)
        assertTrue("远端更新 → remoteWon 应为 true", c.remoteWon)
        assertTrue(c.describe().contains("采用远端"))
    }

    @Test
    fun conflictKeepsLocalWhenLocalIsNewer() {
        val local = listOf(p("k1", 90, 5000L))
        val remote = ProgressSync.Snapshot("b", "另一台", listOf(p("k1", 3, 1000L)))
        val r = ProgressSync.merge(local, listOf(remote), now = 10_000L)
        assertEquals(1, r.conflicts.size)
        assertFalse(r.conflicts[0].remoteWon)
        assertEquals(90, r.conflicts[0].localPage)
        assertTrue(r.conflicts[0].describe().contains("保留本地"))
    }

    @Test
    fun identicalProgressIsNotAConflict() {
        val local = listOf(p("k1", 7, 1000L))
        val remote = ProgressSync.Snapshot("b", "另一台", listOf(p("k1", 7, 2000L)))
        val r = ProgressSync.merge(local, listOf(remote), now = 10_000L)
        assertTrue("读数一样就不该打扰用户", r.conflicts.isEmpty())
    }

    @Test
    fun remoteOnlyBookIsNotAConflict() {
        val remote = ProgressSync.Snapshot("b", "另一台", listOf(p("新书", 33, 2000L)))
        val r = ProgressSync.merge(emptyList(), listOf(remote), now = 10_000L)
        assertTrue("本机没读过的不算冲突（是新增）", r.conflicts.isEmpty())
        assertEquals(1, r.remoteOnly)
    }

    @Test
    fun futureTimestampIsCountedAndNotAConflict() {
        val local = listOf(p("k1", 10, 1000L))
        val remote = ProgressSync.Snapshot("b", "另一台", listOf(p("k1", 99, 10_000_000L)))
        val r = ProgressSync.merge(local, listOf(remote), now = 10_000L)
        assertEquals(1, r.skippedFuture)
        assertTrue(r.conflicts.isEmpty())
        assertEquals("被忽略的条目不能改本地进度", 10, r.books.first { it.key == "k1" }.page)
    }

    // ---------------- 标题兜底 ----------------

    /**
     * `fallbackTitle` 是**两个调用点共用的**兜底（`SyncEngine.titleResolver`、
     * `Conflict.describe`）。抽出来之前它被内联写了两遍——
     * 而"同一个东西写两遍"正是第三轮 #1/#7 的 bug 模式，所以这里钉住它的语义。
     */
    @Test
    fun fallbackTitleStripsDirAndExtension() {
        assertEquals("浪客剑心", ProgressSync.fallbackTitle("primary:Comics/浪客剑心.cbz"))
        assertEquals("vol01", ProgressSync.fallbackTitle("a/b/c/vol01.zip"))
        assertEquals("无扩展名", ProgressSync.fallbackTitle("dir/无扩展名"))
        assertEquals("", ProgressSync.fallbackTitle(""))
        // 末段以点开头：substringBeforeLast('.') 会取到空串（边界行为，钉住防漂移）
        assertEquals("", ProgressSync.fallbackTitle(".hidden"))
    }

    /**
     * ★ 核心回归：**冲突明细必须优先显示刮削来的正式书名**。
     * 原实现 `titleResolver` 收着 `ctx` 却从不读它，只返回文件名末段 ——
     * 于是同步冲突弹窗里明明有正式书名却显示 `sr_small_400x600` 这类原始文件名，
     * 用户根本认不出是哪本书。
     */
    @Test
    fun conflictPrefersScrapedTitle() {
        val c = ProgressSync.Conflict(
            key = "primary:Comics/sr_small_400x600.cbz",
            title = "浪客剑心",
            localPage = 10, localAt = 0L, remotePage = 20, remoteAt = 0L, remoteWon = true,
        )
        assertTrue("有正式书名就该显示它", c.describe().contains("浪客剑心"))
        assertFalse("不该再显示原始文件名", c.describe().contains("sr_small_400x600"))
    }

    /** 没有刮削标题时才退回文件名（兜底路径） */
    @Test
    fun conflictFallsBackToFilenameWhenNoTitle() {
        val c = ProgressSync.Conflict(
            key = "primary:Comics/浪客剑心.cbz",
            title = "",
            localPage = 1, localAt = 0L, remotePage = 2, remoteAt = 0L, remoteWon = false,
        )
        assertTrue("没有正式书名时显示文件名末段", c.describe().contains("浪客剑心"))
    }
}
