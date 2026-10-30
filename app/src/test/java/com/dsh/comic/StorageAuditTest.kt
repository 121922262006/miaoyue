package com.dsh.comic

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [StorageAudit] 的节流判定（纯逻辑，无 Android 依赖）。
 *
 * 为什么值得单独测：这个节流是「后台对账」唯一的刹车。它一旦失效，
 * 每次切到缓存页都会把 51 个目录 `walkTopDown` 一遍 —— 用户看到的是
 * 「缓存页越来越卡」，而不会有人想到是存储对账干的。
 */
class StorageAuditTest {

    @Before
    fun setUp() {
        StorageAudit.resetForTest()
    }

    @Test
    fun firstCallIsAlwaysDue() {
        assertTrue("进程起来第一次必须能跑", StorageAudit.due(1_000_000L))
    }

    @Test
    fun secondCallInsideThrottleIsSkipped() {
        StorageAudit.due(1_000_000L)          // 第一次判定
        StorageAudit.maybeRunNowForTest(1_000_000L)
        assertFalse(
            "刚跑过就不该再跑",
            StorageAudit.due(1_000_000L + StorageAudit.THROTTLE_MS - 1)
        )
    }

    @Test
    fun callAfterThrottleIsDueAgain() {
        StorageAudit.maybeRunNowForTest(1_000_000L)
        assertTrue(
            "过了节流窗口应该能再跑",
            StorageAudit.due(1_000_000L + StorageAudit.THROTTLE_MS)
        )
    }

    @Test
    fun throttleIsTenMinutes() {
        // 这个数写死是有意的：短了没必要（对账幂等），长了会漏掉"压缩完马上进缓存页"
        assertTrue(StorageAudit.THROTTLE_MS == 10L * 60 * 1000)
    }
}
