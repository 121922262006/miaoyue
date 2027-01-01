package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

/** R81 / C-12：阅读信息浮层纯逻辑（取值钳制 / 文案格式化 / 行组装 / 描边色）。 */
class ReaderInfoSettingsTest {

    @Test fun normalizeClampsAllStyleFields() {
        val bad = ReaderInfoConfig(fontSizeSp = 99, strokeDp = -3, colorIndex = 50, marginDp = 999, corner = -1).normalized()
        assertEquals(ReaderInfoSettings.FONT_MAX_SP, bad.fontSizeSp)
        assertEquals(ReaderInfoSettings.STROKE_MIN_DP, bad.strokeDp)
        assertEquals(ReaderInfoSettings.COLOR_VALUES.size - 1, bad.colorIndex)
        assertEquals(ReaderInfoSettings.MARGIN_MAX_DP, bad.marginDp)
        assertEquals(0, bad.corner)
        assertEquals(ReaderInfoSettings.FONT_MIN_SP, ReaderInfoConfig(fontSizeSp = 1).normalized().fontSizeSp)
        assertEquals(3, ReaderInfoConfig(corner = 9).normalized().corner)
    }

    @Test fun activeRequiresEnabledAndAtLeastOneItem() {
        assertFalse(ReaderInfoConfig().active())
        assertTrue(ReaderInfoConfig(enabled = true).active())
        assertFalse(ReaderInfoConfig(enabled = true, clock = false, battery = false, chapter = false, page = false).active())
        assertTrue(ReaderInfoConfig(enabled = true, page = false).active())
    }

    @Test fun clockTextPadsAndClamps() {
        assertEquals("09:05", ReaderInfoSettings.clockText(9, 5))
        assertEquals("23:59", ReaderInfoSettings.clockText(99, 99))
        assertEquals("00:00", ReaderInfoSettings.clockText(-1, -1))
    }

    @Test fun clockTextFromMillisHonorsTimeZone() {
        // 2027-01-01T00:00:00Z
        val ms = 1798761600000L
        assertEquals("08:00", ReaderInfoSettings.clockText(ms, TimeZone.getTimeZone("Asia/Shanghai")))
        assertEquals("00:00", ReaderInfoSettings.clockText(ms, TimeZone.getTimeZone("UTC")))
    }

    @Test fun batteryTextHandlesUnknownAndClamps() {
        assertEquals("", ReaderInfoSettings.batteryText(-1))
        assertEquals("0%", ReaderInfoSettings.batteryText(-99 + 99))
        assertEquals("100%", ReaderInfoSettings.batteryText(150))
        assertEquals("86%", ReaderInfoSettings.batteryText(86))
    }

    @Test fun chapterTextCollapsesWhitespaceAndEllipsizes() {
        assertEquals("", ReaderInfoSettings.chapterText(null))
        assertEquals("", ReaderInfoSettings.chapterText("   "))
        assertEquals("第一话 标题", ReaderInfoSettings.chapterText("  第一话\n\t标题  "))
        assertEquals("一二三…", ReaderInfoSettings.chapterText("一二三四五六", maxChars = 4))
        assertEquals("…", ReaderInfoSettings.chapterText("abc", maxChars = 1))
        assertEquals("", ReaderInfoSettings.chapterText("abc", maxChars = 0))
    }

    @Test fun chapterLinePrefixesOnlyForMultiChapter() {
        assertEquals("第 2 话 · 出发", ReaderInfoSettings.chapterLine(1, 10, "出发"))
        assertEquals("第 2 话", ReaderInfoSettings.chapterLine(1, 10, " "))
        assertEquals("单章标题", ReaderInfoSettings.chapterLine(0, 1, "单章标题"))
        assertEquals("第 1 话", ReaderInfoSettings.chapterLine(0, 2, null))
    }

    @Test fun linesFollowOrderAndSkipDisabledOrBlank() {
        val cfg = ReaderInfoConfig(enabled = true)
        assertEquals(
            listOf("08:00", "86%", "第 2 话 · 出发", "3–4 / 51"),
            ReaderInfoSettings.lines(cfg, "08:00", "86%", "第 2 话 · 出发", "3–4 / 51"),
        )
        val someOff = ReaderInfoConfig(enabled = true, clock = false, chapter = false)
        assertEquals(
            listOf("86%", "3 / 10"),
            ReaderInfoSettings.lines(someOff, "08:00", "86%", "第 1 话 · 出发", "3 / 10"),
        )
        assertEquals(
            listOf("08:00", "3 / 10"),
            ReaderInfoSettings.lines(cfg, "08:00", "", " ", " 3 / 10 "),
        )
        assertTrue(ReaderInfoSettings.lines(ReaderInfoConfig(enabled = false), "08:00", "86%", "c", "p").isEmpty())
        assertTrue(
            ReaderInfoSettings.lines(
                ReaderInfoConfig(enabled = true, clock = false, battery = false, chapter = false, page = false),
                "08:00", "86%", "c", "p",
            ).isEmpty()
        )
    }

    @Test fun outlineColorContrastsWithTextLuminance() {
        assertEquals(0xCC000000.toInt(), ReaderInfoSettings.outlineColor(0xFFFFFFFF.toInt()))
        assertEquals(0xCCFFFFFF.toInt(), ReaderInfoSettings.outlineColor(0xFF000000.toInt()))
        assertEquals(0xCC000000.toInt(), ReaderInfoSettings.outlineColor(0xFFFFD54F.toInt()))
        assertNotEquals(
            ReaderInfoSettings.outlineColor(0xFFFFFFFF.toInt()),
            ReaderInfoSettings.outlineColor(0xFF000000.toInt()),
        )
    }

    @Test fun choiceIndexesAndLabelsMatchChoices() {
        for (i in ReaderInfoSettings.FONT_CHOICES.indices) {
            assertEquals(i, ReaderInfoSettings.fontChoiceIndex(ReaderInfoSettings.FONT_CHOICES[i]))
        }
        assertEquals(ReaderInfoSettings.FONT_CHOICES.size - 1, ReaderInfoSettings.fontChoiceIndex(100))
        assertEquals(0, ReaderInfoSettings.fontChoiceIndex(1))
        for (i in ReaderInfoSettings.STROKE_CHOICES.indices) {
            assertEquals(i, ReaderInfoSettings.strokeChoiceIndex(ReaderInfoSettings.STROKE_CHOICES[i]))
        }
        for (i in ReaderInfoSettings.MARGIN_CHOICES.indices) {
            assertEquals(i, ReaderInfoSettings.marginChoiceIndex(ReaderInfoSettings.MARGIN_CHOICES[i]))
        }
        assertEquals("无", ReaderInfoSettings.strokeLabel(0))
        assertEquals("2dp", ReaderInfoSettings.strokeLabel(2))
        assertEquals("14sp", ReaderInfoSettings.fontLabel(14))
        assertEquals("12dp", ReaderInfoSettings.marginLabel(12))
        assertEquals("右上", ReaderInfoSettings.cornerLabel(1))
        assertEquals("琥珀", ReaderInfoSettings.colorLabel(2))
    }
}
