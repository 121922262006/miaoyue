package com.dsh.comic.tasks

import org.junit.Assert.assertEquals
import org.junit.Test

/** R100 / v0.14.63：翻译流水线分步耗时统计（纯 JVM，不碰 Android）。 */
class TranslateStepTimingTest {

    @Test
    fun emptyTimingHasNoSummaryAndZeroAverages() {
        val t = TranslateStepTiming()
        assertEquals("", t.summary())
        assertEquals(0, t.pages)
        assertEquals(0L, t.avgPageMs())
        assertEquals(0L, t.totalMs())
        for (s in TranslateStepTiming.Step.values()) assertEquals(0L, t.avgMs(s))
    }

    @Test
    fun stepsAreAveragedIndependently() {
        val t = TranslateStepTiming()
        t.record(TranslateStepTiming.Step.LOAD, 10)
        t.record(TranslateStepTiming.Step.LOAD, 20)
        t.record(TranslateStepTiming.Step.OCR, 100)
        t.record(TranslateStepTiming.Step.OCR, 200)
        t.record(TranslateStepTiming.Step.OCR, 300)
        assertEquals(15L, t.avgMs(TranslateStepTiming.Step.LOAD))
        assertEquals(200L, t.avgMs(TranslateStepTiming.Step.OCR))
        // 没记过的段保持 0
        assertEquals(0L, t.avgMs(TranslateStepTiming.Step.RENDER))
        assertEquals(0L, t.avgMs(TranslateStepTiming.Step.SAVE))
        assertEquals(630L, t.totalMs())
    }

    @Test
    fun negativeDurationCountsAsZero() {
        val t = TranslateStepTiming()
        t.record(TranslateStepTiming.Step.SAVE, -50)
        t.record(TranslateStepTiming.Step.SAVE, 1200)
        assertEquals(600L, t.avgMs(TranslateStepTiming.Step.SAVE))
        t.finishPage()
        // 负值也占一次采样但按 0 计；单页均耗 = 该页各段累计和 = 1200ms
        assertEquals(1200L, t.avgPageMs())
    }

    @Test
    fun summaryFormatsPerStepAndPerPageAverages() {
        val t = TranslateStepTiming()
        for (page in 1..2) {
            t.record(TranslateStepTiming.Step.LOAD, if (page == 1) 100 else 200)
            t.record(TranslateStepTiming.Step.OCR, if (page == 1) 2000 else 2400)
            t.record(TranslateStepTiming.Step.RENDER, if (page == 1) 400 else 500)
            t.record(TranslateStepTiming.Step.SAVE, 100)
            t.finishPage()
        }
        assertEquals(2, t.pages)
        assertEquals(2900L, t.avgPageMs())
        assertEquals(5800L, t.totalMs())
        assertEquals(
            "分步均耗：取图 150ms · 识别翻译 2.2s · 重绘 450ms · 落盘 100ms（共 2 页 · 单页均耗 2.9s）",
            t.summary(),
        )
    }

    @Test
    fun summaryNeedsFinishedPagesAndResetClearsEverything() {
        val t = TranslateStepTiming()
        t.record(TranslateStepTiming.Step.LOAD, 500)
        // 只记了耗时但还没收尾成页：不出摘要，避免显示「共 0 页」
        assertEquals("", t.summary())
        t.finishPage()
        assertEquals(500L, t.avgPageMs())
        t.reset()
        assertEquals(0, t.pages)
        assertEquals(0L, t.totalMs())
        assertEquals("", t.summary())
    }

    @Test
    fun fmtUsesMillisUnderOneSecondAndOneDecimalSecondsAbove() {
        assertEquals("0ms", TranslateStepTiming.fmt(0))
        assertEquals("999ms", TranslateStepTiming.fmt(999))
        assertEquals("1.0s", TranslateStepTiming.fmt(1000))
        assertEquals("1.2s", TranslateStepTiming.fmt(1200))
        assertEquals("59.6s", TranslateStepTiming.fmt(59_600))
        assertEquals("0ms", TranslateStepTiming.fmt(-5))
    }
}
