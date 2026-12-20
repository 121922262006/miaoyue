package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [SourceSubs] 订阅表版本号 coercion 与载荷键转义纯函数契约测试（纯 JVM，不碰 Context / SP）。
 *
 * 覆盖：`parseVersion` 对整型/浮点 Number、数字串、非法串、空串、null 与非数字类型的兜底；
 * `escape` 对反斜杠、双引号的转义口径。`all`/`save` 的 SP 与 JSON IO 路径不在本类覆盖。
 */
class SourceSubsTest {

    // ============ parseVersion 版本号 coercion ============

    @Test
    fun parseVersion_intNumber_returnsLong() {
        assertEquals(123L, SourceSubs.parseVersion(123))
    }

    @Test
    fun parseVersion_longNumber_returnsLong() {
        assertEquals(456L, SourceSubs.parseVersion(456L))
    }

    @Test
    fun parseVersion_doubleTruncatesToLong() {
        assertEquals(1L, SourceSubs.parseVersion(1.9))
    }

    @Test
    fun parseVersion_numericStringParses() {
        assertEquals(789L, SourceSubs.parseVersion("789"))
        assertEquals(0L, SourceSubs.parseVersion("0"))
    }

    @Test
    fun parseVersion_nonNumericStringFallsBackZero() {
        assertEquals(0L, SourceSubs.parseVersion("abc"))
        assertEquals(0L, SourceSubs.parseVersion("12.5"))
    }

    @Test
    fun parseVersion_emptyStringFallsBackZero() {
        assertEquals(0L, SourceSubs.parseVersion(""))
    }

    @Test
    fun parseVersion_nullFallsBackZero() {
        assertEquals(0L, SourceSubs.parseVersion(null))
    }

    @Test
    fun parseVersion_otherTypesFallBackZero() {
        assertEquals(0L, SourceSubs.parseVersion(true))
        assertEquals(0L, SourceSubs.parseVersion(listOf(1, 2)))
        assertEquals(0L, SourceSubs.parseVersion(mapOf("a" to 1)))
    }

    // ============ escape 载荷键转义 ============

    @Test
    fun escape_plainTextUnchanged() {
        assertEquals("abc", SourceSubs.escape("abc"))
    }

    @Test
    fun escape_backslashDoubled() {
        assertEquals("a\\\\b", SourceSubs.escape("a\\b"))
    }

    @Test
    fun escape_quotePrefixedWithBackslash() {
        assertEquals("a\\\"b", SourceSubs.escape("a\"b"))
    }

    @Test
    fun escape_backslashBeforeQuoteOrderPreserved() {
        // 输入为反斜杠紧跟双引号：先把反斜杠翻倍，再给双引号加反斜杠前缀。
        assertEquals("a\\\\\\\"b", SourceSubs.escape("a\\\"b"))
    }
}
