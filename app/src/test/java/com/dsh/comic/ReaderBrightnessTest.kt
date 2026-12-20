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
}
