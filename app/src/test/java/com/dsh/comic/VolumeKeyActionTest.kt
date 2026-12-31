package com.dsh.comic

import android.view.KeyEvent
import com.dsh.comic.VolumeKeyAction.Act
import com.dsh.comic.VolumeKeyAction.NavAct
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 音量键动作判定：章内翻页 + 到章头/章尾时可选地跳章。
 * 依据用户调研 venera#250（按键不易误触，希望按键也能跨章）。
 */
class VolumeKeyActionTest {

    private fun r(
        up: Boolean,
        first: Boolean = false,
        last: Boolean = false,
        hasPrev: Boolean = false,
        hasNext: Boolean = false,
        jump: Boolean = false,
    ) = VolumeKeyAction.resolve(up, first, last, hasPrev, hasNext, jump)

    @Test
    fun insideChapterAlwaysFlipsPage() {
        assertEquals(Act.PREV_PAGE, r(up = true))
        assertEquals(Act.NEXT_PAGE, r(up = false))
        // 即使开了跳章，章内仍然只是翻页
        assertEquals(Act.PREV_PAGE, r(up = true, hasPrev = true, jump = true))
        assertEquals(Act.NEXT_PAGE, r(up = false, hasNext = true, jump = true))
    }

    @Test
    fun atChapterEdgeJumpsChapterWhenEnabled() {
        assertEquals(Act.NEXT_CHAPTER, r(up = false, last = true, hasNext = true, jump = true))
        assertEquals(Act.PREV_CHAPTER, r(up = true, first = true, hasPrev = true, jump = true))
    }

    @Test
    fun atChapterEdgeDoesNothingWithoutChapter() {
        // 章末但已经是最后一章：不该假装能跳
        assertEquals(Act.IGNORE, r(up = false, last = true, hasNext = false, jump = true))
        assertEquals(Act.IGNORE, r(up = true, first = true, hasPrev = false, jump = true))
    }

    @Test
    fun jumpDisabledAtEdgeIsSilent() {
        // 没开跳章：到边界什么都不做（把上一页/下一页的边界提示留给翻页路径）
        assertEquals(Act.IGNORE, r(up = false, last = true, hasNext = true, jump = false))
        assertEquals(Act.IGNORE, r(up = true, first = true, hasPrev = true, jump = false))
    }

    // ---- R69 / C-09：外接键盘 / DPad 翻页 + 弹窗抑制 ----

    @Test
    fun navKeysMapToPrevAndNextPage() {
        assertEquals(NavAct.PREV_PAGE, VolumeKeyAction.resolveNavKey(KeyEvent.KEYCODE_DPAD_LEFT, false))
        assertEquals(NavAct.PREV_PAGE, VolumeKeyAction.resolveNavKey(KeyEvent.KEYCODE_DPAD_UP, false))
        assertEquals(NavAct.PREV_PAGE, VolumeKeyAction.resolveNavKey(KeyEvent.KEYCODE_PAGE_UP, false))
        assertEquals(NavAct.NEXT_PAGE, VolumeKeyAction.resolveNavKey(KeyEvent.KEYCODE_DPAD_RIGHT, false))
        assertEquals(NavAct.NEXT_PAGE, VolumeKeyAction.resolveNavKey(KeyEvent.KEYCODE_DPAD_DOWN, false))
        assertEquals(NavAct.NEXT_PAGE, VolumeKeyAction.resolveNavKey(KeyEvent.KEYCODE_PAGE_DOWN, false))
        assertEquals(NavAct.NEXT_PAGE, VolumeKeyAction.resolveNavKey(KeyEvent.KEYCODE_SPACE, false))
    }

    @Test
    fun navKeysIgnoredWhileDialogOpenOrRepeating() {
        // 弹窗 / 菜单 / 目录 / 设置打开（窗口失焦）→ 所有翻页键都不响应，让给弹窗
        assertEquals(NavAct.NONE, VolumeKeyAction.resolveNavKey(KeyEvent.KEYCODE_DPAD_RIGHT, true))
        assertEquals(NavAct.NONE, VolumeKeyAction.resolveNavKey(KeyEvent.KEYCODE_PAGE_UP, true))
        assertEquals(NavAct.NONE, VolumeKeyAction.resolveNavKey(KeyEvent.KEYCODE_SPACE, true))
        // 长按连发 → 不连翻
        assertEquals(NavAct.NONE, VolumeKeyAction.resolveNavKey(KeyEvent.KEYCODE_PAGE_DOWN, false, repeat = true))
        assertEquals(NavAct.NONE, VolumeKeyAction.resolveNavKey(KeyEvent.KEYCODE_DPAD_LEFT, false, repeat = true))
    }

    @Test
    fun nonNavKeysAreLeftAlone() {
        assertEquals(NavAct.NONE, VolumeKeyAction.resolveNavKey(KeyEvent.KEYCODE_BACK, false))
        assertEquals(NavAct.NONE, VolumeKeyAction.resolveNavKey(KeyEvent.KEYCODE_VOLUME_UP, false))
        assertEquals(NavAct.NONE, VolumeKeyAction.resolveNavKey(KeyEvent.KEYCODE_ENTER, false))
        assertEquals(NavAct.NONE, VolumeKeyAction.resolveNavKey(KeyEvent.KEYCODE_A, false))
        assertTrue(VolumeKeyAction.isNavKey(KeyEvent.KEYCODE_SPACE))
        assertTrue(VolumeKeyAction.isNavKey(KeyEvent.KEYCODE_PAGE_DOWN))
        assertTrue(VolumeKeyAction.isNavKey(KeyEvent.KEYCODE_DPAD_UP))
        assertFalse(VolumeKeyAction.isNavKey(KeyEvent.KEYCODE_VOLUME_DOWN))
        assertFalse(VolumeKeyAction.isNavKey(KeyEvent.KEYCODE_BACK))
        assertFalse(VolumeKeyAction.isNavKey(KeyEvent.KEYCODE_DPAD_CENTER))
    }
}
