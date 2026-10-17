package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 屏幕方向锁定偏好的取值归一化与文案。 */
class OrientationLockTest {

    @Test
    fun knownModesAreStable() {
        assertEquals(OrientationLock.FOLLOW, OrientationLock.sanitize(OrientationLock.FOLLOW))
        assertEquals(OrientationLock.PORTRAIT, OrientationLock.sanitize(OrientationLock.PORTRAIT))
        assertEquals(OrientationLock.LANDSCAPE, OrientationLock.sanitize(OrientationLock.LANDSCAPE))
    }

    @Test
    fun outOfRangeFallsBackToFollow() {
        // 坏值不能把界面锁死：一律回落「跟随系统」
        assertEquals(OrientationLock.FOLLOW, OrientationLock.sanitize(-3))
        assertEquals(OrientationLock.FOLLOW, OrientationLock.sanitize(99))
    }

    @Test
    fun lockedFlagAndLabels() {
        assertFalse(OrientationLock.isLocked(OrientationLock.FOLLOW))
        assertTrue(OrientationLock.isLocked(OrientationLock.PORTRAIT))
        assertTrue(OrientationLock.isLocked(OrientationLock.LANDSCAPE))

        assertEquals("跟随系统", OrientationLock.label(OrientationLock.FOLLOW))
        assertEquals("锁定竖屏", OrientationLock.label(OrientationLock.PORTRAIT))
        assertEquals("锁定横屏", OrientationLock.label(OrientationLock.LANDSCAPE))
        assertEquals("非法值按跟随系统显示", "跟随系统", OrientationLock.label(42))
    }
}
