package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [OnlineUpdatePanelSpec] 纯 JVM 单测（R135，零 Android 依赖、零 Robolectric）。 */
class OnlineUpdatePanelSpecTest {

    @Test
    fun intervalChipsPresetOrderLabelsAndSelection() {
        val chips = OnlineUpdatePanelSpec.intervalChips(24)
        assertEquals(4, chips.size)
        assertEquals(listOf(6, 12, 24, 48), chips.map { it.hours })
        assertEquals(listOf("6 小时", "12 小时", "24 小时", "48 小时"), chips.map { it.label })
        assertEquals(listOf(false, false, true, false), chips.map { it.selected })
        assertEquals(2, OnlineUpdatePanelSpec.intervalSelectedIndex(24))
    }

    @Test
    fun intervalNonPresetFallbackIndexAndHonestCurrentText() {
        assertEquals(0, OnlineUpdatePanelSpec.intervalSelectedIndex(18))
        assertEquals(0, OnlineUpdatePanelSpec.intervalSelectedIndex(-4))
        assertEquals(0, OnlineUpdatePanelSpec.intervalSelectedIndex(Int.MIN_VALUE))
        assertEquals(0, OnlineUpdatePanelSpec.intervalSelectedIndex(0))
        // 非标小时数：不伪造「6 小时」高亮，右侧当前值如实显示实际值
        assertTrue(OnlineUpdatePanelSpec.intervalChips(18).none { it.selected })
        assertEquals("每 18 小时", OnlineUpdatePanelSpec.intervalCurrentText(18))
        assertEquals("每 24 小时", OnlineUpdatePanelSpec.intervalCurrentText(24))
        assertEquals("每 1 小时", OnlineUpdatePanelSpec.intervalCurrentText(0))
    }

    @Test
    fun intervalSelectionMovesInPlaceAcrossPresets() {
        val first = OnlineUpdatePanelSpec.intervalChips(6)
        val second = OnlineUpdatePanelSpec.intervalChips(48)
        assertEquals(1, first.count { it.selected })
        assertEquals(0, first.indexOfFirst { it.selected })
        assertEquals(1, second.count { it.selected })
        assertEquals(3, second.indexOfFirst { it.selected })
        assertEquals("6 小时", OnlineUpdatePanelSpec.intervalLabel(6))
    }

    @Test
    fun regularToggleSubtitleAndSettingsInteraction() {
        val on = OnlineUpdatePanelSpec.regularToggle(true)
        val off = OnlineUpdatePanelSpec.regularToggle(false)
        assertEquals("在线书更新检查", on.title)
        assertEquals("在线书更新检查", off.title)
        assertTrue(on.checked && !off.checked)
        assertTrue(on.subtitle.isNotBlank() && off.subtitle.isNotBlank())
        assertTrue(on.subtitle != off.subtitle)
        assertEquals(1f, OnlineUpdatePanelSpec.settingsAlpha(true), 1e-6f)
        assertEquals(0.5f, OnlineUpdatePanelSpec.settingsAlpha(false), 1e-6f)
        assertTrue(OnlineUpdatePanelSpec.settingsInteractive(true))
        assertFalse(OnlineUpdatePanelSpec.settingsInteractive(false))
    }

    @Test
    fun smartToggleSubtitleOnOffDistinct() {
        val on = OnlineUpdatePanelSpec.smartToggle(true)
        val off = OnlineUpdatePanelSpec.smartToggle(false)
        assertEquals("智能调度", on.title)
        assertEquals("智能调度", off.title)
        assertTrue(on.checked && !off.checked)
        assertEquals("已学会更新节奏，未到期不请求源站，更省流稳定", on.subtitle)
        assertEquals("每轮按时检查，不跳过间隔", off.subtitle)
        assertTrue(on.subtitle.isNotBlank() && off.subtitle.isNotBlank())
        assertTrue(on.subtitle != off.subtitle)
    }

    @Test
    fun rosterEmptyPreviewHasHintAndZeroRemaining() {
        val p = OnlineUpdatePanelSpec.previewRoster(emptyList(), 0)
        assertTrue(p.isEmpty)
        assertTrue(p.rows.isEmpty())
        assertEquals(0, p.totalCount)
        assertEquals(0, p.remainingCount)
        assertNull(p.remainingText)
        assertEquals(OnlineUpdatePanelSpec.EMPTY_ROSTER_HINT, p.emptyHint)
        assertTrue(p.emptyHint!!.isNotBlank())
        assertEquals("共 0 部", p.headerCountText)
    }

    @Test
    fun rosterSingleItemAndBlankLabelOrTitleCleaning() {
        val p = OnlineUpdatePanelSpec.previewRoster(listOf("  某漫画  " to "  约 3 天后 "), 1)
        assertFalse(p.isEmpty)
        assertEquals(1, p.rows.size)
        assertEquals("某漫画", p.rows[0].title)
        assertEquals("约 3 天后", p.rows[0].tag)
        assertEquals(0, p.remainingCount)
        assertNull(p.remainingText)
        assertNull(p.emptyHint)
        assertEquals("共 1 部", p.headerCountText)

        val blank = OnlineUpdatePanelSpec.previewRoster(listOf("" to "   ", "   " to null), 2)
        assertEquals(2, blank.rows.size)
        assertEquals("未命名", blank.rows[0].title)
        assertNull(blank.rows[0].tag)
        assertEquals("未命名", blank.rows[1].title)
        assertNull(blank.rows[1].tag)
    }

    @Test
    fun rosterFourItemsWithinDefaultMaxNotTruncated() {
        val pairs = (1..4).map { "书$it" to "标签$it" }
        val p = OnlineUpdatePanelSpec.previewRoster(pairs, 4)
        assertFalse(p.isEmpty)
        assertEquals(4, p.rows.size)
        assertEquals(listOf("书1", "书2", "书3", "书4"), p.rows.map { it.title })
        assertEquals(0, p.remainingCount)
        assertNull(p.remainingText)
        assertEquals("共 4 部", p.headerCountText)
    }

    @Test
    fun rosterOverMaxTruncatesAndReportsRemainingCount() {
        val pairs = (1..10).map { "书$it" to null }
        val p = OnlineUpdatePanelSpec.previewRoster(pairs, 10)
        assertEquals(OnlineUpdatePanelSpec.MAX_ROSTER_SHOW, p.rows.size)
        assertEquals(6, p.rows.size)
        assertEquals("书6", p.rows.last().title)
        assertEquals(4, p.remainingCount)
        assertEquals("…等 4 部", p.remainingText)
        assertEquals("共 10 部", p.headerCountText)
        assertFalse(p.isEmpty)
        assertNull(p.emptyHint)

        val custom = OnlineUpdatePanelSpec.previewRoster(pairs, 10, maxShow = 4)
        assertEquals(4, custom.rows.size)
        assertEquals(6, custom.remainingCount)
        assertEquals("…等 6 部", custom.remainingText)
    }

    @Test
    fun rosterNegativeMaxAndMismatchedCountStaySafe() {
        val negMax = OnlineUpdatePanelSpec.previewRoster(listOf("A" to "B"), 1, maxShow = -3)
        assertTrue(negMax.isEmpty)
        assertTrue(negMax.rows.isEmpty())
        assertEquals(0, negMax.remainingCount)
        assertNotNull(negMax.emptyHint)

        val negTotal = OnlineUpdatePanelSpec.previewRoster(emptyList(), -5)
        assertEquals(0, negTotal.totalCount)
        assertEquals("共 0 部", negTotal.headerCountText)

        val fewerDeclared = OnlineUpdatePanelSpec.previewRoster(listOf("A" to null, "B" to null), 1, maxShow = 5)
        assertEquals(1, fewerDeclared.rows.size)
        assertEquals(0, fewerDeclared.remainingCount)
        assertNull(fewerDeclared.remainingText)
    }

    @Test
    fun footerLastSummaryAndFollowNoteCopy() {
        assertNull(OnlineUpdatePanelSpec.lastSummaryLine(""))
        assertNull(OnlineUpdatePanelSpec.lastSummaryLine("   "))
        assertEquals("上次：已查 5 部", OnlineUpdatePanelSpec.lastSummaryLine("已查 5 部"))
        assertNull(OnlineUpdatePanelSpec.followNoteLine(false))
        val follow = OnlineUpdatePanelSpec.followNoteLine(true)
        assertNotNull(follow)
        assertTrue(follow!!.contains("互不干扰") && follow.contains("追更"))
    }

    @Test
    fun toastContractAndVisualTokens() {
        assertEquals("已开启在线书更新检查", OnlineUpdatePanelSpec.regularToast(true))
        assertEquals("已关闭在线书更新检查", OnlineUpdatePanelSpec.regularToast(false))
        assertEquals("已开启智能调度：没到预测更新时间就不查", OnlineUpdatePanelSpec.smartToast(true))
        assertEquals("已关闭智能调度：每轮按时检查", OnlineUpdatePanelSpec.smartToast(false))
        assertEquals("已改为每 12 小时检查", OnlineUpdatePanelSpec.intervalToast(12))
        assertTrue(OnlineUpdatePanelSpec.MAX_ROSTER_SHOW in 4..6)
        assertTrue(OnlineUpdatePanelSpec.CARD_GAP_DP > 0)
        assertTrue(OnlineUpdatePanelSpec.CARD_PADDING_DP > 0)
        assertTrue(OnlineUpdatePanelSpec.CHIP_RADIUS_DP > 0)
        assertEquals(0.5f, OnlineUpdatePanelSpec.DISABLED_ALPHA, 1e-6f)
    }
}
