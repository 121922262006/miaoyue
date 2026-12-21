package com.dsh.comic

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/**
 * 三个非书架页 + 书架页的**构建冒烟测试**。
 *
 * ## 为什么要有这一组
 * 早期实测的教训：截图审计覆盖不到交互，
 * 而 `Pages.buildCache` / `buildSettings` / `buildDiscover` 都是**主线程现搭视图**的，
 * 一行 null、一个越界的 `getOrElse`、一次 `findViewById` 拿空，都会在用户切页签那一刻崩。
 * 这类代码从来没有自动化覆盖 —— 只能靠人点。
 *
 * 这里把「人点」变成可重复执行的东西：起一个真的 `LibraryActivity`，
 * 依次切四个页签。它抓不到"长得难看"，但能抓到**崩**，而崩是这一页唯一的致命问题。
 *
 * ## 为什么 `@Config(application = App::class)`
 * `App.onCreate` 里装 Rhino、排 WorkManager。用默认的 Application 会漏掉这条真实路径；
 * 而 `buildCache` 里的书源/追更相关分支只有在真实 Application 下才会走到。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class)
class PagesSmokeTest {

    /** 把主线程消息跑干净（buildCache 里多处 `post` / `runOnUiThread`） */
    private fun drain() {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idle()
            ShadowLooper.idleMainLooper()
        }
    }

    @Test
    fun libraryActivityBuildsAndSwitchesAllTabs() {
        val controller = Robolectric.buildActivity(LibraryActivity::class.java).setup()
        val a = controller.get()
        assertNotNull("Activity 应该起来了", a)
        drain()

        // 依次切到发现 / 缓存 / 设置，再切回书架 —— 顺序与用户手指一致
        a.switchTab(LibraryActivity.TAB_DISCOVER)
        drain()
        a.switchTab(LibraryActivity.TAB_CACHE)
        drain()
        a.switchTab(LibraryActivity.TAB_SETTINGS)
        drain()
        a.switchTab(LibraryActivity.TAB_SHELF)
        drain()

        // 切回书架会走 switchTab → applyFilter（列表重绑），不需要单独调
        a.switchTab(LibraryActivity.TAB_SHELF)
        drain()

        controller.pause().stop().destroy()
    }

    /**
     * 缓存页在**有离线副本**时也能搭出来。
     *
     * 空库走不到逐本列表、压缩行、孤儿行 —— 而那些正是历史上出过 P0 的地方
     * （空色块、占 0%、标题撑四行都是"有数据才显形"的毛病）。
     */
    @Test
    fun cachePageBuildsWithPopulatedIndex() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        ComicCache.dir(ctx).listFiles()?.forEach { it.deleteRecursively() }

        // 造两本：一本目录副本、一个单文件副本
        val dirId = "smoke_dir_1"
        val dir = java.io.File(ComicCache.dir(ctx), dirId).apply { mkdirs() }
        java.io.File(dir, "00000.jpg").writeBytes(ByteArray(2048))
        ComicCache.registerDir(ctx, dirId, "冒烟测试的目录书", 1, 0, "smoke://dir")

        // 单文件副本：落点必须与 registerRemote 自己算的一致，
        // 否则它检查 `f.exists()` 会失败、返回 null —— 缓存页就走不到「有书」的分支，
        // 这个用例就白跑了（第一版就是这么写的）。
        val origin = "smoke://file"
        val target = ComicCache.remoteTarget(ctx, origin, Comic.Kind.ZIP)
        target.parentFile?.mkdirs()
        target.writeBytes(ByteArray(1024))
        ComicCache.registerRemote(ctx, "冒烟测试的单文件书", Comic.Kind.ZIP, origin, 1024, 3)

        assertEquals("两本副本都要真的进索引", 2, ComicCache.count(ctx))

        val controller = Robolectric.buildActivity(LibraryActivity::class.java).setup()
        val a = controller.get()
        drain()

        a.switchTab(LibraryActivity.TAB_CACHE)
        drain()

        controller.pause().stop().destroy()
    }

    /**
     * 切走再切回发现页，必须**复用同一个容器**。
     *
     * 这条守的是 2026-10-31 的一个真问题：四个页签原来共用一个 `pageBox`，
     * 每次 `switchTab` 都 `removeAllViews()` 重建，而 `buildDiscover` 会
     * `loadRecommended`（最多 16 个源、并发 4）—— 用户来回切几次页签，
     * 就白打几十个源站请求，还要先闪一句「正在从书源加载推荐…」。
     *
     * 判据用「同一个实例」而不是「内容一样」：内容一样可能是重建后恰好相同，
     * 只有实例相同才能证明**没有重建**。
     */
    @Test
    fun discoverPageIsReusedAcrossTabSwitches() {
        val controller = Robolectric.buildActivity(LibraryActivity::class.java).setup()
        val a = controller.get()
        drain()

        a.switchTab(LibraryActivity.TAB_DISCOVER)
        drain()
        val first = a.tabBoxForTest(LibraryActivity.TAB_DISCOVER)
        assertTrue("发现页首次进入必须有内容", first.childCount > 0)

        a.switchTab(LibraryActivity.TAB_SHELF)
        drain()
        a.switchTab(LibraryActivity.TAB_DISCOVER)
        drain()

        val again = a.tabBoxForTest(LibraryActivity.TAB_DISCOVER)
        assertSame("切回来必须复用同一个容器，否则等于重新联网拉推荐", first, again)
        assertTrue("复用之后内容还得在", again.childCount > 0)

        controller.pause().stop().destroy()
    }

    /**
     * 底部导航四项的文字**常显**。
     *
     * 原来是「仅选中项显示文字」，未选中的三项是纯图标 —— 第一次打开得逐个点开
     * 才知道是什么；而且文字显隐会让图标横向跳动。现在改成常显、只靠颜色区分选中态，
     * 这条挡的是"有人图省事又把 visibility 改成 gone"。
     */
    @Test
    fun bottomNavLabelsAreAlwaysVisible() {
        val controller = Robolectric.buildActivity(LibraryActivity::class.java).setup()
        val a = controller.get()
        drain()

        val ids = listOf(
            R.id.nav_shelf_text, R.id.nav_discover_text,
            R.id.nav_cache_text, R.id.nav_settings_text,
        )
        for (id in ids) {
            assertEquals(
                "未选中页签的标签也必须显示（否则用户只能靠猜图标）",
                android.view.View.VISIBLE,
                a.findViewById<android.view.View>(id).visibility,
            )
        }

        // 切到设置页，其余三项的标签同样不该消失
        a.switchTab(LibraryActivity.TAB_SETTINGS)
        drain()
        for (id in ids) {
            assertEquals(android.view.View.VISIBLE, a.findViewById<android.view.View>(id).visibility)
        }

        controller.pause().stop().destroy()
    }

    /**
     * 发现页必须有「换一批」。
     *
     * 因为发现页现在**建一次就复用**（切页签不再重新联网拉推荐，见
     * `discoverPageIsReusedAcrossTabSwitches`），这个按钮就是推荐流唯一的刷新出口 ——
     * 少了它，推荐会一直停在打开 App 那一刻的样子，用户会以为坏了。
     */
    @Test
    fun discoverPageOffersRefreshForRecommendations() {
        val controller = Robolectric.buildActivity(LibraryActivity::class.java).setup()
        val a = controller.get()
        drain()

        a.switchTab(LibraryActivity.TAB_DISCOVER)
        drain()

        val box = a.tabBoxForTest(LibraryActivity.TAB_DISCOVER)
        assertTrue(
            "发现页缺少「换一批」—— 页面复用之后推荐流就没有刷新出口了",
            containsText(box, "换一批"),
        )

        controller.pause().stop().destroy()
    }

    /** 递归收集视图里全部 TextView 文字（页面是代码搭的，没有 id 可查） */
    private fun collectTexts(v: android.view.View, out: MutableList<String>) {
        if (v is android.widget.TextView) {
            v.text?.toString()?.let { out += it }
        } else if (v is android.view.ViewGroup) {
            for (i in 0 until v.childCount) collectTexts(v.getChildAt(i), out)
        }
    }

    /**
     * 译文缓存行的体积文案：不足 1 MB 也要落到 KB 档，不能被整数除法压成「0 MB」。
     *
     * 原先 `kb / 1024` 取整，几百 KB 的缓存会显示「0 MB」，确认框里同样写「约 0 MB」，
     * 用户没法判断到底占了多少空间。这里造两本各 2 KB 的译文，钉死行内文案走 KB。
     */
    @Test
    fun translateCacheSizeShowsKbInsteadOfZeroMb() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val root = java.io.File(ctx.filesDir, "translate")
        root.deleteRecursively()

        val bookA = java.io.File(root, "smoke_tr_a").apply { mkdirs() }
        java.io.File(bookA, "0.jpg").writeBytes(ByteArray(2048))
        val bookB = java.io.File(root, "smoke_tr_b").apply { mkdirs() }
        java.io.File(bookB, "0.jpg").writeBytes(ByteArray(2048))

        val controller = Robolectric.buildActivity(LibraryActivity::class.java).setup()
        val a = controller.get()
        drain()

        a.switchTab(LibraryActivity.TAB_SETTINGS)
        drain()

        val box = a.tabBoxForTest(LibraryActivity.TAB_SETTINGS)
        val texts = mutableListOf<String>()
        collectTexts(box, texts)
        val row = texts.firstOrNull { it.matches(Regex("^\\d+ 本 · 约 .+")) }
        assertTrue("设置页找不到「清除全部译文」行", row != null)
        assertTrue("体积应落到 KB 档，实际: [$row]", row!!.contains("KB"))
        assertTrue("不该出现整数除法压出的 0 MB: [$row]", !row.contains("0 MB"))

        controller.pause().stop().destroy()
    }

    /**
     * 离线预增强占用的体积文案：不足 1 MB 也要落到 KB/B 档，不能被手写 MB 格式压成「0.0 MB」。
     *
     * 原先行内占用与清除后释放两处都手写 `%.1f MB`，几百 KB 的产物会显示「0.0 MB」，
     * 与订阅缓存、译文缓存等其它行的 `Fmt.bytes` 分级口径不一致。这里造 2 KB 产物，
     * 钉死回填文案走 KB。
     */
    @Test
    fun offlineEnhanceSizeShowsKbInsteadOfZeroMb() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val root = java.io.File(ctx.filesDir, "offline")
        root.deleteRecursively()
        java.io.File(root, "smoke_enh/L0/0.jpg").apply { parentFile?.mkdirs() }
            .writeBytes(ByteArray(2048))

        val controller = Robolectric.buildActivity(LibraryActivity::class.java).setup()
        val a = controller.get()
        drain()

        a.switchTab(LibraryActivity.TAB_SETTINGS)
        drain()
        // 占用体积在 IO 线程回填，给本地目录遍历留一点时间（既有测试也有 sleep 兜底先例）
        Thread.sleep(150)
        drain()

        val box = a.tabBoxForTest(LibraryActivity.TAB_SETTINGS)
        val texts = mutableListOf<String>()
        collectTexts(box, texts)
        val row = texts.firstOrNull { it.startsWith("当前占用 ") }
        assertTrue("设置页找不到「清除离线预增强」行", row != null)
        assertTrue("体积应落到 KB 档，实际: [$row]", row!!.contains("KB"))
        assertTrue("不该出现手写 MB 压出的 0.0 MB: [$row]", !row.contains("0.0 MB"))

        controller.pause().stop().destroy()
    }

    /**
     * 进度行在页数未知（pageCount <= 0）时不能拼出 `/0` 分母。
     *
     * 原先 `读到 $readPage/${e.pageCount} 页` 会把页数统计失败的副本显示成「读到 5/0 页」，
     * 与书架角标、继续阅读横幅（页数未知时省略分母）口径不一致。纯函数直接钉文案。
     */
    @Test
    fun progressLineUnknownPageCountOmitsFraction() {
        val line = Pages.progressLine(readPage = 5, pageCount = 0, ago = "刚刚")
        assertEquals("读到 5 页（0%）· 刚刚", line)
        assertTrue("不该出现 /0 分母", !line.contains("/0"))
    }

    @Test
    fun progressLineKnownPageCountShowsFraction() {
        val line = Pages.progressLine(readPage = 5, pageCount = 20, ago = "12 分钟前")
        assertEquals("读到 5/20 页（25%）· 12 分钟前", line)
    }

    @Test
    fun progressLineStaleProgressClampsPercentTo100() {
        // 陈旧进度（读到的页号比当前页数还大）不能显示成 125%。
        val line = Pages.progressLine(readPage = 10, pageCount = 8, ago = "刚刚")
        assertEquals("读到 10/8 页（100%）· 刚刚", line)
    }

    @Test
    fun progressLineUnreadShowsNotOpened() {
        val line = Pages.progressLine(readPage = 0, pageCount = 20, ago = "刚刚")
        assertEquals("未读 · 打开过 刚刚", line)
    }

    @Test
    fun metaLineKnownCountShowsPagesBytesAndPct() {
        val line = Pages.metaLine(pageCount = 12, bytes = 2048, pctText = "占 12%")
        assertEquals("12 页 · 2 KB · 占 12%", line)
    }

    @Test
    fun metaLineUnknownPageCountOmitsPageSegment() {
        val line = Pages.metaLine(pageCount = 0, bytes = 2048, pctText = "占 0%")
        assertEquals("2 KB · 占 0%", line)
        assertTrue("不该出现 0 页", !line.contains("0 页"))
    }

    @Test
    fun metaLineZeroBytesShowsBytesUnit() {
        val line = Pages.metaLine(pageCount = 5, bytes = 0, pctText = "")
        assertEquals("5 页 · 0 B", line)
    }

    @Test
    fun healthEntryLabelKnownPageCountShowsPages() {
        assertEquals("「本子甲」（12 页）", Pages.healthEntryLabel("本子甲", 12))
    }

    @Test
    fun healthEntryLabelUnknownPageCountOmitsPageSegment() {
        val zero = Pages.healthEntryLabel("本子乙", 0)
        assertEquals("「本子乙」", zero)
        assertTrue("页数未知时不该出现 0 页", !zero.contains("0 页"))
        assertEquals("「本子丙」", Pages.healthEntryLabel("本子丙", -1))
    }

    @Test
    fun healthEntryLabelBlankTitleFallsBackToUntitled() {
        assertEquals("「未命名」", Pages.healthEntryLabel("", 0))
        assertEquals("「未命名」（12 页）", Pages.healthEntryLabel("   ", 12))
    }

    /** 递归找某个文字（页面是代码搭的，没有 id 可查） */
    private fun containsText(v: android.view.View, s: String): Boolean {
        if (v is android.widget.TextView && v.text?.toString() == s) return true
        if (v is android.view.ViewGroup) {
            for (i in 0 until v.childCount) {
                if (containsText(v.getChildAt(i), s)) return true
            }
        }
        return false
    }

    /** 阅读器设置页（`ReaderPrefsActivity`）也要能起来 —— 它复用同一套 UiKit 行构件 */
    @Test
    fun readerPrefsActivityBuilds() {
        val controller = Robolectric.buildActivity(ReaderPrefsActivity::class.java).setup()
        drain()
        controller.pause().stop().destroy()
    }
}
