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
        val schema = if (txt == null) SCHEMA_VERSION else runCatching {
            JSONObject(txt).optInt(K_SCHEMA, SCHEMA_VERSION)
        }.getOrDefault(SCHEMA_VERSION)
        // ★ 内置表也在改：它的 version 必须进缓存键，否则内置术语改了旧译文不重翻。
        //   编成 `内置版本 * 100 + 书级 schema`，两者任一变化都会让缓存失效。
        return DefaultGlossary.version(ctx) * 100 + schema
    }

    /**
     * **实际参与翻译**的术语表：内置通用术语 + 本书术语，书级优先。
     *
     * 覆盖规则（三种情况都要能表达，否则用户没法修内置表的错）：
     * 1. 书级里有同名且 zh 非空 → 用书级的译法
     * 2. 书级里有同名但 zh 为空 → **停用**这条内置术语（用户明确不想要）
     * 3. 书级里没有 → 用内置
     */
    fun effective(ctx: android.content.Context, bookKey: String): List<GlossaryEntry> {
        val user = load(ctx, bookKey).associateBy { it.ja }
        val out = LinkedHashMap<String, GlossaryEntry>()
        for (d in DefaultGlossary.entries(ctx)) {
            val u = user[d.ja]
            when {
                u == null -> out[d.ja] = d
                u.zh.isBlank() -> Unit
                else -> out[d.ja] = u
            }
        }
        for (u in user.values) {
            if (u.ja in out) continue
            if (u.zh.isBlank()) continue
            out[u.ja] = u
        }
        return out.values.sortedByDescending { it.ja.length }
    }

    /**
     * 只把**与内置表不同**的条目落盘（外加"停用内置"的空译文条目）。
     *
     * 这样书级文件保持精简，内置表的后续更新也能继续惠及本书 ——
     * 若把整张内置表抄进每本书，内置表以后改了就再也追不上。
     */
    fun saveOverrides(
        ctx: android.content.Context,
        bookKey: String,
        edited: List<GlossaryEntry>,
    ): Boolean {
        val defaults = DefaultGlossary.load(ctx).byJa
        val editedByJa = edited.associateBy { it.ja.trim() }
        val out = ArrayList<GlossaryEntry>(edited.size)
        for (e in edited) {
            val ja = e.ja.trim()
            if (ja.isEmpty()) continue
            val zh = e.zh.trim()
            val d = defaults[ja]
            // 与内置完全一致 → 不落盘（保持"内置表永远最新"）
            if (d != null && d.zh == zh) continue
            out += e.copy(ja = ja, zh = zh)
        }
        // 内置条目被用户删掉 → 落一条空译文当"停用"标记
        for (d in defaults.values) {
            if (!editedByJa.containsKey(d.ja)) {
                out += GlossaryEntry(ja = d.ja, zh = "", type = d.type, note = "停用内置术语")
            }
        }
        return save(ctx, bookKey, out)
    }

    /** 导出成可传递的 JSON（与内置表同格式，能被本应用或他人直接导入）。 */
    fun exportJson(name: String, entries: List<GlossaryEntry>): String {
        val arr = JSONArray()
        for (e in entries.distinctBy { it.ja }.sortedByDescending { it.ja.length }) {
            arr.put(JSONObject().apply {
                put("ja", e.ja)
                put("zh", e.zh)
                put("type", e.type.name)
                if (e.note.isNotBlank()) put("note", e.note)
            })
        }
        return JSONObject().apply {
            put("schemaVersion", SCHEMA_VERSION)
            put("version", SCHEMA_VERSION)
            put("name", name)
            put(K_ENTRIES, arr)
        }.toString(2)
    }

    /** 导入：解析外部文件，同名条目以**导入方**为准（这是用户的显式动作）。 */
    fun importJson(text: String): List<GlossaryEntry> = DefaultGlossary.parse(text).entries

    /**
     * 删掉一条书级覆盖，让该词重新跟随内置译法。
     *
     * 为什么需要：`saveOverrides` 只落"与当时内置不同"的差异，内置表以后改了同名译法，
     * 用户几年前改的那条仍会一直压住新值 —— 而且从界面上看不出"为什么内置更新没生效"。
     * 「跟随内置」提供一条显式退路（按条目删，不是整表清空）。
     *
     * @return 是否确实存在并删掉了这条覆盖
     */
    fun dropOverride(ctx: android.content.Context, bookKey: String, ja: String): Boolean {
        val cur = load(ctx, bookKey)
        if (cur.none { it.ja == ja }) return false
        // 直接 save 而不是 saveOverrides：后者会把"不在列表里的内置条目"当成停用标记，
        // 传一份只剩覆盖项的表进去会把整张内置表停用掉。
        return save(ctx, bookKey, cur.filterNot { it.ja == ja })
    }

    /**
     * 书级表里**已经失效**的条目（纯函数，便于单测）。
     *
     * 失效只有一种：`zh` 为空（"停用内置术语"标记），但内置表里已经没有这个词。
     * 成因是「内置表删词」——比如多义词移出表（`ガチャ`），书级那条停用标记
     * 从此指向一个不存在的词，永远留着，界面上又看不出它已经没有意义。
     *
     * 为什么不顺手清「与内置重复的覆盖」：那类条目表达的是用户**显式选过**的译法，
     * 内置以后改词时它仍应压住新值（除非用户用「跟随内置」主动放弃），删掉等于替用户做主。
     */
    fun staleEntries(book: List<GlossaryEntry>, builtinJa: Set<String>): List<GlossaryEntry> =
        book.filter { it.zh.isBlank() && it.ja !in builtinJa }

    /**
     * 清掉失效条目并落盘，返回清掉的条数（0 = 本来就没有，不写盘）。
     *
     * 与 `dropOverride` 一样走 `save` 而非 `saveOverrides`：后者会把「不在列表里的内置条目」
     * 当成停用标记，传一份过滤后的表进去会把整张内置表停用掉。
     */
    @Synchronized
    fun pruneStale(ctx: android.content.Context, bookKey: String): Int {
        val cur = load(ctx, bookKey)
        if (cur.isEmpty()) return 0
        val builtinJa = runCatching { DefaultGlossary.load(ctx).byJa.keys }
            .getOrDefault(emptySet())
        val stale = staleEntries(cur, builtinJa)
        if (stale.isEmpty()) return 0
        val staleJa = stale.mapTo(HashSet()) { it.ja }
        val keep = cur.filterNot { it.zh.isBlank() && it.ja in staleJa }
        return if (save(ctx, bookKey, keep)) stale.size else 0
    }

    /**
     * 编辑区 → 待保存条目（纯函数，便于单测）。
     *
     * 规则：
     * - 日文空 → 丢弃（半条术语既没法掩码也没法还原）；
     * - 中文非空 → 正常条目；
     * - 中文空且日文命中内置 → 保留为**停用标记**（zh 留空 = 不要这条内置术语）。
     *   界面上提示写着"中文留空 = 停用内置"，以前这里直接把这种行丢掉，
     *   用户按提示操作却什么也没发生（真机审查发现的死路）。
     * - 中文空且不在内置 → 丢弃（书级空条目没有任何意义）。
     */
    fun collectEditable(
        pairs: List<Pair<String, String>>,
        builtinJa: Set<String>,
    ): List<GlossaryEntry> = pairs.mapNotNull { (rawJa, rawZh) ->
        val ja = rawJa.trim()
        val zh = rawZh.trim()
        when {
            ja.isEmpty() -> null
            zh.isNotEmpty() -> GlossaryEntry(ja = ja, zh = zh)
            ja in builtinJa -> GlossaryEntry(ja = ja, zh = "", note = "停用内置术语")
            else -> null
        }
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
