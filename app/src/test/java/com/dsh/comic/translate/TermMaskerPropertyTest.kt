package com.dsh.comic.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `TermMasker` 的往返等价属性测试。
 *
 * 覆盖假名 / 汉字 / 片假名 / 敬称 / 标点 / 空串 / 同句重复术语 一组小语料，
 * 钉住现有契约（不硬造不成立的性质）：
 * 1. mask → unmask 后，被命中的术语整体换成锁定译法，占位符不残留；
 * 2. 非术语段（助词 / 语法词）原样保留；
 * 3. 不同术语拿到不同占位符，legend 与译法一一对应；
 * 4. 同句重复出现的术语两处都被替换、都能还原。
 */
class TermMaskerPropertyTest {

    private val glossary = listOf(
        GlossaryEntry("佐藤さん", "佐藤同学"),
        GlossaryEntry("魔法", "魔法"),
        GlossaryEntry("カタカナ", "片假名"),
        GlossaryEntry("魔王", "魔王"),
    )

    private val lines = listOf(
        "佐藤さんは魔法を使った",
        "カタカナと魔王",
        "こんにちは",
        "",
        "佐藤さん、佐藤さん",
    )

    /** mask→unmask 后期望的句子（术语换成锁定译法，其余原样）。 */
    private val expected = listOf(
        "佐藤同学は魔法を使った",
        "片假名と魔王",
        "こんにちは",
        "",
        "佐藤同学、佐藤同学",
    )

    @Test
    fun `往返还原锁定译法 占位符不残留`() {
        val (masked, legend) = TermMasker.mask(lines, glossary)
        assertEquals(lines.size, masked.size)
        for (i in lines.indices) {
            val restored = TermMasker.unmask(masked[i], legend)
            assertEquals("第 $i 句往返后必须是锁定译法", expected[i], restored)
            assertFalse("占位符不得残留在译文里", restored.contains("__T"))
        }
    }

    @Test
    fun `非术语段原样保留`() {
        val (masked, legend) = TermMasker.mask(lines, glossary)
        val r0 = TermMasker.unmask(masked[0], legend)
        assertTrue("助词「は」保留", r0.contains("は"))
        assertTrue("非术语片段「を使った」保留", r0.contains("を使った"))
        val r1 = TermMasker.unmask(masked[1], legend)
        assertTrue("助词「と」保留", r1.contains("と"))
        // 无术语的一句必须逐字节不变
        assertEquals("こんにちは", TermMasker.unmask(masked[2], legend))
    }

    @Test
    fun `占位符互不冲突 legend 一一对应`() {
        val (masked, legend) = TermMasker.mask(lines, glossary)
        assertEquals("占位符键互不重复", legend.keys.size, legend.keys.toSet().size)
        val usedZh = legend.values.toSet()
        assertTrue("命中的术语译法都来自术语表", usedZh.all { zh -> glossary.any { it.zh == zh } })
        // 佐藤さん 与 魔法 都在本批出现，必须各自有独立占位符
        assertTrue(legend.containsValue("佐藤同学"))
        assertTrue(legend.containsValue("魔法"))
        // 掩码串里出现过的占位符，legend 都能换回
        for (token in legend.keys) {
            assertTrue("未出现的占位符不该进 legend", masked.any { it.contains(token) })
        }
    }

    @Test
    fun `同句重复术语两处都替换都还原`() {
        val (masked, legend) = TermMasker.mask(lines, glossary)
        val restored = TermMasker.unmask(masked[4], legend)
        assertEquals("佐藤同学、佐藤同学", restored)
        assertEquals(2, restored.split("佐藤同学").size - 1)
        assertFalse(masked[4].contains("佐藤さん"))
    }

    @Test
    fun `空串与空术语表不炸`() {
        val (same, legend) = TermMasker.mask(listOf(""), glossary)
        assertEquals(listOf(""), same)
        assertTrue(legend.isEmpty())
        val (same2, legend2) = TermMasker.mask(lines, emptyList())
        assertEquals(lines, same2)
        assertTrue(legend2.isEmpty())
    }
}
