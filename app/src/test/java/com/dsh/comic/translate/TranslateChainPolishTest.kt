package com.dsh.comic.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 翻译链路边界契约（R18 / v0.13.483）。
 *
 * 钉住 4 个纯函数修复：
 * 1. OcrText.clean 对「末尾句读之间夹空白」也保持幂等；
 * 2. JapaneseText 不把间隔号 ・ 误算作假名（中文译名不被误判日文）；
 * 3. TranslationQuality.repair 对「行尾开关后面还挂装饰符」也能无损修好；
 * 4. CjkWrap.canBreak 禁则优先于空格（不在行尾留开括号、不让逗号站行首）。
 */
class TranslateChainPolishTest {

    @Test
    fun `clean 末尾句读夹空白也幂等`() {
        // 旧实现 TRAIL_PUNCT 只认「连续句读 + 尾部空白」，第二轮还会再剥一颗
        val raw = "これ、 、"
        val once = OcrText.clean(raw)
        assertEquals("これ", once)
        assertEquals(once, OcrText.clean(once))

        val raw2 = "你好,  ,  "
        val once2 = OcrText.clean(raw2)
        assertEquals("你好", once2)
        assertEquals(once2, OcrText.clean(once2))
    }

    @Test
    fun `间隔号不算假名 中文译名不被误判日文`() {
        assertEquals(0, JapaneseText.kanaCount("艾达伍德・斯塔克"))
        assertEquals(0, JapaneseText.kanaCount("゠"))
        assertFalse(JapaneseText.looksJapanese("伍德・斯塔克"))
        // 真日文仍正常判定
        assertEquals(3, JapaneseText.kanaCount("ナルト"))
        assertTrue(JapaneseText.looksJapanese("ナルト"))
        assertTrue(JapaneseText.looksJapanese("うん"))
    }

    @Test
    fun `repair 行尾开关在装饰符之前也能无损修好`() {
        assertEquals("译文", TranslationQuality.repair("译文 /no_think >"))
        assertEquals("译文", TranslationQuality.repair("译文  /no_think  "))
        assertEquals("译文", TranslationQuality.repair("> 译文 /think |"))
        // 句中开关仍按坏行处理（不误放行）：空格分隔与粘着汉字两种形态
        assertTrue(TranslationQuality.broken("原文", "译/no_think 文"))
        assertTrue(TranslationQuality.broken("原文", "译/no_think文"))
        // 不误伤更长的英文词
        assertFalse(TranslationQuality.broken("原文", "去看 /thinker 吧"))
    }

    @Test
    fun `canBreak 禁则优先于空格`() {
        // 「「 你好」：空格后可断，但行尾不能留开引号
        assertFalse(CjkWrap.canBreak("「 你好", 1))
        // 「你好 ， 啊」：逗号前是空格，但逗号不许站行首
        assertFalse(CjkWrap.canBreak("你好 ， 啊", 3))
        // 普通空格断点保留
        assertTrue(CjkWrap.canBreak("hello world", 6))
        assertFalse(CjkWrap.canBreak("hello world", 3))
    }

    @Test
    fun `带空白的标点不会落到下一行行首`() {
        // 36px 宽、10px 字号：一行约 3.6 个汉字
        val lines = CjkWrap.wrap("你好 ， 世界", 36f, 10f)
        assertTrue("至少两行", lines.size >= 2)
        assertTrue("不允许行首逗号: $lines", lines.none { it.startsWith("，") })
        for (l in lines) assertFalse("不允许行尾开括号: $l", l.endsWith("「"))
    }
}