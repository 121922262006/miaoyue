package com.dsh.comic.llm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.dsh.comic.Prefs

class CloudLlmProbeTest {

    private fun profile(url: String = "https://api.example.com/v1", model: String = "deepseek-chat") =
        Prefs.CloudProfile("测试", url, "sk-test", model)

    @Test fun validateRejectsEmptyUrlModelAndBadScheme() {
        assertNotNull(CloudLlmProbe.validate(profile(url = " ")))
        assertNotNull(CloudLlmProbe.validate(profile(model = "")))
        assertNotNull(CloudLlmProbe.validate(profile(url = "ftp://x")))
        assertNull(CloudLlmProbe.validate(profile()))
    }

    @Test fun requestBodyIsOpenAiCompatibleAndShort() {
        val body = CloudLlmProbe.requestBody(" deepseek-chat ")
        assertTrue(body.contains("\"model\":\"deepseek-chat\""))
        assertTrue(body.contains("\"max_tokens\":64"))
        assertTrue(body.contains("\"stream\":false"))
    }

    @Test fun classifyOkRequiresContent() {
        val ok = CloudLlmProbe.classify(200, "{\"choices\":[{\"message\":{\"content\":\"好\"}}]}", null, "deepseek-chat")
        assertTrue(ok.ok)
        assertTrue(ok.message.contains("deepseek-chat"))
        val empty = CloudLlmProbe.classify(200, "{\"choices\":[]}", null)
        assertFalse(empty.ok)
        assertTrue(empty.message.contains("OpenAI"))
    }

    @Test fun classifyMapsCommonHttpErrorsToActionableHints() {
        assertTrue(CloudLlmProbe.classify(401, "").message.contains("API Key"))
        assertTrue(CloudLlmProbe.classify(403, "").message.contains("API Key"))
        // v0.13.465：402（余额不足/欠费）此前落到「检查端点地址与模型名」误导，单独给提示
        assertTrue(CloudLlmProbe.classify(402, "").message.contains("余额"))
        assertTrue(CloudLlmProbe.classify(404, "").message.contains("模型名"))
        assertTrue(CloudLlmProbe.classify(429, "").message.contains("限流"))
        assertTrue(CloudLlmProbe.classify(400, "").message.contains("模型名"))
        assertTrue(CloudLlmProbe.classify(503, "").message.contains("服务端"))
    }

    @Test fun classifyMapsNetworkErrors() {
        assertTrue(CloudLlmProbe.classify(0, "", "SocketTimeoutException: timed out").message.contains("超时"))
        assertTrue(CloudLlmProbe.classify(0, "", "UnknownHostException: api.x").message.contains("域名"))
        assertTrue(CloudLlmProbe.classify(0, "", "ConnectException: Connection refused").message.contains("拒绝"))
        assertTrue(CloudLlmProbe.classify(0, "", "IOException: CLEARTEXT communication not permitted").message.contains("明文"))
    }
}