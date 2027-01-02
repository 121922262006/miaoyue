package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** R116：书架多选全选切换 / 反选 / 有效选中集纯规则契约（纯 JVM，不碰 Android）。 */
class ShelfSelectionTest {

    @Test
    fun allVisibleSelected_requiresNonEmptyVisibleAndAllPresent() {
        assertFalse(ShelfSelection.allVisibleSelected(setOf("a"), emptyList()))
        assertFalse(ShelfSelection.allVisibleSelected(setOf("a"), listOf("a", "b")))
        assertTrue(ShelfSelection.allVisibleSelected(setOf("a", "b", "c"), listOf("a", "b")))
    }

    @Test
    fun toggleAllVisible_partialSelection_completesVisibleAndKeepsOffscreen() {
        val next = ShelfSelection.toggleAllVisible(setOf("a", "off"), listOf("a", "b", "c"))
        assertEquals(setOf("a", "b", "c", "off"), next)
    }

    @Test
    fun toggleAllVisible_allSelected_removesOnlyVisible() {
        val next = ShelfSelection.toggleAllVisible(setOf("a", "b", "off"), listOf("a", "b"))
        assertEquals(setOf("off"), next)
        assertFalse(ShelfSelection.allVisibleSelected(next, listOf("a", "b")))
    }

    @Test
    fun toggleAllVisible_emptyVisible_isNoOp() {
        val sel = setOf("a", "b")
        assertEquals(sel, ShelfSelection.toggleAllVisible(sel, emptyList()))
    }

    @Test
    fun toggleAllVisible_twiceRoundTripsSelectedSet() {
        val sel = setOf("off", "x")
        val vis = listOf("a", "b", "c")
        assertEquals(sel, ShelfSelection.toggleAllVisible(ShelfSelection.toggleAllVisible(sel, vis), vis))
    }

    @Test
    fun invertVisible_flipsOnlyVisibleAndIsInvolution() {
        val sel = setOf("a", "off1", "off2")
        val vis = listOf("a", "b", "b", "c")
        val inverted = ShelfSelection.invertVisible(sel, vis)
        assertEquals(setOf("b", "c", "off1", "off2"), inverted)
        assertEquals(sel, ShelfSelection.invertVisible(inverted, vis))
        assertEquals(sel, ShelfSelection.invertVisible(sel, emptyList()))
    }

    @Test
    fun activeSelected_isIntersectionWithVisible() {
        assertEquals(
            setOf("b"),
            ShelfSelection.activeSelected(setOf("a", "b", "hidden"), listOf("b", "c"))
        )
        assertEquals(emptySet<String>(), ShelfSelection.activeSelected(setOf("a"), emptyList()))
        assertEquals(emptySet<String>(), ShelfSelection.activeSelected(emptySet(), listOf("a")))
    }

    @Test
    fun labels_matchSelectAllStateAndCount() {
        assertEquals("全选", ShelfSelection.selectAllLabel(false))
        assertEquals("取消全选", ShelfSelection.selectAllLabel(true))
        assertEquals("已选 0", ShelfSelection.countLabel(0))
        assertEquals("已选 12", ShelfSelection.countLabel(12))
        assertEquals("已选 0", ShelfSelection.countLabel(-1))
    }
}
