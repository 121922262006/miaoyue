package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ReaderScene] 编解码纯 JVM 测试：往返、坏串返回 null、边界夹取、书 key 匹配校验。
 */
class ReaderSceneTest {

    private val us = "\u001F"

    private fun raw(vararg parts: String): String = parts.joinToString(us)

    @Test
    fun encodeDecodeRoundTrip() {
        val scene = ReaderScene("src|书名: 卷一", 2, 15, 0.37f)
        assertEquals(scene, ReaderScene.decode(scene.encode()))
    }

    @Test
    fun blankOrEmptyRawReturnsNull() {
        assertNull(ReaderScene.decode(""))
        assertNull(ReaderScene.decode("   "))
        assertNull(ReaderScene.decode(null))
    }

    @Test
    fun malformedSegmentsReturnNull() {
        assertNull(ReaderScene.decode("src|1|2"))
        assertNull(ReaderScene.decode(raw("src", "1", "2")))
        assertNull(ReaderScene.decode(raw("src", "1", "2", "3", "4")))
        assertNull(ReaderScene.decode(raw("src", "abc", "2", "0.5")))
        assertNull(ReaderScene.decode(raw("src", "1", "xyz", "0.5")))
        assertNull(ReaderScene.decode(raw("src", "1", "2", "abc")))
    }

    @Test
    fun negativeIndexOrNonFiniteRatioRejected() {
        assertNull(ReaderScene.decode(raw("src", "-2", "2", "0.5")))
        assertNull(ReaderScene.decode(raw("src", "1", "-2", "0.5")))
        assertNull(ReaderScene.decode(raw("src", "1", "2", "NaN")))
        assertNull(ReaderScene.decode(raw("src", "1", "2", "Infinity")))
    }

    @Test
    fun ratioIsCoercedIntoUnitRange() {
        val high = ReaderScene.decode(raw("src", "1", "2", "2.5"))
        requireNotNull(high)
        assertEquals(1f, high.ratio, 1e-6f)
        val low = ReaderScene.decode(raw("src", "1", "2", "-0.4"))
        requireNotNull(low)
        assertEquals(0f, low.ratio, 1e-6f)
    }

    @Test
    fun chapterIndexMinusOneIsAccepted() {
        val scene = ReaderScene.decode(raw("src", "-1", "3", "0.2"))
        requireNotNull(scene)
        assertEquals(-1, scene.chIndex)
    }

    @Test
    fun matchesRejectsDifferentOrEmptyBookKey() {
        val scene = ReaderScene("src|name", 0, 1, 0f)
        assertTrue(ReaderScene.matches(scene, "src|name"))
        assertFalse(ReaderScene.matches(scene, "other|name"))
        assertFalse(ReaderScene.matches(scene, ""))
    }
}