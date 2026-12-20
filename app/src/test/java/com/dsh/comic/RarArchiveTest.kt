package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * RAR/CBR 条目筛选与自然序排序纯函数钉子（不碰 junrar / 文件 IO）。
 *
 * 口径对齐 [selectPages]：隐藏点文件、非图片扩展名剔除，剩余按自然序排好。
 */
class RarArchiveTest {

    @Test
    fun filtersHiddenAndNonImageEntries() {
        val names = listOf("1.jpg", ".secret.png", "note.txt", "2.webp", "3.pdf", "cover.GIF")
        assertEquals(listOf("1.jpg", "2.webp", "cover.GIF"), selectPages(names) { it })
    }

    @Test
    fun naturalOrderPadsNumericPages() {
        assertEquals(
            listOf("1.jpg", "2.jpg", "10.jpg"),
            selectPages(listOf("10.jpg", "2.jpg", "1.jpg")) { it }
        )
    }

    @Test
    fun naturalOrderChapterNames() {
        assertEquals(
            listOf("ch1.png", "ch2.png", "ch10.png"),
            selectPages(listOf("ch10.png", "ch1.png", "ch2.png")) { it }
        )
    }

    @Test
    fun emptyListStaysEmpty() {
        assertEquals(emptyList<String>(), selectPages(emptyList<String>()) { it })
    }

    @Test
    fun extensionIsCaseInsensitive() {
        assertEquals(
            listOf("a.JPG", "b.jpeG"),
            selectPages(listOf("a.JPG", "b.jpeG", "c.svg")) { it }
        )
    }

    @Test
    fun duplicateNamesAreAllKeptInOrder() {
        // 同名重复条目不能只留首条：数量与自然序都要保留，避免 read(index) 偏差
        assertEquals(
            listOf("1.jpg", "1.jpg", "2.jpg"),
            selectPages(listOf("1.jpg", "2.jpg", "1.jpg")) { it }
        )
    }
}
