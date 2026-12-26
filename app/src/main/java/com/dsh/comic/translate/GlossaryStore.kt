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

    /**
     * 读路径的进程内快照。
     *
     * [version] 与 [effective] 是**每一页**都要调的（`PageTranslator.translateBatch`
     * 开头取一次版本、一次术语表）。而它们各自要读盘解析，[effective] 还要合并内置表
     * 两千多条并整体排序。一本 200 页的书 = 200 次「读盘 + 解析 + 排序」，术语表在
     * 一次整章翻译里根本不会变，真机上这是每页几十毫秒的固定税。
     *
     * 失效判据：`绝对路径 + mtime + length + 内置表版本 + 文件内容哈希`。写路径
     * （[save]/[dropOverride]/[pruneStale]）都走 `AtomicWrite`（临时文件 + rename），
     * 新文件 mtime 必然变化，不需要在写侧手动清缓存。只留最近一本书的快照：翻译
     * 队列串行，一本跑完换下一本，淘汰旧的正好。
     */
    private class Snap(val stamp: String, val entries: List<GlossaryEntry>)

    @Volatile private var effSnap: Snap? = null

    @Volatile private var verSnap: Pair<String, Long>? = null

    private fun stampOf(f: File): String = "${f.absolutePath}|${f.lastModified()}|${f.length()}"

    /**
     * 术语表**内容版本**，用作翻译缓存键的一部分。
     *
     * 原来这里算的是 `内置版本 * 100 + 文件里的 schemaVersion`。而 `schemaVersion`
     * 是格式版本常量（恒为 1，只有字段结构变了才动），术语内容怎么改它都不变 ——
     * 缓存键里的版本分量是个死数字。后果：用户改一条译法再整章翻译，每一句都命中
     * 旧译文，改动完全没生效。
     *
     * 现在的口径：内置表版本占高 32 位，书级文件内容哈希（完整 32 位 hashCode）占低 32 位，
     * 64 位内拼接、不再做取模截断。改任何一条译法、加/删条目 → 哈希变 → 旧缓存不再命中。
     * 内置版本分量保留：内置表更新时所有书一起失效。
     */
    fun version(ctx: android.content.Context, bookKey: String): Long {
        val f = file(ctx, bookKey)
        // 内置表版本走 `DefaultGlossary.load` 的进程内缓存，取它几乎零成本。
        val builtin = DefaultGlossary.version(ctx)
        val txt = runCatching { f.takeIf { it.exists() }?.readText() }.getOrNull()
        val contentHash = txt?.hashCode() ?: 0
        val stamp = "${stampOf(f)}|$builtin|$contentHash"
        verSnap?.let { if (it.first == stamp) return it.second }
        val v = composeVersion(builtin, contentHash)
        verSnap = stamp to v
        return v
    }

    /**
     * 合成术语版本号：内置表版本占高 32 位，书级内容哈希完整放进低 32 位（无取模）。
     * 纯函数，便于单测钉住「内置表版本 / 书级内容变化 → 版本变化」。
     */
    internal fun composeVersion(builtin: Int, contentHash: Int): Long =
        (builtin.toLong() shl 32) or (contentHash.toLong() and 0xFFFFFFFFL)

    /**
     * **实际参与翻译**的术语表：内置通用术语 + 本书术语，书级优先。
     *
     * 覆盖规则（三种情况都要能表达，否则用户没法修内置表的错）：
     * 1. 书级里有同名且 zh 非空 → 用书级的译法
     * 2. 书级里有同名但 zh 为空 → **停用**这条内置术语（用户明确不想要）
     * 3. 书级里没有 → 用内置
     */
    fun effective(ctx: android.content.Context, bookKey: String): List<GlossaryEntry> {
        val f = file(ctx, bookKey)
        // 失效判据用 [version]：它已经含「内置表版本 + 文件内容哈希」，比单纯的
        // mtime/len 更严（同毫秒同长度不同内容也能分辨），且有进程内缓存。
        val stamp = stampOf(f) + "|" + version(ctx, bookKey)
        effSnap?.let { if (it.stamp == stamp) return it.entries }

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
        val result = out.values.sortedByDescending { it.ja.length }
        effSnap = Snap(stamp, result)
        return result
    }

    /**
     * 只把**与内置表不同**的条目落盘。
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
        // R22：同一 ja 出现多行时以最后一行为准（与 effective() 的 associateBy 口径一致）；
        // 旧写法同时把重复行交给 save() 的 distinctBy，后者留第一条 → 落盘结果与界面/生效表相反。
        val dedup = LinkedHashMap<String, GlossaryEntry>()
        for (e in edited) {
            val ja = e.ja.trim()
            if (ja.isEmpty()) continue
            dedup[ja] = e
        }
        val out = ArrayList<GlossaryEntry>(dedup.size)
        for ((ja, e) in dedup) {
            val zh = e.zh.trim()
            val d = defaults[ja]
            // 与内置完全一致 → 不落盘（保持"内置表永远最新"）
            if (d != null && d.zh == zh) continue
            out += e.copy(ja = ja, zh = zh)
        }
        // 注意：编辑区只加载书级覆盖，内置条目根本不在里面 —— 不能把"没出现在
        // edited 里"当成"用户删掉了"。显式停用仍由编辑区手工加一行「日文原文」、
        // 中文留空表达（`collectEditable` 转成停用标记随 edited 传进来）。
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
     * 界面上提示写着"中文留空 = 停用内置"，以前这里直接把这种行丢掉，
     * 用户按提示操作却什么也没发生（真机审查发现的死路）。
     * - 中文空且不在内置 → 丢弃（书级空条目没有任何意义）。
     */
    fun collectEditable(
        pairs: List<Pair<String, String>>,
        builtinJa: Set<String>,
    ): List<GlossaryEntry> {
        // R22：重复日文以最后一行为准（去重后顺序按首次出现位置），避免带重复项进编辑器/落盘
        val out = LinkedHashMap<String, GlossaryEntry>()
        for ((rawJa, rawZh) in pairs) {
            val ja = rawJa.trim()
            val zh = rawZh.trim()
            when {
                ja.isEmpty() -> Unit
                zh.isNotEmpty() -> out[ja] = GlossaryEntry(ja = ja, zh = zh)
                ja in builtinJa -> out[ja] = GlossaryEntry(ja = ja, zh = "", note = "停用内置术语")
                else -> Unit
            }
        }
        return out.values.toList()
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
     * Unit，调用方无从判断，写盘失败也会提示「已保存」（真机审查发现）。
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
