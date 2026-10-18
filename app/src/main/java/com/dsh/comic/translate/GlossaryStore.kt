package com.dsh.comic.translate

import com.dsh.comic.AtomicWrite
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 术语表持久化：一本书一份 JSON，落在 `<files>/glossary/<bookKey>.json`。
 *
 * ## 为什么带 schemaVersion
 * 术语表是**人工校正过的资产**（用户会一条条改译法），不能因为以后字段调整
 * 就把用户的劳动成果丢掉。留了版本号就有迁移路径。
 *
 * ## 为什么改前先备份
 * 自动抽取会覆盖条目。万一抽取逻辑出错，用户手改的译法就没了 ——
 * 所以每次写入前把上一版另存 `.bak`，出问题能捞回来。
 */
object GlossaryStore {

    private const val SCHEMA_VERSION = 1
    private const val K_SCHEMA = "schemaVersion"
    private const val K_ENTRIES = "entries"

    private fun dir(ctx: android.content.Context) = File(ctx.filesDir, "glossary")

    fun file(ctx: android.content.Context, bookKey: String): File =
        File(dir(ctx), "${sanitize(bookKey)}.json")

    /** 文件名安全化：书 key 可能来自路径/URL。 */
    private fun sanitize(key: String): String =
        key.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)

    /** 当前术语表版本号，用作翻译缓存键的一部分。 */
    fun version(ctx: android.content.Context, bookKey: String): Int {
        val txt = runCatching { file(ctx, bookKey).takeIf { it.exists() }?.readText() }.getOrNull()
            ?: return SCHEMA_VERSION
        return runCatching { JSONObject(txt).optInt(K_SCHEMA, SCHEMA_VERSION) }
            .getOrDefault(SCHEMA_VERSION)
    }

    fun load(ctx: android.content.Context, bookKey: String): List<GlossaryEntry> {
        val f = file(ctx, bookKey)
        if (!f.exists()) return emptyList()
        val txt = runCatching { f.readText() }.getOrNull() ?: return emptyList()
        return runCatching {
            val obj = JSONObject(txt)
            migrate(obj)
            val arr = obj.optJSONArray(K_ENTRIES) ?: return@runCatching emptyList()
            val out = mutableListOf<GlossaryEntry>()
            for (i in 0 until arr.length()) {
                val e = arr.optJSONObject(i) ?: continue
                val ja = e.optString("ja").trim()
                val zh = e.optString("zh").trim()
                if (ja.isEmpty()) continue
                out += GlossaryEntry(
                    ja = ja,
                    zh = zh,
                    type = runCatching { TermType.valueOf(e.optString("type", "TERM")) }
                        .getOrDefault(TermType.TERM),
                    note = e.optString("note", ""),
                )
            }
            out
        }.getOrDefault(emptyList())
    }

    @Synchronized
    /**
     * 写入术语表。
     *
     * @return 是否真的写成功。**必须回传**：原先内部 `runCatching` 吞掉所有异常且返回
     *         Unit，调用方无从判断，写盘失败也会提示「已保存」（真机审查发现）。
     */
    fun save(ctx: android.content.Context, bookKey: String, entries: List<GlossaryEntry>): Boolean {
        val f = file(ctx, bookKey)
        return runCatching {
            f.parentFile?.mkdirs()
            // 先备份上一版：自动抽取有误时用户手改的译法还能找回
            if (f.exists()) {
                runCatching { f.copyTo(File(f.path + ".bak"), overwrite = true) }
            }
            val arr = JSONArray()
            // 长词优先，掩码时避免被短词先切掉
            for (e in entries.distinctBy { it.ja }.sortedByDescending { it.ja.length }) {
                arr.put(JSONObject().apply {
                    put("ja", e.ja)
                    put("zh", e.zh)
                    put("type", e.type.name)
                    put("note", e.note)
                })
            }
            val obj = JSONObject().apply {
                put(K_SCHEMA, SCHEMA_VERSION)
                put(K_ENTRIES, arr)
            }
            AtomicWrite.write(f, obj.toString())
            true
        }.getOrDefault(false)
    }

    /** 术语表迁移（目前只有 v1；留作后续字段演进的挂载点）。 */
    private fun migrate(obj: JSONObject) {
        val v = obj.optInt(K_SCHEMA, 1)
        if (v <= 1) return
        obj.put(K_SCHEMA, SCHEMA_VERSION)
    }

    /** 把自动抽取的候选合并进已有表（**不动**用户已填的译法）。 */
    fun mergeCandidates(
        current: List<GlossaryEntry>,
        candidates: List<String>,
    ): List<GlossaryEntry> {
        val known = current.associateBy { it.ja }.toMutableMap()
        for (c in candidates) {
            if (!known.containsKey(c)) {
                known[c] = GlossaryEntry(ja = c, zh = "", type = TermType.TERM)
            }
        }
        return known.values.sortedByDescending { it.ja.length }
    }
}
