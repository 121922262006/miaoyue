package com.dsh.comic

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 「恢复默认阅读设置」的行为测试（Robolectric）。
 *
 * 实现是**删键回归默认**（不挨个写默认值），最大的风险是**键清单漏一个** ——
 * 漏了就是"恢复了但那项还是旧值"，静默错。这里把每类（模式/方向/画面/操作/屏幕）
 * 至少钉一项，加上书级覆盖层的清理与「深色主题不被波及」的边界。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReaderSettingsResetTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()

    /**
     * 每个用例都从「不在任何书里」开始。
     *
     * 原来只靠 [resetClearsBookOverrideLayerToo] 自己在末尾复位作用域 ——
     * 那条用例一旦断言失败（正是它该失败的时候），作用域就留在 bookA，
     * 后面所有用例都会带着本书覆盖层跑，报出一堆与真实原因无关的失败。
     * 而 `Prefs` 的作用域是**进程级静态字段**，Robolectric 不会替你清。
     */
    @Before
    fun resetScope() {
        Prefs.setReaderScope(null)
    }

    @After
    fun clearScope() {
        Prefs.setReaderScope(null)
    }

    /** 把一大批设置拨成"明显非默认"，模拟用户调乱后的状态。 */
    private fun messUp() {
        Prefs.setContinuous(ctx, true)
        Prefs.setDualPage(ctx, true)
        Prefs.setDirMode(ctx, 2)
        Prefs.setRtl(ctx, true)
        Prefs.setFitMode(ctx, 3)
        Prefs.setSliceCount(ctx, 4)
        Prefs.setCropBorders(ctx, true)
        Prefs.setSuperResLevel(ctx, SuperRes.LEVEL_GPU)
        Prefs.setTapZone(ctx, 5)
        Prefs.setDimLevel(ctx, 5)
        Prefs.setReaderBrightnessOverride(ctx, 60)
        Prefs.setEinkGray(ctx, true)
        Prefs.setLongStripPadDp(ctx, 24)
        Prefs.setVolKeyPage(ctx, true)
        Prefs.setKeepScreenOn(ctx, false)
        Prefs.setReaderOrientation(ctx, OrientationLock.LANDSCAPE)
        Prefs.setSeamlessScroll(ctx, false)
        Prefs.setAutoWebtoon(ctx, false)
        Prefs.setAutoPageTurnLevel(ctx, 3)
        Prefs.setResolution(ctx, 3)
        Prefs.setDarkMode(ctx, 1)
    }

    @Test
    fun resetRestoresDefaultsAcrossAllCategories() {
        messUp()
        Prefs.resetReadingSettings(ctx)
        // 模式
        assertFalse(Prefs.continuous(ctx))
        assertFalse(Prefs.dualPage(ctx))
        assertEquals(0, Prefs.dirMode(ctx))
        assertFalse(Prefs.rtl(ctx))
        // 画面
        assertEquals(0, Prefs.fitMode(ctx))
        assertEquals(0, Prefs.sliceCount(ctx))
        assertFalse(Prefs.cropBorders(ctx))
        assertEquals(SuperRes.DEFAULT_LEVEL, Prefs.superResLevel(ctx))
        assertEquals(1, Prefs.resolution(ctx))
        assertTrue(Prefs.seamlessScroll(ctx))     // 默认开（页间贴合）
        // 操作
        assertEquals(0, Prefs.tapZone(ctx))
        assertFalse(Prefs.volKeyPage(ctx))
        // 方向：恢复默认回到跟随系统（纯全局键，不走书级覆写）
        assertEquals(OrientationLock.FOLLOW, Prefs.readerOrientation(ctx))
        // 屏幕
        assertEquals(0, Prefs.dimLevel(ctx))
        assertEquals(-1, Prefs.readerBrightnessOverride(ctx))
        assertFalse(Prefs.einkGray(ctx))
        assertTrue(Prefs.keepScreenOn(ctx))
        // 条漫相关
        assertEquals(0, Prefs.longStripPadDp(ctx))
        assertTrue(Prefs.autoWebtoon(ctx))
        // R104：自动翻页间隔恢复默认关闭
        assertEquals(0, Prefs.autoPageTurnLevel(ctx))
    }

    @Test
    fun resetKeepsDarkThemeAndNonReadingKeys() {
        messUp()
        Prefs.resetReadingSettings(ctx)
        // dark_mode 同时驱动整个 App 主题，绝不能被"恢复阅读设置"翻掉
        assertEquals(1, Prefs.darkMode(ctx))
    }

    @Test
    fun resetClearsBookOverrideLayerToo() {
        Prefs.setReaderScope("bookA")
        Prefs.setBookOverride(ctx, true)
        Prefs.setFitMode(ctx, 2)   // 书级覆盖开着 → 写进 bk_bookA_fit
        assertTrue(Prefs.bookOverrideOn(ctx))
        assertEquals(2, Prefs.fitMode(ctx))

        Prefs.resetReadingSettings(ctx)
        // 覆盖开关本身也被清：这本书完全回到默认（恢复默认 = 显式销毁，不留守眠值）
        assertFalse(Prefs.bookOverrideOn(ctx))
        assertEquals(0, Prefs.fitMode(ctx))

        Prefs.setReaderScope(null)
    }

    /**
     * 状态栏 / 指示栏是纯全局键（不在本书覆盖播种清单里，getter 直读裸 SP）。
     * 漏进删除清单时表现为"恢复了但工具栏显隐还是旧值"，这里钉住两个默认值：
     * 状态栏默认关、指示栏默认开。
     */
    @Test
    fun resetClearsStatusBarAndIndicatorPrefs() {
        Prefs.setShowStatusBar(ctx, true)
        Prefs.setShowIndicator(ctx, false)
        Prefs.resetReadingSettings(ctx)
        assertFalse("状态栏恢复默认（关）", Prefs.showStatusBar(ctx))
        assertTrue("指示栏恢复默认（开）", Prefs.showIndicator(ctx))
    }

    /**
     * 「页间贴合」「适宽不裁」也走书级覆盖层（setBoolSetting 落 bk_*）：漏在删除清单外的话，
     * 重置时覆盖开关被删了看不出来，但用户重新打开本书覆盖就会读回旧值。
     */
    @Test
    fun resetClearsBookLayerSeamlessAndFitNoCrop() {
        Prefs.setReaderScope("bookB")
        Prefs.setBookOverride(ctx, true)
        Prefs.setSeamlessScroll(ctx, false)
        Prefs.setFitWidthNoCrop(ctx, false)
        assertEquals(false, Prefs.seamlessScroll(ctx))
        assertEquals(false, Prefs.fitWidthNoCrop(ctx))

        Prefs.resetReadingSettings(ctx)
        // 重新打开本书覆盖：若 bk_*_seamless / bk_*_fitnocrop 漏删，这里会读回旧值 false
        Prefs.setBookOverride(ctx, true)
        assertTrue("页间贴合恢复默认（开）", Prefs.seamlessScroll(ctx))
        assertTrue("适宽不裁恢复默认（开）", Prefs.fitWidthNoCrop(ctx))
        Prefs.setReaderScope(null)
    }}
