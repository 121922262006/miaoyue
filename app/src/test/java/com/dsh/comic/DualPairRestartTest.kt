package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R52 / C-01：按章双页配对边界（[DualPair] `restarts`）纯逻辑测试。
 *
 * 钉住：
 * 1. 空边界 = 旧行为（R49 区间标签、R48 交换、封面独占全部不变）；
 * 2. 指定边界后本章后续配对立即翻转，奇数段落的末页落单（独占一行、不参与交换、单页显示）；
 * 3. 多条边界可叠加、去重、规范化过滤无意义/越界起点，可逐条移除；
 * 4. 网格 span（独占行）与页码区间口径一致，且交换始终是对合；
 * 5. 持久化 JSON 编解码稳定，坏数据不连累其它章。
 */
class DualPairRestartTest {

    private fun spans(count: Int, coverAlone: Boolean, restarts: List<Int>): List<Int> =
        (0 until count).map { DualPair.spanFor(it, count, coverAlone, restarts) }

    @Test
    fun emptyRestarts_matchLegacyBehaviour() {
        assertEquals(listOf(1, 0, 3, 2, 5, 4, 6), (0 until 7).map { DualPair.pageAt(it, 7, false, true) })
        assertEquals(
            listOf(1, 0, 3, 2, 5, 4, 6),
            (0 until 7).map { DualPair.pageAt(it, 7, false, true, restarts = emptyList()) },
        )
        assertEquals("3–4 / 51", DualPair.pageLabel(2, 51, false, true, emptyList()))
        assertEquals("2–3 / 51", DualPair.pageLabel(1, 51, true, true, emptyList()))
        assertEquals("4 / 4", DualPair.pageLabel(3, 4, true, true, emptyList()))
        assertEquals("1 / 8", DualPair.pageLabel(0, 8, true, true, emptyList()))
        // 封面独占：0 独占一行，1..6 三对完整成对；无封面：0..5 三对，末页 6 落单独占一行
        assertEquals(listOf(2, 1, 1, 1, 1, 1, 1), spans(7, true, emptyList()))
        assertEquals(listOf(1, 1, 1, 1, 1, 1, 2), spans(7, false, emptyList()))
    }

    @Test
    fun singleRestartFlipsFollowingPairsAndLeavesLonePage() {
        // 8 页、无封面独占、边界 3（0-based，即"从第 4 页起重新配对"）
        // 段1 [0,3)：0-1 成对，2 落单；段2 [3,8)：3-4、5-6 成对，7 落单
        val r = listOf(3)
        assertEquals(listOf(1, 0, 2, 4, 3, 6, 5, 7), (0 until 8).map { DualPair.pageAt(it, 8, false, true, r) })
        assertEquals(listOf(1, 1, 2, 1, 1, 1, 1, 2), spans(8, false, r))
        assertEquals("1–2 / 8", DualPair.pageLabel(0, 8, false, true, r))
        assertEquals("1–2 / 8", DualPair.pageLabel(1, 8, false, true, r))
        assertEquals("3 / 8", DualPair.pageLabel(2, 8, false, true, r))
        assertEquals("4–5 / 8", DualPair.pageLabel(3, 8, false, true, r))
        assertEquals("4–5 / 8", DualPair.pageLabel(4, 8, false, true, r))
        assertEquals("6–7 / 8", DualPair.pageLabel(5, 8, false, true, r))
        assertEquals("6–7 / 8", DualPair.pageLabel(6, 8, false, true, r))
        assertEquals("8 / 8", DualPair.pageLabel(7, 8, false, true, r))
    }

    @Test
    fun multipleRestartsStackAndDedup() {
        // 7 页、边界 1 与 2：段 [0,1) 页0 落单；[1,2) 页1 落单；[2,7)：2-3、4-5，6 落单
        val r = normalizeOrSelf(listOf(2, 1, 1), 7, false)
        assertEquals(listOf(1, 2), r)
        assertEquals(listOf(0, 1, 3, 2, 5, 4, 6), (0 until 7).map { DualPair.pageAt(it, 7, false, true, r) })
        assertEquals(listOf(2, 2, 1, 1, 1, 1, 2), spans(7, false, r))
        assertEquals("1 / 7", DualPair.pageLabel(0, 7, false, true, r))
        assertEquals("2 / 7", DualPair.pageLabel(1, 7, false, true, r))
        assertEquals("3–4 / 7", DualPair.pageLabel(2, 7, false, true, r))
        assertEquals("3–4 / 7", DualPair.pageLabel(3, 7, false, true, r))
        assertEquals("5–6 / 7", DualPair.pageLabel(4, 7, false, true, r))
        assertEquals("7 / 7", DualPair.pageLabel(6, 7, false, true, r))
    }

    @Test
    fun coverAloneCombinesWithRestarts() {
        // 8 页、封面独占、边界 2：页0 独占；[1,2) 页1 落单；[2,8)：2-3、4-5、6-7
        val r = listOf(2)
        assertEquals(listOf(0, 1, 3, 2, 5, 4, 7, 6), (0 until 8).map { DualPair.pageAt(it, 8, true, true, r) })
        assertEquals(listOf(2, 2, 1, 1, 1, 1, 1, 1), spans(8, true, r))
        assertEquals("1 / 8", DualPair.pageLabel(0, 8, true, true, r))
        assertEquals("2 / 8", DualPair.pageLabel(1, 8, true, true, r))
        assertEquals("3–4 / 8", DualPair.pageLabel(2, 8, true, true, r))
        assertEquals("7–8 / 8", DualPair.pageLabel(6, 8, true, true, r))
    }

    @Test
    fun normalizationDropsInvalidAndDedups() {
        // 无封面：合法起点 1..(count-2)
        assertEquals(listOf(1), DualPair.normalizeRestarts(listOf(-1, 0, 1, 1, 7, 99), 8, false))
        assertEquals(emptyList<Int>(), DualPair.normalizeRestarts(listOf(0, 7), 8, false))
        // 封面独占：合法起点 2..(count-2)
        assertEquals(listOf(2), DualPair.normalizeRestarts(listOf(1, 2, 7), 8, true))
        // 页数太少：没有有意义的边界
        assertEquals(emptyList<Int>(), DualPair.normalizeRestarts(listOf(1), 2, false))
        assertEquals(emptyList<Int>(), DualPair.normalizeRestarts(listOf(2), 3, true))
        assertEquals(emptyList<Int>(), DualPair.normalizeRestarts(listOf(1), 0, false))
        // 3 页无封面：边界 1（1-based 2）→ 页0 落单，1-2 成对
        assertEquals(listOf(1), DualPair.normalizeRestarts(listOf(1), 3, false))
        // 4 页封面独占：边界 2（1-based 3）→ 0 独占，1 落单，2-3 成对
        assertEquals(listOf(2), DualPair.normalizeRestarts(listOf(2), 4, true))
    }

    @Test
    fun restartInputRangeIsOneBasedAndSafe() {
        assertEquals(2..7, DualPair.restartInputRange(8, false))
        assertEquals(3..7, DualPair.restartInputRange(8, true))
        assertEquals(2..2, DualPair.restartInputRange(3, false))
        assertTrue(DualPair.restartInputRange(3, true).isEmpty())
        assertTrue(DualPair.restartInputRange(2, false).isEmpty())
        assertTrue(DualPair.restartInputRange(0, false).isEmpty())
        // 边界输入（1-based）→ 0-based 起点必须恰好被规范化保留
        for (cover in listOf(false, true)) for (count in 1..12) {
            val range = DualPair.restartInputRange(count, cover)
            for (n in range) {
                assertEquals(listOf(n - 1), DualPair.normalizeRestarts(listOf(n - 1), count, cover))
            }
        }
    }

    @Test
    fun addAndRemoveRestart() {
        assertEquals(listOf(3), DualPair.addRestart(emptyList(), 3, 8, false))
        assertEquals(listOf(3), DualPair.addRestart(listOf(3), 3, 8, false))
        assertEquals(listOf(3, 6), DualPair.addRestart(listOf(3), 6, 8, false))
        assertEquals(listOf(3, 6), DualPair.addRestart(listOf(6, 3), 6, 8, false))
        // 无意义 / 越界起点不落盘
        assertEquals(emptyList<Int>(), DualPair.addRestart(emptyList(), 0, 8, false))
        assertEquals(emptyList<Int>(), DualPair.addRestart(emptyList(), 7, 8, false))
        assertEquals(emptyList<Int>(), DualPair.addRestart(emptyList(), 1, 8, true))
        // 移除
        assertEquals(listOf(6), DualPair.removeRestart(listOf(3, 6), 3))
        assertEquals(emptyList<Int>(), DualPair.removeRestart(listOf(3), 3))
        assertEquals(listOf(3, 6), DualPair.removeRestart(listOf(3, 6), 99))
    }

    @Test
    fun swapIsInvolutionWithRestarts() {
        val combos = listOf(
            emptyList(), listOf(1), listOf(2), listOf(3), listOf(1, 2), listOf(2, 5), listOf(1, 3, 6),
        )
        for (count in 1..10) for (cover in listOf(false, true)) for (r in combos) {
            for (p in 0 until count) {
                val m1 = DualPair.pageAt(p, count, cover, true, r)
                assertTrue("不越界 count=$count cover=$cover r=$r p=$p", m1 in 0 until count)
                val m2 = DualPair.pageAt(m1, count, cover, true, r)
                assertEquals("对合 count=$count cover=$cover r=$r p=$p", p, m2)
                if (DualPair.spanFor(p, count, cover, r) == 2) {
                    assertEquals("独占行不参与交换 count=$count r=$r p=$p", p, m1)
                }
            }
        }
    }

    @Test
    fun spanAndLabelStayConsistentAcrossAllLayouts() {
        val combos = listOf(
            emptyList(), listOf(1), listOf(2), listOf(3), listOf(4), listOf(1, 2), listOf(2, 4), listOf(1, 3, 5),
        )
        for (count in 1..12) for (cover in listOf(false, true)) for (r in combos) {
            var p = 0
            while (p < count) {
                val s = DualPair.spanFor(p, count, cover, r)
                assertTrue("span 只能 1 或 2", s == 1 || s == 2)
                val label = DualPair.pageLabel(p, count, cover, dual = true, restarts = r)
                if (s == 2) {
                    assertEquals("独占行显示单页 count=$count cover=$cover r=$r p=$p", "${p + 1} / $count", label)
                    p += 1
                } else {
                    assertTrue("成对首格后还有一格 count=$count cover=$cover r=$r p=$p", p + 1 < count)
                    assertEquals("成对第二格 span 同为 1", 1, DualPair.spanFor(p + 1, count, cover, r))
                    assertEquals(
                        "成对两页区间一致 count=$count cover=$cover r=$r p=$p",
                        "${p + 1}–${p + 2} / $count",
                        label,
                    )
                    assertEquals(label, DualPair.pageLabel(p + 1, count, cover, dual = true, restarts = r))
                    p += 2
                }
            }
        }
        // 非双页时不显示区间，与边界无关
        assertEquals("3 / 8", DualPair.pageLabel(2, 8, false, dual = false, restarts = listOf(3)))
    }

    @Test
    fun invalidArgumentsNeverThrowOrGoOutOfBounds() {
        val r = listOf(3)
        assertEquals(-1, DualPair.pairBase(-1, 8, false, r))
        assertEquals(-1, DualPair.pairBase(8, 8, false, r))
        assertEquals(-1, DualPair.pairBase(0, 8, true, r))
        assertEquals(-1, DualPair.pairBase(0, 0, false, r))
        assertEquals(-1, DualPair.pairLast(-1, 8, false, r))
        assertEquals(7, DualPair.pageAt(7, 0, false, true, r))
        assertEquals(-3, DualPair.pageAt(-3, 8, false, true, r))
        assertEquals(99, DualPair.pageAt(99, 8, false, true, r))
        assertEquals(1, DualPair.spanFor(-1, 8, false, r))
        assertEquals(1, DualPair.spanFor(8, 8, false, r))
        assertEquals(1, DualPair.spanFor(0, 0, false, r))
        assertFalse(DualPair.isRowAlone(99, 8, false, r))
    }

    @Test
    fun codecRoundTripKeepsBooksChaptersAndOrder() {
        val store = linkedMapOf(
            "src1|书名 A" to linkedMapOf(
                "https://a/ch1?x=1" to listOf(3, 1, 3),
                "本地章 key|2" to listOf(2),
            ),
            "bk_local_2" to linkedMapOf("c0" to listOf(5, 4)),
        )
        val raw = DualPair.encodeRestartStore(store)
        val back = DualPair.decodeRestartStore(raw)
        assertEquals(
            mapOf(
                "src1|书名 A" to mapOf(
                    "https://a/ch1?x=1" to listOf(1, 3),
                    "本地章 key|2" to listOf(2),
                ),
                "bk_local_2" to mapOf("c0" to listOf(4, 5)),
            ),
            back,
        )
        // 空表 / 空章 / 空书不写入
        assertEquals("{}", DualPair.encodeRestartStore(mapOf("b" to mapOf("c" to emptyList()))))
        assertEquals("{}", DualPair.encodeRestartStore(emptyMap()))
        assertEquals(emptyMap<Any, Any>(), DualPair.decodeRestartStore("{}"))
    }

    @Test
    fun decodeToleratesCorruptData() {
        assertEquals(emptyMap<Any, Any>(), DualPair.decodeRestartStore(null))
        assertEquals(emptyMap<Any, Any>(), DualPair.decodeRestartStore(""))
        assertEquals(emptyMap<Any, Any>(), DualPair.decodeRestartStore("not json"))
        assertEquals(emptyMap<Any, Any>(), DualPair.decodeRestartStore("[1,2,3]"))
        // 脏字段不连累其它章：非数组丢弃、负值丢弃、重复去重
        val raw = """{"b1":{"bad":"x","neg":[-2,1,1],"ok":[4,2]},"b2":"oops"}"""
        assertEquals(mapOf("b1" to mapOf("neg" to listOf(1), "ok" to listOf(2, 4))), DualPair.decodeRestartStore(raw))
    }

    private fun normalizeOrSelf(restarts: List<Int>, pageCount: Int, coverAlone: Boolean): List<Int> =
        DualPair.normalizeRestarts(restarts, pageCount, coverAlone)
}