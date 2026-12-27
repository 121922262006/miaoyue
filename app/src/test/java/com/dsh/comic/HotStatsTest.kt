package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

/**
 * 热度统计书名归一化（纯逻辑，不碰文件 IO）。
 *
 * 口径与 [HotStats.normalize] 对应：首尾空白剔除 → 转小写 → 折叠内部空白。
 * 这里钉住既有行为，避免后续改动悄悄改变分组口径。
 */
class HotStatsTest {

    @Test
    fun trimsLowercasesAndCollapsesSpaces() {
        assertEquals("helloworld", HotStats.normalize("  Hello   World  "))
    }

    @Test
    fun blankNameBecomesEmpty() {
        assertEquals("", HotStats.normalize(" \t\n  "))
    }

    @Test
    fun mixedCjkAndLatinNormalized() {
        assertEquals("斗罗大陆manga", HotStats.normalize("  斗罗 大陆 Manga  "))
    }

    @Test
    fun internalTabsAndNewlinesCollapsed() {
        assertEquals("ab", HotStats.normalize("A\t\nB"))
    }

    @Test
    fun fullWidthSpaceEdgesTrimmedButInternalKept() {
        // 现有 \s+ 正则只折 ASCII 空白；首尾全角空格被 trim 剔除，内部全角空格保留。
        // 如实钉住当前行为，后续若要连内部全角空格一起折叠需另改口径。
        assertEquals("a\u3000b", HotStats.normalize("\u3000A\u3000B\u3000"))
    }

    /** R30：归一化必须与系统区域无关（土耳其区域 lowercase 会把 I 变成 ı，拆出第二条热度）。 */
    @Test
    fun normalizeIsLocaleIndependent() {
        val old = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            assertEquals("titlei", HotStats.normalize("TITLE I"))
            assertEquals(HotStats.normalize("TITLE I"), HotStats.normalize("title i"))
        } finally {
            Locale.setDefault(old)
        }
    }
}
