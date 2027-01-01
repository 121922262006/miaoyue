package com.dsh.comic

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** R93：自动滚动到章末自动进入下一章判定纯逻辑测试。 */
class AutoScrollAdvanceTest {
    @Test fun onlyWhenAtBottomEnabledAndHasNext() {
        assertTrue(AutoScroll.shouldAdvanceOnBottom(true, true, true))
    }

    @Test fun falseWhenDisabled() {
        assertFalse(AutoScroll.shouldAdvanceOnBottom(true, false, true))
    }

    @Test fun falseWhenNoNextChapter() {
        assertFalse(AutoScroll.shouldAdvanceOnBottom(true, true, false))
    }

    @Test fun falseWhenNotAtBottom() {
        assertFalse(AutoScroll.shouldAdvanceOnBottom(false, true, true))
    }
}
