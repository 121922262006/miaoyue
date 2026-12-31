package com.dsh.comic.novel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** R62 / D-06：对白引号配对纯逻辑单测。 */
class NovelDialogueTest {

    @Before
    fun setUp() {
        NovelDialogue.clearCache()
    }

    @Test
    fun pairs_parsesTwoCharGroupsAndDropsInvalid() {
        assertEquals(
            listOf('「' to '」', '『' to '』', '“' to '”'),
            NovelDialogue.pairs("「」『』“”"),
        )
        assertEquals(listOf('「' to '」'), NovelDialogue.pairs("「」『"))
        assertEquals(emptyList<Pair<Char, Char>>(), NovelDialogue.pairs(""))
        assertEquals(emptyList<Pair<Char, Char>>(), NovelDialogue.pairs("「「"))
    }

    @Test
    fun dialogueParas_marksQuotedParagraphsOnly() {
        val paras = listOf("他走进房间。", "「你好。」", "没有人回答。", "“再见。”")
        val flags = NovelDialogue.dialogueParas(paras)
        assertEquals(listOf(false, true, false, true), flags)
    }

    @Test
    fun dialogueParas_crossLineUnclosedCarriesToFollowingParagraphs() {
        val paras = listOf("「我昨天去了", "很远的地方，", "看到了海。」", "然后回家了。")
        val flags = NovelDialogue.dialogueParas(paras)
        assertEquals(listOf(true, true, true, false), flags)
    }

    @Test
    fun pairSpans_nestedQuotesDoNotCrossClose() {
        val spans = NovelDialogue.pairSpans("「外『内』外」")
        val outer = spans.first { it.depth == 0 }
        val inner = spans.first { it.depth == 1 }
        assertEquals('「', outer.open)
        assertEquals('」', outer.close)
        assertEquals(0, outer.start)
        assertEquals(7, outer.end)
        assertTrue(outer.closed)
        assertEquals('『', inner.open)
        assertEquals('』', inner.close)
        assertEquals(2, inner.start)
        assertEquals(5, inner.end)
        assertTrue(inner.closed)
        // 内层完全落在外层内部：不串色
        assertTrue(inner.start > outer.start && inner.end < outer.end)
    }

    @Test
    fun pairSpans_mismatchedCloserIsIgnored() {
        // 外层是「，中间混入 』（不匹配）→ 不关闭外层的「
        val spans = NovelDialogue.pairSpans("「a』b」")
        val outer = spans.first { it.depth == 0 }
        assertEquals(0, outer.start)
        assertEquals(5, outer.end)
        assertTrue(outer.closed)
        assertEquals(1, spans.size)
    }

    @Test
    fun pairSpans_unclosedOpensToTextEnd() {
        val spans = NovelDialogue.pairSpans("『没有闭合")
        assertEquals(1, spans.size)
        assertEquals(0, spans[0].start)
        assertEquals(5, spans[0].end)
        assertFalse(spans[0].closed)
    }

    @Test
    fun dialogueParas_supportsCustomQuoteSet() {
        val paras = listOf("普通", "[custom]", "普通")
        val flags = NovelDialogue.dialogueParas(paras, "[]")
        assertEquals(listOf(false, true, false), flags)
        // 默认集合不认 []
        assertEquals(listOf(false, false, false), NovelDialogue.dialogueParas(paras))
    }

    @Test
    fun dialogueParas_strayCloserDoesNotMarkOrUnderflow() {
        val flags = NovelDialogue.dialogueParas(listOf("结尾漏了引号」", "正常段"))
        assertEquals(listOf(true, false), flags)
    }

    @Test
    fun cachedParas_invalidatesWhenContentChanges() {
        val key = "book-1#ch-3"
        val a = NovelDialogue.cachedParas(key, listOf("普通", "「对白」"))
        assertEquals(listOf(false, true), a)
        // 同 key 内容变了：重新计算，不返回旧结果
        val b = NovelDialogue.cachedParas(key, listOf("普通段", "普通段2"))
        assertEquals(listOf(false, false), b)
        // 同内容再次取：命中缓存返回等价结果
        assertEquals(b, NovelDialogue.cachedParas(key, listOf("普通段", "普通段2")))
    }

    @Test
    fun tint_keepsTextHueAndAddsLightAlpha() {
        val dark = 0xFF2B2B2B.toInt()
        val light = 0xFFC9C2BC.toInt()
        val t1 = NovelDialogue.tint(dark)
        val t2 = NovelDialogue.tint(light)
        assertEquals(0x1A, (t1 ushr 24) and 0xFF)
        assertEquals(dark and 0x00FFFFFF, t1 and 0x00FFFFFF)
        assertEquals(light and 0x00FFFFFF, t2 and 0x00FFFFFF)
        assertNotEquals(t1, t2)
    }
}
