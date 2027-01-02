package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Test

/** R113：小说左右翻页模式定时自动翻页判定纯逻辑单测（无 Robolectric）。 */
class NovelAutoTurnTest {

    @Test
    fun levelOffOrInvalidIsIdle() {
        assertEquals(
            NovelAutoTurn.Act.IDLE,
            NovelAutoTurn.decide(level = 0, pageMode = true, modalOpen = false, placeholder = false, page = 1, totalPages = 5),
        )
        assertEquals(
            NovelAutoTurn.Act.IDLE,
            NovelAutoTurn.decide(level = -1, pageMode = true, modalOpen = false, placeholder = false, page = 1, totalPages = 5),
        )
        assertEquals(
            NovelAutoTurn.Act.IDLE,
            NovelAutoTurn.decide(level = 9, pageMode = true, modalOpen = false, placeholder = false, page = 1, totalPages = 5),
        )
    }

    @Test
    fun scrollModeIsIdleEvenWithValidLevel() {
        assertEquals(
            NovelAutoTurn.Act.IDLE,
            NovelAutoTurn.decide(level = 2, pageMode = false, modalOpen = false, placeholder = false, page = 0, totalPages = 8),
        )
    }

    @Test
    fun modalOpenWaitsInsteadOfTurning() {
        assertEquals(
            NovelAutoTurn.Act.WAIT,
            NovelAutoTurn.decide(level = 1, pageMode = true, modalOpen = true, placeholder = false, page = 2, totalPages = 8),
        )
        // 失败 / 末页条件同时存在时，弹窗优先按「稍后再判」处理，不误报停止
        assertEquals(
            NovelAutoTurn.Act.WAIT,
            NovelAutoTurn.decide(level = 3, pageMode = true, modalOpen = true, placeholder = false, page = 7, totalPages = 8),
        )
    }

    @Test
    fun placeholderPageWaits() {
        assertEquals(
            NovelAutoTurn.Act.WAIT,
            NovelAutoTurn.decide(level = 2, pageMode = true, modalOpen = false, placeholder = true, page = 0, totalPages = 1),
        )
        assertEquals(
            NovelAutoTurn.Act.WAIT,
            NovelAutoTurn.decide(level = 4, pageMode = true, modalOpen = false, placeholder = true, page = 3, totalPages = 9),
        )
    }

    @Test
    fun invalidPageOrTotalWaits() {
        assertEquals(
            NovelAutoTurn.Act.WAIT,
            NovelAutoTurn.decide(level = 2, pageMode = true, modalOpen = false, placeholder = false, page = 0, totalPages = 0),
        )
        assertEquals(
            NovelAutoTurn.Act.WAIT,
            NovelAutoTurn.decide(level = 2, pageMode = true, modalOpen = false, placeholder = false, page = -1, totalPages = 6),
        )
    }

    @Test
    fun middlePageTurns() {
        assertEquals(
            NovelAutoTurn.Act.TURN,
            NovelAutoTurn.decide(level = 1, pageMode = true, modalOpen = false, placeholder = false, page = 0, totalPages = 2),
        )
        assertEquals(
            NovelAutoTurn.Act.TURN,
            NovelAutoTurn.decide(level = 4, pageMode = true, modalOpen = false, placeholder = false, page = 5, totalPages = 8),
        )
    }

    @Test
    fun lastPageStopsAndDoesNotAdvanceChapter() {
        assertEquals(
            NovelAutoTurn.Act.STOP,
            NovelAutoTurn.decide(level = 2, pageMode = true, modalOpen = false, placeholder = false, page = 7, totalPages = 8),
        )
        // 单页章：第 0 页即末页
        assertEquals(
            NovelAutoTurn.Act.STOP,
            NovelAutoTurn.decide(level = 3, pageMode = true, modalOpen = false, placeholder = false, page = 0, totalPages = 1),
        )
        // 页号越界（理论上不会出现）也按末页停止，不继续翻
        assertEquals(
            NovelAutoTurn.Act.STOP,
            NovelAutoTurn.decide(level = 3, pageMode = true, modalOpen = false, placeholder = false, page = 99, totalPages = 8),
        )
    }

    @Test
    fun delayReusesAutoPageTurnTable() {
        assertEquals(0L, NovelAutoTurn.delayMs(0))
        assertEquals(3000L, NovelAutoTurn.delayMs(1))
        assertEquals(5000L, NovelAutoTurn.delayMs(2))
        assertEquals(8000L, NovelAutoTurn.delayMs(3))
        assertEquals(12000L, NovelAutoTurn.delayMs(4))
        assertEquals(0L, NovelAutoTurn.delayMs(-2))
        assertEquals(0L, NovelAutoTurn.delayMs(5))
    }
}
