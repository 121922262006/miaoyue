package com.dsh.comic

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R77 / C-06：页面布局键（[Prefs.pageLayout]）的 Robolectric 测试：
 * 旧 `dual` 布尔迁移、书级覆盖播种 / 隔离 / 休眠恢复、脏值钳制、恢复阅读设置清理。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PageLayoutPrefsTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences("comic_reader", Context.MODE_PRIVATE).edit().clear().commit()
        Prefs.setReaderScope(null)
    }

    @Test
    fun defaultIsSingle() {
        assertEquals(PageLayout.SINGLE, Prefs.pageLayout(ctx))
    }

    @Test
    fun legacyDualFlagMigratesToDouble() {
        // 旧版没有 reader_page_layout：dual 开着的老「横向连续」书应迁移为双页
        Prefs.setDualPage(ctx, true)
        assertEquals(PageLayout.DOUBLE, Prefs.pageLayout(ctx))
        // 写新键后以新键为准（旧 bool 不再决定）
        Prefs.setPageLayout(ctx, PageLayout.AUTO)
        assertEquals(PageLayout.AUTO, Prefs.pageLayout(ctx))
        Prefs.setPageLayout(ctx, PageLayout.SINGLE)
        assertEquals(PageLayout.SINGLE, Prefs.pageLayout(ctx))
    }

    @Test
    fun bookOverrideIsolatesLayoutFromGlobal() {
        Prefs.setPageLayout(ctx, PageLayout.AUTO)
        Prefs.setReaderScope("书甲")
        Prefs.setBookOverride(ctx, true)
        assertEquals("开启覆盖应从全局播种 AUTO", PageLayout.AUTO, Prefs.pageLayout(ctx))

        Prefs.setPageLayout(ctx, PageLayout.DOUBLE)
        assertEquals(PageLayout.DOUBLE, Prefs.pageLayout(ctx))

        Prefs.setReaderScope(null)
        assertEquals("全局不该被本书改动污染", PageLayout.AUTO, Prefs.pageLayout(ctx))
    }

    @Test
    fun overrideOffFallsBackToGlobalAndRestoresDormantValue() {
        Prefs.setPageLayout(ctx, PageLayout.SINGLE)
        Prefs.setReaderScope("书乙")
        Prefs.setBookOverride(ctx, true)
        Prefs.setPageLayout(ctx, PageLayout.DOUBLE)

        Prefs.setBookOverride(ctx, false)
        assertEquals("关闭覆盖后读全局", PageLayout.SINGLE, Prefs.pageLayout(ctx))

        Prefs.setBookOverride(ctx, true)
        assertEquals("重新打开恢复本书休眠值", PageLayout.DOUBLE, Prefs.pageLayout(ctx))
    }

    @Test
    fun legacyBookWithDualOnStaysDoubleAfterOverrideOn() {
        // 老书：全局 dual=true、无 page_layout；开本书覆盖后播种 -1 → 仍回落到本书 dual（true）
        Prefs.setDualPage(ctx, true)
        Prefs.setReaderScope("书丙")
        Prefs.setBookOverride(ctx, true)
        assertEquals(PageLayout.DOUBLE, Prefs.pageLayout(ctx))
    }

    @Test
    fun dirtyStoredValueIsSanitized() {
        ctx.getSharedPreferences("comic_reader", Context.MODE_PRIVATE).edit()
            .putInt("reader_page_layout", 99).commit()
        assertEquals(PageLayout.SINGLE, Prefs.pageLayout(ctx))
        // 写入同样钳制
        Prefs.setPageLayout(ctx, -5)
        assertEquals(PageLayout.SINGLE, Prefs.pageLayout(ctx))
    }

    @Test
    fun resetReadingSettingsClearsLayoutBothScopes() {
        Prefs.setPageLayout(ctx, PageLayout.AUTO)
        Prefs.setDualPage(ctx, true)
        Prefs.setReaderScope("书丁")
        Prefs.setBookOverride(ctx, true)
        Prefs.setPageLayout(ctx, PageLayout.DOUBLE)

        Prefs.resetReadingSettings(ctx)
        assertEquals("全局清回默认（dual 也清了 → 单页）", PageLayout.SINGLE, Prefs.pageLayout(ctx))
        Prefs.setReaderScope("书丁")
        assertEquals("本书覆盖的 pagelayout 也清掉 → 回落全局", PageLayout.SINGLE, Prefs.pageLayout(ctx))
    }
}
