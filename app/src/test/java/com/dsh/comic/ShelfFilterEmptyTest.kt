package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** R116：书架筛选无结果空态文案与一键复位口径契约（纯 JVM，不碰 Android）。 */
class ShelfFilterEmptyTest {

    @Test
    fun queryOnly_mentionsQueryOffersClearFilter_notTabAll() {
        val c = ShelfFilterEmpty.filteredCopy(ShelfUpdates.TAB_ALL, "三体", "")
        assertEquals("没有找到匹配的漫画", c.title)
        assertTrue(c.subtitle.contains("搜索「三体」"))
        assertFalse(c.subtitle.contains("标签「全部」"))
        assertFalse(c.subtitle.contains("合集"))
        assertEquals("清除筛选", c.actionLabel)
    }

    @Test
    fun collectionOnly_mentionsCollectionOffersClearFilter() {
        val c = ShelfFilterEmpty.filteredCopy(ShelfUpdates.TAB_ALL, "", "悬疑")
        assertTrue(c.subtitle.contains("合集「悬疑」"))
        assertFalse(c.subtitle.contains("搜索"))
        assertEquals("清除筛选", c.actionLabel)
        val reset = ShelfFilterEmpty.resetTarget()
        assertEquals("", reset.collection)
        assertEquals("", reset.query)
        assertEquals(ShelfUpdates.TAB_ALL, reset.tab)
    }

    @Test
    fun tabOnly_keepsShelfUpdatesTitleAndLabel() {
        val unread = ShelfFilterEmpty.filteredCopy(ShelfUpdates.TAB_UNREAD, "  ", "")
        assertEquals(ShelfUpdates.emptyTitle(ShelfUpdates.TAB_UNREAD), unread.title)
        assertTrue(unread.subtitle.contains("标签「未读」"))
        assertEquals("看全部", unread.actionLabel)

        val recent = ShelfFilterEmpty.filteredCopy(ShelfUpdates.TAB_RECENT, "", "")
        assertEquals(ShelfUpdates.emptyTitle(ShelfUpdates.TAB_RECENT), recent.title)
        assertEquals("看全部", recent.actionLabel)
    }

    @Test
    fun combinedFilters_listsAllActiveConditionsInStableOrder() {
        val c = ShelfFilterEmpty.filteredCopy(ShelfUpdates.TAB_UPDATED, "新番", "追更")
        assertEquals("没有找到匹配的漫画", c.title)
        assertEquals("当前筛选：标签「有更新」 + 合集「追更」 + 搜索「新番」，没有匹配的书。", c.subtitle)
        assertEquals("清除筛选", c.actionLabel)
    }

    @Test
    fun tabPlusQuery_actionLabelIsClearFilterBecauseQueryMustAlsoReset() {
        val c = ShelfFilterEmpty.filteredCopy(ShelfUpdates.TAB_UNREAD, "绝版", "")
        assertTrue(c.subtitle.contains("标签「未读」"))
        assertTrue(c.subtitle.contains("搜索「绝版」"))
        assertEquals("清除筛选", c.actionLabel)
    }

    @Test
    fun longQueryAndCollection_areTrimmedAndShortened() {
        val longQ = "  " + "一".repeat(30) + "  "
        val longCol = "超".repeat(20)
        val c = ShelfFilterEmpty.filteredCopy(ShelfUpdates.TAB_ALL, longQ, longCol)
        assertFalse(c.subtitle.contains(" ".repeat(2)))
        assertTrue(c.subtitle.contains("一".repeat(24) + "…"))
        assertFalse(c.subtitle.contains("一".repeat(25)))
        assertTrue(c.subtitle.contains("超".repeat(16) + "…"))
        assertFalse(c.subtitle.contains("超".repeat(17)))
    }

    @Test
    fun renderKey_tracksConditionChangesSoCardRefreshes() {
        val a = ShelfFilterEmpty.filteredCopy(ShelfUpdates.TAB_ALL, "abc", "")
        val b = ShelfFilterEmpty.filteredCopy(ShelfUpdates.TAB_ALL, "abd", "")
        val c = ShelfFilterEmpty.filteredCopy(ShelfUpdates.TAB_UNREAD, "abc", "")
        assertNotEquals(a.renderKey, b.renderKey)
        assertNotEquals(a.renderKey, c.renderKey)
        assertEquals(a.renderKey, ShelfFilterEmpty.filteredCopy(ShelfUpdates.TAB_ALL, "abc", "").renderKey)
    }

    @Test
    fun fallbackWhenNothingActive_hasSensibleCopyAndResetTarget() {
        val c = ShelfFilterEmpty.filteredCopy(ShelfUpdates.TAB_ALL, "", "")
        assertEquals("这里没有漫画", c.title)
        assertEquals("看全部", c.actionLabel)
        assertEquals(ShelfFilterEmpty.ResetTarget(ShelfUpdates.TAB_ALL, "", ""), ShelfFilterEmpty.resetTarget())
    }
}
