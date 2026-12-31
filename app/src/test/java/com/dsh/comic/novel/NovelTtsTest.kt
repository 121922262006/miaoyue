package com.dsh.comic.novel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 小说朗读纯逻辑（R58 / D-05）：语速 / 睡眠档位归一、整章切段（段落 / 句子 / 原文偏移 / 跳过空段与占位）、
 * 占位清洗、英文句点边界、超长句再切、按偏移找起读段。
 */
class NovelTtsTest {

    @Test
    fun normalizeSpeedClampsAndDefaults() {
        assertEquals(100, NovelTts.normalizeSpeed(0))
        assertEquals(100, NovelTts.normalizeSpeed(-5))
        assertEquals(50, NovelTts.normalizeSpeed(30))
        assertEquals(60, NovelTts.normalizeSpeed(60))
        assertEquals(100, NovelTts.normalizeSpeed(100))
        assertEquals(200, NovelTts.normalizeSpeed(250))
    }

    @Test
    fun normalizeSleepAcceptsOnlyKnownGears() {
        assertEquals(NovelTts.SLEEP_OFF, NovelTts.normalizeSleep(0))
        assertEquals(NovelTts.SLEEP_15, NovelTts.normalizeSleep(15))
        assertEquals(NovelTts.SLEEP_30, NovelTts.normalizeSleep(30))
        assertEquals(NovelTts.SLEEP_60, NovelTts.normalizeSleep(60))
        assertEquals(NovelTts.SLEEP_CHAPTER_END, NovelTts.normalizeSleep(-1))
        assertEquals(NovelTts.SLEEP_OFF, NovelTts.normalizeSleep(20))
        assertEquals(NovelTts.SLEEP_OFF, NovelTts.normalizeSleep(-7))
    }

    @Test
    fun speedLabelFormatsOneOrTwoDecimals() {
        assertEquals("1.0x", NovelTts.speedLabel(100))
        assertEquals("0.75x", NovelTts.speedLabel(75))
        assertEquals("1.25x", NovelTts.speedLabel(125))
        assertEquals("1.5x", NovelTts.speedLabel(150))
        assertEquals("2.0x", NovelTts.speedLabel(200))
        // 越界先钳位再格式化
        assertEquals("0.5x", NovelTts.speedLabel(10))
    }

    @Test
    fun segmentsSplitParagraphsAndSentencesWithOriginalOffsets() {
        val text = "第一句。第二句！\n\n第三句？"
        val out = NovelTts.segments(text)
        assertEquals(3, out.size)
        assertEquals(NovelTts.Segment(0, 0, 4, "第一句。"), out[0])
        assertEquals(NovelTts.Segment(0, 4, 8, "第二句！"), out[1])
        assertEquals(NovelTts.Segment(2, 10, 14, "第三句？"), out[2])
        for (s in out) assertEquals(s.text, text.substring(s.start, s.end))
    }

    @Test
    fun skipsBlankAndPlaceholderOnlyParagraphs() {
        val text = "　\n[图片]\n正文内容。"
        val out = NovelTts.segments(text)
        assertEquals(1, out.size)
        val at = text.indexOf("正文内容。")
        assertEquals(NovelTts.Segment(2, at, at + 5, "正文内容。"), out[0])
    }

    @Test
    fun inlinePlaceholderIsStrippedAndOffsetsStayOnOriginalText() {
        val text = "开头 [图片] 后面。"
        val out = NovelTts.segments(text)
        assertEquals(1, out.size)
        assertEquals("开头 后面。", out[0].text)
        assertEquals(0, out[0].start)
        assertEquals(text.length, out[0].end)
    }

    @Test
    fun closingQuotesAfterTerminatorStayWithSentence() {
        val text = "他说：“好。”然后走了。"
        val out = NovelTts.segments(text)
        assertEquals(listOf("他说：“好。”", "然后走了。"), out.map { it.text })
        for (s in out) assertEquals(s.text, text.substring(s.start, s.end))
    }

    @Test
    fun repeatedTerminatorsAndTailWithoutPunctuation() {
        val out = NovelTts.segments("真的……好吧！？结束")
        assertEquals(listOf("真的……", "好吧！？", "结束"), out.map { it.text })
    }

    @Test
    fun englishPeriodSplitsOnlyAtBoundary() {
        val out = NovelTts.segments("Price is 3.14 today. Next one")
        assertEquals(listOf("Price is 3.14 today.", "Next one"), out.map { it.text })
    }

    @Test
    fun cleanSpeechCollapsesWhitespaceAndDropsPlaceholder() {
        val raw = "a\t\t b\u3000\u3000c\u00A0[图片]d\n e"
        assertEquals("a b c d e", NovelTts.cleanSpeech(raw))
        assertEquals("", NovelTts.cleanSpeech(" [图片] \u3000"))
    }

    @Test
    fun overlongSentenceIsChunkedWithinLimitWithoutLosingText() {
        val text = "字".repeat(70) + "，" + "字".repeat(70) + "，" + "字".repeat(70) + "。"
        assertTrue(text.length > NovelTts.MAX_SEGMENT_CHARS)
        val out = NovelTts.segments(text)
        assertTrue("超长句应被切成多段", out.size >= 2)
        for (s in out) {
            assertTrue("单段不超过上限：${s.text.length}", s.text.length <= NovelTts.MAX_SEGMENT_CHARS)
            assertEquals(s.text, text.substring(s.start, s.end))
        }
        assertEquals("切段后不应丢字", text, out.joinToString("") { it.text })
        // 首段优先在逗号处断开
        assertTrue(out[0].text.endsWith("，"))
    }

    @Test
    fun indexAtOffsetPicksCoveringSegmentOrLast() {
        val segs = NovelTts.segments("第一句。第二句！\n\n第三句？")
        assertEquals(0, NovelTts.indexAtOffset(segs, 0))
        assertEquals(0, NovelTts.indexAtOffset(segs, 3))
        assertEquals(1, NovelTts.indexAtOffset(segs, 4))
        assertEquals(2, NovelTts.indexAtOffset(segs, 9))
        assertEquals(2, NovelTts.indexAtOffset(segs, 100))
        assertEquals(-1, NovelTts.indexAtOffset(emptyList(), 0))
    }

    @Test
    fun emptyOrBlankChapterYieldsNoSegments() {
        assertTrue(NovelTts.segments("").isEmpty())
        assertTrue(NovelTts.segments("  \n\u3000\n[图片]").isEmpty())
    }

    @Test
    fun splitSentencesReturnsHalfOpenRanges() {
        val s = "甲。乙！丙"
        assertEquals(listOf(0 to 2, 2 to 4, 4 to 5), NovelTts.splitSentences(s))
        assertTrue(NovelTts.splitSentences("").isEmpty())
    }
}
