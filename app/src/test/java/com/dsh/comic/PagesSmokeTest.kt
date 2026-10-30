package com.dsh.comic

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
 * `docs/交接-20261025-UI细节修复.md` §11.4 的教训：截图审计覆盖不到交互，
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

    /** 阅读器设置页（`ReaderPrefsActivity`）也要能起来 —— 它复用同一套 UiKit 行构件 */
    @Test
    fun readerPrefsActivityBuilds() {
        val controller = Robolectric.buildActivity(ReaderPrefsActivity::class.java).setup()
        drain()
        controller.pause().stop().destroy()
    }
}
