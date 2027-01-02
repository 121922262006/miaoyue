package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** R121：发现页「我的订阅源」管理区纯逻辑契约（纯 JVM，不碰 Android）。 */
class DiscoverManageModelTest {

    @Test
    fun headerValue_tracksExpandedState() {
        assertEquals("12 个 · 点击展开", DiscoverManageModel.headerValue(12, false))
        assertEquals("12 个 · 点击收起", DiscoverManageModel.headerValue(12, true))
        assertEquals("0 个 · 点击展开", DiscoverManageModel.headerValue(0, false))
        assertEquals("0 个 · 点击收起", DiscoverManageModel.headerValue(0, true))
        assertEquals("0 个 · 点击展开", DiscoverManageModel.headerValue(-3, false))
    }

    @Test
    fun emptyState_nonEmptyList_returnsNull() {
        assertNull(DiscoverManageModel.emptyState(5, 1, "漫画", "abc"))
        assertNull(DiscoverManageModel.emptyState(3, 2, "全部", ""))
    }

    @Test
    fun emptyState_noSourcesAtAll_guidesAddWithoutClearButton() {
        val s = DiscoverManageModel.emptyState(0, 0, "全部", "xyz")
        requireNotNull(s)
        assertNull(s.actionLabel)
        assertTrue(s.message.contains("还没有订阅源"))
        assertTrue(s.message.contains("OPML"))
    }

    @Test
    fun emptyState_queryOnly_mentionsQueryAndClearSearch_only() {
        val s = DiscoverManageModel.emptyState(8, 0, "全部", "  晚风  ")
        requireNotNull(s)
        assertEquals("清空搜索", s.actionLabel)
        assertTrue(s.message.contains("搜索「晚风」"))
        assertFalse(s.message.contains("分类「"))
    }

    @Test
    fun emptyState_categoryOnly_mentionsCategoryAndShowAll_withoutQueryPart() {
        val s = DiscoverManageModel.emptyState(8, 0, "轻小说源", "")
        requireNotNull(s)
        assertEquals("查看全部来源", s.actionLabel)
        assertTrue(s.message.contains("分类「轻小说源」"))
        assertFalse(s.message.contains("搜索「"))
    }

    @Test
    fun emptyState_bothCategoryAndQuery_resetsBothAndListsBoth() {
        val s = DiscoverManageModel.emptyState(8, 0, "漫画", "abc")
        requireNotNull(s)
        assertEquals("清空搜索并看全部", s.actionLabel)
        assertTrue(s.message.contains("分类「漫画」"))
        assertTrue(s.message.contains("搜索「abc」"))
        val (cat, q) = DiscoverManageModel.resetFilter()
        assertEquals("全部", cat)
        assertEquals("", q)
        assertEquals(DiscoverManageModel.ALL_CATEGORY, cat)
    }

    @Test
    fun emptyState_blankQueryIsIgnored_andLongLabelsAreTruncated() {
        val s = DiscoverManageModel.emptyState(8, 0, "全部", "   ")
        requireNotNull(s)
        assertEquals("查看全部", s.actionLabel)
        val long = DiscoverManageModel.emptyState(8, 0, "分类名".repeat(10), "词".repeat(40))
        requireNotNull(long)
        assertTrue(long.message.contains("…"))
        assertTrue(long.message.length < 120)
    }

    @Test
    fun chipScrollTarget_alreadyVisible_keepsCurrentOffset() {
        val target = DiscoverManageModel.chipScrollTarget(
            currentScrollX = 200, itemLeft = 230, itemRight = 310,
            viewportWidth = 300, contentWidth = 1000, horizontalPadding = 12,
        )
        assertEquals(200, target)
    }

    @Test
    fun chipScrollTarget_offRight_centersAndClampsToMaxScroll() {
        val mid = DiscoverManageModel.chipScrollTarget(
            currentScrollX = 0, itemLeft = 350, itemRight = 410,
            viewportWidth = 300, contentWidth = 1000, horizontalPadding = 12,
        )
        assertEquals(230, mid) // center=380, 380-150=230
        val farRight = DiscoverManageModel.chipScrollTarget(
            currentScrollX = 0, itemLeft = 900, itemRight = 980,
            viewportWidth = 300, contentWidth = 1000, horizontalPadding = 12,
        )
        assertEquals(700, farRight) // maxScroll = 1000 - 300 = 700
    }

    @Test
    fun chipScrollTarget_offLeft_scrollsLeftAndClampsAtZero() {
        val partial = DiscoverManageModel.chipScrollTarget(
            currentScrollX = 400, itemLeft = 200, itemRight = 260,
            viewportWidth = 300, contentWidth = 1000, horizontalPadding = 12,
        )
        assertEquals(80, partial) // center=230 -> 80 < 400 且 > 0
        val firstChip = DiscoverManageModel.chipScrollTarget(
            currentScrollX = 400, itemLeft = 20, itemRight = 90,
            viewportWidth = 300, contentWidth = 1000, horizontalPadding = 12,
        )
        assertEquals(0, firstChip)
    }

    @Test
    fun chipScrollTarget_contentNarrowerThanViewport_orDegenerate_returnsBoundedZero() {
        assertEquals(0, DiscoverManageModel.chipScrollTarget(50, 0, 100, 300, 240, 12))
        // itemRight <= itemLeft 时保持原偏移但夹紧到合法范围
        assertEquals(150, DiscoverManageModel.chipScrollTarget(150, 100, 50, 300, 1000, 12))
        assertEquals(0, DiscoverManageModel.chipScrollTarget(900, 0, 10, 300, 1000, 12))
        // 已可见但原偏移越界时夹紧到 maxScroll=700
        assertEquals(700, DiscoverManageModel.chipScrollTarget(750, 760, 790, 300, 1000, 0))
        assertEquals(0, DiscoverManageModel.chipScrollTarget(-30, 0, 10, 300, 1000, 12))
    }
}
