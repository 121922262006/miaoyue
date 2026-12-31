package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** R64：章节多选 / 整本下载纯逻辑单测。 */
class ChapterSelectTest {

    private fun item(key: String, done: Boolean = false) =
        ChapterSelect.Item(key = key, title = "章 $key", subtitle = if (done) "已下载" else "", downloaded = done)

    private fun sample() = listOf(
        item("c1", done = true),
        item("c2", done = true),
        item("c3"),
        item("c4"),
        item("c5"),
    )

    @Test
    fun stateToggleUpdatesCountAndIndices() {
        val s = ChapterSelect.State(sample())
        assertEquals("已选 0/5 章", s.summary())
        s.toggle(0)
        s.toggle(3)
        assertEquals(2, s.selectedCount)
        assertEquals(listOf(0, 3), s.selectedIndices())
        assertTrue(s.isSelected(0))
        assertTrue(s.isSelected(3))
        assertFalse(s.isSelected(1))
        s.toggle(0)
        assertEquals(listOf(3), s.selectedIndices())
        // 越界忽略
        s.toggle(99)
        s.toggle(-1)
        assertEquals(1, s.selectedCount)
    }

    @Test
    fun selectAllCoversEveryChapterIncludingBeyondWindow() {
        val s = ChapterSelect.State(sample())
        s.selectAll()
        assertEquals(5, s.selectedCount)
        assertEquals("已选 5/5 章", s.summary())
        assertEquals(listOf(0, 1, 2, 3, 4), s.selectedIndices())
    }

    @Test
    fun clearEmptiesSelection() {
        val s = ChapterSelect.State(sample())
        s.selectAll()
        s.clear()
        assertEquals(0, s.selectedCount)
        assertTrue(s.selectedIndices().isEmpty())
    }

    @Test
    fun invertFlipsSelection() {
        val s = ChapterSelect.State(sample())
        s.toggle(0)
        s.invert()
        assertEquals(listOf(1, 2, 3, 4), s.selectedIndices())
        s.invert()
        assertEquals(listOf(0), s.selectedIndices())
    }

    @Test
    fun selectOnlyUnseenPicksNotDownloaded() {
        val s = ChapterSelect.State(sample())
        s.selectAll()
        s.selectOnlyUnseen()
        assertEquals(listOf(2, 3, 4), s.selectedIndices())
        // 全部已下载时一个不选
        val allDone = ChapterSelect.State(listOf(item("a", true), item("b", true)))
        allDone.selectOnlyUnseen()
        assertEquals(0, allDone.selectedCount)
    }

    @Test
    fun selectFirstPicksNewestN() {
        val s = ChapterSelect.State(sample())
        s.selectFirst(2)
        assertEquals(listOf(0, 1), s.selectedIndices())
        s.selectFirst(0)
        assertEquals(0, s.selectedCount)
        s.selectFirst(999)
        assertEquals(5, s.selectedCount)
    }

    @Test
    fun selectRangeClampsAndUsesHalfOpenInterval() {
        val s = ChapterSelect.State(sample())
        s.selectRange(1, 4)
        assertEquals(listOf(1, 2, 3), s.selectedIndices())
        s.selectRange(-5, 2)
        assertEquals(listOf(0, 1), s.selectedIndices())
        s.selectRange(3, 99)
        assertEquals(listOf(3, 4), s.selectedIndices())
        s.selectRange(4, 1)
        assertEquals(0, s.selectedCount)
    }

    @Test
    fun windowShowsLimitAndReportsHidden() {
        val items = (1..10).map { item("c$it") }
        val w = ChapterSelect.window(items, 4)
        assertEquals(4, w.shown.size)
        assertEquals(6, w.hidden)
        assertEquals(10, w.total)
        assertEquals(listOf("c1", "c2", "c3", "c4"), w.shown.map { it.key })
        // 列表不足上限不折叠
        val small = ChapterSelect.window(items.take(3), 4)
        assertEquals(3, small.shown.size)
        assertEquals(0, small.hidden)
    }

    @Test
    fun dedupeKeepsFirstOccurrenceOrder() {
        val list = listOf(item("a"), item("b"), item("a"), item("c"), item("b"))
        assertEquals(listOf("a", "b", "c"), ChapterSelect.dedupe(list).map { it.key })
        // 空 key 不参与去重
        assertEquals(2, ChapterSelect.dedupe(listOf(item(""), item(""))).size)
    }

    @Test
    fun enqueuePlanRespectsOrderDedupeAndAlreadyQueued() {
        val items = sample()
        val plan = ChapterSelect.enqueuePlan(items, setOf(4, 2, 1, 2, 99), alreadyQueued = setOf("c2"))
        assertEquals(listOf("c3", "c5"), plan.map { it.key })
    }

    @Test
    fun enqueuePlanIgnoresNegativeAndOutOfRangeIndices() {
        val plan = ChapterSelect.enqueuePlan(sample(), setOf(-1, 0, 88))
        assertEquals(listOf("c1"), plan.map { it.key })
    }

    @Test
    fun enqueuePlanWithDuplicateKeysCollapsesToOne() {
        val items = listOf(item("same"), item("same"), item("x"))
        val plan = ChapterSelect.enqueuePlan(items, setOf(0, 1, 2))
        assertEquals(listOf("same", "x"), plan.map { it.key })
    }
}
