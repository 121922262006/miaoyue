package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 章节过渡卡逻辑（P1-8）的纯 JVM 测试。
 *
 * 钉住的都是"边界一错用户就卡住"的点：
 * 第一章点「上一章」、最后一章点「下一章」、目录里索引越界（缓存和目录不同源时会发生）、
 * Intent 里塞的脏 JSON（阅读器必须还能起来）。
 */
class ChapterNavTest {

    private val chapters = listOf(
        ChapterNav.Ch("第 1 话 · 起", "https://x/1"),
        ChapterNav.Ch("第 2 话 · 承", "https://x/2"),
        ChapterNav.Ch("第 3 话 · 转", "https://x/3"),
    )

    @Test
    fun nav_firstChapterHasNoPrev() {
        val n = ChapterNav.nav(chapters, 0)
        assertNull(n.prev)
        assertEquals("第 2 话 · 承", n.next?.title)
        assertEquals(3, n.total)
    }

    @Test
    fun nav_middleChapterHasBoth() {
        val n = ChapterNav.nav(chapters, 1)
        assertEquals("https://x/1", n.prev?.url)
        assertEquals("https://x/3", n.next?.url)
    }

    @Test
    fun nav_lastChapterHasNoNext() {
        val n = ChapterNav.nav(chapters, 2)
        assertNull(n.next)
        assertEquals("第 2 话 · 承", n.prev?.title)
    }

    @Test
    fun nav_clampsOutOfRangeIndex() {
        assertEquals(0, ChapterNav.nav(chapters, -5).index)
        assertEquals(2, ChapterNav.nav(chapters, 99).index)
        assertEquals("只有一章时任何越界索引都归 0", 0, ChapterNav.nav(listOf(chapters[0]), 7).index)
    }

    @Test
    fun nav_emptyListIsSafe() {
        val n = ChapterNav.nav(emptyList(), 0)
        assertEquals(-1, n.index)
        assertNull(n.prev)
        assertNull(n.next)
        assertEquals(0, n.total)
    }

    // ---- JSON（Intent 传递）----

    @Test
    fun jsonRoundTripKeepsTitleAndUrl() {
        val back = ChapterNav.parse(ChapterNav.toJson(chapters))
        assertEquals(chapters, back)
    }

    @Test
    fun parse_badJsonReturnsEmptyNotThrow() {
        assertTrue(ChapterNav.parse(null).isEmpty())
        assertTrue(ChapterNav.parse("").isEmpty())
        assertTrue(ChapterNav.parse("{不是数组}").isEmpty())
        assertTrue(ChapterNav.parse("[\n  {\"t\":\"没有 url\"}\n]").isEmpty())
    }

    @Test
    fun fromChapters_usesTitleAndUrl() {
        val src = listOf(
            com.dsh.comic.source.Chapter(title = "A", url = "u1", coverUrl = "c", time = "t", group = "g"),
        )
        assertEquals(listOf(ChapterNav.Ch("A", "u1")), ChapterNav.fromChapters(src))
    }

    // ---- 文案 ----

    @Test
    fun cardLine_showsPosition() {
        assertEquals("第 1/3 章 · 已读完", ChapterNav.cardLine(ChapterNav.nav(chapters, 0)))
        assertEquals("第 3/3 章 · 已读完", ChapterNav.cardLine(ChapterNav.nav(chapters, 2)))
        assertEquals("本章已读完", ChapterNav.cardLine(ChapterNav.nav(emptyList(), 0)))
    }

    @Test
    fun buttonLabel_includesTruncatedTitle() {
        val n = ChapterNav.nav(chapters, 0)
        assertEquals("上一章", ChapterNav.buttonLabel("上一章", n.prev))
        assertEquals("下一章：第 2 话 · 承", ChapterNav.buttonLabel("下一章", n.next))

        val long = ChapterNav.Ch("一二三四五六七八九十十一十二十三", "u")
        assertEquals("下一章：一二三四五六七八九十十一…", ChapterNav.buttonLabel("下一章", long))
    }

    @Test
    fun buttonLabelBlankTitleDropsColon() {
        assertEquals("上一章", ChapterNav.buttonLabel("上一章", ChapterNav.Ch("", "u")))
        assertEquals("下一章", ChapterNav.buttonLabel("下一章", ChapterNav.Ch("   ", "u")))
    }

    @Test
    fun ellipsis_boundary() {
        assertEquals("短标题", ChapterNav.ellipsis("短标题"))
        assertEquals("123456789012", ChapterNav.ellipsis("123456789012"))
        assertEquals("123456789012…", ChapterNav.ellipsis("1234567890123"))
        assertEquals("去空格", ChapterNav.ellipsis("  去空格  "))
    }

    // ---- 视口章口径（跨章滚动后窗口基准必须跟视口走）----

    @Test
    fun viewportIndex_followsViewportChapterWhenInWindow() {
        // 入口章 0，用户已滚到第 3 章（下标 2），第 3 章在窗口内 → 基准必须是 2
        assertEquals(2, ChapterNav.viewportIndex(currentChapter = 2, entryIndex = 0, chapterInWindow = true))
        // 翻页模式 / 单章书（窗口未建）→ 仍用入口章
        assertEquals(0, ChapterNav.viewportIndex(currentChapter = 2, entryIndex = 0, chapterInWindow = false))
        // 视口章未知（-1）→ 退回入口章
        assertEquals(1, ChapterNav.viewportIndex(currentChapter = -1, entryIndex = 1, chapterInWindow = true))
    }

    @Test
    fun viewportIndex_crossChapterNextTargetsNextChapter() {
        val idx = ChapterNav.viewportIndex(currentChapter = 1, entryIndex = 0, chapterInWindow = true)
        val nav = ChapterNav.nav(chapters, idx)
        assertEquals("视口在第 2 章时「下一章」应是第 3 章", "https://x/3", nav.next?.url)
        // 对照：旧口径（入口章 0）算出来的下一章还是第 2 章 —— 点「下一章」原地打转
        assertEquals("https://x/2", ChapterNav.nav(chapters, 0).next?.url)
    }

    @Test
    fun pageTotal_prefersViewportChapterAndFallsBack() {
        assertEquals(6, ChapterNav.pageTotal(currentChapterPages = 6, entryPages = 12))
        assertEquals("视口章页数拿不到时退回入口章页数", 12, ChapterNav.pageTotal(0, 12))
        assertEquals(0, ChapterNav.pageTotal(0, 0))
    }}
