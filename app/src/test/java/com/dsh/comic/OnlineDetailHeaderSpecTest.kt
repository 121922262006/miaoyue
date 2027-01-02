package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [OnlineDetailHeaderSpec] 纯 JVM 单测：详情页头部卡字段开关、元信息顺序、
 * 空值省略、标题兜底与简介显隐/读屏文案契约。
 */
class OnlineDetailHeaderSpecTest {

    private fun model(
        bookName: String = "测试漫画",
        author: String = "作者甲",
        kind: String = "热血",
        lastChapter: String = "第 120 话",
        updateTime: String = "2027-01-01",
        sourceName: String = "示例书源",
        coverUrl: String = " https://img.example/c.jpg ",
        introduce: String = "  一段简介  ",
        showAuthor: Boolean = true,
        showKind: Boolean = true,
        showLast: Boolean = true,
        showUpdate: Boolean = true,
        showSource: Boolean = true,
    ) = OnlineDetailHeaderSpec.build(
        bookName, author, kind, lastChapter, updateTime, sourceName, coverUrl, introduce,
        showAuthor, showKind, showLast, showUpdate, showSource,
    )

    @Test
    fun allSwitchesOn_keepsStableFiveFieldOrderAndSummary() {
        val m = model()
        assertEquals(listOf("作者", "类型", "最新", "更新", "来源"), m.meta.map { it.label })
        assertEquals(
            listOf("作者甲", "热血", "第 120 话", "2027-01-01", "示例书源"),
            m.meta.map { it.value },
        )
        assertEquals("作者甲 · 热血 · 第 120 话 · 2027-01-01 · 示例书源", m.infoSummary)
        assertEquals("测试漫画", m.title)
        assertEquals("https://img.example/c.jpg", m.coverUrl)
        assertEquals("作者：作者甲", m.meta[0].displayText)
    }

    @Test
    fun partialSwitchCombinations_onlyIncludeEnabledFieldsInOrder() {
        val m1 = model(showAuthor = true, showKind = false, showLast = true, showUpdate = false, showSource = false)
        assertEquals(listOf("作者", "最新"), m1.meta.map { it.label })
        assertEquals("作者甲 · 第 120 话", m1.infoSummary)

        val m2 = model(showAuthor = false, showKind = true, showLast = false, showUpdate = true, showSource = true)
        assertEquals(listOf("类型", "更新", "来源"), m2.meta.map { it.label })
        assertEquals("热血 · 2027-01-01 · 示例书源", m2.infoSummary)

        val m3 = model(showAuthor = false, showKind = false, showLast = false, showUpdate = true, showSource = false)
        assertEquals(listOf("更新"), m3.meta.map { it.label })
    }

    @Test
    fun allSwitchesOff_emptyMetaAndSummaryFallsBackToTitle() {
        val m = model(showAuthor = false, showKind = false, showLast = false, showUpdate = false, showSource = false)
        assertTrue(m.meta.isEmpty())
        assertEquals("测试漫画", m.infoSummary)
        assertEquals("测试漫画", m.title)
        // 简介不受五个字段开关控制
        assertTrue(m.showIntroduce)
    }

    @Test
    fun blankFieldsAreOmittedEvenWhenSwitchOn() {
        val m = model(author = "   ", kind = "", lastChapter = "\n\t", updateTime = " 昨天 ", sourceName = " ")
        assertEquals(listOf("更新"), m.meta.map { it.label })
        assertEquals("昨天", m.meta[0].value)
        assertEquals("昨天", m.infoSummary)
    }

    @Test
    fun blankBookNameFallsBackToSourceThenUnnamed() {
        val m1 = model(bookName = "  ", showAuthor = false, showKind = false, showLast = false, showUpdate = false, showSource = false)
        assertEquals("示例书源", m1.title)
        assertEquals("示例书源", m1.infoSummary)
        val m2 = model(bookName = "", sourceName = " ", showAuthor = false, showKind = false, showLast = false, showUpdate = false, showSource = false)
        assertEquals("未命名", m2.title)
        assertEquals("未命名", m2.infoSummary)
        assertEquals("未命名", OnlineDetailHeaderSpec.fallbackTitle("", ""))
    }

    @Test
    fun blankIntroduceIsHiddenAndCleanedOut() {
        for (raw in listOf("", "   ", " \n\t  ")) {
            val m = model(introduce = raw)
            assertFalse(m.showIntroduce)
            assertEquals("", m.introduce)
        }
        val m = model(introduce = "  第一行\n第二行  ")
        assertTrue(m.showIntroduce)
        assertEquals("第一行\n第二行", m.introduce)
        assertTrue(OnlineDetailHeaderSpec.hasIntroduce("简介"))
    }

    @Test
    fun sourceItemIsSingleLineAndOthersCanWrapTwoLines() {
        val m = model()
        val source = m.meta.last()
        assertTrue(source.singleLine)
        assertEquals("来源：示例书源", source.displayText)
        assertFalse(m.meta.dropLast(1).any { it.singleLine })
        assertEquals(3, OnlineDetailHeaderSpec.INTRO_COLLAPSED_LINES)
        assertEquals(88, OnlineDetailHeaderSpec.COVER_WIDTH_DP)
        assertEquals(118, OnlineDetailHeaderSpec.COVER_HEIGHT_DP)
        assertEquals(10, OnlineDetailHeaderSpec.COVER_RADIUS_DP)
    }

    @Test
    fun introContentDescriptionTracksExpandedState() {
        val collapsed = OnlineDetailHeaderSpec.introContentDescription("正文", expanded = false)
        val expanded = OnlineDetailHeaderSpec.introContentDescription("正文", expanded = true)
        assertTrue(collapsed.contains("点按展开"))
        assertTrue(collapsed.endsWith("正文"))
        assertTrue(expanded.contains("点按收起"))
        assertTrue(expanded.endsWith("正文"))
        assertTrue(collapsed != expanded)
    }
}
