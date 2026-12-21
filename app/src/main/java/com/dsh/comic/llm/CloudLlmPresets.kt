package com.dsh.comic.llm

/**
 * 内置的云端大模型预设。
 *
 * 只填 URL / 模型名，不含任何 Key；用户点选预设后只需粘贴自己的 Key。
 * 部分服务商（火山方舟）模型名是用户自己的推理接入点 ID，保留占位提醒。
 *
 * URL 统一存**基址**（不含 `/chat/completions`），真正请求前用 [endpoint] 归一；
 * 这样用户手填完整 `/v1/chat/completions` 或基址都能工作。
 */
object CloudLlmPresets {

    data class Preset(
        val id: String,
        val name: String,
        val baseUrl: String,
        val model: String,
        val note: String = "",
    )

    /** 主流 OpenAI 兼容服务商（按常用程度排序）+ 自建 Sakura。 */
    val ALL: List<Preset> = listOf(
        Preset(
            "deepseek", "DeepSeek",
            "https://api.deepseek.com/v1", "deepseek-chat",
            "性价比高，中文能力强",
        ),
        Preset(
            "dashscope", "通义千问（DashScope 兼容模式）",
            "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-plus",
            "阿里云百炼，OpenAI 兼容",
        ),
        Preset(
            "zhipu", "智谱 GLM",
            "https://open.bigmodel.cn/api/paas/v4", "glm-4-flash",
            "glm-4-flash 免费额度较友好",
        ),
        Preset(
            "kimi", "月之暗面 Kimi",
            "https://api.moonshot.cn/v1", "moonshot-v1-32k",
            "长上下文",
        ),
        Preset(
            "ark", "火山方舟豆包",
            "https://ark.cn-beijing.volces.com/api/v3", "ep-请填写你的接入点ID",
            "模型名填方舟控制台的推理接入点 ID（ep-…）",
        ),
        Preset(
            "siliconflow", "硅基流动",
            "https://api.siliconflow.cn/v1", "Qwen/Qwen2.5-72B-Instruct",
            "聚合多家开源模型",
        ),
        Preset(
            "openai", "OpenAI",
            "https://api.openai.com/v1", "gpt-4o-mini",
            "需要海外网络",
        ),
        Preset(
            "sakura-ollama", "自建 Sakura（Ollama）",
            "http://192.168.1.100:11434/v1", "sakura-v2",
            "把 IP 换成你的电脑；v2.0 模型名需含 v2/2.0；Key 留空",
        ),
    )

    /** OpenAI 兼容 chat/completions 端点：基址自动补 `/chat/completions`，已带则不重复。 */
    fun endpoint(url: String): String {
        val u = url.trim().trimEnd('/')
        if (u.isEmpty()) return u
        return if (u.endsWith("/chat/completions")) u else "$u/chat/completions"
    }
}