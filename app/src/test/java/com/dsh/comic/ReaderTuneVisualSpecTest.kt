package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [ReaderTuneVisualSpec] 纯 JVM 单测（R136，零 Android 依赖、零 Robolectric）。 */
class ReaderTuneVisualSpecTest {

    private val pcts: List<Int> = (5..100 step 5).toList()

    @Test
    fun labelAtHandlesEmptyAndClampsOutOfRange() {
        val labels = listOf("慢", "中", "快")
        assertEquals("慢", ReaderTuneVisualSpec.labelAt(labels, 0))
        assertEquals("快", ReaderTuneVisualSpec.labelAt(labels, 2))
        assertEquals("慢", ReaderTuneVisualSpec.labelAt(labels, -5))
        assertEquals("快", ReaderTuneVisualSpec.labelAt(labels, 99))
        assertEquals("", ReaderTuneVisualSpec.labelAt(emptyList(), 0))
        assertEquals("", ReaderTuneVisualSpec.labelAt(emptyList(), -3))
    }

    @Test
    fun endLabelsKeepsFirstLastOrderAndEdgeCases() {
        assertEquals("很慢" to "很快", ReaderTuneVisualSpec.endLabels(listOf("很慢", "适中", "很快")))
        assertEquals("仅一档" to "仅一档", ReaderTuneVisualSpec.endLabels(listOf("仅一档")))
        assertEquals("" to "", ReaderTuneVisualSpec.endLabels(emptyList()))
    }

    @Test
    fun sharpenLabelsBuildsTwentyOneLevelsWithDefaultSuffix() {
        val labels = ReaderTuneVisualSpec.sharpenLabels(100, 5, 40)
        assertEquals(21, labels.size)
        assertEquals("0%", labels.first())
        assertEquals("5%", labels[1])
        assertEquals("40%（默认）", labels[8])
        assertEquals("100%", labels.last())
        assertEquals(20, ReaderTuneVisualSpec.sharpenMaxIndex(100, 5))
        assertEquals(1, labels.count { it.contains("（默认）") })
    }

    @Test
    fun sharpenLabelsDefendsAgainstInvalidStepOrRange() {
        assertTrue(ReaderTuneVisualSpec.sharpenLabels(100, 0, 40).isEmpty())
        assertTrue(ReaderTuneVisualSpec.sharpenLabels(100, -5, 40).isEmpty())
        assertTrue(ReaderTuneVisualSpec.sharpenLabels(-10, 5, 40).isEmpty())
        assertEquals(listOf("0%"), ReaderTuneVisualSpec.sharpenLabels(10, 20, 40))
        assertEquals(listOf("0%"), ReaderTuneVisualSpec.sharpenLabels(0, 5, 40))
        assertFalse(ReaderTuneVisualSpec.sharpenLabels(100, 5, -10).any { it.contains("（默认）") })
    }

    @Test
    fun sharpenIndexAndPctMappingClampToValidLevels() {
        assertEquals(8, ReaderTuneVisualSpec.sharpenIndexForPct(40, 100, 5))
        assertEquals(7, ReaderTuneVisualSpec.sharpenIndexForPct(37, 100, 5))
        assertEquals(0, ReaderTuneVisualSpec.sharpenIndexForPct(-25, 100, 5))
        assertEquals(20, ReaderTuneVisualSpec.sharpenIndexForPct(300, 100, 5))
        assertEquals(0, ReaderTuneVisualSpec.sharpenIndexForPct(50, 100, 0))
        assertEquals(100, ReaderTuneVisualSpec.sharpenPctForIndex(99, 100, 5))
        assertEquals(0, ReaderTuneVisualSpec.sharpenPctForIndex(-1, 100, 5))
    }

    @Test
    fun brightnessPillTextFormatsPercentAndClamps() {
        assertEquals("5%", ReaderTuneVisualSpec.brightnessPillText(0, pcts))
        assertEquals("50%", ReaderTuneVisualSpec.brightnessPillText(9, pcts))
        assertEquals("100%", ReaderTuneVisualSpec.brightnessPillText(19, pcts))
        assertEquals("5%", ReaderTuneVisualSpec.brightnessPillText(-2, pcts))
        assertEquals("100%", ReaderTuneVisualSpec.brightnessPillText(500, pcts))
        assertEquals("0%", ReaderTuneVisualSpec.brightnessPillText(0, emptyList()))
    }

    @Test
    fun resetButtonDisabledAndDimmedWhenFollowingSystem() {
        for (overrideValue in listOf(-1f, -0.01f, -100f)) {
            val m = ReaderTuneVisualSpec.resetButtonModel(overrideValue)
            assertEquals(ReaderTuneVisualSpec.FOLLOWING_BUTTON_TEXT, m.text)
            assertFalse(m.enabled)
            assertEquals(0.45f, m.alpha, 0.0001f)
        }
    }

    @Test
    fun resetButtonEnabledWhenManualOverrideActive() {
        for (overrideValue in listOf(0f, 0.05f, 0.42f, 1f)) {
            val m = ReaderTuneVisualSpec.resetButtonModel(overrideValue)
            assertEquals("恢复跟随系统", m.text)
            assertTrue(m.enabled)
            assertEquals(1f, m.alpha, 0.0001f)
        }
    }

    @Test
    fun brightnessStatusTextSwitchesModeWithoutClickHint() {
        val manual = ReaderTuneVisualSpec.brightnessStatusText(0.42f, 42)
        assertEquals("手动覆盖 42%", manual)
        assertFalse(manual.contains("点此"))
        assertEquals("当前跟随系统亮度", ReaderTuneVisualSpec.brightnessStatusText(-1f, 42))
        assertEquals("手动覆盖 0%", ReaderTuneVisualSpec.brightnessStatusText(0f, -10))
    }

    @Test
    fun resetSliderLevelMapsNearestStepAndBoundaries() {
        assertEquals(9, ReaderTuneVisualSpec.resetSliderLevel(0.5f, pcts, 0.5f))
        assertEquals(9, ReaderTuneVisualSpec.resetSliderLevel(0.52f, pcts, 0.5f))
        assertEquals(10, ReaderTuneVisualSpec.resetSliderLevel(0.53f, pcts, 0.5f))
        assertEquals(0, ReaderTuneVisualSpec.resetSliderLevel(0f, pcts, 0.5f))
        assertEquals(19, ReaderTuneVisualSpec.resetSliderLevel(3f, pcts, 0.5f))
        // 距离平局取较前档
        assertEquals(0, ReaderTuneVisualSpec.resetSliderLevel(0.10f, listOf(5, 15), 0.5f))
        assertEquals(0, ReaderTuneVisualSpec.resetSliderLevel(0.5f, emptyList(), 0.5f))
    }

    @Test
    fun resetSliderLevelFallsBackWhenTargetInvalidOrFollowSentinel() {
        assertEquals(9, ReaderTuneVisualSpec.resetSliderLevel(-1f, pcts, 0.5f))
        assertEquals(9, ReaderTuneVisualSpec.resetSliderLevel(Float.NaN, pcts, 0.5f))
        assertEquals(9, ReaderTuneVisualSpec.resetSliderLevel(Float.POSITIVE_INFINITY, pcts, 0.5f))
        // 目标与回退值都无效时兜底半亮 0.5f → 50%（下标 9）
        assertEquals(9, ReaderTuneVisualSpec.resetSliderLevel(-1f, pcts, -2f))
        assertEquals(1, ReaderTuneVisualSpec.resetSliderLevel(-1f, pcts, 0.1f))
    }

    @Test
    fun visualTokensMatchDialogDesign() {
        assertEquals(12, ReaderTuneVisualSpec.CARD_GAP_DP)
        assertTrue(ReaderTuneVisualSpec.PILL_RADIUS_DP >= 16)
        assertTrue(ReaderTuneVisualSpec.DISABLED_ALPHA in 0.1f..0.8f)
        assertEquals("恢复跟随系统", ReaderTuneVisualSpec.RESET_BUTTON_TEXT)
    }
}
