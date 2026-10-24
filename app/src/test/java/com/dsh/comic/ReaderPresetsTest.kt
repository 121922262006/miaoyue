package com.dsh.comic

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 「按读者习惯」一键预设的行为测试（Robolectric：Prefs 落 SharedPreferences）。
 *
 * 预设是"一键改一批设置"——写错一个键，用户点「条漫」却得到页漫配置，
 * 而且是**静默写错**（没有任何报错路径），只能靠测试钉住每个档的关键结果。
 * 引导弹层/设置页只负责触发，写什么全在这里，所以测这里就够了。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReaderPresetsTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun titlesAndDescsStayInSync() {
        assertEquals(4, ReaderPresets.TITLES.size)
        assertEquals(ReaderPresets.TITLES.size, ReaderPresets.DESCS.size)
    }

    @Test
    fun webtoonPresetIsSeamlessVscroll() {
        ReaderPresets.apply(ctx, ReaderPresets.WEBTOON)
        assertTrue(Prefs.continuous(ctx))
        assertFalse(Prefs.dualPage(ctx))
        assertEquals(1, Prefs.fitMode(ctx))            // 适宽
        assertTrue(Prefs.seamlessScroll(ctx))          // 页间贴合（无黑幕的关键）
        assertTrue(Prefs.autoWebtoon(ctx))
        assertEquals(8, Prefs.longStripPadDp(ctx))
    }

    @Test
    fun mangaPresetIsPageModeRightToLeft() {
        ReaderPresets.apply(ctx, ReaderPresets.MANGA_RTL)
        assertFalse(Prefs.continuous(ctx))
        assertFalse(Prefs.dualPage(ctx))
        assertEquals(2, Prefs.dirMode(ctx))            // 右 → 左
        assertTrue(Prefs.rtl(ctx))
        assertEquals(0, Prefs.fitMode(ctx))            // 整页
    }

    @Test
    fun comicPresetIsPageModeLeftToRight() {
        ReaderPresets.apply(ctx, ReaderPresets.COMIC_LTR)
        assertFalse(Prefs.continuous(ctx))
        assertEquals(1, Prefs.dirMode(ctx))            // 左 → 右
        assertFalse(Prefs.rtl(ctx))
        assertEquals(0, Prefs.fitMode(ctx))
    }

    @Test
    fun einkPresetGreysAndSavesWithoutTouchingReadingMode() {
        // 先给一个"非默认"的阅读模式，证明墨水屏预设不动它
        Prefs.setContinuous(ctx, true)
        ReaderPresets.apply(ctx, ReaderPresets.EINK)
        assertEquals(2, Prefs.einkRefresh(ctx))        // 每 3 页全刷
        assertTrue(Prefs.einkGray(ctx))
        assertEquals(0, Prefs.resolution(ctx))         // 省流量
        assertEquals(SuperRes.LEVEL_OFF, Prefs.superResLevel(ctx))
        assertEquals(0, Prefs.dimLevel(ctx))
        assertFalse(Prefs.keepScreenOn(ctx))
        assertTrue(Prefs.continuous(ctx))              // 阅读模式保持原样
    }

    @Test
    fun matchingReflectsExactlyAppliedPreset() {
        // 初始（未应用任何预设）：不匹配任何档
        assertEquals(-1, ReaderPresets.matching(ctx))
        // 应用条漫 → 完全一致 → 命中
        ReaderPresets.apply(ctx, ReaderPresets.WEBTOON)
        assertEquals(ReaderPresets.WEBTOON, ReaderPresets.matching(ctx))
        // 改动任意一项（长条留白 8 → 0）→ 立刻脱配
        Prefs.setLongStripPadDp(ctx, 0)
        assertEquals(-1, ReaderPresets.matching(ctx))
    }

    @Test
    fun matchingPrefersContentHabitOverDevicePreset() {
        // "条漫 + 墨水屏参数"是合法组合：内容习惯优先命中，墨水屏不抢角标
        ReaderPresets.apply(ctx, ReaderPresets.WEBTOON)
        Prefs.setEinkGray(ctx, true)
        Prefs.setResolution(ctx, 0)
        Prefs.setEinkRefresh(ctx, 2)
        Prefs.setSuperResLevel(ctx, SuperRes.LEVEL_OFF)
        assertEquals(ReaderPresets.WEBTOON, ReaderPresets.matching(ctx))
    }
}
