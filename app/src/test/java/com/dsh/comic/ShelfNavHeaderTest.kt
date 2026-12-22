package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [NavModel] 导航装配映射 + [ShelfHeaderPolicy] 头图高度 / inset 纯逻辑测试。
 *
 * 这些规则原来嵌在 LibraryActivity 的四个平行 list（item/text/icon/ind）与
 * setHeaderHeight 字面量里；抽成纯对象后可以钉死：页签顺序、扩展槽 id 映射、
 * 三档高度取舍、inset px → dp 换算。不启 Activity、不碰视图。
 */
class ShelfNavHeaderTest {

    // ================= NavModel：常驻四项 =================

    @Test
    fun baseEntriesMapFourTabsInOrder() {
        val entries = NavModel.build(includeExtension = false)

        assertEquals(4, entries.size)
        assertEquals(LibraryActivity.TAB_SHELF, entries[0].tab)
        assertEquals(LibraryActivity.TAB_DISCOVER, entries[1].tab)
        assertEquals(LibraryActivity.TAB_CACHE, entries[2].tab)
        assertEquals(LibraryActivity.TAB_SETTINGS, entries[3].tab)
    }

    @Test
    fun baseEntryIdsStayInOwnGroup() {
        val (shelf, discover, cache, settings) = NavModel.build(includeExtension = false)

        assertEquals(R.id.nav_shelf, shelf.itemId)
        assertEquals(R.id.nav_shelf_text, shelf.textId)
        assertEquals(R.id.nav_shelf_icon, shelf.iconId)
        assertEquals(R.id.nav_shelf_ind, shelf.indicatorId)

        assertEquals(R.id.nav_discover, discover.itemId)
        assertEquals(R.id.nav_discover_text, discover.textId)
        assertEquals(R.id.nav_discover_icon, discover.iconId)
        assertEquals(R.id.nav_discover_ind, discover.indicatorId)

        assertEquals(R.id.nav_cache, cache.itemId)
        assertEquals(R.id.nav_cache_text, cache.textId)
        assertEquals(R.id.nav_cache_icon, cache.iconId)
        assertEquals(R.id.nav_cache_ind, cache.indicatorId)

        assertEquals(R.id.nav_settings, settings.itemId)
        assertEquals(R.id.nav_settings_text, settings.textId)
        assertEquals(R.id.nav_settings_icon, settings.iconId)
        assertEquals(R.id.nav_settings_ind, settings.indicatorId)
    }

    @Test
    fun entryRoleIdsAreDistinctAndNonZero() {
        for (entry in NavModel.build(includeExtension = false)) {
            val ids = listOf(entry.itemId, entry.textId, entry.iconId, entry.indicatorId)
            assertTrue("角色 id 不能为 0", ids.all { it != 0 })
            assertEquals("同一页签的 item/text/icon/ind 不能串用 id", 4, ids.distinct().size)
        }
    }

    // ================= NavModel：第 5 项扩展槽（v0.13.461 已启用） =================

    @Test
    fun extensionSlotIsEnabled() {
        // N1 起底部导航显示第 5 项「小说」入口：装配开关必须为 true。
        assertTrue(NavModel.EXTENSION_ENABLED)
    }

    @Test
    fun extensionEntryMapsNovelIdsAndTab() {
        val ext = NavModel.extensionEntry

        assertEquals(LibraryActivity.TAB_NOVEL, ext.tab)
        assertEquals(R.id.nav_novel_item, ext.itemId)
        assertEquals(R.id.nav_novel_text, ext.textId)
        assertEquals(R.id.nav_novel_icon, ext.iconId)
        assertEquals(R.id.nav_novel_ind, ext.indicatorId)
    }

    @Test
    fun buildWithExtensionKeepsBaseAndAppendsNovel() {
        val entries = NavModel.build(includeExtension = true)

        assertEquals(5, entries.size)
        assertEquals(LibraryActivity.TAB_SHELF, entries[0].tab)
        assertEquals(LibraryActivity.TAB_SETTINGS, entries[3].tab)
        assertEquals(LibraryActivity.TAB_NOVEL, entries[4].tab)
        assertEquals(R.id.nav_novel_item, entries[4].itemId)
        assertEquals(R.id.nav_novel_ind, entries[4].indicatorId)
    }

    // ================= ShelfHeaderPolicy：三档高度 =================

    @Test
    fun headerHeightPrefersRecordTier() {
        assertEquals(
            ShelfHeaderPolicy.HEIGHT_WITH_RECORD,
            ShelfHeaderPolicy.headerHeightDp(hasRecord = true, hasBooks = true),
        )
        assertEquals(
            ShelfHeaderPolicy.HEIGHT_WITH_RECORD,
            ShelfHeaderPolicy.headerHeightDp(hasRecord = true, hasBooks = false),
        )
    }

    @Test
    fun headerHeightBooksOnlyTier() {
        assertEquals(
            ShelfHeaderPolicy.HEIGHT_BOOKS_ONLY,
            ShelfHeaderPolicy.headerHeightDp(hasRecord = false, hasBooks = true),
        )
    }

    @Test
    fun headerHeightEmptyTier() {
        assertEquals(
            ShelfHeaderPolicy.HEIGHT_EMPTY,
            ShelfHeaderPolicy.headerHeightDp(hasRecord = false, hasBooks = false),
        )
    }

    @Test
    fun headerTiersGrowWithContent() {
        assertTrue(
            "空书架档必须矮于有书档",
            ShelfHeaderPolicy.HEIGHT_EMPTY < ShelfHeaderPolicy.HEIGHT_BOOKS_ONLY,
        )
        assertTrue(
            "有书档必须矮于有记录档",
            ShelfHeaderPolicy.HEIGHT_BOOKS_ONLY < ShelfHeaderPolicy.HEIGHT_WITH_RECORD,
        )
    }

    // ================= ShelfHeaderPolicy：inset → dp =================

    @Test
    fun topPaddingZeroWhenInsetsMissingOrInvalid() {
        assertEquals(0, ShelfHeaderPolicy.topPaddingDp(0, 3f))
        assertEquals(0, ShelfHeaderPolicy.topPaddingDp(-12, 3f))
        assertEquals(0, ShelfHeaderPolicy.topPaddingDp(75, 0f))
    }

    @Test
    fun topPaddingConvertsPxToDpFloor() {
        // 75px @3.0 density = 25dp
        assertEquals(25, ShelfHeaderPolicy.topPaddingDp(75, 3f))
        // 74px @3.0 = 24.67dp，向下取整 24dp
        assertEquals(24, ShelfHeaderPolicy.topPaddingDp(74, 3f))
    }
}
