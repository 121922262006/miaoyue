package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R48 / C-03：页级书签携带页内偏移比例（Entry）的纯逻辑测试。
 * 只测编码 / 解码 / 兼容 / 去重 / 钳位，不挂 Context。
 */
class PageBookmarkEntryTest {

    @Test
    fun zeroFractionEncodesAsPlainPage() {
        assertEquals("3,5", PageBookmarks.encodeEntries(listOf(PageBookmarks.Entry(5), PageBookmarks.Entry(3))))
    }

    @Test
    fun fractionEncodedWithTwoDecimals() {
        assertEquals("12@0.35", PageBookmarks.encodeEntries(listOf(PageBookmarks.Entry(12, 0.35f))))
        assertEquals("12@0.40", PageBookmarks.encodeEntries(listOf(PageBookmarks.Entry(12, 0.4f))))
    }

    @Test
    fun entriesSortedByPage() {
        val raw = PageBookmarks.encodeEntries(
            listOf(PageBookmarks.Entry(9, 0.2f), PageBookmarks.Entry(2), PageBookmarks.Entry(5, 0.5f))
        )
        assertEquals("2,5@0.50,9@0.20", raw)
    }

    @Test
    fun roundTripKeepsPageAndFraction() {
        val entries = listOf(PageBookmarks.Entry(0), PageBookmarks.Entry(4, 0.25f), PageBookmarks.Entry(9, 0.98f))
        val decoded = PageBookmarks.decodeEntries(PageBookmarks.encodeEntries(entries))
        assertEquals(entries, decoded)
    }

    @Test
    fun legacyPlainListDecodesWithZeroFraction() {
        val decoded = PageBookmarks.decodeEntries("10,2,0")
        assertEquals(listOf(PageBookmarks.Entry(0), PageBookmarks.Entry(2), PageBookmarks.Entry(10)), decoded)
        assertTrue(decoded.all { it.fraction == 0f })
    }

    @Test
    fun mixedOldAndNewTokensDecode() {
        val decoded = PageBookmarks.decodeEntries("3, 7@0.45 ,bad,-1,,9@x")
        assertEquals(listOf(PageBookmarks.Entry(3), PageBookmarks.Entry(7, 0.45f), PageBookmarks.Entry(9)), decoded)
    }

    @Test
    fun duplicatePageKeepsLargerFraction() {
        val decoded = PageBookmarks.decodeEntries("4@0.20,4@0.60,4@0.10")
        assertEquals(listOf(PageBookmarks.Entry(4, 0.60f)), decoded)
    }

    @Test
    fun fractionClampedToMaxRatio() {
        val decoded = PageBookmarks.decodeEntries("6@1.80")
        assertEquals(PageProgress.MAX_RATIO, decoded.single().fraction, 0.0001f)
        assertEquals("6@0.98", PageBookmarks.encodeEntries(listOf(PageBookmarks.Entry(6, 5f))))
    }

    @Test
    fun negativeFractionClampedToZero() {
        assertEquals("6", PageBookmarks.encodeEntries(listOf(PageBookmarks.Entry(6, -0.5f))))
        assertEquals(0f, PageBookmarks.decodeEntries("6@-0.3").single().fraction, 0.0001f)
    }

    @Test
    fun nanFractionBecomesZero() {
        assertEquals("8", PageBookmarks.encodeEntries(listOf(PageBookmarks.Entry(8, Float.NaN))))
    }

    @Test
    fun tinyFractionUnderOnePercentDropsToPageOnly() {
        assertEquals("8", PageBookmarks.encodeEntries(listOf(PageBookmarks.Entry(8, 0.004f))))
    }

    @Test
    fun legacyDecodeIgnoresAtSuffix() {
        // 旧 decode 对带比例的串也能取到页号，不至于丢书签
        assertEquals(listOf(3, 7), PageBookmarks.decode("7@0.45,3"))
    }

    @Test
    fun emptyAndNullDecodeToEmpty() {
        assertTrue(PageBookmarks.decodeEntries(null).isEmpty())
        assertTrue(PageBookmarks.decodeEntries("").isEmpty())
        assertTrue(PageBookmarks.decodeEntries(",,,").isEmpty())
        assertEquals("", PageBookmarks.encodeEntries(emptyList()))
    }
}