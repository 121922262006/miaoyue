package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 页级重复检测单测（P1-⑬ 补完）。
 *
 * 全是纯整数运算，不碰 Android —— 用**手工构造的指纹**把每条边界钉死：
 * 相邻重复、连续三页、隔页重复、空白页（指纹 0）、阈值边界、不重复配对。
 *
 * 三个造数原语（务必区分，否则很容易写出"填充页自己互相配对"的假用例）：
 *  - [BASE]：基准页
 *  - [dup]：与 BASE 距离恰好 n 位 → **是** BASE 的重复
 *  - [other]：与 BASE 距离 16 位、彼此距离 32 位 → **不是**任何页的重复（当填充页用）
 */
class PageDedupTest {

    /** 基准指纹（刻意非 0：0 在约定里表示"无效"）。 */
    private val BASE = 0x0F0F_F0F0_1234_5678L

    /** 与 BASE 距离恰好 [bits] 位的指纹（翻最低的几位）。 */
    private fun dup(bits: Int): Long {
        var m = 0L
        for (i in 0 until bits) m = m or (1L shl i)
        return BASE xor m
    }

    /**
     * 与 BASE 无关的"另一页"（距离 16 位），[k] 取 0..3 时彼此相距 32 位。
     *
     * ⚠ 用 `shl` 运行时移位而不是手写十六进制字面量：`0xAAAA5555AAAA5555L` 这类
     * 最高位为 1 的值**超出 Long 范围**，Kotlin 会直接编译失败。
     */
    private fun other(k: Int): Long = BASE xor (0xFFFFL shl (16 * k))

    // ---------- 基本情形 ----------

    @Test
    fun noDuplicates_returnsEmpty() {
        val hashes = listOf(BASE, other(0), other(1))
        assertTrue(PageDedup.findDuplicates(hashes).isEmpty())
    }

    @Test
    fun emptyInput_returnsEmpty() {
        assertTrue(PageDedup.findDuplicates(emptyList()).isEmpty())
    }

    @Test
    fun singlePage_returnsEmpty() {
        assertTrue(PageDedup.findDuplicates(listOf(BASE)).isEmpty())
    }

    @Test
    fun adjacentDuplicate_isFoundAndMarkedAdjacent() {
        // 经典扫描事故：第 2、3 页一模一样
        val hashes = listOf(other(0), BASE, BASE, other(1))
        val groups = PageDedup.findDuplicates(hashes)
        assertEquals(1, groups.size)
        val g = groups[0]
        assertEquals(1, g.keep)
        assertEquals(1, g.dups.size)
        assertEquals(2, g.dups[0].index)
        assertEquals(0, g.dups[0].distance)
        assertTrue("相邻重复应标记为 adjacent", g.dups[0].adjacent)
        assertTrue("整组都相邻 → 高置信度", PageDedup.confident(g))
    }

    @Test
    fun runOfThreeIdentical_isOneGroup() {
        // 连续三页一样（扫描时多扫了不止一次）
        val hashes = listOf(other(0), BASE, BASE, BASE, other(1))
        val groups = PageDedup.findDuplicates(hashes)
        assertEquals("填充页不得自己成组", 1, groups.size)
        assertEquals(1, groups[0].keep)
        assertEquals(listOf(2, 3), groups[0].dups.map { it.index })
        assertTrue(groups[0].dups.all { it.adjacent })
        assertEquals(2, PageDedup.totalDups(groups))
    }

    @Test
    fun nonAdjacentDuplicate_isFoundButNotAdjacent() {
        // 隔了很远的相似页：可能是作者有意（扉页/角色页），置信度要低
        val hashes = listOf(BASE, other(0), other(1), other(2), BASE)
        val groups = PageDedup.findDuplicates(hashes)
        assertEquals(1, groups.size)
        assertEquals(0, groups[0].keep)
        assertEquals(listOf(4), groups[0].dups.map { it.index })
        assertFalse("相隔较远不该标记 adjacent", groups[0].dups[0].adjacent)
        assertFalse("含隔页重复 → 不算高置信度", PageDedup.confident(groups[0]))
    }

    @Test
    fun mixedGroup_confidenceFollowsWeakestMember() {
        // 第 1 页后面紧跟一个重复（高置信），远处还有一个（低置信）→ 整组算低置信
        val hashes = listOf(BASE, BASE, other(0), other(1), dup(3))
        val groups = PageDedup.findDuplicates(hashes)
        assertEquals(1, groups.size)
        val g = groups[0]
        assertEquals(listOf(1, 4), g.dups.map { it.index })
        assertTrue("紧跟保留页的那个应算相邻", g.dups[0].adjacent)
        assertFalse("隔了几个填充页的那个不算相邻", g.dups[1].adjacent)
        assertFalse(PageDedup.confident(g))
    }

    // ---------- 指纹 0 = 无效，必须跳过 ----------

    @Test
    fun blankPages_areSkippedEntirely() {
        // 连续几页纯黑/空白在漫画里很正常（转场），绝不能因此报"重复页"
        val hashes = listOf(0L, 0L, 0L, 0L)
        assertTrue("空白页不得互相配对", PageDedup.findDuplicates(hashes).isEmpty())
    }

    @Test
    fun blankPage_doesNotJoinARealGroup() {
        // 有效指纹周围夹着空白页：空白页不该被算进重复
        val hashes = listOf(BASE, 0L, BASE)
        val groups = PageDedup.findDuplicates(hashes)
        assertEquals(1, groups.size)
        assertEquals(listOf(2), groups[0].dups.map { it.index })
        assertFalse("中间隔着空白页，不算相邻", groups[0].dups[0].adjacent)
    }

    // ---------- 阈值边界 ----------

    @Test
    fun distanceAtThreshold_isDuplicate() {
        val hashes = listOf(BASE, dup(PageDedup.THRESHOLD))
        assertEquals(1, PageDedup.findDuplicates(hashes).size)
    }

    @Test
    fun distanceJustOverThreshold_isNotDuplicate() {
        val hashes = listOf(BASE, dup(PageDedup.THRESHOLD + 1))
        assertTrue(PageDedup.findDuplicates(hashes).isEmpty())
    }

    @Test
    fun thresholdIsStricterThanBookLevel() {
        // 页级比书级更严：页级误报会让用户以为内容有问题
        assertTrue(
            "页级阈值应小于书级阈值（${PageDedup.THRESHOLD} < ${Dedup.THRESHOLD}）",
            PageDedup.THRESHOLD < Dedup.THRESHOLD
        )
    }

    @Test
    fun customThreshold_isHonored() {
        val hashes = listOf(BASE, dup(5))
        assertTrue(PageDedup.findDuplicates(hashes, threshold = 5).isNotEmpty())
        assertTrue(PageDedup.findDuplicates(hashes, threshold = 4).isEmpty())
    }

    // ---------- 结构性质 ----------

    @Test
    fun groupsAreSortedByKeepIndex() {
        val hashes = listOf(BASE, other(0), BASE, other(0), other(1), other(2))
        val groups = PageDedup.findDuplicates(hashes)
        assertEquals(listOf(0, 1), groups.map { it.keep })
    }

    @Test
    fun eachPageAppearsAtMostOnce() {
        // 一页只能属于一个组：既不能当两次 dup，也不能既当 keep 又当 dup
        val hashes = listOf(BASE, BASE, BASE, BASE)
        val groups = PageDedup.findDuplicates(hashes)
        val seen = ArrayList<Int>()
        for (g in groups) {
            seen.add(g.keep)
            g.dups.forEach { seen.add(it.index) }
        }
        assertEquals("每个页号最多出现一次", seen.size, seen.toSet().size)
        assertEquals(4, seen.size)
    }

    @Test
    fun keepIsAlwaysSmallerThanItsDups() {
        val hashes = listOf(BASE, other(0), BASE, dup(2), other(1), dup(1))
        val groups = PageDedup.findDuplicates(hashes)
        assertTrue(groups.isNotEmpty())
        for (g in groups) {
            for (d in g.dups) {
                assertTrue("保留页应是最小下标：keep=${g.keep} dup=${d.index}", d.index > g.keep)
            }
        }
    }

    @Test
    fun totalDups_countsOnlyDuplicates() {
        val hashes = listOf(BASE, BASE, BASE, other(0), other(1))
        val groups = PageDedup.findDuplicates(hashes)
        assertEquals(2, PageDedup.totalDups(groups))
    }

    // ---------- 文案 ----------

    @Test
    fun summary_noDuplicates_saysSo() {
        assertEquals("没有发现重复页", PageDedup.summary(emptyList()))
    }

    @Test
    fun summary_allAdjacent_doesNotHedge() {
        val groups = PageDedup.findDuplicates(listOf(BASE, BASE))
        val s = PageDedup.summary(groups)
        assertTrue("应报出总数：$s", s.contains("1 处"))
        assertTrue("全是相邻重复时不该加'请自行判断'：$s", !s.contains("请自行判断"))
    }

    @Test
    fun summary_withNonAdjacent_hedges() {
        val groups = PageDedup.findDuplicates(listOf(BASE, other(0), other(1), other(2), BASE))
        val s = PageDedup.summary(groups)
        assertTrue("含隔页重复时应提示自行判断：$s", s.contains("请自行判断"))
    }

    @Test
    fun describe_usesOneBasedPageNumbers() {
        val groups = PageDedup.findDuplicates(listOf(other(0), BASE, BASE))
        val text = PageDedup.describe(groups[0])
        // 面向用户必须从 1 开始数
        assertTrue("应出现「第 2 页」：$text", text.contains("第 2 页"))
        assertTrue("应出现「第 3 页」：$text", text.contains("第 3 页"))
        assertFalse("不该出现「第 0 页」：$text", text.contains("第 0 页"))
    }

    @Test
    fun describe_marksExactMatch() {
        val groups = PageDedup.findDuplicates(listOf(BASE, BASE))
        assertTrue(PageDedup.describe(groups[0]).contains("完全一致"))
    }

    @Test
    fun describe_marksFarApartDup() {
        val groups = PageDedup.findDuplicates(listOf(BASE, other(0), other(1), other(2), BASE))
        val text = PageDedup.describe(groups[0])
        assertTrue(
            "相隔较远的重复要标出来，别让用户以为是扫描事故：$text",
            text.contains("相隔较远")
        )
        // ★ 这条是回归：一页可以**既逐位相同、又隔了几十页**，
        //   两个标记必须能同时出现（早期写成 when，后者被前者吃掉了）
        assertTrue("逐位相同也要照样说：$text", text.contains("完全一致"))
    }

    @Test
    fun describe_adjacentDup_isNotMarkedFarApart() {
        val groups = PageDedup.findDuplicates(listOf(BASE, BASE))
        val text = PageDedup.describe(groups[0])
        assertTrue(text.contains("完全一致"))
        assertFalse("紧邻的重复不该标'相隔较远'：$text", text.contains("相隔较远"))
    }

    @Test
    fun describe_farApartWithSmallDiff_showsBothFacts() {
        // 与保留页距离 3 位（不是逐位相同），且相隔较远
        val hashes = listOf(BASE, other(0), other(1), other(2), dup(3))
        val groups = PageDedup.findDuplicates(hashes)
        val text = PageDedup.describe(groups[0])
        assertTrue("应报出差异位数：$text", text.contains("差异 3"))
        assertTrue("应标出相隔较远：$text", text.contains("相隔较远"))
    }

    @Test
    fun title_isShort() {
        val groups = PageDedup.findDuplicates(listOf(BASE, BASE))
        val t = PageDedup.title(groups)
        assertEquals("发现 1 处重复页", t)
        // 对话框标题要短：不能把整段解释塞进去
        assertTrue("标题不该超过 16 字：$t", t.length <= 16)
    }

    @Test
    fun title_noDuplicates() {
        assertEquals("没有发现重复页", PageDedup.title(emptyList()))
    }
}
