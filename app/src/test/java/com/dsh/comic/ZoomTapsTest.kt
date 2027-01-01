package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Test

/** R87：双击缩放倍率档位纯逻辑测试。 */
class ZoomTapsTest {
    @Test fun stepsAndDefault() {
        assertEquals(listOf(150, 200, 250, 300), ZoomTaps.STEPS)
        assertEquals(250, ZoomTaps.DEFAULT_PCT)
        assertEquals(250, ZoomTaps.normalizePct(250))
    }

    @Test fun invalidValuesFallBackToDefault() {
        assertEquals(250, ZoomTaps.normalizePct(0))
        assertEquals(250, ZoomTaps.normalizePct(199))
        assertEquals(250, ZoomTaps.normalizePct(999))
        assertEquals(250, ZoomTaps.normalizePct(-250))
    }

    @Test fun factorUsesPercent() {
        assertEquals(1.5f, ZoomTaps.factor(150), 0.0001f)
        assertEquals(2.0f, ZoomTaps.factor(200), 0.0001f)
        assertEquals(2.5f, ZoomTaps.factor(250), 0.0001f)
        assertEquals(3.0f, ZoomTaps.factor(300), 0.0001f)
        assertEquals(2.5f, ZoomTaps.factor(42), 0.0001f)
    }

    @Test fun labels() {
        assertEquals("1.5×", ZoomTaps.label(150))
        assertEquals("2.0×", ZoomTaps.label(200))
        assertEquals("2.5×", ZoomTaps.label(250))
        assertEquals("3.0×", ZoomTaps.label(300))
        assertEquals("2.5×", ZoomTaps.label(999))
    }
}
