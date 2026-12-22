package com.dsh.comic.llm

import com.dsh.comic.Prefs
import java.net.HttpURLConnection
import java.net.URL

/**
 * 云端 LLM 配置页的「测试连接」探针。
 *
 * 只做一件事：用当前配置发一条极短的 OpenAI 兼容请求，把结果翻译成人话。
 * 以前用户只能保存后去翻一页漫画才知道 Key / 地址 / 模型名写错了，错误还混在
 * 翻译降级里很难定位；这里在保存前就能拿到明确结论。
 *
 * 纯判定逻辑拆成 [classify] / [validate] / [requestBody]，可离线单测；
 * [probe] 只负责网络调用并复用同一套判定。
 */
object CloudLlmProbe {

    /** 测试结果：ok=true 表示端点按 OpenAI 兼容协议正常返回了内容。 */
    data class Result(val ok: Boolean, val message: String)

    /** 保存前的基础校验（不联网）。 */
    fun validate(profile: Prefs.CloudProfile): Result? {
        val url = profile.url.trim()
        val model = profile.model.trim()
        if (url.isEmpty()) return Result(false, "先填写端点地址（例如 https://api.deepseek.com/v1）")
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return Result(false, "端点地址要以 http:// 或 https:// 开头")
        }
        if (model.isEmpty()) return Result(false, "先填写模型名（例如 deepseek-chat）")
        return null
    }

    /** 发给端点的最小请求体：只要模型回一个“好”字。 */
    fun requestBody(model: String): String = CloudLlmRequest.body(
        model = model.trim(),
        system = "你是连接测试助手。",
        user = "只回复一个字：好",
        maxTokens = 64,
        temperature = 0.0,
        stream = false,
        maxTokensCap = 64,
    )

    /**
     * 把 HTTP 状态码 / 响应体 / 异常翻译成用户能照着改的提示。
     *
     * @param code HTTP 状态码；网络异常时传 0
     * @param raw 响应体（可能为空）
     * @param error 网络异常的人类可读描述（为空表示没有异常）
     */
    fun classify(code: Int, raw: String, error: String? = null, model: String = ""): Result {
        if (!error.isNullOrBlank()) {
            val msg = when {
                error.contains("timed out", ignoreCase = true) ||
                    error.contains("timeout", ignoreCase = true) -> "连接超时：端点没响应，检查网络/地址（本机 Sakura 确认电脑和手机在同一网络）"
                error.contains("UnknownHost", ignoreCase = true) -> "找不到这个域名：检查地址拼写与网络"
                error.contains("refused", ignoreCase = true) -> "连接被拒绝：端点服务没启动或端口不对"
                error.contains("Cleartext", ignoreCase = true) || error.contains("cleartext", ignoreCase = true) ->
                    "系统拦截了明文 HTTP：改用 https，或确认已允许该内网明文地址"
                else -> "连接失败：$error"
            }
            return Result(false, msg)
        }
        val content = CloudLlmRequest.extractContent(raw)
        return when {
            code == 200 && content != null ->
                Result(true, "连接成功：模型${if (model.isBlank()) "" else "「$model」"}已响应")
            code == 200 -> Result(false, "端点返回 200，但不是 OpenAI 兼容格式（缺少 choices[0].message.content）")
            code == 401 || code == 403 -> Result(false, "鉴权失败（HTTP $code）：请检查 API Key 是否正确/过期")
            code == 402 -> Result(false, "账户余额不足或欠费（HTTP 402）：请到服务商控制台充值后再试")
            code == 404 -> Result(false, "端点或模型名不对（HTTP 404）：检查 URL 是否要带 /v1，以及模型名拼写")
            code == 429 -> Result(false, "限流或额度不足（HTTP 429）：稍后再试，或检查账户余额")
            code == 400 -> Result(false, "请求被拒绝（HTTP 400）：多半是模型名不对或端点不支持该参数")
            code in 500..599 -> Result(false, "服务端出错（HTTP $code）：稍后再试")
            else -> Result(false, "服务返回 HTTP $code：请检查端点地址与模型名")
        }
    }

    /**
     * 发一条极短请求做连通性测试。阻塞网络调用，调用方需放在 IO 线程。
     * [timeoutMs] 默认 15 秒，避免用户在设置页干等 180 秒默认超时。
     */
    fun probe(profile: Prefs.CloudProfile, timeoutMs: Int = 15_000): Result {
        validate(profile)?.let { return it }
        val endpoint = CloudLlmPresets.endpoint(profile.url)
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                if (profile.key.isNotBlank()) setRequestProperty("Authorization", "Bearer ${profile.key.trim()}")
            }
            val bytes = requestBody(profile.model).toByteArray(Charsets.UTF_8)
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val raw = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            classify(code, raw, null, profile.model)
        } catch (e: Exception) {
            classify(0, "", "${e.javaClass.simpleName}: ${e.message.orEmpty()}", profile.model)
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}