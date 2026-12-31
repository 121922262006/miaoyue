package com.dsh.comic.novel

import com.dsh.comic.novel.NovelStore.NovelAnnotation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 书内标注纯逻辑（R57 / D-04）：锚定（原位 / 回搜迁移 / 多处取最近 / 失配不删）、区间归一、
 * 添加（同章重叠替换、排序、相邻保留）、删除、编辑（批注 + 样式）。
 */
class NovelAnnotationsTest {

    private fun ann(
        id: String = "a1",
        ch: Int = 0,
        start: Int,
        end: Int,
        quote: String,
        style: Int = NovelAnnotations.STYLE_HIGHLIGHT,
        note: String = "",
    ) = NovelAnnotation(id = id, ch = ch, start = start, end = end, quote = quote, style = style, note = note, createdAt = 1L)

    @Test
    fun anchorKeepsOriginalRangeWhenQuoteStillMatches() {
        val text = "第一章 风起\n夜里风起云涌，风再起时。"
        val at = text.indexOf("风起云涌")
        val r = NovelAnnotations.anchor(ann(start = at, end = at + 4, quote = "风起云涌"), text)
        assertEquals(at, r.start)
        assertEquals(at + 4, r.end)
        assertFalse(r.orphan)
    }

    @Test
    fun anchorRelocatesWhenTextShiftedBeforeIt() {
        val text = "序言新增一段。\n第一章 风起\n夜里风起云涌，风再起时。"
        val a = ann(start = 4, end = 8, quote = "风起云涌")
        val r = NovelAnnotations.anchor(a, text)
        assertEquals(text.indexOf("风起云涌"), r.start)
        assertEquals(r.start + 4, r.end)
        assertFalse(r.orphan)
    }

    @Test
    fun anchorPicksNearestOccurrenceAmongMany() {
        // 「暗号」出现 3 次；原 start 离哪一次最近就落到哪一次
        val text = "暗号|第一段暗号|第二段更远的暗号"
        val pos = Regex("暗号").findAll(text).map { it.range.first }.toList()
        assertEquals(3, pos.size)
        val nearSecond = NovelAnnotations.anchor(ann(start = pos[1] + 1, end = pos[1] + 3, quote = "暗号"), text)
        assertEquals(pos[1], nearSecond.start)
        assertEquals(pos[1] + 2, nearSecond.end)
        assertFalse(nearSecond.orphan)
        val nearThird = NovelAnnotations.anchor(ann(start = pos[2] - 1, end = pos[2] + 1, quote = "暗号"), text)
        assertEquals(pos[2], nearThird.start)
        assertFalse(nearThird.orphan)
    }

    @Test
    fun anchorMarksOrphanWhenQuoteIsGone() {
        val text = "改版后正文里没有那几个字了。"
        val a = ann(start = 2, end = 5, quote = "旧片段")
        val r = NovelAnnotations.anchor(a, text)
        assertTrue(r.orphan)
        // 区间仍夹回正文范围，记录保留
        assertEquals(2, r.start)
        assertEquals(5, r.end)
    }

    @Test
    fun anchorEmptyQuoteIsOrphanAndClampsRange() {
        val text = "短文本"
        val r = NovelAnnotations.anchor(ann(start = 1, end = 3, quote = ""), text)
        assertTrue(r.orphan)
        assertEquals(1, r.start)
        assertEquals(3, r.end)
        val out = NovelAnnotations.anchor(ann(start = 50, end = 80, quote = ""), text)
        assertTrue(out.orphan)
        assertEquals(text.length, out.start)
        assertEquals(text.length, out.end)
    }

    @Test
    fun anchorAllOnlyAnchorsMatchingChapter() {
        val text = "第一章 风起\n夜里风起云涌，风再起时。"
        val at = text.indexOf("风起云涌")
        val list = listOf(
            ann(id = "c0", ch = 0, start = at, end = at + 4, quote = "风起云涌"),
            ann(id = "c1", ch = 1, start = 0, end = 2, quote = "风起"),
        )
        val out = NovelAnnotations.anchorAll(list, 0, text)
        assertEquals(1, out.size)
        assertEquals("c0", out[0].ann.id)
        assertFalse(out[0].orphan)
        assertEquals(at, out[0].start)
        val other = NovelAnnotations.anchorAll(list, 1, text)
        assertEquals(1, other.size)
        assertEquals("c1", other[0].ann.id)
        assertFalse(other[0].orphan)
        assertEquals(text.indexOf("风起"), other[0].start)
    }

    @Test
    fun normalizeRangeClampsAndRejectsEmptyOrReversed() {
        assertEquals(0 until 3, NovelAnnotations.normalizeRange(5, -4, 3))
        assertEquals(2 until 5, NovelAnnotations.normalizeRange(5, 2, 99))
        assertNull(NovelAnnotations.normalizeRange(5, 3, 3))
        assertNull(NovelAnnotations.normalizeRange(5, 4, 2))
        assertNull(NovelAnnotations.normalizeRange(0, 0, 1))
    }

    @Test
    fun mergeAddReplacesOverlappingSameChapterAndKeepsOthers() {
        val a = ann(id = "a", ch = 0, start = 0, end = 4, quote = "一二三四")
        val b = ann(id = "b", ch = 1, start = 0, end = 4, quote = "一二三四")
        val neu = ann(id = "n", ch = 0, start = 2, end = 6, quote = "三四五六")
        val out = NovelAnnotations.mergeAdd(listOf(a, b), neu)
        // 同章重叠的 a 被替换；另一章 b 保留；结果按章序排列（ch0 的 n 在 ch1 的 b 前）
        assertEquals(listOf("n", "b"), out.map { it.id })
        assertTrue(out.any { it.id == "n" })
    }

    @Test
    fun mergeAddKeepsAdjacentAndSortsByChapterThenStart() {
        val a = ann(id = "a", ch = 0, start = 0, end = 2, quote = "一二")
        val b = ann(id = "b", ch = 0, start = 2, end = 4, quote = "三四")
        val c = ann(id = "c", ch = 0, start = 5, end = 7, quote = "大七")
        val d = ann(id = "d", ch = 1, start = 0, end = 2, quote = "甲乙")
        val out = NovelAnnotations.mergeAdd(listOf(d, c, a), b)
        assertEquals(listOf("a", "b", "c", "d"), out.map { it.id })
    }

    @Test
    fun mergeAddSameIdDoesNotDuplicate() {
        val a = ann(id = "x", ch = 0, start = 0, end = 2, quote = "一二", note = "旧")
        val same = a.copy(note = "新")
        val out = NovelAnnotations.mergeAdd(listOf(a), same)
        assertEquals(listOf("x"), out.map { it.id })
        assertEquals("新", out[0].note)
    }

    @Test
    fun removeDeletesOnlyMatchingId() {
        val a = ann(id = "a", ch = 0, start = 0, end = 2, quote = "一二")
        val b = ann(id = "b", ch = 0, start = 3, end = 5, quote = "四五")
        assertEquals(listOf("b"), NovelAnnotations.remove(listOf(a, b), "a").map { it.id })
        assertEquals(listOf("a", "b"), NovelAnnotations.remove(listOf(a, b), "nope").map { it.id })
    }

    @Test
    fun editUpdatesNoteAndStyleButKeepsOriginalStyleWhenInvalid() {
        val a = ann(id = "a", ch = 0, start = 0, end = 2, quote = "一二", style = NovelAnnotations.STYLE_HIGHLIGHT)
        val b = ann(id = "b", ch = 1, start = 0, end = 2, quote = "甲乙", note = "保留")
        val edited = NovelAnnotations.edit(listOf(a, b), "a", "我的批注", style = NovelAnnotations.STYLE_UNDERLINE)
        assertEquals("我的批注", edited[0].note)
        assertEquals(NovelAnnotations.STYLE_UNDERLINE, edited[0].style)
        assertEquals("保留", edited[1].note)
        // 样式非法（-1 或越界）保持原样式，批注照常更新
        val kept = NovelAnnotations.edit(listOf(a), "a", "只改批注")
        assertEquals("只改批注", kept[0].note)
        assertEquals(NovelAnnotations.STYLE_HIGHLIGHT, kept[0].style)
        val badStyle = NovelAnnotations.edit(listOf(a), "a", "x", style = 9)
        assertEquals(NovelAnnotations.STYLE_HIGHLIGHT, badStyle[0].style)
        // id 不存在：原样返回
        assertEquals(listOf(b), NovelAnnotations.edit(listOf(b), "zzz", "无效"))
    }
}
