package com.dsh.comic.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [CjkWrap] 的中文断行规则。
 *
 * 这一组用例回答的是**真机上肉眼可见**的那三个问题（2026-10-30，B3）：
 * 1. 标点跑到下一行开头；
 * 2. 开括号被留在行尾；
 * 3. 英文单词被从中间劈开。
 *
 * 每个用例都写清"为什么是这个期望值"，因为断行是最容易「改一处、坏另一处」的地方。
 */
class CjkWrapTest {

    /** 统一用 10px：CJK 一字 10px，ASCII 一字 5.5px，手算方便。 */
    private val size = 10f

    private fun wrap(text: String, width: Float) = CjkWrap.wrap(text, width, size)

    // ---------- 基本行为：不能丢字 ----------

    @Test
    fun basicCjkWrapKeepsEveryChar() {
        val lines = wrap("一二三四五", 20f)
        assertEquals(listOf("一二", "三四", "五"), lines)
        assertEquals("一二三四五", lines.joinToString(""))
    }

    @Test
    fun explicitNewlineIsHonored() {
        assertEquals(listOf("甲", "乙"), wrap("甲\n乙", 100f))
    }

    @Test
    fun blankLineIsPreserved() {
        assertEquals(listOf("甲", "", "乙"), wrap("甲\n\n乙", 100f))
    }

    @Test
    fun emptyTextYieldsSingleEmptyLine() {
        assertEquals(listOf(""), wrap("", 100f))
    }

    @Test
    fun maxWidthInfinityNeverWraps() {
        assertEquals(listOf("一二三四五六七八九十"), wrap("一二三四五六七八九十", Float.MAX_VALUE))
    }

    // ---------- 行首禁则 ----------

    @Test
    fun commaNeverStartsALine() {
        // 8px 宽只放得下 0 个字？不 —— 一列放 1 个字（10px 超出 8，但首字必须放下）。
        // 用 30px = 3 个字宽，让「，」正好落在第 4 位。
        val lines = wrap("一二三，四五", 30f)
        lines.forEach { line ->
            assertFalse("行首不许是逗号：$line", line.isNotEmpty() && CjkWrap.isNoLineStart(line[0]))
        }
        assertEquals("不能丢字", "一二三，四五", lines.joinToString(""))
    }

    @Test
    fun periodNeverStartsALine() {
        val lines = wrap("今天下雨了。明天晴", 40f)
        lines.forEach {
            assertFalse("行首不许是句号：$it", it.isNotEmpty() && CjkWrap.isNoLineStart(it[0]))
        }
        assertEquals("今天下雨了。明天晴", lines.joinToString(""))
    }

    @Test
    fun closingBracketNeverStartsALine() {
        val lines = wrap("他说「好的」然后走了", 40f)
        lines.forEach {
            assertFalse("行首不许是收引号：$it", it.isNotEmpty() && CjkWrap.isNoLineStart(it[0]))
        }
        assertEquals("他说「好的」然后走了", lines.joinToString(""))
    }

    @Test
    fun halfwidthPunctuationAlsoCovered() {
        // 半角 , . ! ? 同样不许起行 —— 译文里混用半角很常见
        listOf(',', '.', '!', '?', ';', ':').forEach { c ->
            assertTrue("$c 应算行首禁则", CjkWrap.isNoLineStart(c))
        }
    }

    @Test
    fun japaneseSmallKanaAlsoCovered() {
        // 拗音/促音在日文禁则里也不能起行
        assertTrue(CjkWrap.isNoLineStart('っ'))
        assertTrue(CjkWrap.isNoLineStart('ゃ'))
        assertTrue(CjkWrap.isNoLineStart('ー'))
    }

    // ---------- 行尾禁则 ----------

    @Test
    fun openingBracketNeverEndsALine() {
        val lines = wrap("他说（真的吗）好吧", 40f)
        lines.forEach {
            assertFalse("行尾不许是开括号：$it", it.isNotEmpty() && CjkWrap.isNoLineEnd(it.last()))
        }
        assertEquals("他说（真的吗）好吧", lines.joinToString(""))
    }

    @Test
    fun canBreakRejectsBothSidesOfBracket() {
        // 0=他 1=说 2=（ 3=真 4=的 5=）
        val s = "他说（真的）"
        assertFalse("「（」之后不许断，否则开括号留在行尾", CjkWrap.canBreak(s, 3))
        assertFalse("「）」之前不许断，否则收括号起行", CjkWrap.canBreak(s, 5))
        assertTrue("「（」之前可以断（开括号起行是允许的）", CjkWrap.canBreak(s, 2))
    }

    // ---------- 拉丁词不拆 ----------

    @Test
    fun latinWordIsNotSplit() {
        // "Story" = 5 × 5.5 = 27.5px；30px 行宽放得下
        val lines = wrap("这是 Story 测试", 30f)
        assertTrue("英文单词不该被劈开：$lines", lines.none { it.endsWith("Sto") })
        assertTrue("整词必须完整出现在某一行", lines.any { it.contains("Story") })
    }

    @Test
    fun longLatinWordHardBreaksWhenWiderThanLine() {
        // 一行都放不下的超长串必须硬断，不能整段溢出
        val lines = wrap("aaaaaaaaaaaaaaaaaaaa", 30f)
        assertTrue("超长串要断成多行", lines.size > 1)
        assertEquals("不能丢字", "aaaaaaaaaaaaaaaaaaaa", lines.joinToString(""))
        lines.forEach { assertTrue("每行都不该超宽：$it", CjkWrap.measure(it, size) <= 30f + 0.01f) }
    }

    @Test
    fun spacesAtLineStartAreDropped() {
        val lines = wrap("甲乙 丙丁 戊", 25f)
        lines.forEach { assertFalse("续行不该以空格开头：[$it]", it.startsWith(" ")) }
    }

    @Test
    fun trailingSpacesAreTrimmed() {
        val lines = wrap("甲乙 丙丁", 25f)
        lines.forEach { assertEquals("行尾不该留空格：[$it]", it, it.trimEnd()) }
    }

    // ---------- 禁则表的自洽性 ----------

    @Test
    fun noLineStartAndNoLineEndDoNotOverlap() {
        // 一个字符同时"不许起行"又"不许收行"会让断行无解（只能硬断）。
        // 正常排版里这两张表是互斥的，这里钉住。
        "。，、；：！？（）「」".forEach { c ->
            assertFalse(
                "$c 不该同时出现在两张表里",
                CjkWrap.isNoLineStart(c) && CjkWrap.isNoLineEnd(c)
            )
        }
    }

    @Test
    fun asciiLettersAreNotPunctuation() {
        assertFalse(CjkWrap.isNoLineStart('a'))
        assertFalse(CjkWrap.isNoLineEnd('a'))
        assertFalse(CjkWrap.isNoLineStart('中'))
        assertFalse(CjkWrap.isNoLineEnd('中'))
    }

    // ---------- 追い出し：宁可这行短一点 ----------

    @Test
    fun kinsokuPushesCharDownInsteadOfBreakingBeforePunctuation() {
        // 行宽 45px = 4.5 个字。第 5 位是「，」：
        // - 断在「，」前 → 第一行 "一二三四"、第二行 "，五六"（标点起行，错）
        // - 正确做法是把「四」一起推到下一行 → 第一行 "一二三"、第二行 "四，五六"
        val lines = wrap("一二三四，五六", 45f)
        assertEquals("一二三", lines[0])
        assertEquals("四，五六", lines[1])
    }

    @Test
    fun punctuationFitsAtLineEndWhenThereIsRoom() {
        // 行宽正好 50px：逗号可以合法地留在行尾（宽度刚好），不必追い出し
        val lines = wrap("一二三四，五六", 50f)
        assertEquals("一二三四，", lines[0])
        assertEquals("五六", lines[1])
    }
}
