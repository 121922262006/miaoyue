package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 书架搜索解析（P1-6）的纯 JVM 测试。
 *
 * 这里钉住的都是"写错也照样能跑、但用户会莫名其妙搜不到"的点：
 * 引号短语被拆词、`-` 排除词被当普通词、全角空格分隔、未闭合引号直接抛异常。
 */
class ShelfSearchTest {

    // ---- 解析 ----

    @Test
    fun parse_emptyIsEmptySpec() {
        assertTrue(ShelfSearch.parse(null).isEmpty)
        assertTrue(ShelfSearch.parse("").isEmpty)
        assertTrue(ShelfSearch.parse("   ").isEmpty)
        assertTrue("单独的 - 应被丢弃", ShelfSearch.parse("-").isEmpty)
    }

    @Test
    fun parse_plainWordsAllInclude() {
        val s = ShelfSearch.parse("作者 卷1")
        assertEquals(listOf("作者", "卷1"), s.include)
        assertEquals(emptyList<String>(), s.exclude)
    }

    @Test
    fun parse_quotedPhraseStaysOneTerm() {
        val s = ShelfSearch.parse("\"字 幕\" 无修")
        assertEquals(listOf("字 幕", "无修"), s.include)
    }

    @Test
    fun parse_minusMarksExclusion() {
        val s = ShelfSearch.parse("无修 -连载")
        assertEquals(listOf("无修"), s.include)
        assertEquals(listOf("连载"), s.exclude)
    }

    @Test
    fun parse_minusQuotedPhraseExclusion() {
        val s = ShelfSearch.parse("-\"连载 中\"")
        assertEquals(emptyList<String>(), s.include)
        assertEquals(listOf("连载 中"), s.exclude)
    }

    @Test
    fun parse_unclosedQuoteTakesRestAsPhrase() {
        // 输入中途（用户还在打字）不该抛异常，剩余整段当短语
        val s = ShelfSearch.parse("a \"未闭合 短语")
        assertEquals(listOf("a", "未闭合 短语"), s.include)
    }

    @Test
    fun parse_fullWidthSpaceAndCaseNormalized() {
        val s = ShelfSearch.parse("ABC　Def")
        assertEquals(listOf("abc", "def"), s.include)
    }

    @Test
    fun parse_dedupesSameTerm() {
        val s = ShelfSearch.parse("重复 重复 \"重复\"")
        assertEquals(listOf("重复"), s.include)
    }

    // ---- 匹配 ----

    @Test
    fun match_emptySpecMatchesEverything() {
        assertTrue(ShelfSearch.match("任意 内容", ShelfSearch.parse("")))
    }

    @Test
    fun match_phraseRequiresContiguousOrder() {
        val hay = "某作者 的 无修 合集"
        assertTrue(ShelfSearch.match(hay, "\"无修 合集\""))
        assertFalse("词序颠倒不算短语命中", ShelfSearch.match(hay, "\"合集 无修\""))
    }

    @Test
    fun match_exclusionBlocksHits() {
        val hay = "无修 · 连载中"
        assertTrue(ShelfSearch.match(hay, "无修"))
        assertFalse(ShelfSearch.match(hay, "无修 -连载"))
    }

    @Test
    fun match_normalizesBothSides() {
        // haystack 里是全角空格 + 大写；查询是小写普通空格
        assertTrue(ShelfSearch.match("字　幕 ABC", "\"字 幕\" abc"))
    }

    @Test
    fun hasSyntax_detectsQuotesAndMinus() {
        assertFalse(ShelfSearch.hasSyntax("普通 查询"))
        assertTrue(ShelfSearch.hasSyntax("\"有引号\""))
        assertTrue(ShelfSearch.hasSyntax("词 -排除"))
    }

    // ---- 书架条目字段匹配（shelfMatch / shelfHaystack） ----

    @Test
    fun shelfMatch_hitsByAuthorWithCaseAndSpaceNormalization() {
        // 作者名大小写混排 + 连续空格，查询小写普通空格，归一化后应命中
        assertTrue(
            ShelfSearch.shelfMatch(
                title = "某漫画",
                displayTitle = "",
                author = "AYUMI  ANGELO",
                collection = "",
                tags = emptyList(),
                uriSegment = "",
                spec = ShelfSearch.parse("ayumi angelo"),
            )
        )
    }

    @Test
    fun shelfMatch_exclusionAppliesToAuthorField() {
        // 排除词命中作者字段时同样不算命中（与书名/标签/合集同一套口径）
        val hit = ShelfSearch.shelfMatch(
            title = "正常书",
            displayTitle = "",
            author = "连载作者",
            collection = "",
            tags = emptyList(),
            uriSegment = "",
            spec = ShelfSearch.parse("正常 -连载"),
        )
        assertFalse(hit)
    }

    @Test
    fun shelfMatch_titleTagCollectionStillMatch() {
        // 书名命中
        assertTrue(
            ShelfSearch.shelfMatch(
                title = "火影忍者",
                displayTitle = "火隐",
                author = "",
                collection = "少年",
                tags = listOf("热血"),
                uriSegment = "",
                spec = ShelfSearch.parse("火影"),
            )
        )
        // 标签命中
        assertTrue(
            ShelfSearch.shelfMatch(
                title = "", displayTitle = "", author = "", collection = "",
                tags = listOf("热血"), uriSegment = "",
                spec = ShelfSearch.parse("热血"),
            )
        )
        // 合集命中
        assertTrue(
            ShelfSearch.shelfMatch(
                title = "", displayTitle = "", author = "", collection = "少年",
                tags = emptyList(), uriSegment = "",
                spec = ShelfSearch.parse("少年"),
            )
        )
    }

    @Test
    fun shelfMatch_authorOnlyHitWhenTitleEmpty() {
        assertTrue(
            ShelfSearch.shelfMatch(
                title = "", displayTitle = "", author = "手冢治虫",
                collection = "", tags = emptyList(), uriSegment = "",
                spec = ShelfSearch.parse("手冢治虫"),
            )
        )
    }

    @Test
    fun shelfMatch_unknownAuthorDoesNotBlockTitleMatch() {
        // 作者字段为空 / 不匹配时，书名命中仍正常
        assertTrue(
            ShelfSearch.shelfMatch(
                title = "火影忍者", displayTitle = "", author = "",
                collection = "", tags = emptyList(), uriSegment = "",
                spec = ShelfSearch.parse("火影"),
            )
        )
    }

    @Test
    fun shelfMatch_fallsBackToEntryAuthorWhenMetaAuthorEmpty() {
        // ShelfMeta 没回填作者时，兜底用索引 Entry.author（本地 CBZ ComicInfo 落在索引）
        assertTrue(
            ShelfSearch.shelfMatch(
                title = "某漫画", displayTitle = "", author = "",
                collection = "", tags = emptyList(), uriSegment = "",
                entryAuthor = "手冢治虫",
                spec = ShelfSearch.parse("手冢治虫"),
            )
        )
    }

    @Test
    fun shelfMatch_metaAuthorWinsOverEntryAuthor() {
        // 两处都有作者时，ShelfMeta 作者优先；索引兜底作者不参与本次命中
        val hit = ShelfSearch.shelfMatch(
            title = "某漫画", displayTitle = "", author = "AYUMI",
            collection = "", tags = emptyList(), uriSegment = "",
            entryAuthor = "别的作者",
            spec = ShelfSearch.parse("别的作者"),
        )
        assertFalse("兜底作者不该在 ShelfMeta 有作者时参与命中", hit)
        assertTrue(
            ShelfSearch.shelfMatch(
                title = "某漫画", displayTitle = "", author = "AYUMI",
                collection = "", tags = emptyList(), uriSegment = "",
                entryAuthor = "别的作者",
                spec = ShelfSearch.parse("ayumi"),
            )
        )
    }
}
