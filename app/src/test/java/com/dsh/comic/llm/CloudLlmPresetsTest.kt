package com.dsh.comic.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 云端大模型预设：URL / 默认模型名 / 无 Key 的纯数据契约。 */
class CloudLlmPresetsTest {

    @Test
    fun `预设覆盖主流服务商与自建 Sakura 且 URL 模型名正确`() {
        val byId = CloudLlmPresets.ALL.associateBy { it.id }
        fun check(id: String, url: String, model: String) {
            val p = byId[id] ?: error("缺少预设 $id")
            assertEquals(url, p.baseUrl)
            assertEquals(model, p.model)
        }
        check("deepseek", "https://api.deepseek.com/v1", "deepseek-chat")
        check("dashscope", "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-plus")
        check("zhipu", "https://open.bigmodel.cn/api/paas/v4", "glm-4-flash")
        check("kimi", "https://api.moonshot.cn/v1", "moonshot-v1-32k")
        check("ark", "https://ark.cn-beijing.volces.com/api/v3", "ep-请填写你的接入点ID")
        check("siliconflow", "https://api.siliconflow.cn/v1", "Qwen/Qwen2.5-72B-Instruct")
        check("openai", "https://api.openai.com/v1", "gpt-4o-mini")
        check("sakura-ollama", "http://192.168.1.100:11434/v1", "sakura-v2")
        assertEquals(8, CloudLlmPresets.ALL.size)
    }

    @Test
    fun `预设不含任何真实密钥`() {
        // 预设只有 id/name/baseUrl/model/note；Key 永远由用户在本地填
        val forbidden = listOf("sk-", "Bearer ", "api_key=", "apiKey")
        for (p in CloudLlmPresets.ALL) {
            val text = listOf(p.id, p.name, p.baseUrl, p.model, p.note).joinToString(" ")
            assertTrue("预设 ${p.id} 不允许携带 Key 片段", forbidden.none { text.contains(it, ignoreCase = true) })
        }
    }

    @Test
    fun `endpoint 归一：基址补 chat completions 完整地址不重复`() {
        assertEquals(
            "https://api.deepseek.com/v1/chat/completions",
            CloudLlmPresets.endpoint("https://api.deepseek.com/v1"),
        )
        assertEquals(
            "https://api.deepseek.com/v1/chat/completions",
            CloudLlmPresets.endpoint("https://api.deepseek.com/v1/"),
        )
        assertEquals(
            "https://api.deepseek.com/v1/chat/completions",
            CloudLlmPresets.endpoint("https://api.deepseek.com/v1/chat/completions"),
        )
        assertEquals(
            "http://192.168.1.10:11434/v1/chat/completions",
            CloudLlmPresets.endpoint("http://192.168.1.10:11434/v1/chat/completions/"),
        )
        assertEquals("", CloudLlmPresets.endpoint("  "))
    }
}