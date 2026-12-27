package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [NaturalOrder] 的回归测试（纯 JVM）。
 *
 * 这个工具早就在用了（书库标题、cbz 页序、压缩包条目、HTTP 目录、远程目录…），
 * 但一直**没有测试**。它一旦退化成朴素 `compareTo`，界面上只表现为"顺序有点怪"，
 * 没人会去怀疑排序器 —— 所以这里把几条关键性质钉住。
 */
class NaturalOrderTest {

    private fun cmp(a: String, b: String) = NaturalOrder.compare(a, b)

    @Test
    fun numbers_compareByValueNotByCharacter() {
        // 朴素 compareTo 会在这三条上全部判反
        assertTrue("第 2 话 应排在 第 10 话 前", cmp("第 2 话", "第 10 话") < 0)
        assertTrue("Vol.9 应排在 Vol.10 前", cmp("Vol.9", "Vol.10") < 0)
        assertTrue("第 99 话 应排在 第 100 话 前", cmp("第 99 话", "第 100 话") < 0)
    }

    @Test
    fun leadingZeros_doNotChangeTheNumericValue() {
        // 前导 0 不参与数值比较：`09` 仍然小于 `10`
        assertTrue(cmp("09", "10") < 0)
        // 但数字段比完之后如果两边都走到头，尾部的收尾规则是 `a.length - b.length`，
        // 所以「数值相等、字符串更长」的那个排后面（`a01` > `a1`）。
        // 这是 NaturalOrder 的既有语义，全 App 都在用，**不要**为了让它们判等去改它。
        assertTrue(cmp("a01", "a1") > 0)
        assertTrue(cmp("007", "7") > 0)
    }

    @Test
    fun caseInsensitive() {
        assertEquals(0, cmp("ABC", "abc"))
        assertTrue(cmp("Volume2", "volume10") < 0)
    }

    @Test
    fun shorterPrefixComesFirst() {
        assertTrue(cmp("第 1 话", "第 1 话 附赠") < 0)
        assertTrue(cmp("", "a") < 0)
        assertTrue(cmp("a", "") > 0)
    }

    @Test
    fun identicalStringsAreEqual() {
        assertEquals(0, cmp("第 12 话", "第 12 话"))
        assertEquals(0, cmp("", ""))
    }

    @Test
    fun sortsMixedDirectoryNamesIntoReadableOrder() {
        val names = listOf(
            "第 10 话.cbz", "第 2 话.cbz", "第 1 话.cbz", "第 100 话.cbz", "第 20 话.cbz",
        )
        assertEquals(
            listOf("第 1 话.cbz", "第 2 话.cbz", "第 10 话.cbz", "第 20 话.cbz", "第 100 话.cbz"),
            names.sortedWith(NaturalOrder),
        )
    }

    @Test
    fun comparatorIsConsistentForEqualValues() {
        // sortedWith 依赖"比较为 0 的元素相对顺序无所谓"，这里确认不会抛异常且元素不丢
        val names = listOf("a1", "a01", "A1")
        assertEquals(3, names.sortedWith(NaturalOrder).size)
        assertEquals(setOf("a1", "a01", "A1"), names.sortedWith(NaturalOrder).toSet())
    }

    /** R33：数字段相等后一侧还有后缀时，旧实现可能返回 0，破坏传递性并让 TimSort 抛异常。 */
    @Test
    fun leadingZeroTieWithSuffixKeepsComparatorContract() {
        assertTrue(cmp("a01", "a1x") < 0)
        assertTrue(cmp("a1x", "a01") > 0)
        val names = listOf("a1x", "a01", "a1y", "a1", "a001", "a1x")
        val sorted = names.sortedWith(NaturalOrder)
        assertEquals(names.size, sorted.size)
        assertEquals(names.toSet(), sorted.toSet())
        // 传递性样例：a01 < a1x < a1y
        assertTrue(cmp("a01", "a1x") < 0 && cmp("a1x", "a1y") < 0 && cmp("a01", "a1y") < 0)
    }
}
