package com.dsh.comic.llm

import android.content.Context
import com.dsh.comic.Prefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

/**
 * AI 章节总结（R80 / 清单 D-10）：复用现有云端 LLM 通道，按「书 + 章 + 模型 + 预设」缓存。
 *
 * 设计要点（参考 kira `chapter_summary_cache.dart` 的「按章缓存、命中不重复请求、提示词预设」思路，独立实现）：
 * - **不建第二套 Provider 配置**：读取 `Prefs.cloudLlmOn / cloudProfiles / cloudProfileIndex / cloudLlmModel`，
 *   请求体复用翻译通道的 [CloudLlmRequest]（OpenAI 兼容），多端点保底复用 [CloudFailover] 的排序与熔断；
 * - **提示词预设**：剧情梗概 / 人物关系 / 一句话 / 自定义（自定义即用户自己写的要求）；
 * - **缓存**：`filesDir/summaries/<sha256>.txt`，key 由「书 key | 章序号 | 模型 | 预设 id | 自定义要求 | 正文」算出 ——
 *   切模型 / 切预设 / 正文变了都会换 key 自然重新生成；`force = true` 可强制重生覆盖；缓存与翻译目录（filesDir/translate）互不干扰；
 * - **独立计数**：`cacheStats` / `clearCache` 只数、只删 summaries 目录。
 */
object ChapterSummary {

    /** 总结缓存的独立目录名（`filesDir/summaries`），与 `translate` / `novels` / `comics` 隔离。 */
    const val DIR_NAME = "summaries"

    /** 喂给模型的正文最多取多少字符（长章只取前段，避免超上下文与浪费 token）。 */
    const val MAX_SOURCE_CHARS = 6000

    /** 单次总结的输出上限（max_tokens）。 */
    const val MAX_TOKENS = 800

    /** 系统提示：只依据正文、不编造、只出总结正文。 */
    const val SYSTEM_PROMPT =
        "你是一名严谨的漫画 / 小说阅读助手。请只根据用户提供的章节正文做总结，不要编造正文里没有的情节；" +
            "直接输出总结正文，不要重复章节标题，也不要解释你在做什么。"

    /** 提示词预设。 */
    enum class Preset(val id: String, val title: String, val instruction: String) {
        PLOT("plot", "剧情梗概", "用 150~250 字概括本章的主要剧情：起因、经过、转折，以及结尾留下的悬念。"),
        CAST("cast", "人物关系", "梳理本章出场人物：每个人的身份、与其他角色的关系，以及在关键事件里的作用；没有出场的人物不要列。"),
        ONE_LINE("one_line", "一句话", "用一句话（不超过 40 字）概括本章内容，不要剧透后文。"),
        CUSTOM("custom", "自定义", ""),
    }

    /** 展示顺序（与 [Preset] 声明顺序一致）。 */
    val PRESETS: List<Preset> = Preset.values().toList()

    /** 按 id 找回预设；未知 / 空值回落 [Preset.PLOT]。 */
    fun presetOf(id: String?): Preset =
        PRESETS.firstOrNull { it.id == id?.trim() } ?: Preset.PLOT

    /** 模型 / 预设等结果的元信息。 */
    data class Prompt(val system: String, val user: String)

    /** 一次总结调用的结果。 */
    sealed class Outcome {
        data class Ok(val summary: String, val fromCache: Boolean, val model: String) : Outcome()
        data class NeedsConfig(val message: String) : Outcome()
        data class Failed(val message: String) : Outcome()
    }

    private data class CallResult(val text: String?, val error: String?)
    private data class OneResult(val text: String?, val error: String?, val fatal: Boolean)

    /**
     * 取正文节选：去掉首尾空白；超过 [maxChars] 只保留前段并标注截断。
     * 纯函数，方便单测与 UI 预览。
     */
    fun sourceSnippet(text: String, maxChars: Int = MAX_SOURCE_CHARS): String {
        val t = text.trim()
        if (maxChars <= 0) return ""
        if (t.length <= maxChars) return t
        return t.substring(0, maxChars) + "\n…（后文已截断）"
    }

    /**
     * 拼系统 / 用户提示词：章节标题 + 预设要求（自定义用用户原文）+ 正文节选。
     */
    fun buildPrompt(
        preset: Preset,
        custom: String,
        chapterTitle: String,
        text: String,
        maxChars: Int = MAX_SOURCE_CHARS,
    ): Prompt {
        val instruction = if (preset == Preset.CUSTOM) custom.trim() else preset.instruction
        val titleLine = chapterTitle.trim().ifEmpty { "（未命名章节）" }
        val body = sourceSnippet(text, maxChars)
        val user = buildString {
            append("章节标题：").append(titleLine).append("\n\n")
            append("要求：").append(instruction).append("\n\n")
            append("章节正文（节选）：\n").append(body)
        }
        return Prompt(SYSTEM_PROMPT, user)
    }

    /**
     * 缓存 key（SHA-256 十六进制）：书 key、章序号、模型、预设 id、自定义要求、正文全文共同决定。
     * 任何一项变了 key 就变 —— 切模型 / 切预设 / 正文更新都会自然重新生成。
     */
    fun cacheKey(
        bookKey: String,
        chapterIndex: Int,
        model: String,
        presetId: String,
        custom: String,
        text: String,
    ): String {
        val md = MessageDigest.getInstance("SHA-256")
        val head = "$bookKey\u0000$chapterIndex\u0000${model.trim()}\u0000${presetId.trim()}\u0000${custom.trim()}\u0000${text.length}\u0000"
        md.update(head.toByteArray(Charsets.UTF_8))
        md.update(text.toByteArray(Charsets.UTF_8))
        return md.digest().joinToString("") { String.format(Locale.ROOT, "%02x", it) }
    }

    /** 缓存目录：`filesDir/summaries`（独立目录，不动 filesDir 下其它数据）。 */
    fun cacheDir(ctx: Context): File = File(ctx.filesDir, DIR_NAME)

    /** 单个缓存文件：`<key>.txt`。 */
    fun cacheFile(ctx: Context, key: String): File = File(cacheDir(ctx), "$key.txt")

    /** 读缓存；不存在 / 空内容 / 读失败返回 null。 */
    fun readCache(ctx: Context, key: String): String? = runCatching {
        val f = cacheFile(ctx, key)
        if (!f.isFile) return null
        f.readText(Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
    }.getOrNull()

    /** 原子写缓存：先写 `<key>.tmp` 再改名覆盖。 */
    fun writeCache(ctx: Context, key: String, summary: String) {
        runCatching {
            val dir = cacheDir(ctx)
            dir.mkdirs()
            val tmp = File(dir, "$key.tmp")
            tmp.writeText(summary.trim(), Charsets.UTF_8)
            val f = cacheFile(ctx, key)
            if (!tmp.renameTo(f)) {
                f.delete()
                tmp.renameTo(f)
            }
        }
    }

    /** 独立计数：返回「篇数 to 总字节」，只统计 `summaries 目录下的 .txt 文件`。 */
    fun cacheStats(ctx: Context): Pair<Int, Long> = runCatching {
        val files = cacheDir(ctx).listFiles { f -> f.isFile && f.name.endsWith(".txt") } ?: emptyArray()
        files.size to files.sumOf { it.length() }
    }.getOrDefault(0 to 0L)

    /** 清空总结缓存：只删 `summaries` 目录下的文件，返回删除的个数。 */
    fun clearCache(ctx: Context): Int = runCatching {
        val files = cacheDir(ctx).listFiles() ?: return 0
        var n = 0
        for (f in files) {
            if (f.isFile && f.delete()) n++
        }
        n
    }.getOrDefault(0)

    /**
     * 生成（或读缓存返回）某一章的 AI 总结。
     *
     * - 未开启云端 LLM / 未配置端点或模型 → [Outcome.NeedsConfig]（带引导文案，不联网）；
     * - 自定义预设但没填要求 → [Outcome.Failed]（提示先填提示词）；
     * - 缓存命中（且 `force = false`）→ 直接返回、不请求；
     * - 全部端点失败 → [Outcome.Failed]（错误文案来自最后一个端点的原因）。
     */
    suspend fun summarize(
        ctx: Context,
        bookKey: String,
        chapterIndex: Int,
        chapterTitle: String,
        text: String,
        preset: Preset = Preset.PLOT,
        custom: String = "",
        force: Boolean = false,
    ): Outcome {
        if (text.isBlank()) return Outcome.Failed("本章正文为空，没法生成总结。")
        val cleanCustom = custom.trim()
        if (preset == Preset.CUSTOM && cleanCustom.isEmpty()) {
            return Outcome.Failed("自定义预设需要先填写提示词。")
        }
        if (!Prefs.cloudLlmOn(ctx)) {
            return Outcome.NeedsConfig(
                "云端 LLM 还没开启：请到 设置 → 翻译 里打开云端 LLM 并配置端点与模型（章节总结复用同一套通道）。"
            )
        }
        val profile = Prefs.activeCloudProfile(ctx)
        val model = profile?.model?.trim().orEmpty().ifEmpty { Prefs.cloudLlmModel(ctx) }
        val url = profile?.url?.trim().orEmpty().ifEmpty { Prefs.cloudLlmUrl(ctx) }
        if (url.isEmpty() || model.isEmpty()) {
            return Outcome.NeedsConfig("云端 LLM 还没配置完整（缺少接口地址或模型名）：请到 设置 → 翻译 → 云端 LLM 里填写。")
        }
        val key = cacheKey(bookKey, chapterIndex, model, preset.id, cleanCustom, text)
        if (!force) {
            readCache(ctx, key)?.let { return Outcome.Ok(it, fromCache = true, model = model) }
        }
        val p = buildPrompt(preset, cleanCustom, chapterTitle, text)
        val res = callCloud(ctx, p.system, p.user, MAX_TOKENS)
        val out = res.text?.trim().orEmpty()
        if (out.isEmpty()) {
            return Outcome.Failed(res.error ?: "生成失败，请稍后重试。")
        }
        writeCache(ctx, key, out)
        return Outcome.Ok(out, fromCache = false, model = model)
    }

    /** 多端点保底调用（顺序 / 熔断复用 [CloudFailover]，与翻译通道一致）。 */
    private suspend fun callCloud(
        ctx: Context,
        system: String,
        user: String,
        maxTokens: Int,
    ): CallResult = withContext(Dispatchers.IO) {
        val profiles = Prefs.cloudProfiles(ctx)
        if (profiles.isEmpty()) return@withContext CallResult(null, "还没有配置云端 LLM 端点")
        val endpoints = profiles.mapIndexed { i, p ->
            CloudFailover.Endpoint(name = p.name, url = p.url, model = p.model, index = i)
        }
        val order = CloudFailover.order(endpoints, Prefs.cloudProfileIndex(ctx))
        var lastError = "云端 LLM 没有可用端点"
        for (ep in order) {
            val prof = profiles.getOrNull(ep.index) ?: continue
            val one = callOnce(prof.url, prof.key, prof.model, system, user, maxTokens)
            if (one.text != null) {
                CloudFailover.onSuccess(ep.id)
                return@withContext CallResult(one.text, null)
            }
            lastError = one.error ?: "请求失败"
            if (one.fatal) CloudFailover.onAuthFailure(ep.id) else CloudFailover.onTransportFailure(ep.id)
        }
        CallResult(null, lastError)
    }

    /** 打单个端点（OpenAI 兼容 chat/completions，非流式）。 */
    private fun callOnce(
        url: String,
        key: String,
        model: String,
        system: String,
        user: String,
        maxTokens: Int,
    ): OneResult {
        val body = CloudLlmRequest.body(
            model = model,
            system = system,
            user = user,
            maxTokens = maxTokens,
            temperature = 0.4,
        )
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(CloudLlmPresets.endpoint(url)).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 5_000
                readTimeout = 60_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                if (key.isNotEmpty()) setRequestProperty("Authorization", "Bearer $key")
            }
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            when {
                code == 401 || code == 403 ->
                    OneResult(null, "云端 LLM 鉴权失败（$code）：请检查 API Key", fatal = true)
                code == 404 ->
                    OneResult(null, "云端 LLM 返回 404：模型名或端点路径不对", fatal = true)
                code !in 200..299 ->
                    OneResult(null, "云端 LLM 返回 $code", fatal = false)
                else -> {
                    val raw = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val content = CloudLlmRequest.extractContent(raw)?.trim().orEmpty()
                    if (content.isEmpty()) OneResult(null, "云端 LLM 响应为空", fatal = false)
                    else OneResult(content, null, fatal = false)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            OneResult(null, "网络不可用或请求失败：${e.javaClass.simpleName}", fatal = false)
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}
