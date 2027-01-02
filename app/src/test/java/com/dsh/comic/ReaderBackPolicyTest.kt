package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Test

/** R119：阅读器返回键分层判定纯 JVM 单测（无 Robolectric）。 */
class ReaderBackPolicyTest {

    private fun resolve(bars: Boolean, turn: Boolean, zoom: Boolean) =
        ReaderBackPolicy.resolve(bars, turn, zoom)

    @Test
    fun barsShownClosesBarsFirstEvenWithAutoTurnOrZoom() {
        assertEquals(ReaderBackPolicy.Act.CLOSE_BARS, resolve(true, false, false))
        assertEquals(ReaderBackPolicy.Act.CLOSE_BARS, resolve(true, true, true))
        assertEquals(ReaderBackPolicy.Act.CLOSE_BARS, resolve(true, false, true))
    }

    @Test
    fun autoTurnStopsBeforeResettingZoomWhenBarsHidden() {
        assertEquals(ReaderBackPolicy.Act.STOP_AUTO_TURN, resolve(false, true, false))
        assertEquals(ReaderBackPolicy.Act.STOP_AUTO_TURN, resolve(false, true, true))
    }

    @Test
    fun zoomResetsOnlyWhenNoBarsAndNoAutoTurn() {
        assertEquals(ReaderBackPolicy.Act.RESET_ZOOM, resolve(false, false, true))
    }

    @Test
    fun exitsWhenAllTransientStatesAreClear() {
        assertEquals(ReaderBackPolicy.Act.EXIT, resolve(false, false, false))
    }

    @Test
    fun fullTruthTableMatchesPriorityOrder() {
        for (bars in listOf(false, true)) {
            for (turn in listOf(false, true)) {
                for (zoom in listOf(false, true)) {
                    val expected = when {
                        bars -> ReaderBackPolicy.Act.CLOSE_BARS
                        turn -> ReaderBackPolicy.Act.STOP_AUTO_TURN
                        zoom -> ReaderBackPolicy.Act.RESET_ZOOM
                        else -> ReaderBackPolicy.Act.EXIT
                    }
                    assertEquals("bars=$bars turn=$turn zoom=$zoom", expected, resolve(bars, turn, zoom))
                }
            }
        }
    }

    @Test
    fun repeatedBackPressesPeelOneLayerAtATimeUntilExit() {
        var bars = true
        var turn = true
        var zoom = true
        val seq = mutableListOf<ReaderBackPolicy.Act>()
        repeat(5) {
            val act = resolve(bars, turn, zoom)
            seq += act
            when (act) {
                ReaderBackPolicy.Act.CLOSE_BARS -> bars = false
                ReaderBackPolicy.Act.STOP_AUTO_TURN -> turn = false
                ReaderBackPolicy.Act.RESET_ZOOM -> zoom = false
                ReaderBackPolicy.Act.EXIT -> Unit
            }
        }
        assertEquals(
            listOf(
                ReaderBackPolicy.Act.CLOSE_BARS,
                ReaderBackPolicy.Act.STOP_AUTO_TURN,
                ReaderBackPolicy.Act.RESET_ZOOM,
                ReaderBackPolicy.Act.EXIT,
                ReaderBackPolicy.Act.EXIT,
            ),
            seq,
        )
    }
}
