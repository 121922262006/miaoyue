package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [PairingVisualSpec] 纯 JVM 单测（R134，零 Android 依赖、零 Robolectric）。 */
class PairingVisualSpecTest {

    @Test
    fun parseInRangeAcceptsBoundsAndWhitespace() {
        assertEquals(3, PairingVisualSpec.parseInRange("3", 3, 20))
        assertEquals(20, PairingVisualSpec.parseInRange("20", 3, 20))
        assertEquals(12, PairingVisualSpec.parseInRange("  12\n", 3, 20))
        assertEquals(5, PairingVisualSpec.parseInRange("+5", 3, 20))
        assertEquals(1, PairingVisualSpec.parseInRange("1", 1, 5))
    }

    @Test
    fun parseInRangeRejectsOutOfBoundsAndInvertedRange() {
        assertNull(PairingVisualSpec.parseInRange("2", 3, 20))
        assertNull(PairingVisualSpec.parseInRange("21", 3, 20))
        assertNull(PairingVisualSpec.parseInRange("0", 3, 20))
        assertNull(PairingVisualSpec.parseInRange("-1", 3, 20))
        assertNull(PairingVisualSpec.parseInRange("4", 5, 3))
        assertEquals(3, PairingVisualSpec.parseInRange("3", 3, 3))
    }

    @Test
    fun parseInRangeRejectsOverflowAndNonNumeric() {
        assertNull(PairingVisualSpec.parseInRange("2147483648", 1, Int.MAX_VALUE))
        assertNull(PairingVisualSpec.parseInRange("999999999999999999999999", 1, Int.MAX_VALUE))
        assertNull(PairingVisualSpec.parseInRange("-999999999999999999999999", 1, Int.MAX_VALUE))
        assertNull(PairingVisualSpec.parseInRange("", 3, 20))
        assertNull(PairingVisualSpec.parseInRange("   ", 3, 20))
        assertNull(PairingVisualSpec.parseInRange("abc", 3, 20))
        assertNull(PairingVisualSpec.parseInRange("1.5", 3, 20))
        assertNull(PairingVisualSpec.parseInRange("1 2", 3, 20))
    }

    @Test
    fun stepClampsToLowerAndUpperBounds() {
        assertEquals(3, PairingVisualSpec.step("3", -1, 3, 20, 8))
        assertEquals(20, PairingVisualSpec.step("20", 1, 3, 20, 8))
        assertEquals(9, PairingVisualSpec.step("10", -1, 3, 20, 8))
        assertEquals(11, PairingVisualSpec.step("10", 1, 3, 20, 8))
    }

    @Test
    fun stepFallsBackOnInvalidOrOverflowInput() {
        assertEquals(9, PairingVisualSpec.step("", 1, 3, 20, 8))
        assertEquals(7, PairingVisualSpec.step("abc", -1, 3, 20, 8))
        assertEquals(9, PairingVisualSpec.step("999999999999999999999999", 1, 3, 20, 8))
        assertEquals(7, PairingVisualSpec.step("  ", -1, 3, 20, 8))
    }

    @Test
    fun stepClampsBaseFallbackAndExtremeDeltaWithoutOverflow() {
        assertEquals(3, PairingVisualSpec.step("0", -1, 3, 20, 8))
        assertEquals(20, PairingVisualSpec.step("100", 5, 3, 20, 8))
        assertEquals(3, PairingVisualSpec.step("3", Int.MIN_VALUE, 3, 20, 8))
        assertEquals(20, PairingVisualSpec.step("20", Int.MAX_VALUE, 3, 20, 8))
        assertEquals(20, PairingVisualSpec.step("", 0, 3, 20, 99))
        assertEquals(3, PairingVisualSpec.step("", 0, 3, 20, -50))
    }

    @Test
    fun defaultStartConvertsZeroBasedAndClamps() {
        assertEquals(3, PairingVisualSpec.defaultStart(2, 3, 20))
        assertEquals(3, PairingVisualSpec.defaultStart(0, 3, 20))
        assertEquals(20, PairingVisualSpec.defaultStart(19, 3, 20))
        assertEquals(20, PairingVisualSpec.defaultStart(99, 3, 20))
        assertEquals(20, PairingVisualSpec.defaultStart(Int.MAX_VALUE, 3, 20))
        assertEquals(1, PairingVisualSpec.defaultStart(0, 1, 5))
    }

    @Test
    fun canRestoreOnlyForPositiveSavedCount() {
        assertFalse(PairingVisualSpec.canRestore(0))
        assertFalse(PairingVisualSpec.canRestore(-1))
        assertTrue(PairingVisualSpec.canRestore(1))
        assertTrue(PairingVisualSpec.canRestore(5))
    }

    @Test
    fun toRowsMapsZeroBasedToOneBasedSortedDistinct() {
        val rows = PairingVisualSpec.toRows(listOf(9, 2, 5, 2, 0))
        assertEquals(listOf(0, 2, 5, 9), rows.map { it.page0 })
        assertEquals(listOf(1, 3, 6, 10), rows.map { it.displayPage })
    }

    @Test
    fun toRowsFiltersNegativesAndOptionalOneBasedRange() {
        val rows = PairingVisualSpec.toRows(listOf(-3, -1, 4, 6, 6, 10), 4..8)
        assertEquals(listOf(4, 6), rows.map { it.page0 })
        assertEquals(listOf(5, 7), rows.map { it.displayPage })
        assertTrue(PairingVisualSpec.toRows(emptyList()).isEmpty())
        assertTrue(PairingVisualSpec.toRows(listOf(3), IntRange.EMPTY).isEmpty())
    }

    @Test
    fun nonUnitFirstStepAndToRowsImmutabilityAndExtremePage() {
        assertEquals(4, PairingVisualSpec.step("4", -1, 4, 30, 10))
        assertEquals(5, PairingVisualSpec.step("", 1, 4, 30, 2))
        val source = mutableListOf(7, 3, 7)
        val rows = PairingVisualSpec.toRows(source)
        assertEquals(listOf(7, 3, 7), source)
        assertEquals(listOf(3, 7), rows.map { it.page0 })
        assertEquals(Int.MAX_VALUE, PairingVisualSpec.toRows(listOf(Int.MAX_VALUE)).single().displayPage)
    }

    @Test
    fun visualTokensMatchDialogSpec() {
        assertEquals(40, PairingVisualSpec.STEP_BUTTON_MIN_DP)
        assertEquals(14, PairingVisualSpec.FIELD_CARD_RADIUS_DP)
        assertEquals(100, PairingVisualSpec.PILL_RADIUS_DP)
        assertEquals(22f, PairingVisualSpec.INPUT_SP)
    }
}
