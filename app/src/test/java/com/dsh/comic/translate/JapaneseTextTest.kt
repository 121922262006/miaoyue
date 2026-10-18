package com.dsh.comic.translate

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 日文判定（假名占比）回归测试。
 *
 * ★ 为什么单独测：
 *   这条判据决定「哪些块送去翻译」。判错的方向有两个，代价都很实在 ——
 *   - 把中文判成日文 → 输出音译乱码（**真机已复现**）；
 *   - 把日文判成中文 → 该翻的地方不翻，用户以为功能坏了。
 *   所以用真机样本把边界钉死。
 */
class JapaneseTextTest {

    @Test
    fun `正常日文对白判为日文`() {
        assertTrue(JapaneseText.looksJapanese("よく来たな勇者よ"))
        assertTrue(JapaneseText.looksJapanese("そんなバカな！嘘だろう…！"))
        assertTrue(JapaneseText.looksJapanese("これはいったい何の術なんだ"))
    }

    @Test
    fun `纯片假名判为日文`() {
        assertTrue(JapaneseText.looksJapanese("ナルト"))
        assertTrue(JapaneseText.looksJapanese("ドキュン！"))
    }

    @Test
    fun `纯中文判为非日文`() {
        assertFalse(JapaneseText.looksJapanese("可恶的远神坡"))
        assertFalse(JapaneseText.looksJapanese("抱歉，小樱……"))
    }

    @Test
    fun `中文里混入一个误识假名_仍判为非日文`() {
        // 真机复现样本：中文译文层被 OCR 误识出一个「さん」，
        // 旧判据（含假名即通过）会放行，导致输出乱码。
        assertFalse(JapaneseText.looksJapanese("省略：可恶的远神坡不需要把那神能量跃制排空"))
        assertFalse(JapaneseText.looksJapanese("偏小樱休述在费用方面さん"))
    }

    @Test
    fun `短句只要含假名就算日文`() {
        // 字符太少时占比不可靠，不能误杀
        assertTrue(JapaneseText.looksJapanese("はい"))
        assertTrue(JapaneseText.looksJapanese("うん"))
    }

    @Test
    fun `页码与纯符号判为非日文`() {
        assertFalse(JapaneseText.looksJapanese("005"))
        assertFalse(JapaneseText.looksJapanese("---"))
        assertFalse(JapaneseText.looksJapanese(""))
    }

    @Test
    fun `英文判为非日文`() {
        assertFalse(JapaneseText.looksJapanese("WE'VE BARELY EVEN SEEN EACH OTHER"))
    }

    @Test
    fun `汉字为主但假名充足时仍判为日文`() {
        // 日语书面语可以汉字很多，但助词假名仍在
        assertTrue(JapaneseText.looksJapanese("遠神坡の術を解くことはできない"))
    }
}
