package com.dsh.comic

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 设置页（[Pages]）与阅读器设置（[ReaderSettings]）里「档位数组」的一致性。
 *
 * 为什么要钉：历史真出过 bug —— `Pages.RES_LABELS` 只写了 3 项，
 * 而 `Prefs.resolution` 的合法域是 0..3（3=原图）。后果：
 * - 用户在阅读器选了「原图」，回设置页却显示成「默认」；
 * - 再点一下用 `coerceIn(0,2)+1 取模` 直接跳到 0，**跳过 1/2**。
 * 这类「档位数组少写一项」不会崩溃，只会静默显示错值，肉眼极难发现。
 *
 * 同时钉住两处 UI 的同源数组不漂移：它们本质是同一个域的两份文案。
 */
class SettingsDomainConsistencyTest {

    @Test
    fun fitLabelsMatchPrefsDomain() {
        assertEquals("fitMode 合法域 0..3", 4, Pages.FIT_LABELS.size)
        assertArrayEquals("设置页与阅读器设置的适配文案必须一致", Pages.FIT_LABELS, ReaderSettings.FIT)
    }

    @Test
    fun sliceLabelsMatchPrefsDomain() {
        assertEquals("sliceCount 合法域 0..3", 4, Pages.SLICE_LABELS.size)
        assertArrayEquals(Pages.SLICE_LABELS, ReaderSettings.SLICE)
    }

    @Test
    fun resolutionLabelsMatchPrefsDomain() {
        assertEquals("resolution 合法域 0..3", 4, Pages.RES_LABELS.size)
        assertEquals("默认档位（1）必须显示为「默认」", "默认", Pages.RES_LABELS[1])
        assertArrayEquals(Pages.RES_LABELS, ReaderSettings.RES)
    }

    @Test
    fun directionalLabelsMatchPrefsDomain() {
        assertEquals("dirMode 合法域 0..2", 3, Pages.DIR_LABELS.size)
    }

    @Test
    fun darkLabelsCoverThreeStates() {
        // darkMode: -1 跟随系统 / 0 关 / 1 开 → 下标 +1 后 0..2
        assertEquals(3, Pages.DARK_LABELS.size)
        assertArrayEquals(Pages.DARK_LABELS, ReaderSettings.DARK_MODE_LABELS)
    }

    @Test
    fun cleanLabelsMatchPrefsDomain() {
        assertEquals("autoClean 合法域 0..3", 4, Pages.CLEAN_LABELS.size)
    }
}
