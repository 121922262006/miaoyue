package com.dsh.comic.novel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 书内搜索纯逻辑（R56 / D-03）：查询归一化、不重叠匹配、片段截取与高亮区间映射、按章聚合与上限/取消。
 */
class NovelSearchTest {

    @Test
    fun normalizeQueryTrimsAndCollapsesWhitespace() {
        assertEquals("", NovelSearch.normalizeQuery(null))
        assertEquals("", NovelSearch.normalizeQuery(""))
        assertEquals("", NovelSearch.normalizeQuery("   \n\t\u3000 "))
        assertEquals("hello world", NovelSearch.normalizeQuery("  hello \n\n world  "))
        assertEquals("关键词 中间", NovelSearch.normalizeQuery("关键词\u3000\u00A0中间"))
        assertEquals("暗号", NovelSearch.normalizeQuery(" 暗号 "))
    }

    @Test
    fun findMatchesReturnsNonOverlappingMatchesInOrder() {
        assertEquals(emptyList<NovelSearch.Match>(), NovelSearch.findMatches("abcabc", " "))
        assertEquals(emptyList<NovelSearch.Match>(), NovelSearch.findMatches("", "abc"))
        assertEquals(emptyList<NovelSearch.Match>(), NovelSearch.findMatches("abc", "xyz"))
        assertEquals(listOf(0 to 2, 2 to 4), NovelSearch.findMatches("aaaa", "aa").map { it.start to it.end })
        assertEquals(listOf(0 to 3, 3 to 6), NovelSearch.findMatches("aaaaaa", "aaa").map { it.start to it.end })
    }

    @Test
    fun findMatchesIsCaseInsensitiveAndKeepsOriginalOffsets() {
        val text = "Hello world, hello HELLO!"
        val ms = NovelSearch.findMatches(text, "hello")
        assertEquals(3, ms.size)
        assertEquals(listOf(0, 13, 19), ms.map { it.start })
        for (m in ms) assertEquals("hello", text.substring(m.start, m.end).lowercase())
        // 查询前后带空白按归一化后匹配
        assertEquals(ms.map { it.start }, NovelSearch.findMatches(text, "  hello  ").map { it.start })
    }

    @Test
    fun findMatchesChineseAndOffsetsAreRawIndices() {
        val text = "第一章：风起。\n夜里风起云涌，风再起时。"
        val ms = NovelSearch.findMatches(text, "风起")
        assertEquals(2, ms.size)
        assertEquals("第一章：风起", text.substring(0, ms[0].end))
        assertEquals("风起", text.substring(ms[1].start, ms[1].end))
        // 偏移可直接当章内偏移用：切片回原文就是命中本身
        for (m in ms) assertEquals("风起", text.substring(m.start, m.end))
    }

    @Test
    fun snippetCollapsesNewlinesAndMapsHighlightRange() {
        val text = "第一段内容\n\n第二段包含关键词在这里，后文继续。\n第三段"
        val start = text.indexOf("关键词")
        val end = start + "关键词".length
        val sn = NovelSearch.snippet(text, start, end)
        assertFalse("窗口未到文首不应有前缀省略号", sn.prefixEllipsis)
        assertFalse("窗口未到文末不应有后缀省略号", sn.suffixEllipsis)
        assertFalse("片段内不应含换行", sn.text.contains('\n'))
        assertTrue("片段应含命中", sn.hlStart in 0 until sn.hlEnd && sn.hlEnd <= sn.text.length)
        assertEquals("关键词", sn.text.substring(sn.hlStart, sn.hlEnd))
        assertTrue(sn.text.contains("第二段"))
    }

    @Test
    fun snippetTruncatesAtTextEdgesWithEllipsisFlags() {
        val text = "开头命中" + "填".repeat(120) + "结尾命中"
        val head = NovelSearch.snippet(text, 0, 4, radius = 10)
        assertFalse(head.prefixEllipsis)
        assertTrue(head.suffixEllipsis)
        assertEquals("开头命中", head.text.substring(head.hlStart, head.hlEnd))
        val lastStart = text.length - 4
        val tail = NovelSearch.snippet(text, lastStart, text.length, radius = 10)
        assertTrue(tail.prefixEllipsis)
        assertFalse(tail.suffixEllipsis)
        assertEquals("结尾命中", tail.text.substring(tail.hlStart, tail.hlEnd))
        // 整段都是文本：两端都不省略，片段即原文（无多余空白）
        val whole = NovelSearch.snippet("短文本", 0, 3, radius = 100)
        assertEquals("短文本", whole.text)
        assertEquals(0, whole.hlStart)
        assertEquals(3, whole.hlEnd)
        assertFalse(whole.prefixEllipsis)
        assertFalse(whole.suffixEllipsis)
    }

    @Test
    fun snippetZeroRadiusAndDegenerateInputsStayInBounds() {
        val sn = NovelSearch.snippet("abcdef", 2, 4, radius = 0)
        assertEquals("cd", sn.text)
        assertEquals(0, sn.hlStart)
        assertEquals(2, sn.hlEnd)
        assertTrue(sn.prefixEllipsis)
        assertTrue(sn.suffixEllipsis)
        // 越界参数被夹住且区间合法
        val clamped = NovelSearch.snippet("abc", 10, 20)
        assertTrue(clamped.hlStart >= 0 && clamped.hlStart <= clamped.hlEnd && clamped.hlEnd <= clamped.text.length)
        val empty = NovelSearch.snippet("", 0, 0)
        assertEquals("", empty.text)
        assertEquals(0, empty.hlStart)
        assertEquals(0, empty.hlEnd)
    }

    @Test
    fun snippetCollapsesWhitespaceInsideLongRunsWithoutMovingHighlight() {
        val text = "前文\n\n\n\n   大量空白之后出现目标词然后\t\t制表空白后续内容"
        val start = text.indexOf("目标词")
        val sn = NovelSearch.snippet(text, start, start + 3)
        assertFalse(sn.text.contains('\n'))
        assertFalse(sn.text.contains('\t'))
        assertFalse("不应出现连续空格", sn.text.contains("  "))
        assertEquals("目标词", sn.text.substring(sn.hlStart, sn.hlEnd))
    }

    @Test
    fun searchBookAggregatesByChapterAndSkipsNullChapters() {
        val chapters = mapOf(
            0 to "序章没有那三个字，只是铺垫。",
            1 to "第一章：关键词出现两次，关键词又出现。",
            3 to "第三章：关键词第三次出现。",
        )
        val calls = ArrayList<Int>()
        val res = NovelSearch.searchBook(5, { ch -> calls.add(ch); chapters[ch] }, "关键词")
        assertEquals(listOf(0, 1, 2, 3, 4), calls)
        assertEquals(2, res.groups.size)
        assertEquals(listOf(1, 3), res.groups.map { it.chapter })
        assertEquals(listOf(2, 1), res.groups.map { it.hits.size })
        assertEquals(3, res.shown)
        assertFalse(res.truncated)
        // 每条命中偏移回原文就是关键词本身，章索引与分组一致
        for (g in res.groups) {
            val raw = chapters.getValue(g.chapter)
            for (h in g.hits) {
                assertEquals(g.chapter, h.chapter)
                assertEquals("关键词", raw.substring(h.offset, h.offset + h.length))
                assertEquals("关键词", h.snippet.text.substring(h.snippet.hlStart, h.snippet.hlEnd))
            }
        }
        // 同章多次命中的偏移严格递增
        val g1 = res.groups.first { it.chapter == 1 }
        assertTrue(g1.hits[1].offset > g1.hits[0].offset)
    }

    @Test
    fun searchBookPerChapterLimitMarksTruncated() {
        val text = (1..5).joinToString("\n") { "第${it}次命中关键字" }
        val res = NovelSearch.searchBook(1, { text }, "关键字", perChapter = 2)
        assertEquals(1, res.groups.size)
        assertEquals(2, res.groups[0].hits.size)
        assertEquals(2, res.shown)
        assertTrue("单章被截断应标 truncated", res.truncated)
    }

    @Test
    fun searchBookTotalLimitStopsEarlyAndMarksTruncated() {
        val res = NovelSearch.searchBook(3, { ch -> "章${ch}：目标词 目标词 目标词" }, "目标词", perChapter = 10, totalLimit = 4)
        assertEquals(4, res.shown)
        assertTrue(res.truncated)
        // 输出按章先后顺序、不超限
        val order = res.groups.map { it.chapter }
        assertEquals(order.sorted(), order)
        assertEquals(4, res.groups.sumOf { it.hits.size })
    }

    @Test
    fun searchBookCancellationStopsLoadingFurtherChapters() {
        var loaded = 0
        val res = NovelSearch.searchBook(
            100, { ch -> loaded++; if (ch < 2) "第${ch}章 关键词" else null }, "关键词",
            isCancelled = { loaded >= 2 },
        )
        assertTrue("取消后不应继续读后面的章", loaded <= 2)
        assertTrue("取消应视为结果不完整", res.truncated)
        assertTrue(res.shown >= 1)
    }

    @Test
    fun searchBookEmptyQueryOrZeroChaptersReturnsEmpty() {
        assertEquals(0, NovelSearch.searchBook(3, { "关键词" }, "  ").shown)
        assertEquals(0, NovelSearch.searchBook(0, { "关键词" }, "关键词").shown)
        assertFalse(NovelSearch.searchBook(0, { null }, "关键词").truncated)
    }

    @Test
    fun shiftChaptersMapsRelativeSingleChapterResultToAbsoluteIndex() {
        val one = NovelSearch.searchBook(1, { "本章含关键词两次：关键词" }, "关键词")
        assertEquals(0, one.groups.single().chapter)
        assertEquals(listOf(3, 9), one.groups.single().hits.map { it.offset })
        val shifted = NovelSearch.shiftChapters(one, 7)
        val g = shifted.groups.single()
        assertEquals(7, g.chapter)
        assertEquals(listOf(7, 7), g.hits.map { it.chapter })
        assertEquals(one.shown, shifted.shown)
        assertEquals(one.groups.single().hits.map { it.offset }, g.hits.map { it.offset })
        // delta == 0 原样返回
        assertEquals(one, NovelSearch.shiftChapters(one, 0))
    }
}
