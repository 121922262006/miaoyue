package com.dsh.comic.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * OCR 噪声规范化的回归测试。样本全部取自 2026-11-10 真机 dump
 * （`3948727-[fu-ta] SUCCUDOKI!` 第 18~22 页，5 页 / 34 块）。
 *
 * 重点不只是「能删掉 `>`」，还有**不能删什么**：`!` `?` `…` 是内容，
 * `NTR`/`OK` 是合法外来语，小假名误认（`やつと`）**刻意不修**。
 */
class OcrTextTest {

    @Test
    fun `句尾的尖括号噪声被剥掉`() {
        assertEquals("あああああああ!", OcrText.clean("あああああああ!>"))
        assertEquals("ふは..やつとイったみたいだな...はあはあ...…んぐ",
            OcrText.clean("ふは..やつとイったみたいだな...はあはあ...…んぐ >>"))
    }

    @Test
    fun `行内装饰符被删掉 但词间空格保留`() {
        assertEquals("バカ.. した舌を入れるな..", OcrText.clean("バカ.. >した舌を入れるな.."))
        assertEquals("別にイったわけじや.ーすげめっおゃ順いた",
            OcrText.clean("別にイったわけじや.ー>すげめっおゃ順いた、"))
    }

    @Test
    fun `行首被带过来的句读被剥掉`() {
        assertEquals("こいつの節じてる顧8", OcrText.clean("、こいつの節じてる顧8"))
    }

    @Test
    fun `标点是内容 不能删`() {
        assertEquals("そうか…！？", OcrText.clean("そうか…！？"))
        assertEquals("まさか……", OcrText.clean("まさか……"))
    }

    @Test
    fun `合法外来语与拉丁缩写原样保留`() {
        assertEquals("NTR 剧情", OcrText.clean("NTR 剧情"))
        assertEquals("OK、行こう", OcrText.clean("OK、行こう"))
    }

    @Test
    fun `小假名误认刻意不修`() {
        // 这一条钉的是边界：自动把「つ」改成「っ」会误伤「やつ（家伙）」，
        // 把「じゆ」改成「じゅ」会把「自由（じゆう）」改成「じゅう」。
        assertEquals("やつと", OcrText.clean("やつと"))
        assertEquals("じや", OcrText.clean("じや"))
    }

    @Test
    fun `纯噪声块没有内容`() {
        assertFalse(OcrText.hasContent(OcrText.clean(" >> ")))
        assertFalse(OcrText.hasContent(OcrText.clean("|^`")))
        assertTrue(OcrText.hasContent(OcrText.clean("あ!>")))
    }

    @Test
    fun `clean 幂等`() {
        val raw = "、バカ.. >した舌を入れるな..、"
        val once = OcrText.clean(raw)
        assertEquals(once, OcrText.clean(once))
    }

    @Test
    fun `整串尾部顿号逗号一次剥掉且幂等`() {
        // 多颗尾随逗号若逐颗剥，第二轮还会再剥一颗，违反 clean 的幂等约定。
        assertEquals("あ", OcrText.clean("あ、、"))
        assertEquals("これ", OcrText.clean("これ、、、"))
        val once = OcrText.clean("これ、、、")
        assertEquals(once, OcrText.clean(once))
    }

    @Test
    fun `全是噪声时返回空串`() {
        assertEquals("", OcrText.clean(">|^"))
        assertEquals("", OcrText.clean("   "))
    }
}
