package com.dsh.comic.llm

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 云端 LLM 通道的纯逻辑（`HANDOFF-20261110-云端LLM通道.md` §4.7）。
 *
 * 这三件事一旦错了，现象都是**长页被截断 → parseOutput 行数校验失败 → 整批降级**，
 * 日志上只看到「什么都没翻到」，极难定位。所以离线钉死。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CloudLlmRequestTest {

    /** 典型漫画一页：18 个气泡、约 90 个日文字。 */
    private val page = List(18) { "あああああ" }   // 90 字

    @Test
    fun estimateMaxTokens_hasHeadroomForChineseLongerThanJapanese() {
        val t = CloudLlmRequest.estimateMaxTokens(page)
        // 90 字 × 1.6 = 144 → ×1.5 余量 = 216
        assertEquals(216, t)
        // 必须比「日文字数」大 —— 中文译文比日文原文长
        assertTrue(t > page.sumOf { it.length })
    }

    @Test
    fun estimateMaxTokens_clampsAtBothEnds() {
        assertEquals(CloudLlmRequest.MIN_TOKENS, CloudLlmRequest.estimateMaxTokens(emptyList()))
        assertEquals(CloudLlmRequest.MIN_TOKENS, CloudLlmRequest.estimateMaxTokens(listOf("あ")))
        // 超长页也不能无限大（个别端点会拒绝过大的 max_tokens）
        val huge = CloudLlmRequest.estimateMaxTokens(List(100) { "あ".repeat(50) })
        assertEquals(CloudLlmRequest.MAX_TOKENS_CAP, huge)
    }

    @Test
    fun body_isOpenAiCompatible() {
        val json = JSONObject(
            CloudLlmRequest.body("sakura", "SYS", "USER", 256)
        )
        assertEquals("sakura", json.getString("model"))
        assertEquals(false, json.getBoolean("stream"))
        assertEquals(256, json.getInt("max_tokens"))
        val msgs = json.getJSONArray("messages")
        assertEquals(2, msgs.length())
        assertEquals("system", msgs.getJSONObject(0).getString("role"))
        assertEquals("SYS", msgs.getJSONObject(0).getString("content"))
        assertEquals("user", msgs.getJSONObject(1).getString("role"))
        // ★ bundle.user 已经含术语表/上文/待译，不能再被拼第二次
        assertEquals("USER", msgs.getJSONObject(1).getString("content"))
    }

    @Test
    fun `通用大模型 max_tokens 上限放宽到 4096 且 Sakura 保持 2048`() {
        val huge = List(100) { "あ".repeat(50) }
        assertEquals(
            CloudLlmRequest.MODERN_MAX_TOKENS_CAP,
            CloudLlmRequest.estimateMaxTokens(huge, CloudLlmRequest.MODERN_MAX_TOKENS_CAP),
        )
        assertEquals(4096, CloudLlmRequest.MODERN_MAX_TOKENS_CAP)
        // 只有显式传 cap 才放宽；默认口径不变（Sakura 等小上下文端点）
        assertEquals(CloudLlmRequest.MAX_TOKENS_CAP, CloudLlmRequest.estimateMaxTokens(huge))
        val json = JSONObject(
            CloudLlmRequest.body("deepseek-chat", "SYS", "USER", 999_999,
                maxTokensCap = CloudLlmRequest.MODERN_MAX_TOKENS_CAP)
        )
        assertEquals(4096, json.getInt("max_tokens"))
    }

    @Test
    fun extractContent_readsChoicesMessageContent() {
        val raw = """{"choices":[{"message":{"content":"第一行\n第二行"}}]}"""
        assertEquals("第一行\n第二行", CloudLlmRequest.extractContent(raw))
    }

    @Test
    fun extractContent_returnsNullOnUnexpectedShape() {
        // 这几种都必须返回 null（调用方据此整批降级），**不能**返回空串 ——
        // 空串会被当成"这行没译出来"混进缓存。
        assertNull(CloudLlmRequest.extractContent(""))
        assertNull(CloudLlmRequest.extractContent("not json"))
        assertNull(CloudLlmRequest.extractContent("""{"choices":[]}"""))
        assertNull(CloudLlmRequest.extractContent("""{"choices":[{"message":{"content":""}}]}"""))
        assertNull(CloudLlmRequest.extractContent("""{"error":{"message":"bad key"}}"""))
    }

    @Test
    fun body_clampsMaxTokens() {
        val json = JSONObject(CloudLlmRequest.body("m", "s", "u", 999_999))
        assertEquals(CloudLlmRequest.MAX_TOKENS_CAP, json.getInt("max_tokens"))
    }

    @Test
    fun body_userOnly_omitsSystemMessage() {
        // Sakura v2.0 官方 prompt 是 user-only：不能发 system 段（模型训练时没见过）
        val json = JSONObject(CloudLlmRequest.body("sakura-v2", "", "USER", 256, userOnly = true))
        val msgs = json.getJSONArray("messages")
        assertEquals(1, msgs.length())
        assertEquals("user", msgs.getJSONObject(0).getString("role"))
        assertEquals("USER", msgs.getJSONObject(0).getString("content"))
    }

    @Test
    fun body_emptySystem_alsoOmitsSystemMessage() {
        // 即使没传 userOnly，空 system 也不该发空 system 段
        val json = JSONObject(CloudLlmRequest.body("m", "", "USER", 256))
        val msgs = json.getJSONArray("messages")
        assertEquals(1, msgs.length())
        assertEquals("user", msgs.getJSONObject(0).getString("role"))
    }
}
