package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [BookOverrideKeys] 纯 JVM 单测（不启 Robolectric）：
 * 钉住 seamless / fitnocrop 补播种、符号默认值注入、重置短名与播种短名同源不漂移、
 * pagelayout 哨兵与布尔默认值、整型/布尔 SP 类型划分与不可变返回。
 */
class BookOverrideKeysTest {

    private val symbolic = BookOverrideKeys.SymbolicDefaults(
        fitOrdinal = 2,
        superResLevel = 3,
        gpuMinGainTenths = 15,
        sharpenPct = 120,
        tapZone = 1,
    )

    @Test
    fun seamlessAndFitNoCropAreSeededWithGlobalDefaultsOn() {
        val entries = BookOverrideKeys.seedEntries(symbolic).associateBy { it.name }
        val seamless = entries["seamless"] ?: error("seamless 必须进播种表")
        val fitNoCrop = entries["fitnocrop"] ?: error("fitnocrop 必须进播种表")
        assertEquals("seamless_scroll", seamless.globalKey)
        assertTrue(seamless.isBool)
        assertEquals(1, seamless.defaultValue)
        assertEquals("fit_width_no_crop", fitNoCrop.globalKey)
        assertTrue(fitNoCrop.isBool)
        assertEquals(1, fitNoCrop.defaultValue)
    }

    @Test
    fun resetShortNamesCoverEverySeededNamePlusLegacyBright() {
        val seedNames = BookOverrideKeys.seedEntries(symbolic).map { it.name }
        val resetNames = BookOverrideKeys.resetBookShortNames()
        assertEquals("重置书级短名集合必须等于播种短名 + bright，不再各自漂移",
            (seedNames + "bright").toSet(), resetNames.toSet())
        assertEquals(24, resetNames.size)
        assertEquals(resetNames.size, resetNames.toSet().size)
        assertTrue("seamless" in resetNames)
        assertTrue("fitnocrop" in resetNames)
    }

    @Test
    fun symbolicDefaultsAreInjectedAndKeysMatchGlobalPrefsKeys() {
        val byName = BookOverrideKeys.seedEntries(symbolic).associateBy { it.name }
        assertEquals(23, byName.size)
        assertEquals(symbolic.fitOrdinal, byName.getValue("fit").defaultValue)
        assertEquals(symbolic.superResLevel, byName.getValue("superres").defaultValue)
        assertEquals(symbolic.gpuMinGainTenths, byName.getValue("gpumingain").defaultValue)
        assertEquals(symbolic.sharpenPct, byName.getValue("sharpenpct").defaultValue)
        assertEquals(symbolic.tapZone, byName.getValue("tapzone").defaultValue)
        assertEquals("fit_mode", byName.getValue("fit").globalKey)
        assertEquals("reader_super_res", byName.getValue("superres").globalKey)
        assertEquals("reader_gpu_min_gain", byName.getValue("gpumingain").globalKey)
        assertEquals("reader_sharpen_pct", byName.getValue("sharpenpct").globalKey)
        assertEquals("reader_tap_zone", byName.getValue("tapzone").globalKey)
    }

    @Test
    fun globalKeysAreUniqueAndSpecialNonSeededKeysExcluded() {
        val entries = BookOverrideKeys.seedEntries(symbolic)
        val globals = entries.map { it.globalKey }
        assertEquals(globals.size, globals.toSet().size)
        assertEquals("bright 跟随系统是删键语义，不进播种表", false, "bright" in entries.map { it.name })
        assertFalse("reader_brightness_override" in globals)
        assertFalse("override_enabled" in entries.map { it.name })
        assertFalse("baseline" in entries.map { it.name })
        assertFalse("dark_mode" in globals)
    }

    @Test
    fun legacyDefaultsAndPageLayoutSentinelPreserved() {
        val byName = BookOverrideKeys.seedEntries(symbolic).associateBy { it.name }
        // -1 哨兵：让未显式设置过 pageLayout 的书继续按 dual 布尔迁移，而非直接落 SINGLE
        assertEquals(-1, byName.getValue("pagelayout").defaultValue)
        assertFalse(byName.getValue("pagelayout").isBool)
        assertEquals(1, byName.getValue("res").defaultValue)
        for (name in listOf("wide", "autozoomwide", "zoomstartedge", "dualcover")) {
            val e = byName.getValue(name)
            assertTrue("$name 默认开", e.isBool && e.defaultValue == 1)
        }
        for (name in listOf("rtl", "cont", "dual", "crop", "gray", "dualswap")) {
            val e = byName.getValue(name)
            assertTrue("$name 默认关", e.isBool && e.defaultValue == 0)
        }
    }

    @Test
    fun boolVsIntStorageTypeSplitIsExact() {
        val intNames = BookOverrideKeys.seedEntries(symbolic).filter { !it.isBool }.map { it.name }.toSet()
        assertEquals(
            setOf("fit", "pagelayout", "dirmode", "slice", "superres", "gpumingain",
                "sharpenpct", "tapzone", "dim", "eink", "res"),
            intNames,
        )
    }

    @Test
    fun seedEntriesReturnFreshImmutableStyleLists() {
        val first = BookOverrideKeys.seedEntries(symbolic)
        val second = BookOverrideKeys.seedEntries(symbolic)
        assertEquals(first, second)
        assertTrue(first !== second)
        assertTrue(first.first() !== second.first())
    }
}
