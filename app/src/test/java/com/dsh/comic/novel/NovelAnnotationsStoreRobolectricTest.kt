package com.dsh.comic.novel

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.dsh.comic.novel.NovelStore.NovelAnnotation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 小说标注存储（R57 / D-04）：`novel_annotations_<书 id>` 存取往返、坏数据逐条跳过、
 * 与书签分键互不影响、删书一并清掉标注键。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NovelAnnotationsStoreRobolectricTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        runCatching { NovelStore.dir(ctx).deleteRecursively() }
        NovelStore.clearMemory()
        ctx.getSharedPreferences(NovelStore.NOVEL_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun sampleNovel(id: String) = Novel(
        id = id,
        title = "书名 $id",
        author = "作者",
        format = NovelFormat.TXT,
        localFile = "$id.txt",
        sizeBytes = 1234L,
        chapterCount = 3,
        totalChars = 5000,
        encoding = "UTF-8",
        addedAt = 100L,
        originUri = "content://test/$id",
        hasCover = false,
    )

    @Test
    fun saveAndLoadRoundTripKeepsAllFields() {
        val list = listOf(
            NovelAnnotation(
                id = "an_1", ch = 0, start = 8, end = 12, quote = "风起云涌",
                style = NovelAnnotations.STYLE_HIGHLIGHT, note = "开篇伏笔", createdAt = 111L,
            ),
            NovelAnnotation(
                id = "an_2", ch = 2, start = 0, end = 3, quote = "第三章",
                style = NovelAnnotations.STYLE_UNDERLINE, note = "", createdAt = 222L,
            ),
            NovelAnnotation(
                id = "an_3", ch = 2, start = 10, end = 14, quote = "甲乙丙丁",
                style = NovelAnnotations.STYLE_SOFT, note = "待复核", createdAt = 333L,
            ),
        )
        NovelStore.saveAnnotations(ctx, "book1", list)
        assertEquals(list, NovelStore.annotations(ctx, "book1"))
        // 另一本书互不串
        assertTrue(NovelStore.annotations(ctx, "book2").isEmpty())
        // 与书签分键：标注不影响书签
        assertTrue(NovelStore.bookmarks(ctx, "book1").isEmpty())
    }

    @Test
    fun dirtyEntriesAreSkippedOneByOneWithoutLosingValidOnes() {
        val raw = """
            [
              {"id":"", "ch":0, "start":0, "end":2, "quote":"无id"},
              {"id":"q", "ch":0, "start":0, "end":2, "quote":""},
              {"id":"s", "ch":0, "start":-1, "end":2, "quote":"负起点"},
              {"id":"r", "ch":0, "start":5, "end":5, "quote":"空区间"},
              {"id":"b", "ch":0, "start":6, "end":3, "quote":"反向"},
              "not-an-object",
              {"id":"ok", "ch":1, "start":3, "end":7, "quote":"有效片段", "style":9, "note":"n", "createdAt":9}
            ]
        """.trimIndent()
        ctx.getSharedPreferences(NovelStore.NOVEL_PREFS, Context.MODE_PRIVATE)
            .edit().putString("novel_annotations_book1", raw).commit()
        val out = NovelStore.annotations(ctx, "book1")
        assertEquals(1, out.size)
        val a = out[0]
        assertEquals("ok", a.id)
        assertEquals(1, a.ch)
        assertEquals(3, a.start)
        assertEquals(7, a.end)
        assertEquals("有效片段", a.quote)
        assertEquals("越界样式夹回上限", NovelAnnotations.STYLE_SOFT, a.style)
        assertEquals("n", a.note)
        assertEquals(9L, a.createdAt)
    }

    @Test
    fun corruptJsonReturnsEmptyList() {
        ctx.getSharedPreferences(NovelStore.NOVEL_PREFS, Context.MODE_PRIVATE)
            .edit().putString("novel_annotations_book1", "{bad json").commit()
        assertTrue(NovelStore.annotations(ctx, "book1").isEmpty())
    }

    @Test
    fun removeNovelAlsoClearsItsAnnotations() {
        val n = sampleNovel("book1")
        assertTrue(NovelStore.saveIndex(ctx, listOf(n)))
        NovelStore.saveAnnotations(
            ctx, "book1",
            listOf(NovelAnnotation(id = "x", ch = 0, start = 0, end = 2, quote = "一二", createdAt = 1L)),
        )
        val sp = ctx.getSharedPreferences(NovelStore.NOVEL_PREFS, Context.MODE_PRIVATE)
        assertTrue(sp.contains("novel_annotations_book1"))
        NovelStore.remove(ctx, n)
        assertFalse("删书应清掉 novel_annotations_<id> 键", sp.contains("novel_annotations_book1"))
        assertTrue(NovelStore.annotations(ctx, "book1").isEmpty())
    }
}
