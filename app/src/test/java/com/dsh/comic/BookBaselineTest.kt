package com.dsh.comic

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R82 / C-14：首次进书自动快照基线（[Prefs.maybeSeedBaseline]）Robolectric 测试：
 * 默认关不改旧行为；开启后首开快照全局并自动开启本书覆盖、全局改动不回溯；
 * 已关闭覆盖 / 休眠值不被自动重新开启；恢复默认后重新快照；备份白名单登记。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BookBaselineTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences("comic_reader", Context.MODE_PRIVATE).edit().clear().commit()
        Prefs.setReaderScope(null)
    }

    private fun stored(key: String): Boolean =
        ctx.getSharedPreferences("comic_reader", Context.MODE_PRIVATE).contains(key)

    @Test
    fun defaultOffKeepsLegacyBehaviour() {
        assertFalse(Prefs.baselineOnOpen(ctx))
        Prefs.setFitMode(ctx, 2)
        Prefs.setReaderScope("书甲")
        Prefs.maybeSeedBaseline(ctx)
        assertFalse("默认关不应自动开启覆盖", Prefs.bookOverrideOn(ctx))
        assertFalse(stored("bk_书甲_fit"))
        assertFalse(stored("bk_书甲_baseline"))
        assertEquals(2, Prefs.fitMode(ctx))
    }

    @Test
    fun baselineSeedRequiresScope() {
        Prefs.setBaselineOnOpen(ctx, true)
        Prefs.setReaderScope(null)
        Prefs.maybeSeedBaseline(ctx) // 不崩、不写任何键
        assertFalse(stored("bk_null_baseline"))
    }

    @Test
    fun firstOpenSnapshotsGlobalAndLaterGlobalChangesDoNotApply() {
        Prefs.setBaselineOnOpen(ctx, true)
        Prefs.setFitMode(ctx, 3)
        Prefs.setPageLayout(ctx, PageLayout.AUTO)
        Prefs.setReaderScope("书甲")
        Prefs.maybeSeedBaseline(ctx)
        assertTrue("首次进书应自动开覆盖", Prefs.bookOverrideOn(ctx))
        assertTrue(stored("bk_书甲_baseline"))
        assertEquals(3, Prefs.fitMode(ctx))
        assertEquals(PageLayout.AUTO, Prefs.pageLayout(ctx))

        // 全局改设置：已快照的书不受影响
        Prefs.setReaderScope(null)
        Prefs.setFitMode(ctx, 1)
        Prefs.setPageLayout(ctx, PageLayout.DOUBLE)
        Prefs.setReaderScope("书甲")
        Prefs.maybeSeedBaseline(ctx) // 已有基线 → 幂等
        assertEquals(3, Prefs.fitMode(ctx))
        assertEquals(PageLayout.AUTO, Prefs.pageLayout(ctx))

        // 没打开过的新书按当时全局值快照
        Prefs.setReaderScope("书乙")
        Prefs.maybeSeedBaseline(ctx)
        assertTrue(Prefs.bookOverrideOn(ctx))
        assertEquals(1, Prefs.fitMode(ctx))
        assertEquals(PageLayout.DOUBLE, Prefs.pageLayout(ctx))
    }

    @Test
    fun userTurnedOffOverrideIsNotReEnabledOnNextOpen() {
        Prefs.setBaselineOnOpen(ctx, true)
        Prefs.setFitMode(ctx, 2)
        Prefs.setReaderScope("书丙")
        Prefs.maybeSeedBaseline(ctx)
        assertTrue(Prefs.bookOverrideOn(ctx))
        Prefs.setFitMode(ctx, 1) // 本书改成 1
        Prefs.setBookOverride(ctx, false) // 用户手动关掉覆盖 → 跟随全局
        assertEquals(2, Prefs.fitMode(ctx))

        Prefs.setReaderScope(null)
        Prefs.setFitMode(ctx, 0)
        Prefs.setReaderScope("书丙")
        Prefs.maybeSeedBaseline(ctx) // 已有基线标记 → 不再自动开
        assertFalse("手动关覆盖后不应被自动重新开启", Prefs.bookOverrideOn(ctx))
        assertEquals("跟随当前全局", 0, Prefs.fitMode(ctx))

        Prefs.setBookOverride(ctx, true) // 手动再开 → 恢复休眠值 1
        assertEquals(1, Prefs.fitMode(ctx))
    }

    @Test
    fun dormantBookValuesWithoutBaselineAreRespectedAndOnlyFlagged() {
        // 开关开启前已有休眠覆盖值的书：不自动打开覆盖、不覆盖休眠值，只补基线标记
        Prefs.setFitMode(ctx, 1)
        Prefs.setReaderScope("书丁")
        Prefs.setBookOverride(ctx, true)
        Prefs.setFitMode(ctx, 2)
        Prefs.setBookOverride(ctx, false)
        Prefs.setReaderScope(null)

        Prefs.setBaselineOnOpen(ctx, true)
        Prefs.setReaderScope("书丁")
        Prefs.maybeSeedBaseline(ctx)
        assertFalse(Prefs.bookOverrideOn(ctx))
        assertEquals(1, Prefs.fitMode(ctx))
        assertTrue(stored("bk_书丁_baseline"))
        Prefs.setBookOverride(ctx, true)
        assertEquals("休眠值原样保留", 2, Prefs.fitMode(ctx))
    }

    @Test
    fun resetReadingSettingsClearsBaselineAndResnapshotsCurrentGlobal() {
        Prefs.setBaselineOnOpen(ctx, true)
        Prefs.setFitMode(ctx, 3)
        Prefs.setReaderScope("书戊")
        Prefs.maybeSeedBaseline(ctx)
        assertTrue(Prefs.bookOverrideOn(ctx))

        Prefs.resetReadingSettings(ctx)
        assertFalse(Prefs.bookOverrideOn(ctx))
        assertFalse(stored("bk_书戊_baseline"))

        // 全局已恢复默认（fit = 0），重新进书按当前全局再快照
        Prefs.setReaderScope("书戊")
        Prefs.maybeSeedBaseline(ctx)
        assertTrue(Prefs.bookOverrideOn(ctx))
        assertEquals(0, Prefs.fitMode(ctx))
        assertTrue(stored("bk_书戊_baseline"))
    }

    @Test
    fun switchPersistsAndIsRegisteredInBackup() {
        Prefs.setBaselineOnOpen(ctx, true)
        assertTrue(Prefs.baselineOnOpen(ctx))
        Prefs.setBaselineOnOpen(ctx, false)
        assertFalse(Prefs.baselineOnOpen(ctx))
        assertTrue("reader_baseline_on_open" in Backup.ALL_GLOBAL_PREFS_KEYS)
    }
}
