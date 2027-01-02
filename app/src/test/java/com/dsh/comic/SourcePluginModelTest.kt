package com.dsh.comic

import com.dsh.comic.source.ComicSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R67：书源插件纯逻辑（纯 JVM）——标签清洗 / 归类排序 / 默认 Tab / 插件卡片排序 / 翻页判定。
 */
class SourcePluginModelTest {

    private fun src(
        id: String,
        name: String = "源$id",
        enabled: Boolean = true,
        health: Int = 0,
        total: Int = 0,
    ) = ComicSource(id = id, name = name, enabled = enabled).apply {
        healthScore = health
        healthTotal = total
    }

    @Test
    fun cleanLabelStripsEmojiAndDecoration() {
        assertEquals("最新更新", SourcePluginModel.cleanLabel("🔥最新更新"))
        assertEquals("推荐", SourcePluginModel.cleanLabel("✨ 推荐 ✨"))
        assertEquals("日榜", SourcePluginModel.cleanLabel("·日榜·"))
        assertEquals("分类热血", SourcePluginModel.cleanLabel("分类:热血"))
        assertEquals("发现", SourcePluginModel.cleanLabel("🔥✨"))
        assertEquals("发现", SourcePluginModel.cleanLabel("   "))
    }

    @Test
    fun buildTabsSortsByCategoryAndMergesSynonyms() {
        val raw = listOf(
            "热血" to "u1",
            "日榜🔥" to "u2",
            "推荐" to "u3",
            "最近更新" to "u4",
            "最新" to "u5",
            "今日推荐" to "u6",
            "分类" to "u7",
        )
        val tabs = SourcePluginModel.buildTabs(raw)
        val labels = tabs.map { it.label }
        // 最新（最近更新/最新同义合并，保留第一次出现的「最近更新」）→ 推荐（今日推荐合并）→ 日榜 → 其他（原始顺序）
        assertEquals(5, tabs.size)
        assertEquals(SourcePluginModel.CAT_LATEST, tabs[0].category)
        assertEquals(SourcePluginModel.CAT_RECOMMEND, tabs[1].category)
        assertEquals(SourcePluginModel.CAT_RANK, tabs[2].category)
        assertEquals("日榜", tabs[2].label)
        assertEquals("热血", tabs[3].label)
        assertEquals("分类", tabs[4].label)
        assertTrue(labels.contains("推荐"))
    }

    @Test
    fun buildTabsSkipsBlankUrlsAndKeepsOriginalUrl() {
        val tabs = SourcePluginModel.buildTabs(
            listOf("最新" to "", "推荐" to "https://x/rec?page={{page}}", " " to "https://x/empty")
        )
        // 空 URL 被跳过；空白标签落「发现」，URL 保留
        assertEquals(2, tabs.size)
        assertEquals("发现", tabs.last().label)
        assertEquals("https://x/empty", tabs.last().url)
    }

    @Test
    fun defaultTabPrefersLatestThenRecommendThenFirst() {
        val withLatest = SourcePluginModel.buildTabs(listOf("日榜" to "a", "推荐" to "b", "最新" to "c"))
        assertEquals(0, SourcePluginModel.defaultTabIndex(withLatest))
        assertEquals("最新", withLatest[SourcePluginModel.defaultTabIndex(withLatest)].label)

        val noLatest = SourcePluginModel.buildTabs(listOf("日榜" to "a", "推荐" to "b"))
        val idx = SourcePluginModel.defaultTabIndex(noLatest)
        assertEquals(SourcePluginModel.CAT_RECOMMEND, noLatest[idx].category)

        val othersOnly = SourcePluginModel.buildTabs(listOf("热血" to "a", "玄幻" to "b"))
        assertEquals(0, SourcePluginModel.defaultTabIndex(othersOnly))
        assertEquals(-1, SourcePluginModel.defaultTabIndex(emptyList()))
    }

    @Test
    fun templatePagedDetectsPagePlaceholders() {
        fun tab(url: String) = SourcePluginModel.PluginTab("l", "l", url, 1, 0)
        assertTrue(tab("https://x/list?page={{page}}").templatePaged)
        assertTrue(tab("https://x/list?page={{48*(page-1)}}").templatePaged)
        assertTrue(tab("https://x/list?p={{searchPage}}").templatePaged)
        assertFalse(tab("https://x/list/latest").templatePaged)
        assertFalse(tab("https://x/list?q={{key}}").templatePaged)
    }

    @Test
    fun pluginCardsHideDisabledAndHiddenAndSortByAffinity() {
        val all = listOf(
            src("a", "普通A"),
            src("b", "停用B", enabled = false),
            src("c", "隐藏C"),
            src("d", "用过D"),
            src("e", "置顶E"),
            src("f", "健康F", health = 3, total = 3),
        )
        val cards = SourcePluginModel.pluginCards(
            sources = all,
            usage = mapOf("d" to 4, "a" to 1),
            pinned = setOf("e"),
            hidden = setOf("c"),
        )
        assertEquals(listOf("e", "d", "a", "f"), cards.map { it.source.id })
        assertTrue(cards.first().pinned)
        assertEquals(4, cards[1].usage)
    }

    @Test
    fun allSourceRowsKeepsEverythingHiddenAtBottom() {
        val all = listOf(
            src("a", "普通A"),
            src("b", "隐藏B"),
            src("c", "置顶C"),
            src("d", "停用D", enabled = false),
        )
        val rows = SourcePluginModel.allSourceRows(all, mapOf("a" to 1), setOf("c"), setOf("b"))
        assertEquals(4, rows.size)
        assertEquals("c", rows[0].source.id)
        assertEquals("b", rows.last().source.id)
        assertTrue(rows.last().hidden)
    }

    @Test
    fun healthLabelCoversAllStates() {
        fun label(health: Int, total: Int): String {
            val s = src("x", health = health, total = total)
            return SourcePluginModel.healthLabel(
                SourcePluginModel.PluginCard(s, 0, false, false, SourcePluginModel.healthPct(s))
            )
        }
        assertEquals("未体检", label(0, 0))
        assertEquals("健康", label(3, 3))
        assertEquals("部分可用 50%", label(1, 2))
        assertEquals("待修复", label(0, 3))
    }

    @Test
    fun filterManageRowsBlankQueryReturnsAllUnchanged() {
        val rows = SourcePluginModel.allSourceRows(
            listOf(src("a", "Alpha"), src("b", "隐藏B"), src("c", "停用C", enabled = false)),
            mapOf("a" to 2), setOf("b"), setOf("b"),
        )
        assertEquals(rows, SourcePluginModel.filterManageRows(rows, ""))
        assertEquals(rows, SourcePluginModel.filterManageRows(rows, "   \t\n "))
        assertTrue(SourcePluginModel.filterManageRows(emptyList(), "abc").isEmpty())
    }

    @Test
    fun filterManageRowsIgnoresCaseAndMatchesNameOrId() {
        val rows = SourcePluginModel.allSourceRows(
            listOf(src("SRC_ALPHA", "Manga 猫屋"), src("src_beta", "Comic 星球"), src("gamma", "MANGA 基地")),
            emptyMap(), emptySet(), emptySet(),
        )
        assertEquals(
            listOf("SRC_ALPHA", "gamma"),
            SourcePluginModel.filterManageRows(rows, "mAnGa").map { it.source.id }.sorted(),
        )
        assertEquals(
            listOf("SRC_ALPHA", "src_beta"),
            SourcePluginModel.filterManageRows(rows, "src_").map { it.source.id }.sorted(),
        )
        assertEquals(
            listOf("SRC_ALPHA"),
            SourcePluginModel.filterManageRows(rows, "猫屋").map { it.source.id },
        )
    }

    @Test
    fun filterManageRowsCanFindHiddenAndDisabledSources() {
        val all = listOf(
            src("hid1", "隐藏漫画站"),
            src("dis1", "停用漫画站", enabled = false),
            src("ok1", "正常站"),
            src("other", "无关源"),
        )
        val rows = SourcePluginModel.allSourceRows(all, emptyMap(), emptySet(), setOf("hid1"))
        assertEquals(
            listOf("hid1"),
            SourcePluginModel.filterManageRows(rows, "hid1").map { it.source.id },
        )
        assertEquals(
            setOf("hid1", "dis1"),
            SourcePluginModel.filterManageRows(rows, "漫画站").map { it.source.id }.toSet(),
        )
        assertTrue(rows.first { it.source.id == "hid1" }.hidden)
        assertFalse(rows.first { it.source.id == "dis1" }.enabled)
    }

    @Test
    fun filterManageRowsKeepsOriginalSortingAndHandlesNoMatch() {
        val all = listOf(
            src("p", "同名目标", health = 1, total = 1),
            src("u", "普通用户源"),
            src("pin", "同名置顶", enabled = true),
            src("h", "隐藏同名"),
        )
        val rows = SourcePluginModel.allSourceRows(
            all,
            mapOf("u" to 5, "p" to 2),
            pinned = setOf("pin"),
            hidden = setOf("h"),
        )
        val filtered = SourcePluginModel.filterManageRows(rows, "源")
        val expected = rows.filter { it.source.name.contains("源") || it.source.id.contains("源", ignoreCase = true) }
        assertEquals(expected, filtered)
        // 用单字「同名」过滤出分散的行，相对顺序必须与 allSourceRows 完全一致
        val f2 = SourcePluginModel.filterManageRows(rows, "同名")
        assertEquals(listOf("pin", "p", "h"), f2.map { it.source.id })
        assertTrue(SourcePluginModel.filterManageRows(rows, "不存在的书源xyz").isEmpty())
    }

    @Test
    fun manageSummaryTextReflectsShownVsTotalAndPinnedHidden() {
        val all = listOf(src("a", "Alpha"), src("b", "Beta"), src("c", "Gamma"))
        val rows = SourcePluginModel.allSourceRows(all, mapOf("a" to 3), setOf("a"), setOf("c"))
        assertEquals("显示 3 / 共 3 个书源 · 置顶 1 · 隐藏 1", SourcePluginModel.manageSummaryText(rows, rows))
        val shown = SourcePluginModel.filterManageRows(rows, "Beta")
        assertEquals("显示 1 / 共 3 个书源 · 置顶 1 · 隐藏 1", SourcePluginModel.manageSummaryText(rows, shown))
    }

    @Test
    fun quickGridTitleAndTrailingSpacersKeepFourColumnsAligned() {
        assertEquals("书源插件（13）", SourcePluginModel.quickGridTitle(13))
        assertEquals("书源插件（0）", SourcePluginModel.quickGridTitle(0))
        assertEquals(3, SourcePluginModel.quickGridTrailingSpacers(1))
        assertEquals(2, SourcePluginModel.quickGridTrailingSpacers(2))
        assertEquals(1, SourcePluginModel.quickGridTrailingSpacers(3))
        assertEquals(0, SourcePluginModel.quickGridTrailingSpacers(4))
        assertEquals(0, SourcePluginModel.quickGridTrailingSpacers(5))
        assertEquals(0, SourcePluginModel.quickGridTrailingSpacers(-1, 0))
    }

}
