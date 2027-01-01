package com.dsh.comic

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.dsh.comic.llm.ChapterSummary
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * R80 / 清单 D-10：[ChapterSummary] 的缓存与引导行为（Robolectric，不联网）。
 *
 * 覆盖：缓存目录独立于 translate；写入 / 读出 / 覆盖；独立计数与清空；清空不碰别的目录；
 * 未开启云端 LLM 时返回 NeedsConfig 且不写缓存。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChapterSummaryCacheTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ChapterSummary.cacheDir(ctx).deleteRecursively()
        File(ctx.filesDir, "translate").deleteRecursively()
        ctx.getSharedPreferences("comic_reader", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun cacheDirIsIndependentFromTranslate() {
        assertEquals("summaries", ChapterSummary.cacheDir(ctx).name)
        assertEquals(ctx.filesDir.absolutePath, ChapterSummary.cacheDir(ctx).parentFile?.absolutePath)
        assertTrue(ChapterSummary.cacheDir(ctx).absolutePath != File(ctx.filesDir, "translate").absolutePath)
    }

    @Test
    fun writeReadAndStatsRoundTrip() {
        assertEquals(0, ChapterSummary.cacheStats(ctx).first)
        assertEquals(0L, ChapterSummary.cacheStats(ctx).second)
        assertNull(ChapterSummary.readCache(ctx, "missing"))

        val k1 = ChapterSummary.cacheKey("book1", 0, "m", "plot", "", "正文一")
        val k2 = ChapterSummary.cacheKey("book1", 1, "m", "plot", "", "正文二")
        ChapterSummary.writeCache(ctx, k1, "  总结一  ")
        ChapterSummary.writeCache(ctx, k2, "总结二")
        assertEquals("总结一", ChapterSummary.readCache(ctx, k1))
        assertEquals("总结二", ChapterSummary.readCache(ctx, k2))
        val st = ChapterSummary.cacheStats(ctx)
        assertEquals(2, st.first)
        assertTrue(st.second > 0L)
        // 只统计 summaries 下的 .txt（临时文件 / 其他目录不算）
        File(ChapterSummary.cacheDir(ctx), "leftover.tmp").writeText("zzz")
        assertEquals(2, ChapterSummary.cacheStats(ctx).first)
        File(ChapterSummary.cacheDir(ctx), "leftover.tmp").delete()

        // 覆盖写：同 key 只有一篇
        ChapterSummary.writeCache(ctx, k1, "新的总结一")
        assertEquals("新的总结一", ChapterSummary.readCache(ctx, k1))
        assertEquals(2, ChapterSummary.cacheStats(ctx).first)
    }

    @Test
    fun clearOnlyRemovesSummariesAndKeepsOtherDirs() {
        val translateDir = File(ctx.filesDir, "translate").apply { mkdirs() }
        val translateFile = File(translateDir, "t.txt").apply { writeText("译文缓存不能删") }
        val novelDir = File(ctx.filesDir, "novels").apply { mkdirs() }
        val novelFile = File(novelDir, "n.txt").apply { writeText("小说正文不能删") }
        ChapterSummary.writeCache(ctx, ChapterSummary.cacheKey("b", 0, "m", "plot", "", "a"), "一")
        ChapterSummary.writeCache(ctx, ChapterSummary.cacheKey("b", 1, "m", "plot", "", "b"), "二")
        assertEquals(2, ChapterSummary.cacheStats(ctx).first)

        val removed = ChapterSummary.clearCache(ctx)
        assertEquals(2, removed)
        assertEquals(0, ChapterSummary.cacheStats(ctx).first)
        assertNull(ChapterSummary.readCache(ctx, ChapterSummary.cacheKey("b", 0, "m", "plot", "", "a")))
        // 翻译缓存与小说正文不受影响
        assertTrue(translateFile.isFile)
        assertEquals("译文缓存不能删", translateFile.readText())
        assertTrue(novelFile.isFile)
    }

    @Test
    fun summarizeWithoutCloudLlmReturnsGuidanceAndWritesNothing() = runBlocking {
        Prefs.setCloudLlmOn(ctx, false)
        val out = ChapterSummary.summarize(ctx, "book", 0, "第一章", "正文内容")
        assertTrue(out is ChapterSummary.Outcome.NeedsConfig)
        assertTrue((out as ChapterSummary.Outcome.NeedsConfig).message.contains("云端 LLM"))
        assertEquals(0, ChapterSummary.cacheStats(ctx).first)
    }

    @Test
    fun summarizeEmptyTextAndEmptyCustomFailFast() = runBlocking {
        val blank = ChapterSummary.summarize(ctx, "book", 0, "第一章", "   ")
        assertTrue(blank is ChapterSummary.Outcome.Failed)

        Prefs.setCloudLlmOn(ctx, true)
        val noCustom = ChapterSummary.summarize(
            ctx, "book", 0, "第一章", "正文", preset = ChapterSummary.Preset.CUSTOM, custom = "  ",
        )
        assertTrue(noCustom is ChapterSummary.Outcome.Failed)
        assertNotNull((noCustom as ChapterSummary.Outcome.Failed).message)
    }
}
