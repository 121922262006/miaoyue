package com.dsh.comic

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R51 / C-02：章末读完判定（停稳 + 连续模式末图底部可见）纯函数测试。
 */
class ChapterCompletionPolicyTest {

    @Test
    fun pagedModeCompletesOnLastPageWhenSettled() {
        assertTrue(ChapterCompletionPolicy.completed(4, 5, settled = true, lastBottomVisible = true, continuous = false))
        assertFalse(ChapterCompletionPolicy.completed(3, 5, settled = true, lastBottomVisible = true, continuous = false))
        assertTrue(ChapterCompletionPolicy.completed(0, 1, settled = true, lastBottomVisible = true, continuous = false))
    }

    @Test
    fun pagedModeIgnoresBottomFlag() {
        // 翻页模式一屏就是整页，末页停稳即读完，不依赖连续模式的底边判定
        assertTrue(ChapterCompletionPolicy.completed(4, 5, settled = true, lastBottomVisible = false, continuous = false))
    }

    @Test
    fun continuousModeNeedsLastBottomVisible() {
        assertFalse(ChapterCompletionPolicy.completed(4, 5, settled = true, lastBottomVisible = false, continuous = true))
        assertTrue(ChapterCompletionPolicy.completed(4, 5, settled = true, lastBottomVisible = true, continuous = true))
    }

    @Test
    fun continuousModeOnlyRequiresBottomVisible() {
        // 参考口径：连续模式不要求 page == count-1（短页同屏、首可见页可能还是前一页）
        assertTrue(ChapterCompletionPolicy.completed(2, 5, settled = true, lastBottomVisible = true, continuous = true))
        assertFalse(ChapterCompletionPolicy.completed(2, 5, settled = true, lastBottomVisible = false, continuous = true))
    }

    @Test
    fun draggingOrFlingingNeverCompletes() {
        assertFalse(ChapterCompletionPolicy.completed(4, 5, settled = false, lastBottomVisible = true, continuous = false))
        assertFalse(ChapterCompletionPolicy.completed(4, 5, settled = false, lastBottomVisible = true, continuous = true))
        assertFalse(ChapterCompletionPolicy.completed(0, 1, settled = false, lastBottomVisible = true, continuous = true))
    }

    @Test
    fun invalidInputsNeverComplete() {
        assertFalse(ChapterCompletionPolicy.completed(0, 0, settled = true, lastBottomVisible = true, continuous = true))
        assertFalse(ChapterCompletionPolicy.completed(0, -3, settled = true, lastBottomVisible = true, continuous = false))
        assertFalse(ChapterCompletionPolicy.completed(-1, 5, settled = true, lastBottomVisible = true, continuous = true))
        // 越界页号在翻页模式不算读完（不是末页）
        assertFalse(ChapterCompletionPolicy.completed(9, 5, settled = true, lastBottomVisible = true, continuous = false))
    }

    @Test
    fun lastBottomVisibleHonoursTolerance() {
        assertTrue(ChapterCompletionPolicy.lastBottomVisible(itemBottom = 2000, viewportBottom = 2000))
        assertTrue(ChapterCompletionPolicy.lastBottomVisible(itemBottom = 2002, viewportBottom = 2000))
        assertFalse(ChapterCompletionPolicy.lastBottomVisible(itemBottom = 2003, viewportBottom = 2000))
        assertTrue(ChapterCompletionPolicy.lastBottomVisible(itemBottom = 1500, viewportBottom = 2000))
    }

    @Test
    fun lastBottomVisibleRejectsUnlaidOutViewportAndNegativeTolerance() {
        assertFalse(ChapterCompletionPolicy.lastBottomVisible(itemBottom = 0, viewportBottom = 0))
        assertFalse(ChapterCompletionPolicy.lastBottomVisible(itemBottom = 100, viewportBottom = -1))
        // 负容差按 0 处理：正好贴边仍算可见，但超出 1px 就不算
        assertTrue(ChapterCompletionPolicy.lastBottomVisible(itemBottom = 2000, viewportBottom = 2000, tolerancePx = -5))
        assertFalse(ChapterCompletionPolicy.lastBottomVisible(itemBottom = 2001, viewportBottom = 2000, tolerancePx = -5))
    }

    @Test
    fun longStripMidPageIsNotCompletedUntilBottomReached() {
        // 一页 3 屏高（itemBottom 3000，视口 1000）：停在中部还没到底
        assertFalse(
            ChapterCompletionPolicy.completed(
                page = 4, pageCount = 5, settled = true,
                lastBottomVisible = ChapterCompletionPolicy.lastBottomVisible(3000, 1000),
                continuous = true,
            )
        )
        // 滚到底（itemBottom <= 视口底边）才算
        assertTrue(
            ChapterCompletionPolicy.completed(
                page = 4, pageCount = 5, settled = true,
                lastBottomVisible = ChapterCompletionPolicy.lastBottomVisible(1000, 1000),
                continuous = true,
            )
        )
    }
}