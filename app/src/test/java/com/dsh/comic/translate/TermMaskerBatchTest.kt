package com.dsh.comic.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `TermMasker` 的**整批预筛**（只扫本批真正出现的术语）。
 *
 * 原实现对每一行都跑整张术语表（2000+ 条内置表 × 每行一次 contains + replace）。
 * 预筛把「整批里没出现过的词」提前剔掉，**语义必须与原实现完全等价**：
 * 该掩码的一句不少、不该出现的词不进 legend、长词优先不被打乱、unmask 能原样还原。
 */
class TermMaskerBatchTest {

    private val g = listOf(
        GlossaryEntry("佐藤さん", "佐藤同学"),
        GlossaryEntry("佐藤", "佐藤"),
        GlossaryEntry("魔法", "魔法"),
        GlossaryEntry("無関係", "无关"),
        GlossaryEntry("空译文", ""),   // 没填译文：不参与
    )

    @Test
    fun 只掩码本批出现的词_未出现的词不进legend() {
        val lines = listOf("佐藤さんは魔法を使った", "佐藤は笑った", "こんにちは")
        val (masked, legend) = TermMasker.mask(lines, g)

        val used = legend.values.toSet()
        assertTrue("本批出现的词必须被掩码", used.containsAll(listOf("佐藤同学", "佐藤", "魔法")))
        assertFalse("整批都没出现的词不该占位", used.contains("无关"))
        assertFalse("没填译文的条目不该参与", legend.values.any { it.isEmpty() })
        assertEquals("第三行没有命中任何术语，必须原样返回", "こんにちは", masked[2])
    }

    @Test
    fun 掩码后能逐行还原成锁定译法_长词优先() {
        val lines = listOf("佐藤さんは魔法を使った", "佐藤は笑った")
        val (masked, legend) = TermMasker.mask(lines, g)

        // 「佐藤さん」必须先于「佐藤」命中，不能被切成「__T?__さん」
        assertEquals("佐藤同学は魔法を使った", TermMasker.unmask(masked[0], legend))
        assertEquals("佐藤は笑った", TermMasker.unmask(masked[1], legend))
        assertTrue("长词整体被换成占位符，不留「さん」碎片", !masked[0].contains("さん"))
    }

    @Test
    fun entriesUsed_只返回本批出现的有效条目() {
        val lines = listOf("佐藤さんは魔法を使った", "佐藤は笑った")
        val used = TermMasker.entriesUsed(lines, g).map { it.ja }.toSet()
        assertEquals(setOf("佐藤さん", "佐藤", "魔法"), used)
    }

    @Test
    fun 空输入不炸也不改原文() {
        val lines = listOf("こんにちは")
        val (same, legend) = TermMasker.mask(lines, g)
        assertEquals(lines, same)
        assertTrue(legend.isEmpty())
        assertTrue(TermMasker.entriesUsed(emptyList(), g).isEmpty())
        assertTrue(TermMasker.entriesUsed(lines, emptyList()).isEmpty())
    }
}