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
}
