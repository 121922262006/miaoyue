package com.dsh.comic

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * `SyncEngine.titleResolver` 的 Context 路径测试（Robolectric）。
 *
 * ★ 为什么需要：
 *   它是"进度键 → 展示用标题"的唯一入口，被同步冲突弹窗依赖。
 *   原实现**收着 `ctx` 却从不读它**，直接返回文件名末段 ——
 *   参数留在那里就是在暗示"我该读点什么"，而 doc 又写着"优先刮削到的显示标题"。
 *   纯 JVM 单测跑不了 `ShelfMeta`（要 `filesDir`），所以这个"读了没有"
 *   一直没人验。本文件正面钉住三档优先级。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SyncEngineTitleResolverTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        File(ctx.filesDir, "shelf_meta.json").delete()
    }

    /** ★ 有刮削标题 → 必须用它（这就是原来失效的那条路径） */
    @Test
    fun prefersScrapedTitleFromShelfMeta() {
        ShelfMeta.put(ctx, "primary:Comics/sr_small_400x600.cbz", ShelfMeta.Meta(title = "浪客剑心"))
        val title = SyncEngine.titleResolver(ctx)("primary:Comics/sr_small_400x600.cbz")
        assertEquals("应优先用刮削来的正式书名", "浪客剑心", title)
    }

    /** 没有刮削标题 → 退回文件名末段（不能崩、不能返回空） */
    @Test
    fun fallsBackToFilenameWhenNoScrapedTitle() {
        val title = SyncEngine.titleResolver(ctx)("primary:Comics/浪客剑心.cbz")
        assertEquals("浪客剑心", title)
    }

    /** 有合集/标签、但没有刮削标题 → 仍走文件名兜底（别把合集名当书名） */
    @Test
    fun collectionOnlyDoesNotBecomeTitle() {
        ShelfMeta.put(ctx, "k.cbz", ShelfMeta.Meta(collection = "热血", tags = listOf("日漫")))
        assertEquals("k", SyncEngine.titleResolver(ctx)("k.cbz"))
    }

    /** 空 key / 怪 key 不该抛异常（同步数据可能来自别的设备） */
    @Test
    fun weirdKeysDoNotThrow() {
        val f = SyncEngine.titleResolver(ctx)
        assertEquals("", f(""))
        assertEquals("noext", f("noext"))
        assertEquals("deep", f("a/b/c/deep.cbz"))
    }

    /** 返回的闭包可复用（`sync` 会对每本书调一次） */
    @Test
    fun resolverIsReusableAcrossKeys() {
        ShelfMeta.put(ctx, "primary:Comics/a.cbz", ShelfMeta.Meta(title = "甲书"))
        val f = SyncEngine.titleResolver(ctx)
        assertEquals("甲书", f("primary:Comics/a.cbz"))
        assertEquals("b", f("primary:Comics/b.cbz"))
        assertEquals("甲书", f("primary:Comics/a.cbz"))
    }
}
