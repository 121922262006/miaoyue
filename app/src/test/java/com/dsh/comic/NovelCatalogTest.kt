package com.dsh.comic

import com.dsh.comic.novel.NovelCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R68 / D-09：小说目录进度条打点与位置换算（纯逻辑）。
 *
 * 钉住：千分比换算、各章起点刻度（去重 / 不含两端 / 抽稀后保留主刻度）、
 * 当前阅读位置、千分比 → (章, 章内字数) 的落点（含末章 / 越界 / 单章 / 空目录），
 * 以及「刻度 → locate」闭环回到原章首。
 */
class NovelCatalogTest {

    /** 3 章，字数 100 / 200 / 100，总 400。 */
    private val cum = intArrayOf(0, 100, 300, 400)

    @Test
    fun permilleOfBasicAndBounds() {
        assertEquals(0, NovelCatalog.permilleOf(0, 400))
        assertEquals(250, NovelCatalog.permilleOf(100, 400))
        assertEquals(500, NovelCatalog.permilleOf(200, 400))
        assertEquals(1000, NovelCatalog.permilleOf(400, 400))
        assertEquals(1000, NovelCatalog.permilleOf(999, 400))
        assertEquals(0, NovelCatalog.permilleOf(50, 0))
    }

    @Test
    fun tickPositionsUseChapterStartsInPermille() {
        assertEquals(listOf(250, 750), NovelCatalog.tickPositions(cum, 400))
    }

    @Test
    fun tickPositionsSkipZeroPermilleAndDedupeDenseChapters() {
        // 500 章、每章 10 字：大量章首被取整到同一个千分比 → 必须去重
        val n = 500
        val c = IntArray(n + 1) { it * 10 }
        val ticks = NovelCatalog.tickPositions(c, n * 10)
        assertEquals(ticks.sorted(), ticks)
        assertEquals(ticks.distinct(), ticks)
        assertTrue(ticks.isNotEmpty())
        assertTrue(ticks.none { it == 0 || it == NovelCatalog.PERMILLE })
    }

    @Test
    fun denseBookThinningKeepsLimitAndMajorMarks() {
        // 300 章、每章 10 字 → 299 个原始刻度，超过 maxTicks=20 → 抽稀但保留主刻度
        val n = 300
        val c = IntArray(n + 1) { it * 10 }
        val ticks = NovelCatalog.tickPositions(c, n * 10, maxTicks = 20)
        assertTrue("抽稀后数量应受控：${ticks.size}", ticks.size <= 20 + 9)
        val majors = NovelCatalog.majorMarks(ticks)
        assertTrue("应保留至少 8 个 10% 主刻度：$majors", majors.size >= 8)
        assertTrue(ticks.containsAll(majors))
    }

    @Test
    fun majorMarksPickNearestWithinHalfStep() {
        assertEquals(listOf(98, 512, 899), NovelCatalog.majorMarks(listOf(98, 512, 899)))
        // 全部挤在 0..100 之间：只有 100 落在 10% 目标的半格内，后面 200…900 离得太远不选
        assertEquals(listOf(100), NovelCatalog.majorMarks(listOf(50, 100)))
        assertTrue(NovelCatalog.majorMarks(emptyList()).isEmpty())
    }

    @Test
    fun progressPermilleUsesChapterBasePlusDoneChars() {
        // 第 1 章（索引 1，起点 100）已读 100 字 → 200/400 = 500‰
        assertEquals(500, NovelCatalog.progressPermille(cum, 400, 1, 100))
        assertEquals(250, NovelCatalog.progressPermille(cum, 400, 1, 0))
        assertEquals(1000, NovelCatalog.progressPermille(cum, 400, 2, 100))
        // 章索引越界夹到最后/开头；负的已读夹到 0
        assertEquals(1000, NovelCatalog.progressPermille(cum, 400, 99, 100))
        assertEquals(250, NovelCatalog.progressPermille(cum, 400, 1, -50))
        assertEquals(0, NovelCatalog.progressPermille(intArrayOf(0), 0, 0, 10))
    }

    @Test
    fun locateMapsPermilleToChapterAndCharsOffset() {
        assertEquals(0 to 0, NovelCatalog.locate(cum, 400, 0))
        assertEquals(1 to 0, NovelCatalog.locate(cum, 400, 250))
        assertEquals(1 to 100, NovelCatalog.locate(cum, 400, 500))
        assertEquals(2 to 0, NovelCatalog.locate(cum, 400, 750))
        assertEquals(2 to 100, NovelCatalog.locate(cum, 400, 1000))
        // 越界千分比夹到 [0, 1000]
        assertEquals(0 to 0, NovelCatalog.locate(cum, 400, -30))
        assertEquals(2 to 100, NovelCatalog.locate(cum, 400, 1500))
    }

    @Test
    fun locateRoundTripsEveryChapterStart() {
        for (i in 0 until cum.size - 1) {
            val p = NovelCatalog.permilleOf(cum[i], 400)
            val loc = NovelCatalog.locate(cum, 400, p)
            assertEquals("第 $i 章起点刻度回查", i, loc?.first)
            if (i > 0) assertEquals("第 $i 章起点偏移", 0, loc?.second)
        }
    }

    @Test
    fun locateOnSingleChapterAndEmptyToc() {
        val one = intArrayOf(0, 500)
        assertEquals(listOf<Int>(), NovelCatalog.tickPositions(one, 500))
        assertEquals(0 to 250, NovelCatalog.locate(one, 500, 500))
        assertNull(NovelCatalog.locate(intArrayOf(0), 100, 300))
        assertNull(NovelCatalog.locate(intArrayOf(), 100, 300))
        assertNull(NovelCatalog.locate(one, 0, 300))
    }

    @Test
    fun emptyOrZeroInputsGiveEmptyTicks() {
        assertTrue(NovelCatalog.tickPositions(intArrayOf(0), 0).isEmpty())
        assertTrue(NovelCatalog.tickPositions(cum, 0).isEmpty())
        assertTrue(NovelCatalog.tickPositions(intArrayOf(0, 100), 100).isEmpty())
        assertTrue(NovelCatalog.tickPositions(cum, 400, maxTicks = 0).isEmpty())
    }
}
