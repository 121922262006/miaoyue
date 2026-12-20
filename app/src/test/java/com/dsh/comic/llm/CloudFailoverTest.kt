package com.dsh.comic.llm

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 云端多端点排序 + 熔断的契约（`CloudFailover`）。
 *
 * 这套逻辑曾经是**死代码** —— 生产走的是 `PageTranslator.cloudLlm` 里自己写的
 * 简版（当前端点优先 + 上次成功的排最前），没有熔断：端点挂掉后每一页都要重新
 * 撞一次 connectTimeout。现在接线到 `cloudLlm`，这里的每一条都钉住那个行为。
 */
class CloudFailoverTest {

    private fun ep(i: Int, url: String = "http://e$i", model: String = "m") =
        CloudFailover.Endpoint(name = "p$i", url = url, model = model, index = i)

    @Before
    fun setUp() = CloudFailover.reset()

    @After
    fun tearDown() = CloudFailover.reset()

    @Test
    fun orderStartsFromActiveThenRotates() {
        val all = listOf(ep(0), ep(1), ep(2))
        assertEquals(
            "当前选中的放最前，其余按原顺序轮转",
            listOf(1, 2, 0),
            CloudFailover.order(all, activeIndex = 1, now = 0L).map { it.index },
        )
    }

    @Test
    fun activeIndexOutOfBoundsFallsBackToFirst() {
        val all = listOf(ep(0), ep(1))
        assertEquals(listOf(0, 1), CloudFailover.order(all, activeIndex = 99, now = 0L).map { it.index })
        assertEquals(listOf(0, 1), CloudFailover.order(all, activeIndex = -3, now = 0L).map { it.index })
    }

    @Test
    fun blankUrlAndDuplicateEndpointAreDropped() {
        val all = listOf(
            ep(0, url = " "),                 // 新建配置时留空的字段
            ep(1, url = "http://a", model = "m"),
            ep(2, url = "http://a", model = "m"),   // 同 URL + 同模型 = 同一端点
            ep(3, url = "http://b", model = "m"),
        )
        assertEquals(listOf(1, 3), CloudFailover.order(all, activeIndex = 0, now = 0L).map { it.index })
    }

    @Test
    fun allBlankUrlsGivesEmptyOrder() {
        assertTrue(CloudFailover.order(listOf(ep(0, url = "")), 0, 0L).isEmpty())
        assertTrue(CloudFailover.order(emptyList(), 0, 0L).isEmpty())
    }

    @Test
    fun sameUrlDifferentModelAreDistinctEndpoints() {
        val all = listOf(ep(0, url = "http://a", model = "m1"), ep(1, url = "http://a", model = "m2"))
        assertEquals(2, CloudFailover.order(all, 0, 0L).size)
    }

    @Test
    fun stickyEndpointMovesToFrontAmongAlive() {
        val all = listOf(ep(0), ep(1), ep(2))
        CloudFailover.onSuccess(ep(2).id, now = 0L)
        assertEquals(
            "最近成功过的端点直接排第一，其余保持轮转次序",
            listOf(2, 0, 1),
            CloudFailover.order(all, activeIndex = 0, now = 0L).map { it.index },
        )
    }

    @Test
    fun transportFailureNeedsThreeStrikesBeforeOpening() {
        val id = ep(0).id
        CloudFailover.onTransportFailure(id, now = 1_000L)
        assertFalse(CloudFailover.isOpen(id, 1_000L))
        CloudFailover.onTransportFailure(id, now = 1_000L)
        assertFalse("两次还不够阈值（3 次）", CloudFailover.isOpen(id, 1_000L))
        CloudFailover.onTransportFailure(id, now = 1_000L)
        assertTrue(CloudFailover.isOpen(id, 1_000L))
        assertEquals(CloudFailover.BASE_COOLDOWN_MS, CloudFailover.cooldownLeft(id, 1_000L))
        // 冷却过期后自动恢复可尝试
        assertFalse(CloudFailover.isOpen(id, 1_000L + CloudFailover.BASE_COOLDOWN_MS))
    }

    @Test
    fun cooldownDoublesAndIsCapped() {
        val id = ep(0).id
        fun strike() {
            repeat(CloudFailover.FAILURE_THRESHOLD) { CloudFailover.onTransportFailure(id, now = 0L) }
        }
        strike()
        assertEquals(90_000L, CloudFailover.cooldownLeft(id, 0L))
        strike()
        assertEquals(180_000L, CloudFailover.cooldownLeft(id, 0L))
        strike()
        assertEquals(360_000L, CloudFailover.cooldownLeft(id, 0L))
        strike()   // 720_000 被 10 分钟封顶
        assertEquals(CloudFailover.MAX_COOLDOWN_MS, CloudFailover.cooldownLeft(id, 0L))
        strike()
        assertEquals(CloudFailover.MAX_COOLDOWN_MS, CloudFailover.cooldownLeft(id, 0L))
    }

    @Test
    fun authFailureOpensForThirtyMinutesDirectly() {
        val id = ep(0).id
        CloudFailover.onAuthFailure(id, now = 5_000L)
        assertTrue(CloudFailover.isOpen(id, 5_000L))
        assertEquals(CloudFailover.AUTH_COOLDOWN_MS, CloudFailover.cooldownLeft(id, 5_000L))
        assertFalse(CloudFailover.isOpen(id, 5_000L + CloudFailover.AUTH_COOLDOWN_MS + 1))
    }

    @Test
    fun successResetsFailuresAndRecordsLastGood() {
        val id = ep(0).id
        CloudFailover.onTransportFailure(id, now = 0L)
        CloudFailover.onTransportFailure(id, now = 0L)
        CloudFailover.onSuccess(id, now = 0L)
        // 计数被清掉：再失败两次也不该熔断（否则第一次的 2 次还在账上）
        CloudFailover.onTransportFailure(id, now = 0L)
        CloudFailover.onTransportFailure(id, now = 0L)
        assertFalse(CloudFailover.isOpen(id, 0L))
        assertEquals(id, CloudFailover.lastGood())
    }

    @Test
    fun successClosesCooldownAndHalvesBackoff() {
        val id = ep(0).id
        // 两次"三次失败" → openCount = 2
        repeat(6) { CloudFailover.onTransportFailure(id, now = 0L) }
        assertTrue(CloudFailover.isOpen(id, 0L))
        CloudFailover.onSuccess(id, now = 0L)
        assertFalse("成功一次立刻解除冷却", CloudFailover.isOpen(id, 0L))
        // openCount 2 → 1：下一次熔断的冷却回到 180 秒，而不是 360
        repeat(3) { CloudFailover.onTransportFailure(id, now = 0L) }
        assertEquals(180_000L, CloudFailover.cooldownLeft(id, 0L))
    }

    @Test
    fun coolingEndpointsSortLastButAreStillTried() {
        val all = listOf(ep(0), ep(1))
        repeat(CloudFailover.FAILURE_THRESHOLD) { CloudFailover.onTransportFailure(ep(0).id, now = 1_000L) }
        val order = CloudFailover.order(all, activeIndex = 0, now = 1_000L)
        assertEquals("冷却中的端点排到最后，但不剔除（宁可多撞一次也别掉机翻）", listOf(1, 0), order.map { it.index })
        assertTrue(CloudFailover.isOpen(ep(0).id, 1_000L))
    }

    @Test
    fun cooldownExpiresSoEndpointComesBack() {
        val all = listOf(ep(0), ep(1))
        repeat(CloudFailover.FAILURE_THRESHOLD) { CloudFailover.onTransportFailure(ep(1).id, now = 0L) }
        val later = CloudFailover.BASE_COOLDOWN_MS + 1
        assertEquals(
            "冷却过期后按正常轮转排序（active 0 → [0, 1]）",
            listOf(0, 1),
            CloudFailover.order(all, activeIndex = 0, now = later).map { it.index },
        )
    }

    @Test
    fun resetClearsEverything() {
        val id = ep(0).id
        CloudFailover.onSuccess(id, now = 0L)
        CloudFailover.onAuthFailure(id, now = 0L)
        CloudFailover.reset()
        assertNull(CloudFailover.lastGood())
        assertFalse(CloudFailover.isOpen(id, 0L))
        assertEquals(0L, CloudFailover.cooldownLeft(id, 0L))
    }

    @Test
    fun concurrentReadWriteDoesNotCorruptState() {
        // 手动「翻译本页」与后台整章任务可能并发跑，failover 内部的三张表必须扛得住
        // 多线程读写：不抛异常、状态可读，最后 sticky 仍是已知端点之一。
        val all = List(3) { ep(it) }
        val threads = all.map { e ->
            Thread {
                repeat(100) {
                    CloudFailover.onTransportFailure(e.id, now = 1_000L)
                    CloudFailover.order(all, activeIndex = 0, now = 1_000L)
                    CloudFailover.isOpen(e.id, now = 1_000L)
                    CloudFailover.onSuccess(e.id, now = 1_000L)
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertTrue(CloudFailover.lastGood() in all.map { it.id })
    }
}