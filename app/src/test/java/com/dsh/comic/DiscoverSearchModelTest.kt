package com.dsh.comic

import com.dsh.comic.source.Book
import com.dsh.comic.source.ComicSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R67：发现页「搜漫画」聚合搜索 + 常用源优先（纯 JVM）。
 *
 * 钉住：跨源同作品合并口径（归一化 / 版本括注）、来源去重计数、
 * 置顶 > 常用次数 > 体检健康度 的主来源与排序优先级、常用源优先调度分道。
 */
class DiscoverSearchModelTest {

    private fun src(id: String, name: String = "源$id", health: Int = 0, total: Int = 0) =
        ComicSource(id = id, name = name).apply {
            healthScore = health
            healthTotal = total
        }

    @Test
    fun normalizeMergesWidthCasePunctuationAndSpaces() {
        val a = DiscoverSearchModel.normalizeTitle("进击的巨人")
        assertEquals(a, DiscoverSearchModel.normalizeTitle("进击的巨人！"))
        assertEquals(a, DiscoverSearchModel.normalizeTitle("进击 的 巨人"))
        assertEquals(a, DiscoverSearchModel.normalizeTitle(" 进击的巨人 "))
        assertEquals("abc123", DiscoverSearchModel.normalizeTitle("ＡＢＣ１２３"))
    }

    @Test
    fun normalizeStripsVersionTagsOnly() {
        val base = DiscoverSearchModel.normalizeTitle("进击的巨人")
        assertEquals(base, DiscoverSearchModel.normalizeTitle("进击的巨人（全本）"))
        assertEquals(base, DiscoverSearchModel.normalizeTitle("进击的巨人 [完结]"))
        assertEquals(base, DiscoverSearchModel.normalizeTitle("进击的巨人（全本）【高清】"))
        // 番外 / 外传不是版本标注：不能被并进正传
        assertNotEquals(base, DiscoverSearchModel.normalizeTitle("进击的巨人（番外）"))
    }

    @Test
    fun aggregateMergesSameWorkAcrossSources() {
        val a = src("a", "源A")
        val b = src("b", "源B")
        val out = DiscoverSearchModel.aggregate(
            listOf(
                a to Book(name = "进击的巨人（全本）", bookUrl = "http://a/1", author = "谏山创"),
                b to Book(name = "进击的巨人", bookUrl = "http://b/1", lastChapter = "第139话"),
            )
        )
        assertEquals(1, out.size)
        val g = out[0]
        assertEquals(2, g.sourceCount)
        assertEquals(2, g.hits.size)
        assertEquals("进击的巨人", g.title)
        assertEquals("谏山创", g.author)
    }

    @Test
    fun pinnedSourceBecomesPrimaryAndRanksFirst() {
        val plain = src("plain", "普通源", health = 3, total = 3)
        val pinned = src("pin", "置顶源")
        val other = src("other", "别的书")
        val out = DiscoverSearchModel.aggregate(
            listOf(
                plain to Book(name = "海贼王", bookUrl = "http://plain/1"),
                pinned to Book(name = "海贼王", bookUrl = "http://pin/1"),
                other to Book(name = "火影忍者", bookUrl = "http://other/1"),
            ),
            usage = mapOf("plain" to 9),
            pinned = setOf("pin"),
        )
        assertEquals(2, out.size)
        assertEquals("海贼王", out[0].title)
        assertEquals("pin", out[0].primary.sourceId)
        assertEquals(2, out[0].sourceCount)
    }

    @Test
    fun usageMakesASourcePrimaryOverHealthierOne() {
        val healthy = src("healthy", "健康源", health = 3, total = 3)
        val common = src("common", "常用源", health = 0, total = 3)
        val out = DiscoverSearchModel.aggregate(
            listOf(
                healthy to Book(name = "鬼灭之刃", bookUrl = "http://h/1"),
                common to Book(name = "鬼灭之刃", bookUrl = "http://c/1"),
            ),
            usage = mapOf("common" to 1),
        )
        assertEquals("common", out[0].primary.sourceId)
    }

    @Test
    fun duplicateHitsFromSameSourceCountOnce() {
        val a = src("a", "源A")
        val b = src("b", "源B")
        val out = DiscoverSearchModel.aggregate(
            listOf(
                a to Book(name = "咒术回战", bookUrl = "http://a/1"),
                a to Book(name = "咒术回战", bookUrl = "http://a/1"),
                b to Book(name = "咒术回战", bookUrl = "http://b/1"),
            )
        )
        assertEquals(1, out.size)
        assertEquals(2, out[0].hits.size)
        assertEquals(2, out[0].sourceCount)
    }

    @Test
    fun blankTitlesNeverMerge() {
        val a = src("a", "源A")
        val b = src("b", "源B")
        val out = DiscoverSearchModel.aggregate(
            listOf(
                a to Book(name = "", bookUrl = "http://a/1"),
                b to Book(name = "", bookUrl = "http://b/1"),
            )
        )
        assertEquals(2, out.size)
        assertTrue(out.all { it.title.isEmpty() })
    }

    @Test
    fun emptyResultsGiveEmptyList() {
        assertTrue(DiscoverSearchModel.aggregate(emptyList()).isEmpty())
    }

    @Test
    fun sourceFacetsCountsAndKeepsFirstAppearanceOrder() {
        val a = src("a", "源A")
        val b = src("b", "源B")
        val results = listOf(
            b to Book(name = "书1", bookUrl = "u1"),
            a to Book(name = "书2", bookUrl = "u2"),
            b to Book(name = "书3", bookUrl = "u3"),
        )
        val facets = DiscoverSearchModel.sourceFacets(results)
        assertEquals(listOf("b", "a"), facets.map { it.first.id })
        assertEquals(listOf(2, 1), facets.map { it.second })
        assertEquals(1, DiscoverSearchModel.filterBySource(results, "a").size)
    }

    @Test
    fun planSearchPutsPinnedAndUsedSourcesInCommonChannel() {
        val warm = (1..5).map { src("n$it", "普通$it") }
        val used = src("used", "用过")
        val pinned = src("pin", "置顶")
        val plan = DiscoverSearchModel.planSearch(
            sources = warm + listOf(used, pinned),
            usage = mapOf("used" to 2, "n1" to 0),
            pinned = setOf("pin"),
        )
        assertEquals(listOf("pin", "used"), plan.common.map { it.id })
        assertEquals(5, plan.normal.size)
        assertTrue(plan.normal.none { it.id == "pin" || it.id == "used" })
    }

    @Test
    fun planSearchCapsCommonChannel() {
        val all = (1..4).map { src("s$it", "源$it") }
        val plan = DiscoverSearchModel.planSearch(
            sources = all,
            usage = mapOf("s1" to 3, "s2" to 2, "s3" to 1),
            pinned = setOf("s4"),
            maxCommon = 2,
        )
        assertEquals(listOf("s4", "s1"), plan.common.map { it.id })
        assertEquals(listOf("s2", "s3"), plan.normal.map { it.id })
    }

    @Test
    fun healthRatioClampedAndZeroWhenUnchecked() {
        assertEquals(0.0, DiscoverSearchModel.healthRatio(src("x")), 0.0)
        assertEquals(1.0, DiscoverSearchModel.healthRatio(src("y", health = 3, total = 3)), 0.0)
        assertEquals(0.5, DiscoverSearchModel.healthRatio(src("z", health = 1, total = 2)), 0.0)
    }
}
