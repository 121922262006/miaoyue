package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [MenuVisualSpec] 纯 JVM 单测（R126）：无 Robolectric、零 Android 调用。 */
class MenuVisualSpecTest {

    @Test
    fun optionTokensRespectTouchTargetAndSpacing() {
        assertTrue(MenuVisualSpec.MENU_OPTION_MIN_H_DP >= 44)
        assertEquals(48, MenuVisualSpec.MENU_OPTION_MIN_H_DP)
        assertEquals(16, MenuVisualSpec.MENU_OPTION_H_PAD_DP)
        assertEquals(8, MenuVisualSpec.MENU_OPTION_V_PAD_DP)
        assertTrue(MenuVisualSpec.MENU_TEXT_SP >= 14f)
        assertTrue(MenuVisualSpec.MENU_CARD_H_PAD_DP > 0)
    }

    @Test
    fun optionDividerInsetAlignsWithLabelStart() {
        assertEquals(50, MenuVisualSpec.optionDividerInsetStartDp(true))
        assertEquals(16, MenuVisualSpec.optionDividerInsetStartDp(false))
        assertEquals(16 + 20 + 14, MenuVisualSpec.optionDividerInsetStartDp())
    }

    @Test
    fun optionDividerSuppressedNextToSelectedBand() {
        assertTrue(MenuVisualSpec.showOptionDivider(false, false))
        assertFalse(MenuVisualSpec.showOptionDivider(true, false))
        assertFalse(MenuVisualSpec.showOptionDivider(false, true))
        assertFalse(MenuVisualSpec.showOptionDivider(true, true))
    }

    @Test
    fun optionContentDescriptionMarksSelectedWithoutCheckSymbol() {
        assertEquals("继续阅读", MenuVisualSpec.optionContentDescription("继续阅读", false))
        assertEquals("科幻合集，已选中", MenuVisualSpec.optionContentDescription("科幻合集", true))
        assertFalse(MenuVisualSpec.optionContentDescription("合集", true).contains("✓"))
    }

    @Test
    fun commonCollectionOnlyWhenAllAgreeAndNonBlank() {
        val no = "（无合集）"
        assertEquals("科幻", MenuVisualSpec.commonCollection(listOf("科幻", "科幻"), no))
        assertEquals("", MenuVisualSpec.commonCollection(emptyList(), no))
        assertEquals("", MenuVisualSpec.commonCollection(listOf("科幻", "日常"), no))
        assertEquals("", MenuVisualSpec.commonCollection(listOf("科幻", ""), no))
        assertEquals("", MenuVisualSpec.commonCollection(listOf(no, no), no))
        assertEquals("", MenuVisualSpec.commonCollection(listOf("", ""), no))
    }

    @Test
    fun selectedIndexExactMatchAndBlankHandling() {
        val cols = listOf("科幻", "日常", "科幻")
        assertEquals(0, MenuVisualSpec.selectedIndex(cols, "科幻"))
        assertEquals(1, MenuVisualSpec.selectedIndex(cols, "日常"))
        assertEquals(-1, MenuVisualSpec.selectedIndex(cols, "悬疑"))
        assertEquals(-1, MenuVisualSpec.selectedIndex(cols, ""))
        assertEquals(-1, MenuVisualSpec.selectedIndex(emptyList(), "科幻"))
    }

    @Test
    fun isNewCollectionOptionChecksExactTailIndex() {
        assertFalse(MenuVisualSpec.isNewCollectionOption(0, 2))
        assertFalse(MenuVisualSpec.isNewCollectionOption(1, 2))
        assertTrue(MenuVisualSpec.isNewCollectionOption(2, 2))
        assertFalse(MenuVisualSpec.isNewCollectionOption(3, 2))
        assertFalse(MenuVisualSpec.isNewCollectionOption(-1, 2))
        assertTrue(MenuVisualSpec.isNewCollectionOption(0, 0))
        assertFalse(MenuVisualSpec.isNewCollectionOption(0, -1))
    }

    @Test
    fun cacheBookCardTokensAndLabelCopy() {
        assertEquals(18 + 40 + 12, MenuVisualSpec.CACHE_BOOK_DIVIDER_INSET_DP)
        assertEquals(70, MenuVisualSpec.CACHE_BOOK_DIVIDER_INSET_DP)
        assertTrue(MenuVisualSpec.CACHE_THUMB_RADIUS_DP > 0f)
        assertEquals("＋ 新建合集…", MenuVisualSpec.NEW_COLLECTION_LABEL)
    }
}
