package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 书架排序回归（纯 JVM，不需要 Context）。
 *
 * 排序写反的症状是「顺序不对」——不崩、不报错、也不会被当成 bug 报上来，
 * 所以这几条断言故意钉得很死：升/降、按时间还是按体积、没打开过的排哪。
 */
class ShelfSortTest {

    private data class Book(val title: String, val size: Long, val key: String, val stage: Int = 0, val pin: Boolean = false)

    private val books = listOf(
        Book("第10卷", 300, "k10"),
        Book("第2卷", 100, "k2"),
        Book("第1卷", 200, "k1"),
    )

    private fun sorted(mode: Int, openedAt: (String) -> Long = { 0L }): List<String> =
        books.sortedWith(
            ShelfSort.comparator(
                mode = mode,
                title = { it.title },
                size = { it.size },
                key = { it.key },
                openedAt = openedAt,
            )
        ).map { it.title }

    @Test
    fun `默认按书名自然升序（第2卷在第10卷前）`() {
        assertEquals(
            listOf("第1卷", "第2卷", "第10卷"),
            sorted(Prefs.SORT_NAME_ASC),
        )
    }

    @Test
    fun `书名倒序是升序的严格翻转`() {
        assertEquals(
            listOf("第10卷", "第2卷", "第1卷"),
            sorted(Prefs.SORT_NAME_DESC),
        )
    }

    @Test
    fun `按体积降序（大的在前）`() {
        assertEquals(
            listOf("第10卷", "第1卷", "第2卷"),
            sorted(Prefs.SORT_SIZE),
        )
    }

    @Test
    fun `按最近打开降序，没打开过的排最后`() {
        // k1 最近打开过、k10 更早、k2 从未打开
        val at = mapOf("k1" to 900L, "k10" to 100L)
        assertEquals(
            listOf("第1卷", "第10卷", "第2卷"),
            sorted(Prefs.SORT_RECENT) { at[it] ?: 0L },
        )
    }

    @Test
    fun `未知排序值回退到书名升序`() {
        assertEquals(listOf("第1卷", "第2卷", "第10卷"), sorted(999))
    }

    @Test
    fun `按加入时间降序（新的在前），无记录的排最后`() {
        val added = listOf(Book("新书A", 1, "a"), Book("旧书B", 1, "b"), Book("无记录C", 1, "c"))
        val seen = mapOf("a" to 300L, "b" to 100L)
        val out = added.sortedWith(
            ShelfSort.comparator(
                mode = Prefs.SORT_ADDED,
                title = { it.title }, size = { it.size }, key = { it.key },
                openedAt = { 0L }, addedAt = { seen[it] ?: 0L },
            )
        ).map { it.title }
        assertEquals(listOf("新书A", "旧书B", "无记录C"), out)
    }

    @Test
    fun `未读优先按 未读-进行中-已读 分组，组内按最近阅读`() {
        val list = listOf(
            Book("已读X", 1, "x", stage = 2),
            Book("进行中Y", 1, "y", stage = 1),
            Book("未读Z", 1, "z", stage = 0),
            Book("进行中W", 1, "w", stage = 1),
        )
        val opened = mapOf("y" to 100L, "w" to 200L)   // W 更近，组内 W 在前
        val out = list.sortedWith(
            ShelfSort.comparator(
                mode = Prefs.SORT_UNREAD,
                title = { it.title }, size = { it.size }, key = { it.key },
                openedAt = { opened[it] ?: 0L }, progress = { it.stage },
            )
        ).map { it.title }
        assertEquals(listOf("未读Z", "进行中W", "进行中Y", "已读X"), out)
    }

    @Test
    fun `置顶在任何排序模式下都压到最前`() {
        val list = listOf(
            Book("普通A", 1, "a"),
            Book("钉住的B", 1, "b", pin = true),
            Book("普通C", 1, "c"),
        )
        // 名称升序下 B 本该在中间；置顶后必须第一
        val out = list.sortedWith(
            ShelfSort.comparator(
                mode = Prefs.SORT_NAME_ASC,
                title = { it.title }, size = { it.size }, key = { it.key },
                openedAt = { 0L }, pinned = { it.pin },
            )
        ).map { it.title }
        assertEquals(listOf("钉住的B", "普通A", "普通C"), out)
    }

    @Test
    fun `最近打开只查一次每个 key（排序期缓存的前提）`() {
        val hits = HashMap<String, Int>()
        books.sortedWith(
            ShelfSort.comparator(
                mode = Prefs.SORT_RECENT,
                title = { it.title },
                size = { it.size },
                key = { it.key },
                // 调用方若按 key 缓存，这里的回调次数就等于书的本数；不缓存则会被比较次数放大
                openedAt = { k ->
                    hits[k] = (hits[k] ?: 0) + 1
                    0L
                },
            )
        )
        // 排序本身不负责缓存，这里只钉住「回调只传 key、不传整个对象」这个契约，
        // 以免以后有人把 key 换成 index，缓存就悄悄失效了。
        assertEquals(setOf("k1", "k2", "k10"), hits.keys)
    }
}
