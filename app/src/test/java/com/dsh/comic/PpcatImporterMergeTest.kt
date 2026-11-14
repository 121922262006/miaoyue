package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 皮皮喵「分批导出」的合并规划单测（纯逻辑，不需要 Android / 文件）。
 *
 * 背景：同一本书这次导出前几章、下次导出后几章，源目录只是「一批」，
 * 书架 manifest 才是各批次的并集。旧逻辑把源目录当全书，会把已导入章节
 * 全删重建，或直接跳过后续批次 —— 表现为丢章 / 乱序。
 */
class PpcatImporterMergeTest {

    private fun rec(hash: String, index: Int, pages: Int = 10, hasIndex: Boolean = true) =
        MergeRec(hash, pages, index, hasIndex, hash)

    private fun hashes(rs: List<MergeRec>) = rs.map { it.hash }

    @Test
    fun `首次导入按章号排序`() {
        val plan = MergePlanner.plan(
            emptyList(),
            listOf(rec("c", 2), rec("a", 0), rec("b", 1)),
        )
        assertEquals(listOf("a", "b", "c"), hashes(plan))
        assertTrue(MergePlanner.appendOnly(emptyList(), plan))
    }

    @Test
    fun `累积导出只追加 不重排`() {
        val old = listOf(rec("a", 0), rec("b", 1))
        val plan = MergePlanner.plan(old, listOf(rec("a", 0), rec("b", 1), rec("c", 2)))
        assertEquals(listOf("a", "b", "c"), hashes(plan))
        assertTrue(MergePlanner.appendOnly(old, plan))
        assertFalse(MergePlanner.upToDate(old, plan))
    }

    @Test
    fun `源只剩新批次 旧章被归集搬走后仍能追加`() {
        // 旧逻辑在这里 old.size > b.chapters.size 会直接跳过，后到的批次永远导不进来
        val old = listOf(rec("a", 0), rec("b", 1))
        val plan = MergePlanner.plan(old, listOf(rec("c", 2)))
        assertEquals(listOf("a", "b", "c"), hashes(plan))
        assertTrue(MergePlanner.appendOnly(old, plan))
    }

    @Test
    fun `先导出后几章 再导出前几章 会重排到正确顺序`() {
        val old = listOf(rec("x", 100), rec("y", 101))
        val plan = MergePlanner.plan(old, listOf(rec("a", 0), rec("b", 1)))
        assertEquals(listOf("a", "b", "x", "y"), hashes(plan))
        assertFalse(MergePlanner.appendOnly(old, plan))   // 必须走重排，不能简单追加
    }

    @Test
    fun `中间插章也重排`() {
        val old = listOf(rec("a", 0), rec("c", 2))
        val plan = MergePlanner.plan(old, listOf(rec("a", 0), rec("b", 1), rec("c", 2)))
        assertEquals(listOf("a", "b", "c"), hashes(plan))
        assertFalse(MergePlanner.appendOnly(old, plan))
    }

    @Test
    fun `本批已全部导入则不动任何文件`() {
        val old = listOf(rec("a", 0), rec("b", 1))
        val plan = MergePlanner.plan(old, listOf(rec("a", 0), rec("b", 1)))
        assertTrue(MergePlanner.upToDate(old, plan))
    }

    @Test
    fun `同一章重新导出 页数变多才更新 变少绝不覆盖`() {
        val old = listOf(rec("a", 0, pages = 10))
        assertEquals(12, MergePlanner.plan(old, listOf(rec("a", 0, pages = 12))).single().pages)
        assertEquals(10, MergePlanner.plan(old, listOf(rec("a", 0, pages = 3))).single().pages)
    }

    @Test
    fun `老 manifest 缺章号时保守追加 不猜顺序`() {
        val old = listOf(rec("x", 0, hasIndex = false), rec("y", 1, hasIndex = false))
        val plan = MergePlanner.plan(old, listOf(rec("a", 0)))
        assertEquals(listOf("x", "y", "a"), hashes(plan))
        assertTrue(MergePlanner.appendOnly(old, plan))
    }

    @Test
    fun `章号重复时用 hash 稳定排序 顺序不抖动`() {
        val batch = listOf(rec("z", 5), rec("a", 5), rec("m", 5))
        assertEquals(listOf("a", "m", "z"), hashes(MergePlanner.plan(emptyList(), batch)))
    }

    @Test
    fun `空批次保持原样`() {
        val old = listOf(rec("a", 0), rec("b", 1))
        assertTrue(MergePlanner.upToDate(old, MergePlanner.plan(old, emptyList())))
    }
}
