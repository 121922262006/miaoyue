package com.dsh.comic

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * `Prefs` 的 Context 路径测试（Robolectric）。
 *
 * ★ 为什么需要这个文件：
 *   `Prefs` 是**历史 bug 高发区**——前三轮排查出的典型：
 *     - 键口径不一致（`bk_*` 前缀与全局键混用）
 *     - 「关掉再打开」把本书设置抹成全局值（数据被删了）
 *     - 档位下标越界（裸 `getInt` 拿到旧版本残留值）
 *   这些 bug 的共同点是**都能在"测试全绿"下存活**，因为纯 JVM 单测跑不了
 *   `getSharedPreferences`。本文件用 Robolectric 把这块补上。
 *
 * 覆盖重点不是"get 能取到 set 的值"这种废话，而是**三层作用域的交互**：
 * 全局 / 本书覆盖 / 休眠值之间的优先级与保留语义。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PrefsRobolectricTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        // 每个用例从干净状态开始：Prefs 的真实存储是 SharedPreferences，
        // 不清理会让用例互相污染（Robolectric 默认每个测试是独立沙箱，
        // 但作用是进程级静态字段 scopeKey 必须手动复位）。
        ctx.getSharedPreferences("comic_reader", Context.MODE_PRIVATE).edit().clear().commit()
        Prefs.setReaderScope(null)
    }

    @After
    fun tearDown() {
        Prefs.setReaderScope(null)
    }

    // ============ 基础存取 ============

    @Test
    fun treeUriRoundTrip() {
        assertNull("初始应无 tree_uri", Prefs.treeUri(ctx))
        val uri = android.net.Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AComics")
        Prefs.setTreeUri(ctx, uri)
        assertEquals(uri.toString(), Prefs.treeUri(ctx)?.toString())
    }

    @Test
    fun treeUriNullRemovesKey() {
        Prefs.setTreeUri(ctx, android.net.Uri.parse("content://x/y"))
        Prefs.setTreeUri(ctx, null)
        assertNull(Prefs.treeUri(ctx))
    }

    @Test
    fun lastPageDefaultsToZero() {
        assertEquals(0, Prefs.lastPage(ctx, "从未读过的书"))
        Prefs.setLastPage(ctx, "书A", 7)
        assertEquals(7, Prefs.lastPage(ctx, "书A"))
    }

    // ============ 手动亮度覆盖 ============

    @Test
    fun readerBrightnessDefaultsToFollowSystem() {
        assertEquals(-1, Prefs.readerBrightnessOverride(ctx))
    }

    @Test
    fun readerBrightnessRoundTrip() {
        Prefs.setReaderBrightnessOverride(ctx, 60)
        assertEquals(60, Prefs.readerBrightnessOverride(ctx))
    }

    @Test
    fun readerBrightnessFollowSystemClearsStoredKey() {
        Prefs.setReaderBrightnessOverride(ctx, 80)
        assertTrue("写入后键应存在", ctx.getSharedPreferences("comic_reader", Context.MODE_PRIVATE)
            .contains("reader_brightness_override"))
        Prefs.setReaderBrightnessOverride(ctx, -1)
        assertEquals(-1, Prefs.readerBrightnessOverride(ctx))
        assertFalse("跟随系统后覆盖键应被清除", ctx.getSharedPreferences("comic_reader", Context.MODE_PRIVATE)
            .contains("reader_brightness_override"))
    }

    @Test
    fun readerBrightnessClampsOutOfRange() {
        Prefs.setReaderBrightnessOverride(ctx, 150)
        assertEquals(100, Prefs.readerBrightnessOverride(ctx))
        Prefs.setReaderBrightnessOverride(ctx, -7)
        assertEquals(-1, Prefs.readerBrightnessOverride(ctx))
    }

    // ============ 进度合并（换源场景）============

    @Test
    fun mergeProgressOnlyOneSide() {
        Prefs.setLastPage(ctx, "旧位置", 0)
        Prefs.setLastPage(ctx, "新位置", 12)
        Prefs.setOpenedAt(ctx, "新位置", 500L)

        val changed = Prefs.mergeProgress(ctx, "旧位置", "新位置")
        assertTrue("有进度的一边应补齐另一边", changed)
        assertEquals(12, Prefs.lastPage(ctx, "旧位置"))
        assertEquals(12, Prefs.lastPage(ctx, "新位置"))
        assertEquals(500L, Prefs.openedAt(ctx, "旧位置"))
    }

    /**
     * ★ 回归：两边都有进度时**不能各留各的**。
     * 原实现只在"一边为 0"时搬运，两边都有就各留各的页码
     * → 换源后用户莫名回到更早的一页（"换源"的意义就没了）。
     */
    @Test
    fun mergeProgressBothSidesPicksNewer() {
        Prefs.setLastPage(ctx, "旧", 50)
        Prefs.setOpenedAt(ctx, "旧", 900L)
        Prefs.setLastPage(ctx, "新", 12)
        Prefs.setOpenedAt(ctx, "新", 100L)     // 时间更早

        assertTrue(Prefs.mergeProgress(ctx, "旧", "新"))
        // 时间新的赢 → 应以"旧位置"的 50 页为准
        assertEquals(50, Prefs.lastPage(ctx, "旧"))
        assertEquals(50, Prefs.lastPage(ctx, "新"))
        assertEquals(900L, Prefs.openedAt(ctx, "新"))
    }

    @Test
    fun mergeProgressSameKeyIsNoop() {
        Prefs.setLastPage(ctx, "同一本", 5)
        assertFalse("同一个 key 不该算迁移", Prefs.mergeProgress(ctx, "同一本", "同一本"))
        assertEquals(5, Prefs.lastPage(ctx, "同一本"))
    }

    // ============ 书籍级设置覆盖（P1-⑮，三层作用域）============

    @Test
    fun withoutScopeUsesGlobalValue() {
        Prefs.setFitMode(ctx, 1)
        // 没有设置 scope → 读全局
        assertEquals(1, Prefs.fitMode(ctx))
    }

    @Test
    fun bookOverrideSeedsFromGlobalThenIsIndependent() {
        Prefs.setFitMode(ctx, 1)                 // 全局 = 1
        Prefs.setReaderScope("书A")
        assertFalse("刚开始未开启覆盖", Prefs.bookOverrideOn(ctx))

        Prefs.setBookOverride(ctx, true)         // 开启覆盖
        assertTrue(Prefs.bookOverrideOn(ctx))
        // 开启时以"当前生效值"为起点 → 应是全局的 1，不是默认值
        assertEquals("应从全局值开始，而非默认值", 1, Prefs.fitMode(ctx))

        Prefs.setFitMode(ctx, 3)                 // 改本书 → 只影响本书
        assertEquals(3, Prefs.fitMode(ctx))

        Prefs.setReaderScope(null)               // 切回全局视角
        assertEquals("全局不该被本书改动污染", 1, Prefs.fitMode(ctx))
    }

    /**
     * ★ 核心回归：**「关掉再打开」不能丢本书设置**。
     *
     * 原实现关闭时 `filter { startsWith(prefix) }.forEach { remove }` 把 `bk_*` 全删了
     * → 用户"关掉 → 再打开"时本书设置**必然**重置成全局值（数据已经没了），
     * 表现为"我刚调好的本书画面设置莫名其妙没了"。
     *
     * 正确语义：关闭只是翻标志（值进入"休眠"），重新打开能原样恢复。
     */
    @Test
    fun bookOverrideOffThenOnKeepsDormantValues() {
        Prefs.setFitMode(ctx, 1)                 // 全局 1
        Prefs.setReaderScope("书B")
        Prefs.setBookOverride(ctx, true)
        Prefs.setFitMode(ctx, 3)                 // 本书改成 3

        Prefs.setBookOverride(ctx, false)        // 关掉
        assertFalse(Prefs.bookOverrideOn(ctx))
        assertEquals("关闭后读的应是全局值", 1, Prefs.fitMode(ctx))

        Prefs.setBookOverride(ctx, true)         // 再打开
        assertEquals(
            "★ 重新打开必须恢复休眠的本书值 3，而不是被重置为全局的 1",
            3, Prefs.fitMode(ctx)
        )
    }

    /**
     * 开着覆盖时再点"开启"，不该用全局值覆盖已调好的本书值。
     * （原实现在这种情形下读的是全局键的原始存储值 → 错。）
     */
    @Test
    fun bookOverrideReopenWhileAlreadyOnKeepsBookValue() {
        Prefs.setFitMode(ctx, 1)
        Prefs.setReaderScope("书C")
        Prefs.setBookOverride(ctx, true)
        Prefs.setFitMode(ctx, 2)

        Prefs.setBookOverride(ctx, true)         // 幂等地再开一次
        assertEquals("已是覆盖态时再开，不该动本书值", 2, Prefs.fitMode(ctx))
    }

    @Test
    fun bookOverrideWithoutScopeIsNoop() {
        Prefs.setFitMode(ctx, 1)
        // 没设 scope 就开覆盖 → 不该崩、不该写任何东西
        Prefs.setBookOverride(ctx, true)
        assertEquals(1, Prefs.fitMode(ctx))
    }

    /**
     * ★ 2026-10-31：「覆盖开关」现在是**进程级缓存**的（见 `Prefs.overrideOn`），
     * 这条用例专门钉住它的失效时机。
     *
     * 不做失效的话，[Prefs.setReaderScope] 换书之后还会拿上一本的 `true` 去读
     * 这一本的 `bk_<新书>_fit` —— 读到的是默认值，表现为**换一本书后画面设置莫名回到出厂**，
     * 而且只有"上一本开过本书覆盖"时才复现，用户很难描述清楚。
     */
    @Test
    fun overrideFlagDoesNotLeakAcrossBooks() {
        Prefs.setFitMode(ctx, 1)                 // 全局 = 1
        Prefs.setReaderScope("书甲")
        Prefs.setBookOverride(ctx, true)
        Prefs.setFitMode(ctx, 3)                 // 书甲：3
        assertTrue("书甲开着覆盖", Prefs.bookOverrideOn(ctx))
        assertEquals(3, Prefs.fitMode(ctx))

        Prefs.setReaderScope("书乙")             // 换书 → 开关必须重读
        assertFalse("书乙没开覆盖，不能继承书甲的状态", Prefs.bookOverrideOn(ctx))
        assertEquals("书乙应读全局值", 1, Prefs.fitMode(ctx))

        Prefs.setReaderScope("书甲")             // 换回来 → 书甲的覆盖还在
        assertTrue(Prefs.bookOverrideOn(ctx))
        assertEquals(3, Prefs.fitMode(ctx))
    }

    /**
     * 退出阅读器（scope → null）之后，一切设置都必须落回全局层。
     *
     * 缓存最容易在这里出错：`overrideOn` 留着 `true`，而 `overridePrefix` 已经没了 ——
     * 若 getter 只判开关不判前缀，就会去拼 `null + name`。
     */
    @Test
    fun leavingReaderFallsBackToGlobal() {
        Prefs.setFitMode(ctx, 1)
        Prefs.setReaderScope("书丙")
        Prefs.setBookOverride(ctx, true)
        Prefs.setFitMode(ctx, 3)

        Prefs.setReaderScope(null)
        assertFalse(Prefs.bookOverrideOn(ctx))
        assertEquals(1, Prefs.fitMode(ctx))
    }

    // ============ 双页（书级可覆写 Boolean）/ 横屏方向（纯全局）一致性 ============

    /**
     * 双页是书级可覆写键（[Prefs.dualPage] 走 `getBoolSetting`/`setBoolSetting`）：
     * 覆盖关闭时读全局；开启后写入只落本书，全局层不被污染。
     * 既有覆写回归全部钉在 fitMode（Int），这里补 Boolean 型键的同一条路径。
     */
    @Test
    fun dualPageBookOverrideWritesIndependentOfGlobal() {
        Prefs.setDualPage(ctx, true)                 // 全局双页 = 开
        Prefs.setReaderScope("书丁")
        assertFalse("未开覆盖", Prefs.bookOverrideOn(ctx))

        Prefs.setBookOverride(ctx, true)              // 开启覆盖 → 从全局播种
        assertTrue("播种值应取全局 true，而非默认 false", Prefs.dualPage(ctx))

        Prefs.setDualPage(ctx, false)                // 本书改成单页
        assertFalse(Prefs.dualPage(ctx))

        Prefs.setReaderScope(null)
        assertTrue("全局双页不该被本书改动污染", Prefs.dualPage(ctx))
    }

    /**
     * 覆盖关闭后回落全局；再开恢复休眠的本书值。与 fitMode 同一条回归，
     * 钉住 Boolean 型覆写键关/开切换时不丢本书值。
     */
    @Test
    fun dualPageOverrideOffThenOnKeepsDormantValue() {
        Prefs.setDualPage(ctx, true)
        Prefs.setReaderScope("书己")
        Prefs.setBookOverride(ctx, true)
        Prefs.setDualPage(ctx, false)

        Prefs.setBookOverride(ctx, false)
        assertTrue("关闭后读全局值", Prefs.dualPage(ctx))

        Prefs.setBookOverride(ctx, true)
        assertFalse("重新打开必须恢复休眠的本书 false", Prefs.dualPage(ctx))
    }

    /**
     * 横屏方向是**纯全局键**：[Prefs.readerOrientation] 直接读写裸 SP，
     * 不在 `setBookOverride` 的播种清单里，也不走 `getIntSetting`。
     * 这条钉住：即使本书覆盖开着，方向写入也只落全局、不产生 `bk_*` 书级键，换书不串。
     */
    @Test
    fun readerOrientationIsGlobalOnlyUnderBookScope() {
        assertEquals(OrientationLock.FOLLOW, Prefs.readerOrientation(ctx))
        Prefs.setReaderOrientation(ctx, OrientationLock.LANDSCAPE)
        assertEquals(OrientationLock.LANDSCAPE, Prefs.readerOrientation(ctx))

        Prefs.setReaderScope("书戊")
        Prefs.setBookOverride(ctx, true)
        assertEquals("覆盖开着也应读全局方向", OrientationLock.LANDSCAPE, Prefs.readerOrientation(ctx))

        Prefs.setReaderOrientation(ctx, OrientationLock.PORTRAIT)
        Prefs.setReaderScope(null)
        assertEquals(OrientationLock.PORTRAIT, Prefs.readerOrientation(ctx))

        val keys = sp().all.keys
        assertFalse(
            "方向键不该产生任何 bk_ 书级键",
            keys.any { it.startsWith("bk_书戊_") && it.contains("orientation", ignoreCase = true) }
        )
    }

    // ============ 清除类操作的边界 ============

    @Test
    fun clearProgressOnlyTouchesThatBook() {
        Prefs.setLastPage(ctx, "书A", 5)
        Prefs.setLastPage(ctx, "书B", 9)
        Prefs.clearProgress(ctx, "书A")
        assertEquals(0, Prefs.lastPage(ctx, "书A"))
        assertEquals("不该误删别的书", 9, Prefs.lastPage(ctx, "书B"))
    }

    @Test
    fun clearAllProgressRemovesBothPageAndTime() {
        Prefs.setLastPage(ctx, "书A", 5)
        Prefs.setOpenedAt(ctx, "书A", 100L)
        Prefs.clearAllProgress(ctx)
        assertEquals(0, Prefs.lastPage(ctx, "书A"))
        assertEquals(0L, Prefs.openedAt(ctx, "书A"))
    }

    private fun sp() = ctx.getSharedPreferences("comic_reader", Context.MODE_PRIVATE)

    @Test
    fun clearProgressAlsoRemovesTotalPagesKey() {
        sp().edit()
            .putInt("last_page_书A", 5)
            .putLong("opened_at_书A", 100L)
            .putInt("total_pages_书A", 42)
            .putInt("last_page_书B", 9)
            .commit()

        Prefs.clearProgress(ctx, "书A")
        val out = sp().all
        assertFalse("页码键移除", out.containsKey("last_page_书A"))
        assertFalse("时间键移除", out.containsKey("opened_at_书A"))
        assertFalse("总量键移除", out.containsKey("total_pages_书A"))
        assertTrue("别的书不受影响", out.containsKey("last_page_书B"))
    }

    @Test
    fun clearAllProgressAlsoRemovesTotalPagesKeys() {
        sp().edit()
            .putInt("last_page_书A", 5)
            .putLong("opened_at_书A", 100L)
            .putInt("total_pages_书A", 42)
            .commit()

        Prefs.clearAllProgress(ctx)
        val out = sp().all
        assertFalse(out.containsKey("last_page_书A"))
        assertFalse(out.containsKey("opened_at_书A"))
        assertFalse(out.containsKey("total_pages_书A"))
    }

    /**
     * `setProgress` 是「页码 + 时间」的**单次写**（见其 KDoc：两次 `apply()`
     * 会让整份 prefs 被序列化两遍）。这里钉住它确实两个键都写了 ——
     * 漏写时间会让 [ProgressMerge] 在换源/跨设备合并时选错方向。
     */
    @Test
    fun setProgressWritesBothPageAndTime() {
        Prefs.setProgress(ctx, "书A", 7, 1234L)
        assertEquals(7, Prefs.lastPage(ctx, "书A"))
        assertEquals(1234L, Prefs.openedAt(ctx, "书A"))
    }

    // ============ 阅读统计（单次写）============

    /**
     * `addStats` 把「当日 + 累计」合成一次 `apply()`（见其 KDoc）。
     *
     * 合并的**风险**是漏写其中一半：翻页路径只传 pages、结算路径只传 seconds，
     * 一旦某个分支把另一半也顺手覆盖成 0，统计就会莫名其妙地不涨。
     * 这里把三条路径（都传 / 只页数 / 只时长）逐个钉住，并确认互不踩踏。
     */
    @Test
    fun addStatsWritesDayAndTotalInOneGo() {
        Prefs.addStats(ctx, "20261031", seconds = 30, pages = 2)
        assertEquals(30L, Prefs.readingSeconds(ctx, "20261031"))
        assertEquals(30L, Prefs.totalReadingSeconds(ctx))
        assertEquals(2, Prefs.pagesRead(ctx, "20261031"))
        assertEquals(2, Prefs.totalPagesRead(ctx))

        // 只加页数（翻页路径）→ 时长一动不动
        Prefs.addStats(ctx, "20261031", seconds = 0, pages = 1)
        assertEquals("只加页数不该动时长", 30L, Prefs.readingSeconds(ctx, "20261031"))
        assertEquals(30L, Prefs.totalReadingSeconds(ctx))
        assertEquals(3, Prefs.pagesRead(ctx, "20261031"))
        assertEquals(3, Prefs.totalPagesRead(ctx))

        // 只加时长（结算路径）→ 页数一动不动
        Prefs.addStats(ctx, "20261031", seconds = 5, pages = 0)
        assertEquals(35L, Prefs.readingSeconds(ctx, "20261031"))
        assertEquals(35L, Prefs.totalReadingSeconds(ctx))
        assertEquals("只加时长不该动页数", 3, Prefs.pagesRead(ctx, "20261031"))
        assertEquals(3, Prefs.totalPagesRead(ctx))
    }

    @Test
    fun addStatsWithNothingToAddIsNoop() {
        Prefs.addStats(ctx, "20261031", seconds = 0, pages = 0)
        assertEquals(0L, Prefs.totalReadingSeconds(ctx))
        assertEquals(0, Prefs.totalPagesRead(ctx))
    }

    // ============ 小说阅读统计（R63 / D-07）============

    @Test
    fun addNovelStatsWritesDayTotalAndRangesInOneGo() {
        Prefs.addNovelStats(ctx, "20261031", seconds = 30, chars = 0, ranges = null)
        assertEquals(30L, Prefs.novelReadingSeconds(ctx, "20261031"))
        assertEquals(30L, Prefs.totalNovelReadingSeconds(ctx))
        assertEquals(0, Prefs.novelChars(ctx, "20261031"))

        Prefs.addNovelStats(ctx, "20261031", seconds = 0, chars = 120, ranges = "0:0-120")
        assertEquals("只加字数不该动时长", 30L, Prefs.novelReadingSeconds(ctx, "20261031"))
        assertEquals(120, Prefs.novelChars(ctx, "20261031"))
        assertEquals(120, Prefs.totalNovelChars(ctx))
        assertEquals("0:0-120", Prefs.novelRanges(ctx, "20261031"))

        Prefs.addNovelStats(ctx, "20261031", seconds = 5, chars = 0, ranges = null)
        assertEquals(35L, Prefs.totalNovelReadingSeconds(ctx))
        assertEquals("只加时长不该动字数", 120, Prefs.totalNovelChars(ctx))
        assertEquals("0:0-120", Prefs.novelRanges(ctx, "20261031"))
    }

    @Test
    fun novelStatsSameDayAndNextDayAreSeparate() {
        Prefs.addNovelStats(ctx, "20261031", seconds = 10, chars = 100, ranges = "0:0-100")
        Prefs.addNovelStats(ctx, "20261031", seconds = 5, chars = 50, ranges = "0:0-150")
        assertEquals(150, Prefs.novelChars(ctx, "20261031"))
        assertEquals(150, Prefs.totalNovelChars(ctx))
        assertEquals(15L, Prefs.totalNovelReadingSeconds(ctx))

        // 隔天重新从空区间计（当日字数独立；累计继续累加）
        Prefs.addNovelStats(ctx, "20261101", seconds = 20, chars = 100, ranges = "0:0-100")
        assertEquals(150, Prefs.novelChars(ctx, "20261031"))
        assertEquals(100, Prefs.novelChars(ctx, "20261101"))
        assertEquals(250, Prefs.totalNovelChars(ctx))
        assertEquals(35L, Prefs.totalNovelReadingSeconds(ctx))
        assertEquals("0:0-150", Prefs.novelRanges(ctx, "20261031"))
        assertEquals("0:0-100", Prefs.novelRanges(ctx, "20261101"))
    }

    @Test
    fun addNovelStatsWithNothingIsNoop() {
        Prefs.addNovelStats(ctx, "20261031", seconds = 0, chars = 0, ranges = null)
        assertEquals(0L, Prefs.totalNovelReadingSeconds(ctx))
        assertEquals(0, Prefs.totalNovelChars(ctx))
        assertEquals("", Prefs.novelRanges(ctx, "20261031"))
    }

    // ============ 已保存搜索（P1-6）============

    @Test
    fun savedSearchNewestFirstAndRoundTrip() {
        assertTrue(Prefs.addSavedSearch(ctx, "画集"))
        assertTrue(Prefs.addSavedSearch(ctx, "-连载"))
        assertEquals("最新保存的排最前", listOf("-连载", "画集"), Prefs.savedSearches(ctx))
        assertEquals("原样保留查询串（含引号/排除词）", "-连载", Prefs.savedSearches(ctx)[0])
    }

    @Test
    fun savedSearchDedupesByNormalizedForm() {
        Prefs.addSavedSearch(ctx, "字 幕")
        assertFalse("大小写/空白不同但归一化相同 → 不重复存", Prefs.addSavedSearch(ctx, "  字　幕 "))
        assertEquals(1, Prefs.savedSearches(ctx).size)
    }

    @Test
    fun savedSearchEmptyRejectedAndRemoveExact() {
        assertFalse("空查询不该存", Prefs.addSavedSearch(ctx, "   "))
        assertTrue(Prefs.savedSearches(ctx).isEmpty())

        Prefs.addSavedSearch(ctx, "甲")
        Prefs.addSavedSearch(ctx, "乙")
        assertTrue(Prefs.removeSavedSearch(ctx, "甲"))
        assertEquals(listOf("乙"), Prefs.savedSearches(ctx))
        assertFalse("删已经删掉的不该再报成功", Prefs.removeSavedSearch(ctx, "甲"))
    }

    // ============ 章节级跳过（P1-7）============

    @Test
    fun chapterSkipDefaultsAllOn() {
        assertTrue("默认跳过已读（追更场景的默认诉求）", Prefs.chapterSkipRead(ctx))
        assertTrue(Prefs.chapterSkipDuplicate(ctx))
        assertTrue(Prefs.chapterFilterKeywords(ctx).isEmpty())
    }

    @Test
    fun chapterSkipRoundTripAndKeywordSanitize() {
        Prefs.setChapterSkipRead(ctx, false)
        Prefs.setChapterSkipDuplicate(ctx, false)
        assertFalse(Prefs.chapterSkipRead(ctx))
        assertFalse(Prefs.chapterSkipDuplicate(ctx))

        Prefs.setChapterFilterKeywords(ctx, listOf(" 公告 ", "公告", "", "番外"))
        assertEquals("去空、去重、去首尾空白", listOf("公告", "番外"), Prefs.chapterFilterKeywords(ctx))

        val rules = Prefs.chapterSkipRules(ctx)
        assertFalse(rules.skipRead)
        assertEquals(listOf("公告", "番外"), rules.keywords)
    }

    // ============ 宽图自动放大 / 起始位置（P1-10）============

    @Test
    fun wideZoomDefaultsOnAndRoundTrip() {
        assertTrue("宽图自动放大默认开（不开时宽页缩成一条）", Prefs.autoZoomWide(ctx))
        assertTrue("缩放起点默认对齐阅读起点", Prefs.zoomStartEdge(ctx))
        Prefs.setAutoZoomWide(ctx, false)
        Prefs.setZoomStartEdge(ctx, false)
        assertFalse(Prefs.autoZoomWide(ctx))
        assertFalse(Prefs.zoomStartEdge(ctx))
    }

    // ============ 智能更新调度（P1-4）============

    @Test
    fun smartUpdateDefaultOnAndRoundTrip() {
        assertTrue("智能调度默认开（纯省请求，只可能推迟不会多发）", Prefs.onlineSmartUpdate(ctx))
        Prefs.setOnlineSmartUpdate(ctx, false)
        assertFalse(Prefs.onlineSmartUpdate(ctx))
    }

    // ============ 双页左右交换（P0-2，2026-10-17 补）============

    @Test
    fun dualSwapDefaultsOffAndRoundTrip() {
        assertFalse("左右交换默认关（只有扫描顺序反了的书才需要打开）", Prefs.dualSwap(ctx))
        Prefs.setDualSwap(ctx, true)
        assertTrue(Prefs.dualSwap(ctx))
        Prefs.setDualSwap(ctx, false)
        assertFalse(Prefs.dualSwap(ctx))
        assertTrue("「封面独占」默认保持不变", Prefs.dualCoverAlone(ctx))
    }

    // ============ 菜单自动收起（P0-7 残余，2026-10-17 补）============

    @Test
    fun menuAutoHideDefaultsOffAndRoundTrip() {
        assertEquals("默认不自动收起（保持旧行为：工具栏一直显示到再点中间区）", 0, Prefs.menuAutoHideSec(ctx))
        Prefs.setMenuAutoHideSec(ctx, 4)
        assertEquals(4, Prefs.menuAutoHideSec(ctx))
    }

    // ============ 2026-10-20 新增：搜索并发 / 术语表 A-B 开关 ============

    @Test
    fun searchConcurrencyDefaultsToSixAndClamps() {
        assertEquals("默认 6（实测较稳）", 6, Prefs.searchConcurrency(ctx))
        Prefs.setSearchConcurrency(ctx, 9)
        assertEquals(9, Prefs.searchConcurrency(ctx))
        Prefs.setSearchConcurrency(ctx, 99)
        assertEquals("越界上界必须钳到 12", 12, Prefs.searchConcurrency(ctx))
        Prefs.setSearchConcurrency(ctx, 0)
        assertEquals("越界下界必须钳到 1", 1, Prefs.searchConcurrency(ctx))
    }

    @Test
    fun glossaryAbOffDefaultsOffAndRoundTrip() {
        assertFalse("默认关：正常翻译要用内置术语表", Prefs.glossaryAbOff(ctx))
        Prefs.setGlossaryAbOff(ctx, true)
        assertTrue("A/B 停用后必须能读回 true", Prefs.glossaryAbOff(ctx))
        Prefs.setGlossaryAbOff(ctx, false)
        assertFalse(Prefs.glossaryAbOff(ctx))
    }

    @Test
    fun translateDiagDefaultsOffAndRoundTrip() {
        assertFalse("默认关：诊断转储/二次测量不留在生产路径上", Prefs.translateDiag(ctx))
        Prefs.setTranslateDiag(ctx, true)
        assertTrue("打开后必须能读回 true", Prefs.translateDiag(ctx))
        Prefs.setTranslateDiag(ctx, false)
        assertFalse(Prefs.translateDiag(ctx))
    }

    @Test
    fun detailFieldVisibilityDefaultsOnAndRoundTrip() {
        assertTrue("详情页字段默认全显（保持旧行为）", Prefs.detailFieldVisible(ctx, Prefs.DETAIL_AUTHOR))
        Prefs.setDetailFieldVisible(ctx, Prefs.DETAIL_AUTHOR, false)
        assertFalse(Prefs.detailFieldVisible(ctx, Prefs.DETAIL_AUTHOR))
        assertTrue("关掉一个字段不影响其它字段", Prefs.detailFieldVisible(ctx, Prefs.DETAIL_KIND))
    }

    @Test
    fun crossPageContextDefaultsOffAndRoundTrip() {
        assertFalse("默认关：不额外增加 prefill 开销", Prefs.crossPageContext(ctx))
        Prefs.setCrossPageContext(ctx, true)
        assertTrue("打开后必须能读回", Prefs.crossPageContext(ctx))
    }

    @Test
    fun updateAvailableTagDefaultsEmptyAndRoundTrip() {
        // 没查过更新 → 空串（设置页「版本」行只显示当前版本号）
        assertEquals("", Prefs.updateAvailableTag(ctx))
        Prefs.setUpdateAvailableTag(ctx, "v0.13.349")
        assertEquals("发现新版本后要能读回 tag", "v0.13.349", Prefs.updateAvailableTag(ctx))
        // 清空（手动确认已是最新 / 升级完成）后回到空串
        Prefs.setUpdateAvailableTag(ctx, "")
        assertEquals("", Prefs.updateAvailableTag(ctx))
    }

    // ============ 退订/移除订阅源时清理已读标记 SP 残留 ============

    @Test
    fun deleteSourceAlsoRemovesItsReadMarkers() {
        val a = RssSource("源A", "https://example.com/feed-a", "自定义", "")
        val b = RssSource("源B", "https://example.com/feed-b", "自定义", "")
        Prefs.addSource(ctx, a)
        Prefs.addSource(ctx, b)
        Prefs.markRead(ctx, a.url, "guid-a-1")
        Prefs.markRead(ctx, b.url, "guid-b-1")

        assertTrue(Prefs.deleteSource(ctx, a.url))
        assertTrue("删除后该源的已读标记应被清理", Prefs.readSet(ctx, a.url).isEmpty())
        assertEquals("别的源已读标记不受影响", setOf("guid-b-1"), Prefs.readSet(ctx, b.url))
    }

    @Test
    fun deleteSourcesAlsoRemovesTheirReadMarkers() {
        val a = RssSource("源A", "https://example.com/feed-a", "自定义", "")
        val b = RssSource("源B", "https://example.com/feed-b", "自定义", "")
        Prefs.addSource(ctx, a)
        Prefs.addSource(ctx, b)
        Prefs.markRead(ctx, a.url, "guid-a-1")
        Prefs.markRead(ctx, b.url, "guid-b-1")

        val n = Prefs.deleteSources(ctx, listOf(a.url, b.url))
        assertEquals(2, n)
        assertTrue(Prefs.readSet(ctx, a.url).isEmpty())
        assertTrue(Prefs.readSet(ctx, b.url).isEmpty())
    }

    @Test
    fun lockedSourceDeletionKeepsItsReadMarkers() {
        val a = RssSource("源A", "https://example.com/feed-a", "自定义", "", locked = true)
        Prefs.addSource(ctx, a)
        Prefs.markRead(ctx, a.url, "guid-a-1")

        assertFalse("锁定源删不掉", Prefs.deleteSource(ctx, a.url))
        assertEquals("锁定源的已读标记必须保留", setOf("guid-a-1"), Prefs.readSet(ctx, a.url))
    }

    @Test
    fun readKeyForPrefixesWithReadKey() {
        assertEquals("read_https://example.com/feed", Prefs.readKeyFor("https://example.com/feed"))
    }

    @Test
    fun cloudDefaultsStayLocalFirstAndSwitchIsOptIn() {
        assertFalse("公开版默认本地优先", Prefs.translateCloudFirst(ctx))
        assertFalse("公开版云端 LLM 通道默认关", Prefs.cloudLlmOn(ctx))
        Prefs.setTranslateCloudFirst(ctx, true)
        assertTrue("显式开启后云端优先生效", Prefs.translateCloudFirst(ctx))
        Prefs.setTranslateCloudFirst(ctx, false)
        assertFalse(Prefs.translateCloudFirst(ctx))
    }
}
