package com.dsh.comic.translate

import android.content.Context
import org.json.JSONObject

/**
 * 内置通用术语表（汉化组口径）。
 *
 * ## 数据在哪
 * `assets/glossary/default.json` —— **单一份可传递的文件**：改术语只改它，
 * 不用碰 Kotlin。格式与书级术语表同族（`entries[{ja,zh,type,note}]`），
 * 因此应用里的「导出术语表」产物可以直接分享/导入。
 *
 * ## 为什么只收名词
 * 掩码是**字面替换**，不认词形变化。收「ありがとう」会把
 * 「ありがとうございます」切成「<占位符>ございます」；收「パン」会把
 * 「パンツ」切成「<占位符>ツ」。所以这里只收**不常和其他词黏在一起**的名词。
 *
 * ## 与书级术语表的关系
 * 书级文件里的同名词条**优先**（用户手改的译法永远赢）；书级文件里
 * `zh` 留空的同名词条表示「停用这条内置术语」。
 *
 * 改 JSON 里的条目必须把里面的 `version` +1 —— 它会进翻译缓存键，
 * 否则旧译文不会重翻，用户看到的还是旧译法。
 */
object DefaultGlossary {

    const val ASSET = "glossary/default.json"

    /** 资产读不到时的兜底版本（0 表示"没有内置表"）。 */
    private const val FALLBACK_VERSION = 0

    /** 一次解析结果。 */
    data class Loaded(
        val version: Int,
        val name: String,
        val entries: List<GlossaryEntry>,
    ) {
        val byJa: Map<String, GlossaryEntry> = entries.associateBy { it.ja }
    }

    private val empty = Loaded(FALLBACK_VERSION, "", emptyList())

    @Volatile
    private var cache: Loaded? = null

    /** 进程内缓存：assets 解析一次就够（翻译热路径会反复取版本号）。 */
    fun load(ctx: Context): Loaded {
        cache?.let { return it }
        synchronized(this) {
            cache?.let { return it }
            val parsed = runCatching {
                ctx.assets.open(ASSET).bufferedReader().use { parse(it.readText()) }
            }.getOrDefault(empty)
            // 空表不缓存：assets 出问题时下次调用还能重试
            if (parsed.entries.isNotEmpty()) cache = parsed
            return parsed
        }
    }

    /**
     * 解析 JSON（纯函数，单测直接用）。
     *
     * 容错口径：条目字段缺失/留空就跳过那一条，**不整表失败** ——
     * 用户手写/第三方分享的文件经常多一个逗号少一个字段。
     */
    fun parse(json: String): Loaded {
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return empty
        val arr = obj.optJSONArray("entries") ?: return empty
        val out = ArrayList<GlossaryEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val e = arr.optJSONObject(i) ?: continue
            val ja = e.optString("ja").trim()
            val zh = e.optString("zh").trim()
            if (ja.isEmpty() || zh.isEmpty()) continue
            out += GlossaryEntry(
                ja = ja,
                zh = zh,
                type = runCatching { TermType.valueOf(e.optString("type", "TERM")) }
                    .getOrDefault(TermType.TERM),
                note = e.optString("note", ""),
            )
        }
        // 长词优先：与 TermMasker 一致，避免「騎士団」被「騎士」先切碎
        return Loaded(
            version = obj.optInt("version", FALLBACK_VERSION).coerceAtLeast(0),
            name = obj.optString("name", ""),
            entries = out.distinctBy { it.ja }.sortedByDescending { it.ja.length },
        )
    }

    fun entries(ctx: Context): List<GlossaryEntry> = load(ctx).entries

    fun version(ctx: Context): Int = load(ctx).version

    /** 仅供测试：清掉进程内缓存。 */
    internal fun resetForTest() {
        synchronized(this) { cache = null }
    }
}
