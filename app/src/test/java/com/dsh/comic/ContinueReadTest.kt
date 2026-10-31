package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 「继续阅读」候选的挑选（[ContinueRead.pick]）。
 *
 * ## 为什么要有这一组
 * 这段逻辑原来写在 `LibraryActivity.lastRead()` 里：
 * ```kotlin
 * all.filter { (isUnlocked() || !isPrivate(key)) && openedAt(key) > 0 }
 *    .maxByOrNull { openedAt(key) }
 * ```
 * 它的错法**不崩、不报错、不打日志** —— 横幅只是显示了"不是最近读的那一本"，
 * 用户会觉得"这 App 记性不好"，没人会当成 bug 报上来。
 * 而这轮为了去掉热路径上的 stat/SP 读，把它重写成了单次遍历，语义必须钉住。
 *
 * ## 这一组守什么
 * 1. 取**最大**时间戳（不是第一个、不是最后一个）；
 * 2. `openedAt <= 0` 的不参与（0 = 从没打开过，**不是**"1970 年读过"）；
 * 3. 锁定时私密书不参与（否则等于从横幅侧面报出隐藏书的存在）；
 * 4. 时间戳相同时取**先遇到**的那本 —— 与 `maxByOrNull` 的语义一致，
 *    换实现时不能悄悄变成"后遇到的那本"。
 */
class ContinueReadTest {

    private fun pick(
        books: List<String>,
        hidden: Set<String> = emptySet(),
        opened: Map<String, Long>,
    ): String? = ContinueRead.pick(
        books,
        hidden = { it in hidden },
        openedAt = { opened[it] ?: 0L },
    )

    @Test
    fun picksMostRecentlyOpened() {
        val got = pick(
            listOf("a", "b", "c"),
            opened = mapOf("a" to 100L, "b" to 900L, "c" to 500L),
        )
        assertEquals("b", got)
    }

    @Test
    fun neverOpenedIsIgnored() {
        // c 从没打开过（无记录 = 0），b 才是真正最近读的
        val got = pick(
            listOf("a", "b", "c"),
            opened = mapOf("a" to 100L, "b" to 200L),
        )
        assertEquals("b", got)
    }

    @Test
    fun zeroAndNegativeAreTreatedAsNeverOpened() {
        val got = pick(
            listOf("zero", "neg", "real"),
            opened = mapOf("zero" to 0L, "neg" to -5L, "real" to 1L),
        )
        assertEquals("real", got)
    }

    @Test
    fun nothingOpenedGivesNull() {
        assertNull(pick(listOf("a", "b"), opened = emptyMap()))
    }

    @Test
    fun emptyLibraryGivesNull() {
        assertNull(pick(emptyList(), opened = mapOf("a" to 100L)))
    }

    @Test
    fun hiddenBookIsSkippedEvenIfMostRecent() {
        // 锁定态：私密书是最近读的，但横幅必须显示下一本可见的（不能泄露它的存在）
        val got = pick(
            listOf("public", "secret"),
            hidden = setOf("secret"),
            opened = mapOf("public" to 100L, "secret" to 999L),
        )
        assertEquals("public", got)
    }

    @Test
    fun onlyHiddenBookGivesNull() {
        val got = pick(
            listOf("secret"),
            hidden = setOf("secret"),
            opened = mapOf("secret" to 999L),
        )
        assertNull(got)
    }

    @Test
    fun tieKeepsFirstEncountered() {
        // 与 maxByOrNull 一致：相同最大值时返回**先出现**的那个
        val got = pick(
            listOf("first", "second"),
            opened = mapOf("first" to 500L, "second" to 500L),
        )
        assertEquals("first", got)
    }

    @Test
    fun worksWithObjectsNotJustStrings() {
        // 泛型版本：宿主传的是 List<Comic>，用本地小类确认没有隐式的 String 假设
        data class Book(val key: String)
        val books = listOf(Book("a"), Book("b"))
        val got = ContinueRead.pick(
            books,
            hidden = { it.key == "a" },
            openedAt = { if (it.key == "b") 42L else 100L },
        )
        assertEquals("b", got?.key)
    }
}
