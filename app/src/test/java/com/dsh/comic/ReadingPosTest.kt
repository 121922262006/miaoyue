package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 书级进度 `"chIndex:pageIndex:ratio"` 的编解码（P0-9 S3 2.6）。
 *
 * 它直接决定「继续阅读」能不能落到对的章：解析函数必须对脏数据一律返回 null
 * （调用方据此退回旧行为），而**不能抛**——进度是每次翻页都写的，一条脏值
 * 让阅读器起不来比丢一次进度严重得多。
 */
class ReadingPosTest {

    @Test
    fun formatAndParseRoundTrip() {
        val p = ReadingPos(chIndex = 2, pageIndex = 5, ratio = 0.32f)
        assertEquals(p, ReadingPos.parse(p.format()))
        assertEquals("2:5:0.32", p.format())
    }

    @Test
    fun parseZeroChapter() {
        assertEquals(ReadingPos(0, 0, 0f), ReadingPos.parse("0:0:0.0"))
    }

    @Test
    fun parseNullBlankReturnsNull() {
        assertNull(ReadingPos.parse(null))
        assertNull(ReadingPos.parse(""))
        assertNull(ReadingPos.parse("   "))
    }

    @Test
    fun parseWrongSegmentCountReturnsNull() {
        assertNull(ReadingPos.parse("2:5"))          // 少一段
        assertNull(ReadingPos.parse("2:5:0.5:9"))    // 多一段
        assertNull(ReadingPos.parse("25"))           // 完全没有分隔
    }

    @Test
    fun parseNonNumericReturnsNull() {
        assertNull(ReadingPos.parse("a:5:0.5"))
        assertNull(ReadingPos.parse("2:b:0.5"))
        assertNull(ReadingPos.parse("2:5:x"))
    }

    @Test
    fun negativeChapterOrPageReturnsNull() {
        // 负章号/负页号不可能是合法进度（章索引从 0 开始）
        assertNull(ReadingPos.parse("-1:5:0.5"))
        assertNull(ReadingPos.parse("2:-3:0.5"))
    }

    @Test
    fun ratioOutOfRangeIsClampedNotDropped() {
        // 比例越界只夹回 [0,1]，不把整条丢掉：章丢了用户才会真的回到第一页
        assertEquals(ReadingPos(2, 5, 1f), ReadingPos.parse("2:5:1.8"))
        assertEquals(ReadingPos(2, 5, 0f), ReadingPos.parse("2:5:-0.4"))
    }

    @Test
    fun nonFiniteRatioReturnsNull() {
        // NaN / Infinity 穿得过 coerceIn（NaN < 0f 为 false），必须显式拒
        assertNull(ReadingPos.parse("2:5:NaN"))
        assertNull(ReadingPos.parse("2:5:Infinity"))
        assertNull(ReadingPos.parse("2:5:-Infinity"))
    }

    @Test
    fun whitespaceAroundSegmentsIsTolerated() {
        assertEquals(ReadingPos(2, 5, 0.5f), ReadingPos.parse(" 2 : 5 : 0.5 "))
    }

    @Test
    fun largeValuesSurvive() {
        // 目录几百章、一章几百页都是常态
        val p = ReadingPos(327, 9527, 0.75f)
        assertEquals(p, ReadingPos.parse(p.format()))
    }
}
