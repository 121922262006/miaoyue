package com.dsh.comic

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 阅读解码的「最新请求」代际闸门（F1）。
 *
 * 钉住的是"过期的解码结果必须被丢弃"这条：快速滑动时同一 VH 会被反复重绑，
 * 只有单调递增的代际号能区分新旧两轮（`iv.tag` 是页号，同页重绑时不变）。
 */
class LoadTokenTest {

    @Test
    fun onlyLatestTokenIsCurrent() {
        val gate = LoadToken()
        val a = gate.next()
        assertTrue("刚取到的代号是最新的", gate.isCurrent(a))
        val b = gate.next()
        assertFalse("又发了一轮后，旧代号过期", gate.isCurrent(a))
        assertTrue("新代号是最新的", gate.isCurrent(b))
    }

    @Test
    fun tokensAreStrictlyIncreasing() {
        val gate = LoadToken()
        val t1 = gate.next()
        val t2 = gate.next()
        val t3 = gate.next()
        assertTrue(t1 < t2 && t2 < t3)
    }

    @Test
    fun nextInvalidatesPreviousAfterRecycle() {
        // onViewRecycled 里会 next() 递代：即使有在途结果回来，也应判为过期
        val gate = LoadToken()
        val inFlight = gate.next()
        gate.next()   // 相当于 onViewRecycled
        assertFalse(gate.isCurrent(inFlight))
    }

    @Test
    fun unknownTokenIsNotCurrent() {
        val gate = LoadToken()
        gate.next()
        assertFalse("从未发放过的代号不可能是最新", gate.isCurrent(9999L))
    }
}
