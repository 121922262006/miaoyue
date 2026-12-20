package com.dsh.comic

import com.dsh.comic.llm.CloudFailover
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 云端 LLM 多端点装配的纯逻辑契约。
 *
 * 网络调用本身不联网、不在单测里跑；这里钉住装配时的两条记账口径：
 * - 鉴权/配置硬错误（401/403/404）→ 鉴权冷却；
 * - 其余传输失败 → 三次退避。
 *
 * 端点排序与熔断细节由 [CloudFailoverTest] 覆盖，本类只补 `cloudLlm` 循环里
 * 「硬/软失败分流」这一层。
 */
class CloudLlmAssemblyTest {

    @Before
    fun setUp() = CloudFailover.reset()

    @Test
    fun `硬错误归鉴权冷却 传输失败归退避`() {
        assertEquals(PageTranslator.FailoverCharge.AUTH, PageTranslator.chargeFor(true))
        assertEquals(PageTranslator.FailoverCharge.TRANSPORT, PageTranslator.chargeFor(false))
    }

    @Test
    fun `装配记账 鉴权失败直接冷却 传输失败三次才熔断`() {
        val ep = CloudFailover.Endpoint(name = "p", url = "http://x", model = "m", index = 0)

        // 鉴权失败：一次就进 30 分钟冷却，不参与指数退避。
        CloudFailover.onAuthFailure(ep.id, now = 0L)
        assertTrue("鉴权失败应直接冷却", CloudFailover.isOpen(ep.id, 0L))

        // 换一个端点走传输路径：前两次不熔断，第三次才开冷却。
        val tp = CloudFailover.Endpoint(name = "t", url = "http://y", model = "m", index = 1)
        repeat(2) { CloudFailover.onTransportFailure(tp.id, now = 0L) }
        assertFalse("两次传输失败还没到阈值", CloudFailover.isOpen(tp.id, 0L))
        CloudFailover.onTransportFailure(tp.id, now = 0L)
        assertTrue("第三次传输失败才熔断", CloudFailover.isOpen(tp.id, 0L))
    }

    @Test
    fun `全硬错误聚合为 fatal 混合失败允许降级`() {
        assertTrue(PageTranslator.cloudFatalAll(listOf(true)))
        assertTrue(PageTranslator.cloudFatalAll(listOf(true, true)))
        assertFalse("任一传输类失败就不算 fatal", PageTranslator.cloudFatalAll(listOf(true, false)))
        assertFalse(PageTranslator.cloudFatalAll(listOf(false)))
        assertFalse(PageTranslator.cloudFatalAll(emptyList()))
    }
}
