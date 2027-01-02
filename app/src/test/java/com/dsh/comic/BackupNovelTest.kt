package com.dsh.comic

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.dsh.comic.novel.Novel
import com.dsh.comic.novel.NovelFormat
import com.dsh.comic.novel.NovelStore
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * [Backup] 小说字段（`novels` + `novelSchema`，v0.13.461）测试。
 *
 * 口径：备份不含正文；恢复只按本机 `books/` 文件是否还在决定恢复或计 missing；
 * 旧备份没有 `novels` 字段时**不动本机小说**；全局键清单登记 8 个 `novel_*` 设置键。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackupNovelTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        runCatching { NovelStore.dir(ctx).deleteRecursively() }
        NovelStore.clearMemory()
        ctx.getSharedPreferences("comic_reader", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun novelJson(
        id: String,
        localFile: String,
        format: String = "TXT",
        title: String = "书 $id",
    ) = JSONObject().apply {
        put("id", id)
        put("title", title)
        put("author", "作者")
        put("format", format)
        put("localFile", localFile)
        put("sizeBytes", 100L)
        put("chapterCount", 2)
        put("totalChars", 300)
        put("encoding", "UTF-8")
        put("addedAt", 123L)
        put("originUri", "content://x/$id")
        put("hasCover", true)
    }

    private fun putBook(localFile: String) {
        val books = NovelStore.booksDir(ctx)
        books.mkdirs()
        File(books, localFile).writeText("dummy")
    }

    private fun sampleNovel(id: String, localFile: String) = Novel(
        id = id,
        title = "本地书 $id",
        author = "作者",
        format = NovelFormat.TXT,
        localFile = localFile,
        sizeBytes = 100L,
        chapterCount = 2,
        totalChars = 300,
        encoding = "UTF-8",
        addedAt = 123L,
        originUri = "content://x/$id",
        hasCover = true,
    )

    @Test
    fun exportOmitsNovelsWhenEmptyAndIncludesSchemaWhenPresent() {
        val empty = JSONObject(Backup.exportJson(ctx))
        assertFalse("没有小说时不应写 novels 字段", empty.has("novels"))
        assertFalse(empty.has("novelSchema"))

        val novel = sampleNovel("n1", "n1.txt")
        assertTrue(NovelStore.saveIndex(ctx, listOf(novel)))
        val root = JSONObject(Backup.exportJson(ctx))
        assertTrue(root.has("novels"))
        assertEquals(Backup.NOVEL_SCHEMA, root.getInt("novelSchema"))
        val arr = root.getJSONArray("novels")
        assertEquals(1, arr.length())
        val o = arr.getJSONObject(0)
        assertEquals("n1", o.getString("id"))
        assertEquals("本地书 n1", o.getString("title"))
        assertEquals("TXT", o.getString("format"))
        assertEquals("n1.txt", o.getString("localFile"))
        assertEquals("UTF-8", o.getString("encoding"))
        assertEquals(true, o.getBoolean("hasCover"))
    }

    @Test
    fun importRestoresExistingFilesMergesLocalAndCountsMissing() {
        // 本机已有一本（备份里没有）→ 保留
        assertTrue(NovelStore.saveIndex(ctx, listOf(sampleNovel("local", "local.txt"))))
        putBook("n1.txt")

        val backup = JSONObject().apply {
            put("version", Backup.VERSION)
            put(
                "novels",
                JSONArray().apply {
                    put(novelJson("n1", "n1.txt"))
                    put(novelJson("n2", "n2.txt"))
                },
            )
            put("novelSchema", Backup.NOVEL_SCHEMA)
            put("prefs", JSONObject())
        }
        val res = Backup.importJson(ctx, backup.toString())
        assertEquals(1, res.novels)
        assertEquals(1, res.novelMissing)
        assertEquals("missing 总数应包含缺失小说", 1, res.missing)
        val ids = NovelStore.list(ctx).map { it.id }.toSet()
        assertEquals(setOf("local", "n1"), ids)
        val restored = NovelStore.list(ctx).first { it.id == "n1" }
        assertEquals("书 n1", restored.title)
        assertEquals(NovelFormat.TXT, restored.format)
        assertEquals("n1.txt", restored.localFile)
    }

    @Test
    fun oldBackupWithoutNovelsDoesNotTouchLocalNovels() {
        assertTrue(NovelStore.saveIndex(ctx, listOf(sampleNovel("keep", "keep.txt"))))
        val res = Backup.importJson(ctx, """{"version":1,"prefs":{}}""")
        assertEquals(0, res.novels)
        assertEquals(0, res.novelMissing)
        assertEquals(0, res.missing)
        assertEquals(listOf("keep"), NovelStore.list(ctx).map { it.id })
    }

    @Test
    fun futureNovelSchemaSkipsNovelsAndKeepsLocal() {
        // R103：嵌套 novelSchema 高于当前支持版本 → 整段跳过并保本机小说，结果带说明
        assertTrue(NovelStore.saveIndex(ctx, listOf(sampleNovel("local", "local.txt"))))
        putBook("n1.txt")
        val backup = JSONObject().apply {
            put("version", Backup.VERSION)
            put("novels", JSONArray().apply { put(novelJson("n1", "n1.txt")) })
            put("novelSchema", Backup.NOVEL_SCHEMA + 1)
            put("prefs", JSONObject())
        }
        val res = Backup.importJson(ctx, backup.toString())
        assertEquals(0, res.novels)
        assertEquals(0, res.novelMissing)
        assertEquals(listOf("local"), NovelStore.list(ctx).map { it.id })
        assertTrue(res.note.contains("novelSchema ${Backup.NOVEL_SCHEMA + 1}"))
    }

    @Test
    fun legacyNovelsWithoutSchemaFieldStillApplies() {
        // R103：旧备份无 novelSchema 字段按 v0 读取，照常应用
        putBook("n1.txt")
        val backup = JSONObject().apply {
            put("version", Backup.VERSION)
            put("novels", JSONArray().apply { put(novelJson("n1", "n1.txt")) })
            put("prefs", JSONObject())
        }
        val res = Backup.importJson(ctx, backup.toString())
        assertEquals(1, res.novels)
        assertEquals(setOf("n1"), NovelStore.list(ctx).map { it.id }.toSet())
    }

    @Test
    fun parseNovelEntriesSkipsDirtyEntriesAndCountsOnlyMissingFiles() {
        putBook("ok.txt")
        val arr = JSONArray().apply {
            put(novelJson("", "ok.txt")) // 无 id
            put(novelJson("x", "")) // 无 localFile
            put(novelJson("y", "../evil.txt")) // 路径穿越
            put(novelJson("z", "sub\\evil.txt")) // Windows 分隔符
            put(novelJson("u", "ok.txt", format = "NOPE")) // 未知格式
            put(novelJson("gone", "gone.txt")) // 合法但文件缺失
            put(novelJson("ok", "ok.txt", format = "EPUB")) // 合法且存在
        }
        val (incoming, missing) = Backup.parseNovelEntries(arr, NovelStore.booksDir(ctx))
        assertEquals(1, missing)
        assertEquals(1, incoming.size)
        assertEquals("ok", incoming[0].id)
        assertEquals(NovelFormat.EPUB, incoming[0].format)
    }

    @Test
    fun restoreSummaryMentionsNovelsAndDistinguishesAllMissingAreNovels() {
        val allNovelMissing = Backup.restoreSummaryText(
            Backup.Result(0, 0, 0, 0, missing = 3, novels = 2, novelMissing = 3),
            unlocked = true,
        )
        assertTrue(allNovelMissing.contains("小说 2 本（正文需在本机）"))
        assertTrue(allNovelMissing.contains("另有 3 本小说备份里有记录但本机没有文件，未恢复"))

        val mixedMissing = Backup.restoreSummaryText(
            Backup.Result(0, 0, 4, 0, missing = 3, novels = 1, novelMissing = 1),
            unlocked = true,
        )
        assertTrue(mixedMissing.contains("小说 1 本（正文需在本机）"))
        assertTrue(mixedMissing.contains("另有 3 本在备份里有记录但本机没有文件，未恢复"))

        val noNovels = Backup.restoreSummaryText(Backup.Result(0, 0, 0, 1), unlocked = true)
        assertFalse(noNovels.contains("小说"))

        val locked = Backup.restoreSummaryText(
            Backup.Result(0, 0, 0, 0, missing = 3, novels = 1, novelMissing = 1),
            unlocked = false,
        )
        assertFalse("锁定态不暴露缺失数量", locked.contains("3 本"))
        assertTrue(locked.contains("另有部分备份记录在本机找不到文件，未恢复"))
    }

    @Test
    fun allGlobalPrefsKeysCoverNovelSettingsAndExcludeFromRetain() {
        val novelKeys = setOf(
            "novel_reader_font_size", "novel_reader_line_gap", "novel_reader_para_gap",
            "novel_reader_margin", "novel_reader_bg", "novel_reader_mode", "novel_reader_volkey",
            "novel_shelf_sort", "novel_shelf_filter",
            // R113 左右翻页模式定时自动翻页间隔档位
            "novel_reader_auto_turn_level",
            // R55 / D-02 排版增强（字体族 / 字重 / 内容宽度 / 隐藏空行 / 分栏 / 常亮 / 自定义配色）
            "novel_reader_font_family", "novel_reader_font_weight", "novel_reader_content_width",
            "novel_reader_hide_blank", "novel_reader_columns", "novel_reader_keep_screen_on",
            "novel_reader_theme_custom",
            // R58 / D-05 小说朗读（语速 / 自动续读 / 睡眠定时档位）
            "novel_tts_speed", "novel_tts_auto_continue", "novel_tts_sleep",
            // R62 / D-06 对白样式（开关 + 引号集）
            "novel_dialogue_style", "novel_dialogue_quotes",
        )
        assertTrue("全局键清单应登记全部小说设置键", Backup.ALL_GLOBAL_PREFS_KEYS.containsAll(novelKeys))
        assertTrue("小说设置键不应进保留白名单", Backup.SNAPSHOT_RETAIN_KEYS.intersect(novelKeys).isEmpty())
    }

    @Test
    fun novelAnnotationsPrefsFallIntoBookmarksCategory() {
        // R57 / D-04：`novel_annotations_<书 id>` 与书签同归「书签与摘录」分类，随备份导出 / 恢复
        assertEquals(Backup.Category.BOOKMARKS, Backup.categoryOfPref("novel_annotations_abc123"))
        assertEquals(Backup.Category.BOOKMARKS, Backup.categoryOfPref("novel_bookmarks_abc123"))
        assertFalse(Backup.ALL_GLOBAL_PREFS_KEYS.any { it.startsWith("novel_annotations_") })
    }
}
