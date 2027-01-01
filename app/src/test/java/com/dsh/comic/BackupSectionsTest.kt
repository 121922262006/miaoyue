package com.dsh.comic

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.dsh.comic.source.ComicSource
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R101：备份顶层分节「写出 / 应用」口径测试。
 *
 * 核心回归：导出时未勾选「书源与订阅」分类，不能写出 `sources: []`——恢复端会把显式空数组
 * 当成「用户确实没有书源」把本机书源清空；未勾选的分类必须整节省略（与书架段一致）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackupSectionsTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        SourceStore.save(ctx, emptyList())
        ctx.getSharedPreferences("comic_reader", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun localSource(id: String) = ComicSource(id = id, name = "源 $id", url = "https://$id.example")

    // ---------- 纯逻辑：分节写出 ----------

    @Test
    fun writesSourcesFollowsSourceCategory() {
        assertTrue(BackupSections.writesSources(Backup.ExportScope()))
        assertTrue(BackupSections.writesSources(Backup.ExportScope(setOf(Backup.Category.SOURCES))))
        assertFalse(BackupSections.writesSources(Backup.ExportScope(setOf(Backup.Category.READING))))
        assertFalse(
            BackupSections.writesSources(
                Backup.ExportScope(Backup.Category.values().toSet() - Backup.Category.SOURCES)
            )
        )
    }

    @Test
    fun writesShelfFollowsShelfCategory() {
        assertTrue(BackupSections.writesShelf(Backup.ExportScope()))
        assertFalse(BackupSections.writesShelf(Backup.ExportScope(setOf(Backup.Category.SOURCES))))
        assertFalse(
            BackupSections.writesShelf(
                Backup.ExportScope(Backup.Category.values().toSet() - Backup.Category.SHELF)
            )
        )
    }

    // ---------- 纯逻辑：恢复端 sources 处置 ----------

    @Test
    fun missingSourcesKeyKeepsLocalSources() {
        assertEquals(
            BackupSections.SourcesAction.SKIP_KEEP_LOCAL,
            BackupSections.sourcesAction(hasSourcesKey = false, arrayLen = 0, parsedCount = 0),
        )
    }

    @Test
    fun explicitEmptySourcesClearsLocalSources() {
        assertEquals(
            BackupSections.SourcesAction.CLEAR,
            BackupSections.sourcesAction(hasSourcesKey = true, arrayLen = 0, parsedCount = 0),
        )
    }

    @Test
    fun nonEmptySourcesApplyOnlyWhenSomethingParsed() {
        assertEquals(
            BackupSections.SourcesAction.APPLY,
            BackupSections.sourcesAction(hasSourcesKey = true, arrayLen = 2, parsedCount = 1),
        )
        assertEquals(
            BackupSections.SourcesAction.APPLY,
            BackupSections.sourcesAction(hasSourcesKey = true, arrayLen = 2, parsedCount = 2),
        )
        assertEquals(
            BackupSections.SourcesAction.SKIP_KEEP_LOCAL,
            BackupSections.sourcesAction(hasSourcesKey = true, arrayLen = 2, parsedCount = 0),
        )
    }

    // ---------- 端到端：导出 / 恢复 ----------

    @Test
    fun exportWithoutSourceCategoryOmitsSourceSections() {
        SourceStore.save(ctx, listOf(localSource("s1")))
        val scope = Backup.ExportScope(Backup.Category.values().toSet() - Backup.Category.SOURCES)
        val root = JSONObject(Backup.exportJson(ctx, scope))
        assertFalse("未勾选书源分类时不应写出 sources 键", root.has("sources"))
        assertFalse("未勾选书源分类时不应写出 subs 键", root.has("subs"))
    }

    @Test
    fun exportWithFullScopeKeepsSourceSections() {
        SourceStore.save(ctx, listOf(localSource("s1")))
        val root = JSONObject(Backup.exportJson(ctx))
        assertTrue(root.has("sources"))
        assertEquals(1, root.getJSONArray("sources").length())
        assertEquals("s1", root.getJSONArray("sources").getJSONObject(0).getString("id"))
        assertTrue(root.has("subs"))
    }

    @Test
    fun roundTripWithoutSourcesCategoryKeepsLocalSources() {
        SourceStore.save(ctx, listOf(localSource("s1"), localSource("s2")))
        val scope = Backup.ExportScope(Backup.Category.values().toSet() - Backup.Category.SOURCES)
        val exported = Backup.exportJson(ctx, scope)
        // 模拟导出后本机又导入了一个新源，再恢复这份「不含书源」的备份
        SourceStore.save(ctx, listOf(localSource("s1"), localSource("s2"), localSource("s3")))
        val res = Backup.importJson(ctx, exported)
        assertEquals(0, res.sources)
        assertEquals(setOf("s1", "s2", "s3"), SourceStore.list(ctx).map { it.id }.toSet())
    }

    @Test
    fun importMissingSourcesKeyKeepsLocalAndExplicitEmptyClears() {
        SourceStore.save(ctx, listOf(localSource("s1")))

        // 旧备份 / 缺省键：跳过，保留本机源
        val old = Backup.importJson(ctx, """{"version":1,"prefs":{}}""")
        assertEquals(0, old.sources)
        assertEquals(listOf("s1"), SourceStore.list(ctx).map { it.id })

        // 显式空数组：用户确实没有书源，清空（保持既有语义）
        val cleared = Backup.importJson(ctx, """{"version":1,"sources":[],"prefs":{}}""")
        assertEquals(0, cleared.sources)
        assertTrue(SourceStore.list(ctx).isEmpty())
    }
}
