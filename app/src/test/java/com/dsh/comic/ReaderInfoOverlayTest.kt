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
 * R81 / C-12：阅读信息浮层偏好（[Prefs.readerInfoConfig] 等）与浮层视图 [ReaderInfoOverlayView] 的 Robolectric 测试：
 * 默认关闭、各字段持久化与越界钳制、备份核对清单登记、视图按配置渲染且不拦截触摸。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReaderInfoOverlayTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences("comic_reader", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun defaultsAreOffWithAllItemsOnAndReasonableStyle() {
        val c = Prefs.readerInfoConfig(ctx)
        assertFalse(c.enabled)
        assertFalse(c.active())
        assertTrue(c.clock && c.battery && c.chapter && c.page)
        assertEquals(ReaderInfoSettings.DEFAULT_FONT_SP, c.fontSizeSp)
        assertEquals(ReaderInfoSettings.DEFAULT_STROKE_DP, c.strokeDp)
        assertEquals(ReaderInfoSettings.DEFAULT_COLOR_INDEX, c.colorIndex)
        assertEquals(ReaderInfoSettings.DEFAULT_MARGIN_DP, c.marginDp)
        assertEquals(ReaderInfoSettings.DEFAULT_CORNER, c.corner)
    }

    @Test
    fun settersPersistAndClampOutOfRange() {
        Prefs.setReaderInfoEnabled(ctx, true)
        Prefs.setReaderInfoClock(ctx, false)
        Prefs.setReaderInfoBattery(ctx, false)
        Prefs.setReaderInfoChapter(ctx, false)
        Prefs.setReaderInfoPage(ctx, false)
        Prefs.setReaderInfoFontSp(ctx, 999)
        Prefs.setReaderInfoStrokeDp(ctx, 99)
        Prefs.setReaderInfoColor(ctx, 99)
        Prefs.setReaderInfoMarginDp(ctx, 999)
        Prefs.setReaderInfoCorner(ctx, 99)
        val c = Prefs.readerInfoConfig(ctx)
        assertTrue(c.enabled)
        assertFalse(c.active())
        assertFalse(c.clock || c.battery || c.chapter || c.page)
        assertEquals(ReaderInfoSettings.FONT_MAX_SP, c.fontSizeSp)
        assertEquals(ReaderInfoSettings.STROKE_MAX_DP, c.strokeDp)
        assertEquals(ReaderInfoSettings.COLOR_VALUES.size - 1, c.colorIndex)
        assertEquals(ReaderInfoSettings.MARGIN_MAX_DP, c.marginDp)
        assertEquals(3, c.corner)
    }

    @Test
    fun badStoredValuesAreClampedOnRead() {
        ctx.getSharedPreferences("comic_reader", Context.MODE_PRIVATE).edit()
            .putInt("reader_info_font_sp", -5)
            .putInt("reader_info_stroke_dp", -1)
            .putInt("reader_info_color", -3)
            .putInt("reader_info_margin_dp", -2)
            .putInt("reader_info_corner", -9)
            .commit()
        val c = Prefs.readerInfoConfig(ctx)
        assertEquals(ReaderInfoSettings.FONT_MIN_SP, c.fontSizeSp)
        assertEquals(0, c.strokeDp)
        assertEquals(0, c.colorIndex)
        assertEquals(0, c.marginDp)
        assertEquals(0, c.corner)
    }

    @Test
    fun allTenKeysRegisteredInBackupWhitelist() {
        val keys = listOf(
            "reader_info_enabled", "reader_info_clock", "reader_info_battery",
            "reader_info_chapter", "reader_info_page", "reader_info_font_sp",
            "reader_info_stroke_dp", "reader_info_color", "reader_info_margin_dp",
            "reader_info_corner",
        )
        for (k in keys) assertTrue("缺少备份登记: $k", k in Backup.ALL_GLOBAL_PREFS_KEYS)
    }

    @Test
    fun overlayBindsLinesWithConfiguredStyleAndNoTouchInterception() {
        val cfg = ReaderInfoConfig(
            enabled = true, fontSizeSp = 20, strokeDp = 2, colorIndex = 2, marginDp = 16, corner = 3,
        )
        val ov = ReaderInfoOverlayView(ctx)
        assertFalse(ov.isClickable)
        assertFalse(ov.isFocusable)
        ov.bind(cfg, listOf("08:00", "86%", "第 2 话 · 出发", "3–4 / 51"), 2f)
        assertEquals(4, ov.childCount)
        val first = ov.getChildAt(0) as android.widget.TextView
        assertEquals("08:00", first.text.toString())
        assertEquals(cfg.colorArgb(), first.currentTextColor)
        val expectPx = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, 20f, ctx.resources.displayMetrics)
        assertEquals(expectPx, first.textSize, 0.01f)
        assertTrue(first.shadowRadius > 0f)
        assertEquals((ov.getChildAt(1).layoutParams as android.widget.LinearLayout.LayoutParams).topMargin, 4)
        // 触摸事件不消费（返回 false，不拦截下层阅读手势）
        val ev = android.view.MotionEvent.obtain(0L, 0L, android.view.MotionEvent.ACTION_DOWN, 1f, 1f, 0)
        assertFalse(ov.dispatchTouchEvent(ev))
        ev.recycle()
    }

    @Test
    fun overlayClearsChildrenWhenNoLinesAndClearsShadowAtZeroStroke() {
        val ov = ReaderInfoOverlayView(ctx)
        ov.bind(ReaderInfoConfig(enabled = true, strokeDp = 0), listOf("08:00"), 2f)
        assertEquals(1, ov.childCount)
        assertEquals(0f, (ov.getChildAt(0) as android.widget.TextView).shadowRadius, 0.001f)
        ov.bind(ReaderInfoConfig(enabled = true), emptyList(), 2f)
        assertEquals(0, ov.childCount)
    }
}
