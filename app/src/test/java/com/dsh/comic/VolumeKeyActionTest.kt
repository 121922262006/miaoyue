package com.dsh.comic

import com.dsh.comic.VolumeKeyAction.Act
import org.junit.Assert.assertEquals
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
}
