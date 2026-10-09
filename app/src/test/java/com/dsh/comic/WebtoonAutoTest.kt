package com.dsh.comic

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 条漫自动切换的决策（"该不该动用户的阅读模式"）。
 *
 * 这类"自动帮用户改设置"的功能，最重要的不是"能识别出来"，而是**不打扰**：
 * 用户关掉了、用户已经为这本书调过、或已经自动切过一次 —— 都不该再动。
 */
class WebtoonAutoTest {

    @Test
    fun switchesOnlyWhenEverythingLinesUp() {
        assertTrue(WebtoonAuto.shouldSwitch(true, false, false, true))
    }

    @Test
    fun neverSwitchesWhenAutoIsOff() {
        assertFalse(WebtoonAuto.shouldSwitch(false, false, false, true))
    }

    @Test
    fun neverSwitchesWhenBookHasItsOwnOverride() {
        // 用户为这本书专门调过设置（条漫+页漫混着看的典型场景）→ 不许覆盖他
        assertFalse(WebtoonAuto.shouldSwitch(true, true, false, true))
    }

    @Test
    fun neverSwitchesTwice() {
        // 已经自动切过一次（或用户手动改回来了）→ 不再自作主张
        assertFalse(WebtoonAuto.shouldSwitch(true, false, true, true))
    }

    @Test
    fun normalMangaIsNeverSwitched() {
        assertFalse(WebtoonAuto.shouldSwitch(true, false, false, false))
    }
}
