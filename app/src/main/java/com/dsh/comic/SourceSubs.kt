package com.dsh.comic

import android.content.Context
import com.dsh.comic.source.Json

/**
 * 源仓库**订阅表**：`仓库标识 → 已应用的 ruleVersion`，存 Prefs。
 *
 * 用途是「增量更新」：`检查更新` 时只拉 `meta` 比版本（几 KB），
 * 只有远端版本更大时才去拉全量 store。
 *
 * ⚠ 本类直接读写 `comic_reader` SP；确切全局键须登记 `Backup.ALL_GLOBAL_PREFS_KEYS`，
 * 由 `BackupSnapshotKeysTest` 双向核对。
 */
object SourceSubs {

    /**
     * ⚠ 键名别图省事复用 `subscribed_sources`——那个键在**旧版本**里被 RSS 订阅
     * 存成了 `StringSet`，再往同键读 String 会直接
     * `ClassCastException: HashSet cannot be cast to String`（实测崩在打开订阅对话框）。
     */
    private const val KEY = "source_repo_subs_v1"

    /** 已订阅仓库 → 本地已应用版本。 */
    fun all(ctx: Context): LinkedHashMap<String, Long> {
        val raw = runCatching {
            ctx.getSharedPreferences("comic_reader", Context.MODE_PRIVATE)
                .getString(KEY, null)
        }.getOrNull() ?: return LinkedHashMap()
        val m = runCatching { Json.decode(raw) }.getOrNull() as? Map<*, *> ?: return LinkedHashMap()
        val out = LinkedHashMap<String, Long>()
        m.forEach { (k, v) ->
            val key = k?.toString() ?: return@forEach
            out[key] = parseVersion(v)
        }
        return out
    }

    fun set(ctx: Context, repo: String, version: Long) {
        val m = all(ctx)
        m[repo] = version
        save(ctx, m)
    }

    fun remove(ctx: Context, repo: String) {
        val m = all(ctx)
        m.remove(repo)
        save(ctx, m)
    }

    private fun save(ctx: Context, m: Map<String, Long>) {
        val payload = m.entries.joinToString(",") { (k, v) ->
            "\"${escape(k)}\":$v"
        }
        ctx.getSharedPreferences("comic_reader", Context.MODE_PRIVATE)
            .edit().putString(KEY, "{$payload}").apply()
    }

    /**
     * 版本值 coercion：`Number` 原样取 long；数字串解析，失败/空串/非数字 → 0；
     * 其余类型（Boolean/List/Map/null 等）→ 0。与旧 `when` 分支口径逐字符一致。
     */
    internal fun parseVersion(raw: Any?): Long = when (raw) {
        is Number -> raw.toLong()
        is String -> raw.toLongOrNull() ?: 0L
        else -> 0L
    }

    /** 订阅表载荷键转义：先转义反斜杠，再转义双引号（与手写 JSON 字符串口径一致）。 */
    internal fun escape(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"")
}
