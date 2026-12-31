package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R46 / A-09：备份分类勾选（ExportScope）与偏好键归类纯逻辑测试。
 */
class BackupExportScopeTest {

    @Test
    fun sixCategoriesInOrder() {
        assertEquals(
            listOf(
                Backup.Category.READING, Backup.Category.PROGRESS, Backup.Category.BOOKMARKS,
                Backup.Category.STATS, Backup.Category.SOURCES, Backup.Category.SHELF,
            ),
            Backup.Category.values().toList(),
        )
    }

    @Test
    fun defaultScopeIncludesEverything() {
        val s = Backup.ExportScope()
        Backup.Category.values().forEach { assertTrue("默认应包含 $it", s.includes(it)) }
    }

    @Test
    fun emptyScopeIncludesNothing() {
        val s = Backup.ExportScope(emptySet())
        Backup.Category.values().forEach { assertFalse(s.includes(it)) }
        assertFalse(s.acceptsPref("fit_mode"))
    }

    @Test
    fun comicProgressKeysGoToProgress() {
        assertEquals(Backup.Category.PROGRESS, Backup.categoryOfPref("last_page_abc"))
        assertEquals(Backup.Category.PROGRESS, Backup.categoryOfPref("last_pos_abc"))
        assertEquals(Backup.Category.PROGRESS, Backup.categoryOfPref("opened_at_abc"))
    }

    @Test
    fun novelProgressKeysGoToProgress() {
        assertEquals(Backup.Category.PROGRESS, Backup.categoryOfPref("novel_progress_abc"))
        assertEquals(Backup.Category.PROGRESS, Backup.categoryOfPref("novel_opened_at_abc"))
    }

    @Test
    fun bookmarkKeysGoToBookmarks() {
        assertEquals(Backup.Category.BOOKMARKS, Backup.categoryOfPref("page_bookmarks_abc"))
        assertEquals(Backup.Category.BOOKMARKS, Backup.categoryOfPref("novel_bookmarks_abc"))
    }

    @Test
    fun statKeysGoToStats() {
        assertEquals(Backup.Category.STATS, Backup.categoryOfPref("stat_sec_2026-12-27"))
        assertEquals(Backup.Category.STATS, Backup.categoryOfPref("stat_pages_total"))
        // R63 / D-07：小说统计键与当日区间也归统计分类
        assertEquals(Backup.Category.STATS, Backup.categoryOfPref("stat_novel_sec_2026-12-27"))
        assertEquals(Backup.Category.STATS, Backup.categoryOfPref("stat_novel_chars_total"))
        assertEquals(Backup.Category.STATS, Backup.categoryOfPref("stat_novel_ranges_2026-12-27"))
    }

    @Test
    fun sourceSubscriptionKeysGoToSources() {
        listOf("rss_sources_v1", "remote_sources_v1", "source_repo_subs_v1", "remote_sort", "source_health_keyword")
            .forEach { assertEquals(Backup.Category.SOURCES, Backup.categoryOfPref(it)) }
    }

    @Test
    fun ordinaryPrefsGoToReading() {
        listOf("fit_mode", "dark_mode", "novel_reader_font_size", "download_concurrency")
            .forEach { assertEquals(Backup.Category.READING, Backup.categoryOfPref(it)) }
    }

    @Test
    fun secretsNeverAcceptedEvenInFullScope() {
        Backup.SECRET_PREFS_KEYS.forEach {
            assertFalse("凭据 $it 不应被任何范围接受", Backup.ExportScope().acceptsPref(it))
            assertFalse(Backup.ExportScope(Backup.Category.values().toSet()).acceptsPref(it))
        }
    }

    @Test
    fun scopeFiltersOutUncheckedCategory() {
        val onlyReading = Backup.ExportScope(setOf(Backup.Category.READING))
        assertTrue(onlyReading.acceptsPref("fit_mode"))
        assertFalse(onlyReading.acceptsPref("last_page_abc"))
        assertFalse(onlyReading.acceptsPref("stat_sec_2026-12-27"))
        assertFalse(onlyReading.acceptsPref("rss_sources_v1"))
    }

    @Test
    fun sourceCategoryCoversSourcePrefsOnly() {
        val onlySources = Backup.ExportScope(setOf(Backup.Category.SOURCES))
        assertTrue(onlySources.acceptsPref("rss_sources_v1"))
        assertFalse(onlySources.acceptsPref("fit_mode"))
        assertFalse(onlySources.acceptsPref("page_bookmarks_x"))
    }

    @Test
    fun scopeEqualityAndCopyBehaves() {
        val a = Backup.ExportScope(setOf(Backup.Category.READING, Backup.Category.STATS))
        val b = a.copy(categories = a.categories + Backup.Category.PROGRESS)
        assertTrue(b.includes(Backup.Category.PROGRESS))
        assertFalse(a.includes(Backup.Category.PROGRESS))
        assertEquals(a, Backup.ExportScope(setOf(Backup.Category.STATS, Backup.Category.READING)))
    }
}