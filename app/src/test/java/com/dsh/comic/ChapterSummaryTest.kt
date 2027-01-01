package com.dsh.comic

import com.dsh.comic.llm.ChapterSummary
import com.dsh.comic.llm.ChapterSummary.Preset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R80 / 清单 D-10：[ChapterSummary] 的纯逻辑测试（提示词预设、正文节选、缓存 key 敏感度、未配置引导）。
 * 不碰网络：未开启云端 LLM 时 summarize 直接返回 NeedsConfig。
 */
class ChapterSummaryTest {

    @Test
    fun presetsCoverFourModesAndFallbackToPlot() {
        assertEquals(4, ChapterSummary.PRESETS.size)
        assertEquals(
            listOf("剧情梗概", "人物关系", "一句话", "自定义"),
            ChapterSummary.PRESETS.map { it.title },
        )
        assertEquals(Preset.PLOT, ChapterSummary.presetOf("plot"))
        assertEquals(Preset.CAST, ChapterSummary.presetOf("cast"))
        assertEquals(Preset.ONE_LINE, ChapterSummary.presetOf("one_line"))
        assertEquals(Preset.CUSTOM, ChapterSummary.presetOf("custom"))
        assertEquals(Preset.PLOT, ChapterSummary.presetOf("no-such-preset"))
        assertEquals(Preset.PLOT, ChapterSummary.presetOf(null))
        assertEquals(Preset.PLOT, ChapterSummary.presetOf("   "))
        // 三个内置预设必须有非空要求；自定义为空（由用户填）
        for (p in listOf(Preset.PLOT, Preset.CAST, Preset.ONE_LINE)) {
            assertTrue(p.title + " 缺 instruction", p.instruction.isNotBlank())
        }
        assertTrue(Preset.CUSTOM.instruction.isEmpty())
    }

    @Test
    fun sourceSnippetTrimsAndTruncates() {
        assertEquals("abc", ChapterSummary.sourceSnippet("  abc \n"))
        assertEquals("", ChapterSummary.sourceSnippet("   "))
        assertEquals("", ChapterSummary.sourceSnippet("abc", 0))
        val exact = "x".repeat(ChapterSummary.MAX_SOURCE_CHARS)
        assertEquals(exact, ChapterSummary.sourceSnippet(exact))
        val longer = "y".repeat(ChapterSummary.MAX_SOURCE_CHARS + 50)
        val snip = ChapterSummary.sourceSnippet(longer)
        assertTrue(snip.endsWith("（后文已截断）"))
        assertEquals(ChapterSummary.MAX_SOURCE_CHARS, snip.substringBefore("\n").length)
        // 小上限也遵守
        val tiny = ChapterSummary.sourceSnippet("一二三四五六", 3)
        assertTrue(tiny.startsWith("一二三"))
        assertTrue(tiny.endsWith("（后文已截断）"))
    }

    @Test
    fun buildPromptCarriesTitleInstructionAndBody() {
        val p = ChapterSummary.buildPrompt(Preset.PLOT, "", "第一章 出发", "  正文内容在这里  ")
        assertEquals(ChapterSummary.SYSTEM_PROMPT, p.system)
        assertTrue(p.system.contains("只根据"))
        assertTrue(p.user.contains("章节标题：第一章 出发"))
        assertTrue(p.user.contains("要求：${Preset.PLOT.instruction}"))
        assertTrue(p.user.contains("章节正文（节选）：\n正文内容在这里"))
        assertTrue(!p.user.contains("  正文内容在这里  "))
    }

    @Test
    fun emptyTitleFallsBackAndCustomUsesUserInstruction() {
        val p = ChapterSummary.buildPrompt(Preset.CUSTOM, "  只列伏笔与回收  ", "   ", "正文")
        assertTrue(p.user.contains("章节标题：（未命名章节）"))
        assertTrue(p.user.contains("要求：只列伏笔与回收"))
    }

    @Test
    fun cacheKeyIsDeterministicAndSensitiveToEveryInput() {
        val base = ChapterSummary.cacheKey("book1", 0, "deepseek-chat", "plot", "", "正文A")
        assertEquals(base, ChapterSummary.cacheKey("book1", 0, "deepseek-chat", "plot", "", "正文A"))
        assertEquals(64, base.length)
        assertTrue(base.all { it in '0'..'9' || it in 'a'..'f' })

        assertNotEquals(base, ChapterSummary.cacheKey("book2", 0, "deepseek-chat", "plot", "", "正文A"))
        assertNotEquals(base, ChapterSummary.cacheKey("book1", 1, "deepseek-chat", "plot", "", "正文A"))
        assertNotEquals(base, ChapterSummary.cacheKey("book1", 0, "gpt-4o-mini", "plot", "", "正文A"))
        assertNotEquals(base, ChapterSummary.cacheKey("book1", 0, "deepseek-chat", "cast", "", "正文A"))
        assertNotEquals(base, ChapterSummary.cacheKey("book1", 0, "deepseek-chat", "custom", "只列伏笔", "正文A"))
        assertNotEquals(base, ChapterSummary.cacheKey("book1", 0, "deepseek-chat", "plot", "", "正文B"))
        // 自定义要求的首尾空白不影响 key（写入前会 trim）
        assertEquals(
            ChapterSummary.cacheKey("book1", 0, "m", "custom", "要求", "正文"),
            ChapterSummary.cacheKey("book1", 0, "m", "custom", "  要求  ", "正文"),
        )
    }
}
