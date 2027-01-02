package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ReaderBrightness] 取值口径的纯 JVM 用例：跟随系统判定、百分比→浮点换算与钳位。
 */
class ReaderBrightnessTest {

    @Test
    fun followSystemDetectsNegative() {
        assertTrue("默认 -1 应为跟随系统", ReaderBrightness.followSystem(-1))
        assertTrue("负值旧残留也按未覆盖处理", ReaderBrightness.followSystem(-7))
        assertFalse("0 是有效覆盖亮度", ReaderBrightness.followSystem(0))
        assertFalse("100 是有效覆盖亮度", ReaderBrightness.followSystem(100))
    }

    @Test
    fun floatFromPctMapsNormalRange() {
        assertEquals(1f, ReaderBrightness.floatFromPct(100), 0f)
        assertEquals(0.5f, ReaderBrightness.floatFromPct(50), 0f)
        assertEquals(0.55f, ReaderBrightness.floatFromPct(55), 0.001f)
    }

    @Test
    fun floatFromPctClampsExtremes() {
        // 下限不取 0：极暗时保留一点可见度，避免边缘滑动到黑屏
        assertEquals(0.02f, ReaderBrightness.floatFromPct(0), 0f)
        assertEquals(0.02f, ReaderBrightness.floatFromPct(1), 0f)
        assertEquals(1f, ReaderBrightness.floatFromPct(200), 0f)
    }

    @Test
    fun pctRoundTripStaysInRange() {
        val pct = (ReaderBrightness.floatFromPct(60) * 100).toInt()
        assertTrue("回算百分比应在 0..100", pct in 0..100)
        assertEquals(60, pct)
    }

    @Test
    fun pctFromSystemBrightnessNormalizesAndClamps() {
        assertEquals(0, ReaderBrightness.pctFromSystemBrightness(0))
        assertEquals(100, ReaderBrightness.pctFromSystemBrightness(255))
        assertEquals(50, ReaderBrightness.pctFromSystemBrightness(128))
        // 越界：负值钳 0、超满档钳 100
        assertEquals(0, ReaderBrightness.pctFromSystemBrightness(-10))
        assertEquals(100, ReaderBrightness.pctFromSystemBrightness(999))
    }

    @Test
    fun initialBrightnessPrefersWindowValue() {
        assertEquals(0.8f, ReaderBrightness.initialBrightness(0.8f, 30), 0f)
    }

    @Test
    fun initialBrightnessUsesSystemWhenWindowInvalid() {
        val v = ReaderBrightness.initialBrightness(-1f, ReaderBrightness.pctFromSystemBrightness(128))
        assertEquals(0.5f, v, 0.01f)
    }

    @Test
    fun initialBrightnessFallsBackWhenSystemUnavailable() {
        assertEquals(
            ReaderBrightness.FALLBACK_BRIGHTNESS,
            ReaderBrightness.initialBrightness(-1f, null),
            0f
        )
    }

    @Test
    fun initialBrightnessSystemExtremesClampToWindowRange() {
        assertEquals(0.02f, ReaderBrightness.floatFromPct(ReaderBrightness.pctFromSystemBrightness(0)), 0f)
        assertEquals(1f, ReaderBrightness.floatFromPct(ReaderBrightness.pctFromSystemBrightness(255)), 0f)
    }

    @Test
    fun pctWithNonPositiveMaxFallsBackHalf() {
        // 满档非法（0 或负数）时不能除出 NaN / 负值，固定回到中性 50
        assertEquals(50, ReaderBrightness.pctFromSystemBrightness(0, 0))
        assertEquals(50, ReaderBrightness.pctFromSystemBrightness(128, -1))
    }

    @Test
    fun initialBrightnessZeroWindowValueIsKept() {
        // 0f 落在有效亮度区间内，应按窗口亮度返回，不能被当成缺失值回退
        assertEquals(0f, ReaderBrightness.initialBrightness(0f, null), 0.0001f)
    }

    @Test
    fun stepAdjustsByGainAndClampsBothEnds() {
        assertEquals(0.5f, ReaderBrightness.step(0.4f, 0.1f / 1.2f), 0.001f)
        assertEquals(0.3f, ReaderBrightness.step(0.4f, -0.1f / 1.2f), 0.001f)
        assertEquals(1f, ReaderBrightness.step(0.9f, 1f), 0f)
        assertEquals(0.02f, ReaderBrightness.step(0.1f, -1f), 0f)
        assertEquals(0.62f, ReaderBrightness.step(0.5f, 0.1f, gain = 1.2f), 0.001f)
    }

    @Test
    fun percentOfAndIndicatorTextRoundAndClamp() {
        assertEquals(62, ReaderBrightness.percentOf(0.62f))
        assertEquals(0, ReaderBrightness.percentOf(0.001f))
        assertEquals(2, ReaderBrightness.percentOf(ReaderBrightness.floatFromPct(0)))
        assertEquals(100, ReaderBrightness.percentOf(1.5f))
        assertEquals("屏幕亮度 62%", ReaderBrightness.indicatorText(0.62f))
    }

    @Test
    fun tuneStatusTextSwitchesBetweenFollowAndManual() {
        assertTrue(ReaderBrightness.tuneStatusText(-1f).contains("跟随系统"))
        assertFalse(ReaderBrightness.tuneStatusText(-1f).contains("点此恢复"))
        val manual = ReaderBrightness.tuneStatusText(0.42f)
        assertTrue(manual.contains("42%"))
        assertTrue(manual.contains("点此恢复跟随系统"))
    }

    @Test
    fun sliderLevelRoundTripsAndSnapsNearest() {
        for (i in ReaderBrightness.SLIDER_PCTS.indices) {
            assertEquals(i, ReaderBrightness.sliderLevelFor(ReaderBrightness.sliderPctForLevel(i) / 100f))
        }
        assertEquals(0, ReaderBrightness.sliderLevelFor(0.01f))
        assertEquals(ReaderBrightness.SLIDER_PCTS.lastIndex, ReaderBrightness.sliderLevelFor(2f))
        assertEquals(20, ReaderBrightness.sliderPctForLevel(3))
        assertEquals(5, ReaderBrightness.sliderPctForLevel(-4))
        assertEquals(100, ReaderBrightness.sliderPctForLevel(999))
    }
}
