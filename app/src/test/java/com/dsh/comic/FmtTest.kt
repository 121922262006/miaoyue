package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * [Fmt] 的边界测试。
 *
 * 抽这个类的动机就是**边界值可以钉死** —— 原来它嵌在 `Pages` 里（有 Activity 依赖）、
 * 无法单测，只能靠肉眼审"差一/进位"对不对。
 */
class FmtTest {

    // ================= bytes =================

    @Test
    fun bytesBelowOneKbShowsB() {
        assertEquals("0 B", Fmt.bytes(0))
        assertEquals("1 B", Fmt.bytes(1))
        assertEquals("1023 B", Fmt.bytes(1023))
    }

    @Test
    fun bytesAtOneKbSwitchesToKb() {
        assertEquals("1 KB", Fmt.bytes(1024))          // ★ 边界：恰好 1024
        assertEquals("1 KB", Fmt.bytes(2047))          // 整数截断，不写 1.9 KB
        assertEquals("2 KB", Fmt.bytes(2048))
    }

    @Test
    fun bytesAtOneMbSwitchesToMbWithOneDecimal() {
        assertEquals("1.0 MB", Fmt.bytes(1024L * 1024))          // ★ 边界
        assertEquals("1.5 MB", Fmt.bytes(1024L * 1024 * 3 / 2))
        assertEquals("2.0 MB", Fmt.bytes(2L * 1024 * 1024))
    }

    @Test
    fun bytesHandlesLargeValuesWithoutOverflow() {
        // 10 GB，确认用 Long 不溢出
        val tenGb = 10L * 1024 * 1024 * 1024
        assertEquals("10240.0 MB", Fmt.bytes(tenGb))
    }

    // ================= duration =================

    @Test
    fun durationAtOrBelowZeroGivesZero() {
        assertEquals("0 分钟", Fmt.duration(0))
        // ★ 负数也必须给 "0 分钟"，不能出现 "-5 秒" 这种文案
        assertEquals("0 分钟", Fmt.duration(-1))
        assertEquals("0 分钟", Fmt.duration(-9999))
    }

    @Test
    fun durationSecondsRange() {
        assertEquals("1 秒", Fmt.duration(1))
        assertEquals("59 秒", Fmt.duration(59))
    }

    @Test
    fun durationAtOneMinuteSwitchesToMinutes() {
        assertEquals("1 分钟", Fmt.duration(60))       // ★ 边界
        assertEquals("1 分钟", Fmt.duration(119))      // 向下取整
        assertEquals("2 分钟", Fmt.duration(120))
        assertEquals("59 分钟", Fmt.duration(3599))
    }

    @Test
    fun durationAtOneHourShowsHourAndMinute() {
        assertEquals("1 小时 0 分", Fmt.duration(3600))  // ★ 边界
        assertEquals("1 小时 0 分", Fmt.duration(3659))
        assertEquals("1 小时 1 分", Fmt.duration(3660))
        assertEquals("2 小时 30 分", Fmt.duration(9000))
    }

    // ================= dayKey =================

    @Test
    fun dayKeyTodayMatchesSystemDateFormat() {
        val expect = SimpleDateFormat("yyyyMMdd", Locale.US).format(java.util.Date())
        assertEquals(expect, Fmt.dayKey(0))
    }

    @Test
    fun dayKeyHasEightDigits() {
        val k = Fmt.dayKey(0)
        assertEquals("应为 8 位数字: $k", 8, k.length)
        assertTrue("应全为数字: $k", k.all { it.isDigit() })
    }

    @Test
    fun dayKeyOffsetMinusOneIsYesterday() {
        val cal = Calendar.getInstance()
        cal.add(Calendar.DAY_OF_YEAR, -1)
        val expect = SimpleDateFormat("yyyyMMdd", Locale.US).format(cal.time)
        assertEquals(expect, Fmt.dayKey(-1))
        assertNotEquals(Fmt.dayKey(0), Fmt.dayKey(-1))
    }

    @Test
    fun dayKeyAdvancesWithPositiveOffset() {
        assertNotEquals(Fmt.dayKey(0), Fmt.dayKey(1))
    }

    // ================= queueBrief =================

    @Test
    fun queueBriefAllZeroIsIdle() {
        assertEquals("空闲", Fmt.queueBrief(0, 0, 0))
    }

    @Test
    fun queueBriefSingleState() {
        assertEquals("进行 3", Fmt.queueBrief(3, 0, 0))
        assertEquals("排队 5", Fmt.queueBrief(0, 5, 0))
        assertEquals("失败 2", Fmt.queueBrief(0, 0, 2))
    }

    @Test
    fun queueBriefCombinesWithSeparator() {
        assertEquals("进行 1 · 排队 2", Fmt.queueBrief(1, 2, 0))
        assertEquals("进行 1 · 排队 2 · 失败 3", Fmt.queueBrief(1, 2, 3))
        assertEquals("排队 2 · 失败 3", Fmt.queueBrief(0, 2, 3))
    }

    @Test
    fun queueBriefNeverHasLeadingOrTrailingSeparator() {
        // 拼接逻辑若写成"先 append 分隔符"就会出这种 bug —— 钉住它
        for ((r, q, f) in listOf(
            Triple(1, 0, 0), Triple(0, 1, 0), Triple(0, 0, 1),
            Triple(1, 1, 0), Triple(0, 1, 1), Triple(1, 0, 1), Triple(1, 1, 1)
        )) {
            val s = Fmt.queueBrief(r, q, f)
            assertTrue("不该以分隔符开头: [$s]", !s.startsWith(" · "))
            assertTrue("不该以分隔符结尾: [$s]", !s.endsWith(" · "))
            assertTrue("不该有连续分隔符: [$s]", !s.contains(" ·  · "))
        }
    }

    @Test
    fun queueBriefSkipsZeroCounts() {
        // 为 0 的状态不该出现在文案里
        val s = Fmt.queueBrief(2, 0, 0)
        assertTrue("不该出现『排队』: $s", !s.contains("排队"))
        assertTrue("不该出现『失败』: $s", !s.contains("失败"))
    }

    /** R28：MB 小数分隔符固定为点，不随系统区域变成逗号。 */
    @Test
    fun bytesMbUsesDotRegardlessOfDefaultLocale() {
        val old = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.GERMANY)
            assertEquals("1.5 MB", Fmt.bytes(1536L * 1024))
        } finally {
            java.util.Locale.setDefault(old)
        }
    }
}
