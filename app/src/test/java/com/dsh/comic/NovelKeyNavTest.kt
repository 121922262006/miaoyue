package com.dsh.comic

import android.view.KeyEvent
import com.dsh.comic.NovelKeyNav.Act
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * R111：小说阅读器按键行为判定（音量键 + 外接键盘 / DPad / 翻页器）。
 */
class NovelKeyNavTest {

    private fun r(
        key: Int,
        repeat: Boolean = false,
        modal: Boolean = false,
        ready: Boolean = true,
        vol: Boolean = true,
        tts: Boolean = false,
    ) = NovelKeyNav.resolve(
        keyCode = key,
        repeat = repeat,
        modalOpen = modal,
        novelReady = ready,
        volKeyEnabled = vol,
        ttsPlaying = tts,
    )

    @Test
    fun volumeKeysFlipPagesWhenEnabledAndReady() {
        assertEquals(Act.NEXT_PAGE, r(KeyEvent.KEYCODE_VOLUME_DOWN))
        assertEquals(Act.PREV_PAGE, r(KeyEvent.KEYCODE_VOLUME_UP))
    }

    @Test
    fun volumeKeysPassThroughWhenPrefDisabled() {
        assertEquals(Act.PASS, r(KeyEvent.KEYCODE_VOLUME_DOWN, vol = false))
        assertEquals(Act.PASS, r(KeyEvent.KEYCODE_VOLUME_UP, vol = false))
    }

    @Test
    fun volumeKeysYieldToSystemWhileTtsPlaying() {
        // 朗读中让位给系统音量，不翻页也不吞键
        assertEquals(Act.PASS, r(KeyEvent.KEYCODE_VOLUME_DOWN, tts = true))
        assertEquals(Act.PASS, r(KeyEvent.KEYCODE_VOLUME_UP, tts = true))
    }

    @Test
    fun volumeKeysPassThroughBeforeNovelReady() {
        assertEquals(Act.PASS, r(KeyEvent.KEYCODE_VOLUME_DOWN, ready = false))
        assertEquals(Act.PASS, r(KeyEvent.KEYCODE_VOLUME_UP, ready = false))
    }

    @Test
    fun volumeKeyRepeatIsConsumedWithoutFlipping() {
        // 长按连发只认第一次按下：重复事件吞掉但不翻页
        assertEquals(Act.CONSUME, r(KeyEvent.KEYCODE_VOLUME_DOWN, repeat = true))
        assertEquals(Act.CONSUME, r(KeyEvent.KEYCODE_VOLUME_UP, repeat = true))
    }

    @Test
    fun navKeysMapToPrevAndNext() {
        assertEquals(Act.PREV_PAGE, r(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals(Act.PREV_PAGE, r(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals(Act.PREV_PAGE, r(KeyEvent.KEYCODE_PAGE_UP))
        assertEquals(Act.NEXT_PAGE, r(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals(Act.NEXT_PAGE, r(KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals(Act.NEXT_PAGE, r(KeyEvent.KEYCODE_PAGE_DOWN))
        assertEquals(Act.NEXT_PAGE, r(KeyEvent.KEYCODE_SPACE))
    }

    @Test
    fun navKeysWorkEvenWhenVolumeKeyPrefDisabledOrTtsPlaying() {
        // 翻页器映射与音量键开关、朗读状态无关（不占用音量通道）
        assertEquals(Act.NEXT_PAGE, r(KeyEvent.KEYCODE_PAGE_DOWN, vol = false, tts = true))
        assertEquals(Act.PREV_PAGE, r(KeyEvent.KEYCODE_PAGE_UP, vol = false, tts = true))
    }

    @Test
    fun navKeyRepeatIsConsumedWithoutFlipping() {
        assertEquals(Act.CONSUME, r(KeyEvent.KEYCODE_PAGE_DOWN, repeat = true))
        assertEquals(Act.CONSUME, r(KeyEvent.KEYCODE_DPAD_LEFT, repeat = true))
    }

    @Test
    fun modalOpenLetsKeysGoToDialog() {
        assertEquals(Act.PASS, r(KeyEvent.KEYCODE_PAGE_DOWN, modal = true))
        assertEquals(Act.PASS, r(KeyEvent.KEYCODE_VOLUME_DOWN, modal = true))
    }

    @Test
    fun navKeysPassThroughBeforeNovelReady() {
        assertEquals(Act.PASS, r(KeyEvent.KEYCODE_PAGE_DOWN, ready = false))
        assertEquals(Act.PASS, r(KeyEvent.KEYCODE_SPACE, ready = false))
    }

    @Test
    fun unrelatedKeysAreLeftAlone() {
        assertEquals(Act.PASS, r(KeyEvent.KEYCODE_BACK))
        assertEquals(Act.PASS, r(KeyEvent.KEYCODE_ENTER))
        assertEquals(Act.PASS, r(KeyEvent.KEYCODE_A))
        assertEquals(Act.PASS, r(KeyEvent.KEYCODE_DPAD_CENTER))
    }
}
