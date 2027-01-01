package com.dsh.comic

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** R92：翻页触感反馈判定纯逻辑测试。 */
class PageHapticTest {
    @Test fun disabledNeverFires() {
        assertFalse(PageHaptic.shouldFire(0, 1, false))
        assertFalse(PageHaptic.shouldFire(-1, 1, false))
    }

    @Test fun firstEntryNeverFires() {
        assertFalse(PageHaptic.shouldFire(-1, 0, true))
        assertFalse(PageHaptic.shouldFire(-1, 5, true))
    }

    @Test fun samePageNeverFires() {
        assertFalse(PageHaptic.shouldFire(3, 3, true))
    }

    @Test fun pageChangeFires() {
        assertTrue(PageHaptic.shouldFire(0, 1, true))
        assertTrue(PageHaptic.shouldFire(5, 4, true))
        assertTrue(PageHaptic.shouldFire(2, 0, true))
    }
}
