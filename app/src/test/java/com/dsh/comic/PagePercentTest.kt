package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Test

/** R91：页码百分比纯逻辑测试。 */
class PagePercentTest {
    @Test fun percentOfBasicCases() {
        assertEquals(5, PagePercent.of(1, 20))
        assertEquals(35, PagePercent.of(7, 20))
        assertEquals(95, PagePercent.of(19, 20))
        assertEquals(100, PagePercent.of(20, 20))
    }

    @Test fun percentClampsAndHandlesEdgeCases() {
        assertEquals(100, PagePercent.of(1, 1))
        assertEquals(0, PagePercent.of(5, 0))
        assertEquals(0, PagePercent.of(5, -3))
        assertEquals(5, PagePercent.of(0, 20))
        assertEquals(100, PagePercent.of(99, 20))
    }

    @Test fun decorateKeepsLabelWhenDisabledOrBlank() {
        assertEquals("3 / 20", PagePercent.decorate("3 / 20", 3, 20, false))
        assertEquals("", PagePercent.decorate("", 3, 20, true))
        assertEquals("3 / 20", PagePercent.decorate("3 / 20", 3, 0, true))
    }

    @Test fun decorateAppendsPercent() {
        assertEquals("3 / 20 · 15%", PagePercent.decorate("3 / 20", 3, 20, true))
        assertEquals("3–4 / 20 · 15%", PagePercent.decorate("3–4 / 20", 3, 20, true))
        assertEquals("20 / 20 · 100%", PagePercent.decorate("20 / 20", 20, 20, true))
    }
}
