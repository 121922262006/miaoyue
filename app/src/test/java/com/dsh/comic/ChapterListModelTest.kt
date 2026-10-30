package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ChapterListModel] —— 章节目录面板的三个交互（搜索 / 方向 / 数字跳转）。
 *
 * ## 为什么这组用例存在
 * `docs/交接-20261025-远程目录与阅读器工具栏.md` §7 记着：面板能开、结构对，
 * 但**搜索过滤、方向切换、「最新」跳转**只有代码审查，没有实测
 * （当时模拟器 adb 坐标与 uiautomator bounds 差 50px，点不中）。
 * 这三个是 128 话连载唯一的导航手段，坏一个就等于整章没法跳。
 *
 * 把判定抽成纯函数之后，这里就是它们的"手点"。
 */
class ChapterListModelTest {

    /** 造一个 128 话的目录：「第 1 话」…「第 128 话」 */
    private val titles128 = (1..128).map { "第 $it 话" }
    private fun titleOf128(i: Int) = titles128[i]

    private fun visible(
        desc: Boolean = true,
        query: String = "",
        filter: Int = ChapterListModel.FILTER_ALL,
        cacheAware: Boolean = true,
        cached: (Int) -> Boolean = { false },
    ) = ChapterListModel.visible(
        total = titles128.size,
        desc = desc,
        query = query,
        filter = filter,
        cacheAware = cacheAware,
        titleOf = ::titleOf128,
        cached = cached,
    )

    // ---------- 方向 ----------

    @Test
    fun descPutsLatestFirst() {
        val v = visible(desc = true)
        assertEquals("最新在上：第一个是最后一话", 127, v.first())
        assertEquals("最后一个是最早的话", 0, v.last())
        assertEquals(128, v.size)
    }

    @Test
    fun ascPutsEarliestFirst() {
        val v = visible(desc = false)
        assertEquals(0, v.first())
        assertEquals(127, v.last())
    }

    @Test
    fun directionToggleKeepsEveryChapter() {
        val a = visible(desc = true)
        val b = visible(desc = false)
        assertEquals("换方向不能丢章", a.toSet(), b.toSet())
        assertEquals(b, a.reversed())
    }

    // ---------- 搜索 ----------

    @Test
    fun searchFiltersByTitleIgnoringCase() {
        val v = visible(query = "第 12")
        // 「第 12 话」「第 120~128 话」都含 "第 12"
        assertEquals(10, v.size)
        assertTrue(v.all { titles128[it].contains("第 12") })
    }

    @Test
    fun emptyQueryKeepsEverything() {
        assertEquals(128, visible(query = "").size)
        assertEquals("纯空格等于没搜", 128, visible(query = "   ").size)
    }

    @Test
    fun searchWithNoMatchReturnsEmpty() {
        assertTrue(visible(query = "不存在的章节名").isEmpty())
    }

    @Test
    fun searchDoesNotChangeOrder() {
        val v = visible(desc = true, query = "第 1")
        assertEquals("搜索结果仍按最新在上", v.sortedDescending(), v)
    }

    // ---------- 缓存筛选 ----------

    @Test
    fun cachedFilterKeepsOnlyCachedChapters() {
        val cachedSet = setOf(0, 5, 127)
        val v = visible(filter = ChapterListModel.FILTER_CACHED, cached = { it in cachedSet })
        assertEquals("已缓存 3 话", 3, v.size)
        assertEquals(setOf(0, 5, 127), v.toSet())
    }

    @Test
    fun uncachedFilterIsTheComplement() {
        val cachedSet = setOf(0, 5, 127)
        val cached = visible(filter = ChapterListModel.FILTER_CACHED) { it in cachedSet }
        val uncached = visible(filter = ChapterListModel.FILTER_UNCACHED) { it in cachedSet }
        assertEquals("已缓存 + 未缓存 = 全部", 128, cached.size + uncached.size)
        assertTrue("两个集合不该有交集", cached.intersect(uncached.toSet()).isEmpty())
    }

    @Test
    fun cacheFilterIgnoredForLocalBooks() {
        // 本地书没有"缓存"概念：chip 本来就不出现，所以传了 filter 也必须当全量
        val v = visible(filter = ChapterListModel.FILTER_CACHED, cacheAware = false)
        assertEquals("本地书不该被缓存筛选切掉", 128, v.size)
    }

    @Test
    fun searchAndFilterCompose() {
        // 索引 120/121/122 → 标题「第 121/122/123 话」，三者都含 "第 12"；
        // 索引 11 → 「第 12 话」也含，但它不在 cachedSet 里，所以被筛掉。
        val cachedSet = setOf(120, 121, 122)
        val v = visible(query = "第 12", filter = ChapterListModel.FILTER_CACHED) { it in cachedSet }
        assertEquals(setOf(120, 121, 122), v.toSet())
    }

    // ---------- 数字跳转 ----------

    @Test
    fun chapterNoReadsFirstNumber() {
        assertEquals(128, ChapterListModel.chapterNo("第 128 话"))
        assertEquals(7, ChapterListModel.chapterNo("第7话 决战"))
        assertEquals(1, ChapterListModel.chapterNo("1"))
        assertEquals(null, ChapterListModel.chapterNo("序章"))
        assertEquals(null, ChapterListModel.chapterNo(""))
    }

    @Test
    fun jumpTargetFindsChapterPositionInCurrentOrder() {
        val v = visible(desc = true)
        // 第 1 话在倒序列表的最后
        assertEquals(127, ChapterListModel.jumpTarget(v, ::titleOf128, 1))
        // 第 128 话在最前
        assertEquals(0, ChapterListModel.jumpTarget(v, ::titleOf128, 128))
        // 第 64 话：倒序里位置 = 128 - 64 = 64
        assertEquals(64, ChapterListModel.jumpTarget(v, ::titleOf128, 64))
    }

    @Test
    fun jumpTargetReturnsMinusOneWhenMissing() {
        val v = visible(desc = true)
        assertEquals(-1, ChapterListModel.jumpTarget(v, ::titleOf128, 999))
    }

    @Test
    fun jumpTargetRespectsSearchFilter() {
        // 搜「第 12」之后只剩 10 条（索引 11 与 119..127），跳转必须在这个子集里找位置。
        // 注意 n 是**话数**不是索引：「第 125 话」在索引 124。
        val v = visible(query = "第 12")
        val pos = ChapterListModel.jumpTarget(v, ::titleOf128, 125)
        assertTrue("命中时位置必须落在筛选结果内", pos in v.indices)
        assertEquals("落在「第 125 话」这一条上", 124, v[pos])
    }

    // ---------- 空目录 / 边界 ----------

    @Test
    fun emptyCatalogYieldsEmptyList() {
        val v = ChapterListModel.visible(0, true, "", ChapterListModel.FILTER_ALL, true, { "" }, { false })
        assertTrue(v.isEmpty())
    }

    @Test
    fun singleChapterWorks() {
        val v = ChapterListModel.visible(1, true, "", ChapterListModel.FILTER_ALL, true, { "第 1 话" }, { false })
        assertEquals(listOf(0), v)
    }

    // ---------- 方向标签 ----------

    @Test
    fun directionLabelForOnlineBook() {
        assertEquals("最新在上 ↓", ChapterListModel.directionLabel(desc = true, cacheAware = true))
        assertEquals("最早在上 ↑", ChapterListModel.directionLabel(desc = false, cacheAware = true))
    }

    @Test
    fun directionLabelForLocalBookStaysInOneVocabulary() {
        // 本地书的"倒序"就是默认顺序，别写成"最新在上"（本地没有"新"的概念）
        assertEquals("默认顺序 ↓", ChapterListModel.directionLabel(desc = true, cacheAware = false))
        assertEquals("最早在上 ↑", ChapterListModel.directionLabel(desc = false, cacheAware = false))
    }
}
