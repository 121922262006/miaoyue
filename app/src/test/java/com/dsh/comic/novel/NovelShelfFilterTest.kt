package com.dsh.comic.novel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [NovelShelfFilter] 纯 JVM 单测（R96 / v0.14.59）。 */
class NovelShelfFilterTest {

    private fun novel(id: String, title: String, author: String = "", addedAt: Long = 0L) = Novel(
        id = id,
        title = title,
        author = author,
        format = NovelFormat.TXT,
        localFile = "/tmp/$id.txt",
        sizeBytes = 100L,
        chapterCount = 10,
        totalChars = 1000,
        addedAt = addedAt,
    )

    @Test
    fun filterDefaultsToAllAndCoercesInvalidValues() {
        assertEquals(NovelShelfFilter.FILTER_ALL, NovelShelfFilter.coerceFilter(0))
        assertEquals(NovelShelfFilter.FILTER_ALL, NovelShelfFilter.coerceFilter(-5))
        assertEquals(NovelShelfFilter.FILTER_FINISHED, NovelShelfFilter.coerceFilter(99))
        for (p in listOf(0, 50, 100)) {
            assertTrue(NovelShelfFilter.matchesStatus(NovelShelfFilter.FILTER_ALL, p))
        }
        assertFalse(NovelShelfFilter.matchesStatus(99, 0))
    }

    @Test
    fun statusFilterMatchesCardBadgeSemantics() {
        val unread = NovelShelfFilter.FILTER_UNREAD
        val reading = NovelShelfFilter.FILTER_READING
        val done = NovelShelfFilter.FILTER_FINISHED
        assertTrue(NovelShelfFilter.matchesStatus(unread, 0))
        assertTrue(NovelShelfFilter.matchesStatus(unread, -10))
        assertFalse(NovelShelfFilter.matchesStatus(unread, 1))
        assertFalse(NovelShelfFilter.matchesStatus(unread, 100))

        assertFalse(NovelShelfFilter.matchesStatus(reading, 0))
        assertTrue(NovelShelfFilter.matchesStatus(reading, 1))
        assertTrue(NovelShelfFilter.matchesStatus(reading, 99))
        assertFalse(NovelShelfFilter.matchesStatus(reading, 100))

        assertFalse(NovelShelfFilter.matchesStatus(done, 99))
        assertTrue(NovelShelfFilter.matchesStatus(done, 100))
        assertTrue(NovelShelfFilter.matchesStatus(done, 150))
    }

    @Test
    fun queryMatchesTitleOrAuthorIgnoringCaseAndWhitespace() {
        assertTrue(NovelShelfFilter.matchesQuery("斗罗大陆", "唐家三少", "  "))
        assertTrue(NovelShelfFilter.matchesQuery("斗罗大陆", "唐家三少", " 斗罗 "))
        assertTrue(NovelShelfFilter.matchesQuery("斗罗大陆", "唐家三少", "三少"))
        assertTrue(NovelShelfFilter.matchesQuery("My Hero Academia", "Horikoshi", "MY HERO"))
        assertTrue(NovelShelfFilter.matchesQuery("My Hero Academia", "Horikoshi", "horikoshi"))
        assertFalse(NovelShelfFilter.matchesQuery("斗罗大陆", "唐家三少", "海贼王"))
    }

    @Test
    fun naturalCompareOrdersNumbersByValueNotLexicographically() {
        assertTrue(NovelShelfFilter.compareNatural("第2卷", "第10卷") < 0)
        assertTrue(NovelShelfFilter.compareNatural("第10卷", "第2卷") > 0)
        assertTrue(NovelShelfFilter.compareNatural("Vol.2 Chapter 3", "Vol.10 Chapter 1") < 0)
        assertTrue(NovelShelfFilter.compareNatural("abc2def", "abc10def") < 0)
        assertTrue(NovelShelfFilter.compareNatural("Book", "book2") < 0)
        // 数值相等但前导零不同：仍返回非零且方向自洽，不返回随机相等
        val cmp = NovelShelfFilter.compareNatural("第02卷", "第2卷")
        assertTrue(cmp != 0)
        assertTrue(cmp * NovelShelfFilter.compareNatural("第2卷", "第02卷") < 0)
        assertEquals(0, NovelShelfFilter.compareNatural("第2卷", "第2卷"))
    }

    @Test
    fun titleSortUsesNaturalOrderWithDeterministicTieBreak() {
        val items = listOf(
            novel("a", "第10卷", addedAt = 300),
            novel("b", "第2卷", addedAt = 100),
            novel("c", "第2卷", addedAt = 200),
            novel("d", "第1卷", addedAt = 50),
        )
        val sorted = NovelShelfFilter.filterAndSort(items, { 0 }, { 0L }, "", 0, NovelShelfFilter.SORT_TITLE)
        assertEquals(listOf("d", "c", "b", "a"), sorted.map { it.id })
    }

    @Test
    fun recentAndProgressSortBreakTiesDeterministically() {
        val items = listOf(
            novel("a", "书10", addedAt = 1),
            novel("b", "书2", addedAt = 2),
            novel("c", "书1", addedAt = 3),
        )
        val byRecent = NovelShelfFilter.filterAndSort(
            items, { 10 }, { id -> if (id == "c") 0L else 100L }, "", 0, NovelShelfFilter.SORT_RECENT
        )
        // openedAt 并列 100 时按自然书名：书2 在 书10 前；未打开的 c（0）垫底
        assertEquals(listOf("b", "a", "c"), byRecent.map { it.id })

        val byProgress = NovelShelfFilter.filterAndSort(
            items,
            progressOf = { id -> if (id == "a") 50 else 20 },
            openedAtOf = { id -> if (id == "b") 200L else 100L },
            query = "",
            filter = 0,
            sortMode = NovelShelfFilter.SORT_PROGRESS,
        )
        assertEquals(listOf("a", "b", "c"), byProgress.map { it.id })
    }

    @Test
    fun filterAndSortCombinesStatusAndKeyword() {
        val items = listOf(
            novel("u1", "星战前夜", "作者甲", addedAt = 10),
            novel("r1", "星战风云", "作者乙", addedAt = 20),
            novel("r2", "别的故事", "作者甲", addedAt = 30),
            novel("d1", "星战完结篇", "作者甲", addedAt = 40),
        )
        val prog = mapOf("u1" to 0, "r1" to 45, "r2" to 60, "d1" to 100)
        val opened = mapOf("u1" to 0L, "r1" to 100L, "r2" to 200L, "d1" to 300L)
        val readingStar = NovelShelfFilter.filterAndSort(
            items, { prog[it] ?: 0 }, { opened[it] ?: 0L }, "星战", NovelShelfFilter.FILTER_READING, NovelShelfFilter.SORT_ADDED
        )
        assertEquals(listOf("r1"), readingStar.map { it.id })
        val unreadAll = NovelShelfFilter.filterAndSort(
            items, { prog[it] ?: 0 }, { opened[it] ?: 0L }, "", NovelShelfFilter.FILTER_UNREAD, NovelShelfFilter.SORT_ADDED
        )
        assertEquals(listOf("u1"), unreadAll.map { it.id })
    }
}
