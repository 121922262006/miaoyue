package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** R84 / C-10：窗口保留策略与稳定锚点纯逻辑测试。 */
class ReaderWindowPolicyTest {

    private fun window(vararg pages: Int): ChapterWindow {
        val w = ChapterWindow()
        pages.forEachIndexed { i, n -> w.append(ChapterWindow.Seg(i, "book-ch-$i", n)) }
        return w
    }

    @Test fun keepSetKeepsCurrentAndNeighborsOnly() {
        val w = window(3, 4, 5, 2, 6)
        val keep = ReaderWindowPolicy.keepSet(2, w.segments(), lowRam = false)
        assertEquals(setOf(1, 2, 3), keep)
        assertFalse(0 in keep)
        assertFalse(4 in keep)
    }

    @Test fun keepSetAlwaysIncludesCurrentEvenIfOutsideSegments() {
        val w = window(3, 4)
        val keep = ReaderWindowPolicy.keepSet(9, w.segments(), lowRam = true)
        assertTrue(9 in keep)
        assertFalse(0 in keep)
    }

    @Test fun needsReloadOnlyWhenSegExistsAndSessionMissing() {
        val w = window(3, 4, 5)
        assertTrue(ReaderWindowPolicy.needsReload(w, 1, setOf(0, 2)))
        assertFalse(ReaderWindowPolicy.needsReload(w, 1, setOf(0, 1, 2)))
        assertFalse(ReaderWindowPolicy.needsReload(w, 8, emptySet()))
    }

    @Test fun farOpenChaptersFindsBeyondRadius() {
        val w = window(3, 4, 5, 2, 6)
        val far = ReaderWindowPolicy.farOpenChapters(3, w.segments(), setOf(0, 1, 2, 3), lowRam = false)
        assertEquals(listOf(0, 1), far)
    }

    @Test fun anchorRoundTripAndSlotResolveByKey() {
        val w = window(3, 4, 5)
        val a = ReaderWindowPolicy.anchorOf(w, 1, 2, 0.5f)
        assertNotNull(a)
        val parsed = ReaderWindowPolicy.ReaderAnchor.parse(a!!.format())
        assertEquals(a, parsed)
        assertEquals(w.slotOf(1, 2), ReaderWindowPolicy.resolveSlot(w, parsed!!))
    }

    @Test fun anchorResolvesAfterPrependByKeyNotIndex() {
        val w = ChapterWindow()
        w.append(ChapterWindow.Seg(1, "book-ch-1", 3))
        w.append(ChapterWindow.Seg(2, "book-ch-2", 4))
        val a = ReaderWindowPolicy.anchorOf(w, 1, 1, 0.25f)!!
        // 前插一章：旧章索引整体 +1，key 不变 → 仍应落到原章原页
        w.prepend(ChapterWindow.Seg(0, "book-ch-0", 2))
        val slot = ReaderWindowPolicy.resolveSlot(w, a)
        assertEquals(w.slotOf(1, 1), slot)
        assertTrue(slot > 0)
    }

    @Test fun anchorFallsBackToChIndexWhenKeyMissing() {
        val w = window(3, 4)
        val stale = ReaderWindowPolicy.ReaderAnchor("other-key", 1, 0.4f, fallbackChIndex = 1)
        assertEquals(w.slotOf(1, 1), ReaderWindowPolicy.resolveSlot(w, stale))
    }

    @Test fun anchorPageOutOfRangeFallsBackToChapterHead() {
        val w = window(3, 4)
        val a = ReaderWindowPolicy.ReaderAnchor("book-ch-1", 99, 0f, 1)
        assertEquals(w.slotOf(1, 0), ReaderWindowPolicy.resolveSlot(w, a))
    }

    @Test fun anchorParseRejectsDirtyValuesAndClampsFraction() {
        assertNull(ReaderWindowPolicy.ReaderAnchor.parse(null))
        assertNull(ReaderWindowPolicy.ReaderAnchor.parse(""))
        assertNull(ReaderWindowPolicy.ReaderAnchor.parse("bad"))
        assertNull(ReaderWindowPolicy.ReaderAnchor.parse("\u0001" + "0\u00010\u00010"))
        assertNull(ReaderWindowPolicy.ReaderAnchor.parse("k\u0001x\u00010\u00010"))
        assertNull(ReaderWindowPolicy.ReaderAnchor.parse("k\u00010\u0001-1\u00010"))
        assertNull(ReaderWindowPolicy.ReaderAnchor.parse("k\u00010\u00010\u0001NaN"))
        val clamped = ReaderWindowPolicy.ReaderAnchor.parse("k\u00010\u00012\u00019.5")
        assertEquals(1f, clamped!!.fraction, 0f)
    }

    @Test fun anchorOfMissingChapterReturnsNull() {
        assertNull(ReaderWindowPolicy.anchorOf(window(1), 5, 0, 0f))
    }

    @Test fun maxResidentAndRadiusConstants() {
        assertEquals(5, ReaderWindowPolicy.MAX_RESIDENT_CHAPTERS)
        assertEquals(1, ReaderWindowPolicy.radius(false))
        assertEquals(1, ReaderWindowPolicy.radius(true))
    }
}
