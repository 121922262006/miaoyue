package com.dsh.comic.llm

import org.json.JSONArray
import org.json.JSONObject

/**
 * 云端 LLM 通道的**纯逻辑**部分：请求体构造 + max_tokens 估算。
 *
 * 为什么单独抽出来（`）：
 * `cloudLlm` 本身是 suspend + 网络，没法离线测；但「怎么估 token」「JSON 长什么样」
 * 这两件事一旦错了，表现是**长页被截断 → parseOutput 行数校验失败 → 整批降级**，
 * 从日志上只看到「什么都没翻到」。所以把它们做成纯函数、离线钉死。
 *
 * ## max_tokens 为什么按字数估
 *
 * 译文字数 ≈ 日文字数 × 1.5~1.7（中文比日文短，但加了标点后反而略长；
 * 实测取 1.6）。给 1.5 倍余量。写死小值会截断长页，
 * 写死大值对多数端点无害（它只按实际输出计费），但有些自建端点会拒绝超限请求。
 */
object CloudLlmRequest {

    /** 译文/日文的字数倍率（实测中位 1.6）。 */
    private const val ZH_PER_JA = 1.6f

    /** 给输出留的余量倍数。 */
    private const val HEADROOM = 1.5f

    /** 上限（Sakura 等小上下文端点）：单页译文再长也不该超过这个（防端点拒绝过大 max_tokens）。 */
    const val MAX_TOKENS_CAP = 2048

    /** 公开版：主流通用大模型上下文更长，整页批输出上限放宽到 4096。 */
    const val MODERN_MAX_TOKENS_CAP = 4096

    /** 下限：太小的值会让短页也拿不到完整输出。 */
    const val MIN_TOKENS = 64

    /**
     * 按待译文本估 max_tokens。
     *
     * @param masked 掩码后的待译行（术语占位符已替换，长度与原文相当）
     * @param cap 上限；通用大模型传 [MODERN_MAX_TOKENS_CAP]
     */
    fun estimateMaxTokens(masked: List<String>, cap: Int = MAX_TOKENS_CAP): Int {
        val jaChars = masked.sumOf { it.length }
        if (jaChars <= 0) return MIN_TOKENS
        val zh = (jaChars * ZH_PER_JA).toInt()
        val withHeadroom = (zh * HEADROOM).toInt()
        return withHeadroom.coerceIn(MIN_TOKENS, cap)
    }

    /**
     * 构造 OpenAI 兼容的请求体。
     *
     * ★ `bundle.user` 里**已经**含术语表 / 跨页上文 / 占位符对照 / 待译行，
     * 这里绝不能再拼一遍 —— 拼重了会把模型带偏（它会把重复的那段也当正文翻译）。
     *
     * @return JSON 字符串（UTF-8 编码前的字符序列）
     */
    fun body(
        model: String,
        system: String,
        user: String,
        maxTokens: Int,
        temperature: Double = 0.3,
        stream: Boolean = false,
        userOnly: Boolean = false,
        maxTokensCap: Int = MAX_TOKENS_CAP,
    ): String {
        val messages = JSONArray()
        // Sakura v2.0 官方 prompt 是 user-only（训练时没有 system 段），
        // 发 system 会被包进模型没见过的 `<|im_start|>system` 段。
        if (!userOnly && system.isNotEmpty()) {
            messages.put(JSONObject().put("role", "system").put("content", system))
        }
        messages.put(JSONObject().put("role", "user").put("content", user))
        return JSONObject()
            .put("model", model)
            .put("messages", messages)
            .put("temperature", temperature)
            .put("stream", stream)
            .put("max_tokens", maxTokens.coerceIn(MIN_TOKENS, maxTokensCap))
            .toString()
    }

    /**
     * 从 OpenAI 兼容响应里取正文。
     *
     * 形状：`{"choices":[{"message":{"content":"…"}}]}`。
     * 取不到返回 null（调用方据此**整批降级**，不要返回空串——
     * 空串会被当成「这行没译出来」混进缓存）。
     */
    fun extractContent(raw: String): String? {
        if (raw.isBlank()) return null
        return runCatching {
            val choices = JSONObject(raw).optJSONArray("choices") ?: return null
            if (choices.length() == 0) return null
            val msg = choices.getJSONObject(0).optJSONObject("message") ?: return null
            msg.optString("content", "").takeIf { it.isNotBlank() }
        }.getOrNull()
    }
}
