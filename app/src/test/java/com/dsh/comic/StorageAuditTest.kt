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

    // ---------- 2026-11-15：大库保护（重装后点缓存/设置页卡死崩溃的修复） ----------
    // 486 本 / 60 G 在鸿蒙 ANCO + bindfs 上逐本 walkTopDown 会锁住 ComicCache 对象
    // 几分钟，主线程 ANR 被杀。对账只是让数字更准，不值得拿响应性换。

    @Test
    fun emptyShelfIsNotAudited() {
        assertFalse("空书架没必要对账", StorageAudit.shouldAudit(0))
    }

    @Test
    fun smallShelfIsAudited() {
        assertTrue("小库仍保留原来的自愈能力", StorageAudit.shouldAudit(1))
        assertTrue(StorageAudit.shouldAudit(StorageAudit.MAX_AUDIT_ENTRIES))
    }

    @Test
    fun largeShelfIsSkipped() {
        assertFalse(
            "超过阈值必须整轮跳过，绝不进 verifyBytes",
            StorageAudit.shouldAudit(StorageAudit.MAX_AUDIT_ENTRIES + 1)
        )
        assertFalse("486 本的真机库必须跳过", StorageAudit.shouldAudit(486))
    }

    @Test
    fun thresholdIsConservative() {
        assertTrue(
            "阈值不能大过百本量级，否则小机上同样会卡",
            StorageAudit.MAX_AUDIT_ENTRIES <= 100
        )
    }
}
