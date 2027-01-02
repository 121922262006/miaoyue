package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * [CoverVisualSpec] 纯 JVM 单测（无 Robolectric）：封面比例、列宽公式、瀑布流夹紧与小封面尺寸一致性。
 */
class CoverVisualSpecTest {

    @Test
    fun gridRatioCloserToMangaCoverThanOldFourThirds() {
        assertEquals(1.4f, CoverVisualSpec.GRID_RATIO, 1e-5f)
        assertTrue("比旧 4:3 更修长", CoverVisualSpec.GRID_RATIO > 4f / 3f)
        assertTrue("不超过常见漫画封面 1.45", CoverVisualSpec.GRID_RATIO < 1.45f)
    }

    @Test
    fun colWidthDeductsParentPaddingAndItemMargins() {
        // 1080px @ density=3f：左右 padding 共 60px，每列左右 margin 共 36px
        val colW = CoverVisualSpec.colWidthPx(parentW = 1080, cols = 3, density = 3f)
        assertEquals((1080 - 60) / 3 - 36, colW)
        assertEquals(304, colW)
    }

    @Test
    fun colWidthCoercesMinimumTwoColumns() {
        assertEquals(
            CoverVisualSpec.colWidthPx(1080, 2, 3f),
            CoverVisualSpec.colWidthPx(1080, 1, 3f),
        )
        assertEquals(
            CoverVisualSpec.colWidthPx(1080, 2, 3f),
            CoverVisualSpec.colWidthPx(1080, 0, 3f),
        )
    }

    @Test
    fun colWidthClampsToMinWidthAndSurvivesBadDensity() {
        assertEquals(160, CoverVisualSpec.colWidthPx(parentW = 100, cols = 3, density = 2f))
        val fallback = CoverVisualSpec.colWidthPx(parentW = 360, cols = 2, density = 0f)
        assertEquals(CoverVisualSpec.colWidthPx(parentW = 360, cols = 2, density = 1f), fallback)
        assertTrue(fallback >= 80)
    }

    @Test
    fun gridCoverHeightUsesFixedRatioNotBitmapShape() {
        val colW = 300
        val expected = (colW * CoverVisualSpec.GRID_RATIO).toInt()
        assertEquals(expected, CoverVisualSpec.coverHeightPx(colW, waterfall = false, bmpW = 600, bmpH = 1400))
        assertEquals(expected, CoverVisualSpec.coverHeightPx(colW, waterfall = false, bmpW = 1200, bmpH = 600))
        assertEquals(expected, CoverVisualSpec.coverHeightPx(colW, waterfall = false, bmpW = 0, bmpH = 0))
    }

    @Test
    fun waterfallCoverHeightUsesRealAspectRatioWithinClamp() {
        val colW = 400
        // 常见单行本 1.414 比例按原比例撑高
        assertEquals((colW * (1414f / 1000f)).toInt(), CoverVisualSpec.coverHeightPx(colW, true, 1000, 1414))
        // 超长条海报夹紧到 MAX_RATIO
        assertEquals((colW * CoverVisualSpec.MAX_RATIO).toInt(), CoverVisualSpec.coverHeightPx(colW, true, 100, 3000))
        // 横版宽图夹紧到 MIN_RATIO
        assertEquals((colW * CoverVisualSpec.MIN_RATIO).toInt(), CoverVisualSpec.coverHeightPx(colW, true, 3000, 100))
    }

    @Test
    fun waterfallPlaceholderRatioUsedWhenBitmapMissing() {
        val colW = 470
        val expected = (colW * CoverVisualSpec.WATERFALL_PLACEHOLDER_RATIO).toInt()
        assertEquals(expected, CoverVisualSpec.coverHeightPx(colW, waterfall = true, bmpW = 0, bmpH = 0))
        assertEquals(expected, CoverVisualSpec.coverHeightPx(colW, waterfall = true, bmpW = -5, bmpH = 100))
        assertEquals(expected, CoverVisualSpec.coverHeightPx(colW, waterfall = true, bmpW = 100, bmpH = 0))
        assertTrue(abs(CoverVisualSpec.WATERFALL_PLACEHOLDER_RATIO - CoverVisualSpec.GRID_RATIO) < 0.05f)
    }

    @Test
    fun waterfallColumnWidthUsesTwoSpansAndSubtractsPadding() {
        val colW = CoverVisualSpec.colWidthPx(1080, CoverVisualSpec.WATERFALL_SPAN, 3f)
        assertEquals(2, CoverVisualSpec.WATERFALL_SPAN)
        assertEquals((1080 - 60) / 2 - 36, colW)
        assertTrue("瀑布流高度必须小于横向未扣 padding 的旧口径", CoverVisualSpec.coverHeightPx(colW, true, 0, 0) < (540 - 36) * 1.45f)
    }

    @Test
    fun invalidColWidthReturnsZeroHeight() {
        assertEquals(0, CoverVisualSpec.coverHeightPx(0, waterfall = false, bmpW = 100, bmpH = 100))
        assertEquals(0, CoverVisualSpec.coverHeightPx(-10, waterfall = true, bmpW = 100, bmpH = 100))
    }

    @Test
    fun thumbSizeKeepsGridRatioAndNarrowWidth() {
        assertEquals(54, CoverVisualSpec.THUMB_W_DP)
        assertEquals(76, CoverVisualSpec.thumbHeightDp())
        assertTrue(abs(CoverVisualSpec.thumbHeightDp().toFloat() / CoverVisualSpec.THUMB_W_DP - CoverVisualSpec.GRID_RATIO) < 0.01f)
        assertEquals(151, CoverVisualSpec.thumbHeightDp(108))
        assertEquals(0, CoverVisualSpec.thumbHeightDp(0))
    }

    @Test
    fun slotHeightScalesWithSlotWidthAndDefaultGridRatio() {
        assertEquals(420, CoverVisualSpec.heightForSlotWidth(300))
        assertEquals(280, CoverVisualSpec.heightForSlotWidth(200))
        assertEquals(168, CoverVisualSpec.heightForSlotWidth(120))
        assertEquals(150, CoverVisualSpec.heightForSlotWidth(100, ratio = 1.5f))
    }

    @Test
    fun slotHeightReturnsZeroForNonPositiveWidth() {
        assertEquals(0, CoverVisualSpec.heightForSlotWidth(0))
        assertEquals(0, CoverVisualSpec.heightForSlotWidth(-1))
        assertEquals(0, CoverVisualSpec.heightForSlotWidth(-320, ratio = 2.0f))
        assertEquals(0, CoverVisualSpec.heightForSlotWidth(Int.MIN_VALUE))
    }

    @Test
    fun slotHeightClampsUltraWideWidthAndExtremeRatios() {
        assertEquals(2800, CoverVisualSpec.heightForSlotWidth(Int.MAX_VALUE))
        assertEquals(CoverVisualSpec.MAX_COVER_H_PX, CoverVisualSpec.heightForSlotWidth(100_000, ratio = 2.4f))
        assertEquals((CoverVisualSpec.MAX_RATIO * 100).roundToInt(), CoverVisualSpec.heightForSlotWidth(100, ratio = 99f))
        assertEquals((CoverVisualSpec.MIN_RATIO * 100).roundToInt(), CoverVisualSpec.heightForSlotWidth(100, ratio = 0.1f))
    }

    @Test
    fun slotHeightFallsBackToGridRatioForInvalidRatio() {
        val expected = CoverVisualSpec.heightForSlotWidth(300, CoverVisualSpec.GRID_RATIO)
        assertEquals(expected, CoverVisualSpec.heightForSlotWidth(300, ratio = Float.NaN))
        assertEquals(expected, CoverVisualSpec.heightForSlotWidth(300, ratio = Float.POSITIVE_INFINITY))
        assertEquals(expected, CoverVisualSpec.heightForSlotWidth(300, ratio = Float.NEGATIVE_INFINITY))
        assertEquals(expected, CoverVisualSpec.heightForSlotWidth(300, ratio = 0f))
        assertEquals(expected, CoverVisualSpec.heightForSlotWidth(300, ratio = -1.2f))
    }

    @Test
    fun slotHeightConsistentWithCoverVisualSpecGridHeight() {
        for (w in listOf(150, 240, 300, 320, 360)) {
            assertEquals(
                CoverVisualSpec.coverHeightPx(w, waterfall = false, bmpW = 10, bmpH = 10),
                CoverVisualSpec.heightForSlotWidth(w, CoverVisualSpec.GRID_RATIO),
            )
        }
        assertEquals(CoverVisualSpec.GRID_RATIO, 1.4f, 1e-5f)
    }
}
