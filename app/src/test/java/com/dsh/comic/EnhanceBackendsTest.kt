package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 离线增强后端的选择逻辑（[EnhanceBackends.choose]，纯函数部分）。
 *
 * 为什么值得单测：选错后端的表现是"离线预增强写了但读不到"（写 A 目录、读 B 目录），
 * 排查时很难联想到选择逻辑 —— 这种坑必须在逻辑层钉死，而不是靠设备上试。
 */
class EnhanceBackendsTest {

    @Test
    fun preferred_available_isUsed() {
        assertEquals("esrgan", EnhanceBackends.choose("esrgan", setOf("cpu", "esrgan")))
    }

    @Test
    fun preferred_unavailable_fallsBack() {
        // 设备不支持 CNN（无 Vulkan / 模型没下）→ 必须回落，不能选一个用不了的
        assertEquals("cpu", EnhanceBackends.choose("esrgan", setOf("cpu")))
    }

    @Test
    fun noPreference_usesDefault() {
        assertEquals("cpu", EnhanceBackends.choose(null, setOf("cpu", "esrgan")))
    }

    @Test
    fun emptyAvailable_stillReturnsFallback() {
        // 兜底后端理论上永远可用；即使调用方传了空集合，也要给出确定值而不是 null
        assertEquals("cpu", EnhanceBackends.choose("esrgan", emptySet()))
        assertEquals("cpu", EnhanceBackends.choose(null, emptySet()))
    }

    @Test
    fun customFallback_isRespected() {
        assertEquals("esrgan", EnhanceBackends.choose(null, setOf("cpu", "esrgan"), fallback = "esrgan"))
    }

    @Test
    fun registry_containsDefaultBackend() {
        // 抽接口之后默认后端必须还注册着，否则 current() 会拿到 null 走兜底分支，
        // 表现为"离线任务用了另一个后端、阅读端读不到"
        assertTrue(EnhanceBackends.ids().contains(OfflineEnhance.DEFAULT_BACKEND))
        assertEquals(OfflineEnhance.DEFAULT_BACKEND, EnhanceBackends.get(OfflineEnhance.DEFAULT_BACKEND)?.id)
    }
}
