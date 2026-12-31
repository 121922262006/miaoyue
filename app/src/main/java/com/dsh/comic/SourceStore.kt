package com.dsh.comic

import android.content.Context
import com.dsh.comic.source.ComicSource
import com.dsh.comic.source.Json
import java.io.File

/**
 * 用户的「在线漫画书源」仓库（`filesDir/sources.json`）。
 *
 * ## 纪律（别破坏）
 * 只存**用户自己导入**的源：**不预置、不分发**任何社区源快照
 * （喵阅
 * 只提供**引擎**，不预置任何指向盗版站的源规则）。
 *
 * 存储格式与 [ComicCache] 的索引一致：`{"version":1,"sources":[...]}`，
 * 每个源用 [ComicSource.toJson] 落盘，读回走 [ComicSource.fromJson]（未知键不丢）。
 */
object SourceStore {

    /**
     * 内存缓存：483 条源的 JSON 有 ~5 MB，每次 `list` 都重新解析会让
     * 设置页/书源页明显卡顿。所有写路径都会刷新它。
     */
    @Volatile
    private var cache: List<ComicSource>? = null

    private fun file(ctx: Context): File = File(ctx.filesDir, "sources.json")

    @Synchronized
    fun list(ctx: Context): List<ComicSource> {
        cache?.let { return it }
        val parsed = readFromDisk(ctx)
        cache = parsed
        return parsed
    }

    private fun readFromDisk(ctx: Context): List<ComicSource> {
        val f = file(ctx)
        if (!f.exists()) return emptyList()
        val root = runCatching { Json.decode(f.readText()) }.getOrNull() as? Map<*, *> ?: return emptyList()
        val arr = root["sources"] as? List<*> ?: return emptyList()
        return arr.mapNotNull { raw ->
            val m = raw as? Map<*, *> ?: return@mapNotNull null
            runCatching { ComicSource.fromJson(m.toStrMap()) }.getOrNull()
        }
    }

    @Synchronized
    fun save(ctx: Context, list: List<ComicSource>) {
        val payload = mapOf<String, Any>(
            "version" to 1,
            "sources" to list.map { it.toJson() },
        )
        runCatching { AtomicWrite.write(file(ctx), Json.encode(payload)) }
        cache = list
    }

    /** 导入结果统计（R39：新增 / 更新 / 跳过 三态，供统一导入结果一行展示）。 */
    data class AddReport(val added: Int, val updated: Int, val skipped: Int)

    /** 新增（按 id 去重：重复导入 = 覆盖更新，不会堆重复源）。 */
    @Synchronized
    fun add(ctx: Context, incoming: List<ComicSource>): Int = addWithReport(ctx, incoming).added

    /**
     * 带统计的导入：同 id 且规则/名称/请求头都没变 → 跳过（不写盘）；有变化 → 合并更新（保留用户开关/锁定/体检状态）。
     */
    @Synchronized
    fun addWithReport(ctx: Context, incoming: List<ComicSource>): AddReport {
        if (incoming.isEmpty()) return AddReport(0, 0, 0)
        val cur = list(ctx).toMutableList()
        var added = 0
        var updated = 0
        var skipped = 0
        for (s in incoming) {
            if (s.id.isEmpty()) { skipped++; continue }
            val idx = cur.indexOfFirst { it.id == s.id }
            if (idx >= 0) {
                val old = cur[idx]
                if (sameRuleContent(old, s)) {
                    skipped++
                } else {
                    cur[idx] = mergeExisting(old, s)
                    updated++
                }
            } else {
                cur.add(s)
                added++
            }
        }
        if (added > 0 || updated > 0) save(ctx, cur)
        return AddReport(added, updated, skipped)
    }

    /** 只比较会影响抓取行为的字段（不比较健康/锁定等本地状态）。 */
    internal fun sameRuleContent(a: ComicSource, b: ComicSource): Boolean =
        a.id == b.id && a.name == b.name && a.group == b.group && a.icon == b.icon &&
            a.url == b.url && a.comment == b.comment && a.headers == b.headers &&
            a.mirrors == b.mirrors && a.rules.toJson() == b.rules.toJson()

    /**
     * 覆盖已存在源时保留用户设置与体检状态；`incoming` 作为规则/名称载体被就地并入后返回。
     *
     * 保留白名单与 [add] 口径一致：启用开关、失败计数、最近错误/失败/成功时间、锁定，
     * 以及体检分 `healthScore` / 总档 `healthTotal` / 体检时间 `healthCheckedAt` ——
     * 重新导入不能把历史体检分清零成 incoming 默认 0。
     *
     * **必须一并保留 `locked`**：`locked` 是用户主动设的"防误删"保护（书源列表显示 🔒、
     * 批量删除跳过、单个删除被拦下）。重新导入时 `incoming` 是全新解析对象，`locked`
     * 默认 false；白名单漏了它，就会"更新一次订阅 = 所有锁全掉"，下次批量删除把用户
     * 特意保护的源删掉（数据丢失）。
     */
    internal fun mergeExisting(old: ComicSource, incoming: ComicSource): ComicSource {
        incoming.enabled = old.enabled
        incoming.failCount = old.failCount
        incoming.lastError = old.lastError
        incoming.lastFailedAt = old.lastFailedAt
        incoming.lastOkAt = old.lastOkAt
        incoming.locked = old.locked
        incoming.healthScore = old.healthScore
        incoming.healthTotal = old.healthTotal
        incoming.healthCheckedAt = old.healthCheckedAt
        // R60 / B-03：镜像列表随规则更新（新导入没带就保留旧的），钉住与最近可用镜像始终保留本地选择
        if (incoming.mirrors.isEmpty()) incoming.mirrors = old.mirrors
        if (old.pinnedMirror.isNotEmpty()) incoming.pinnedMirror = old.pinnedMirror
        if (old.lastMirror.isNotEmpty()) incoming.lastMirror = old.lastMirror
        return incoming
    }

    @Synchronized
    fun remove(ctx: Context, id: String) {
        save(ctx, list(ctx).filterNot { it.id == id })
    }

    @Synchronized
    fun setEnabled(ctx: Context, id: String, enabled: Boolean) {
        save(ctx, list(ctx).map { if (it.id == id) it.apply { this.enabled = enabled } else it })
    }

    /** 记录一次源健康回报（供后续「失效源一键禁用」用）。 */
    @Synchronized
    fun reportHealth(ctx: Context, id: String, ok: Boolean, error: String = "") {
        reportHealthBatch(ctx, listOf(Triple(id, ok, error)))
    }

    /**
     * 批量健康回报：**一次**读-改-写。
     *
     * ⚠ 别在并发搜索里逐条调 [reportHealth]：那是「读全量 → 改一条 → 写全量」，
     * 483 个源并发跑会变成 O(n²) 磁盘 IO，而且读改写相互覆盖会丢结果。
     */
    @Synchronized
    fun reportHealthBatch(ctx: Context, results: List<Triple<String, Boolean, String>>) {
        if (results.isEmpty()) return
        val now = System.currentTimeMillis()
        val byId = results.groupBy({ it.first }, { it })
        save(
            ctx,
            list(ctx).map { s ->
                val hits = byId[s.id] ?: return@map s
                val last = hits.last()
                applyHealthReport(s, last.second, last.third, now)
                s
            }
        )
    }

    /** 单条健康回报落到源上（纯状态更新，不碰存储；由批量方法委托）。 */
    internal fun applyHealthReport(s: ComicSource, ok: Boolean, error: String, now: Long) {
        // 同一源在一次批次里多次回报时，按「最后一次」定状态
        if (ok) {
            s.lastOkAt = now
            s.lastError = ""
            s.failCount = 0
        } else {
            s.lastFailedAt = now
            s.lastError = error
            s.failCount += 1
        }
    }

    /** 批量启用/禁用（体检后一键收拾失效源）。 */
    @Synchronized
    fun setEnabledMany(ctx: Context, ids: Set<String>, enabled: Boolean) {
        if (ids.isEmpty()) return
        save(ctx, list(ctx).map { if (it.id in ids) it.apply { this.enabled = enabled } else it })
    }

    /** 锁定/解锁（锁定的源不会被误删）。 */
    @Synchronized
    fun setLocked(ctx: Context, id: String, locked: Boolean) {
        save(ctx, list(ctx).map { if (it.id == id) it.apply { this.locked = locked } else it })
    }

    /** R60 / B-03：写镜像列表与手动钉住（pinned 为空 = 自动）。 */
    @Synchronized
    fun setMirrors(ctx: Context, id: String, mirrors: List<String>, pinned: String) {
        val cleaned = ArrayList<String>()
        for (m in mirrors) {
            val n = com.dsh.comic.source.MirrorFailover.normalizeBase(m)
            if (n.isNotEmpty() && n !in cleaned) cleaned.add(n)
        }
        val pin = com.dsh.comic.source.MirrorFailover.normalizeBase(pinned)
        save(ctx, list(ctx).map {
            if (it.id == id) it.apply {
                this.mirrors = cleaned
                this.pinnedMirror = pin
                if (pin.isNotEmpty()) this.lastMirror = ""
            } else it
        })
    }

    /** R60 / B-03：记录最近可用的非主域镜像（空 = 主域可用，清掉旧镜像记忆）。 */
    @Synchronized
    fun recordLastMirror(ctx: Context, id: String, base: String) {
        val b = com.dsh.comic.source.MirrorFailover.normalizeBase(base)
        save(ctx, list(ctx).map {
            if (it.id == id && it.lastMirror != b) it.apply { lastMirror = b } else it
        })
    }

    /**
     * 导出源为 JSON 文本（单个或全部）。
     *
     * ⚠ 合规：导出的**只能是用户自己导入/订阅进来的源**，App 不内置也不代发；
     * 分享功能因此只做「把自己设备上的源导出成文本/文件」，不做任何源商店或托管。
     */
    fun exportJson(@Suppress("UNUSED_PARAMETER") ctx: Context, sources: List<ComicSource>): String {
        val payload = mapOf<String, Any>(
            "version" to 1,
            "exportedAt" to System.currentTimeMillis(),
            "sources" to sources.map { it.toJson() },
        )
        return Json.encode(payload)
    }

    /** 一次体检的结论。 */
    data class ProbeReport(
        val id: String,
        val score: Int,
        val total: Int,
        val note: String,
    )

    /**
     * 批量写回体检结果：一次读-改-写，顺带维护成功/失败计数与最近时间。
     * 与 [reportHealthBatch] 一样，别在并发流程里逐条调用。
     */
    @Synchronized
    fun reportProbeBatch(ctx: Context, reports: List<ProbeReport>) {
        if (reports.isEmpty()) return
        val now = System.currentTimeMillis()
        val byId = reports.groupBy { it.id }
        save(
            ctx,
            list(ctx).map { s ->
                val hits = byId[s.id] ?: return@map s
                val last = hits.last()
                applyProbeReport(s, last.score, last.total, last.note, now)
                s
            }
        )
    }

    /**
     * 单条体检结论落到源上（纯状态更新，不碰存储；由批量方法委托）。
     *
     * 口径（产品确认）：部分成功（`0 < score < total`）不算健康通过——
     * 保留历史 `failCount`（不清零、不累加），不写 `lastOkAt`（不记为最近成功），
     * 错误提示留 `note`；仅全成功清零 `failCount`、写 `lastOkAt` 并清空 `lastError`；
     * 全失败（`score == 0`）累加 `failCount`、写 `lastFailedAt` 与 `note`。
     */
    internal fun applyProbeReport(s: ComicSource, score: Int, total: Int, note: String, now: Long) {
        s.healthScore = score
        s.healthTotal = total
        s.healthCheckedAt = now
        when {
            score <= 0 -> {
                s.lastFailedAt = now
                s.lastError = note
                s.failCount += 1
            }
            score >= total -> {
                s.lastOkAt = now
                s.lastError = ""
                s.failCount = 0
            }
            else -> {
                // 半成功：历史失败计数原样保留，不记最近成功，仅留 note
                s.lastError = note
            }
        }
    }

    fun enabled(ctx: Context): List<ComicSource> = list(ctx).filter { it.enabled }

    /**
     * 解析导入文本，接受这些形态：
     * - 单个嵌套源 `{"id":..,"rules":{...}}`
     * - 平铺源 `{"bookSourceName":..,"ruleSearchUrl":..}`
     * - 数组 `[ {...}, {...} ]`
     * - 仓库快照 `{"sources":[ ... ]}`
     */
    fun parseImport(text: String): List<ComicSource> {
        val v = runCatching { Json.decode(text) }.getOrNull() ?: return emptyList()
        val out = mutableListOf<ComicSource>()

        fun one(m: Map<*, *>) {
            val j = m.toStrMap()
            val nested = j["rules"] is Map<*, *>
            val flat = j.keys.any { it.startsWith("rule") || it.startsWith("bookSource") }
            val s = if (nested || !flat) ComicSource.fromJson(j) else ComicSource.fromFlatJson(j)
            if (s.id.isEmpty()) return
            val usable = s.rules.searchUrl.isNotEmpty() || s.rules.findUrl.isNotEmpty() ||
                s.rules.searchList.isNotEmpty() || s.rules.findList.isNotEmpty()
            if (usable) out.add(s)
        }

        when (v) {
            is List<*> -> v.forEach { (it as? Map<*, *>)?.let(::one) }
            is Map<*, *> -> {
                val sources = v["sources"]
                if (sources is List<*>) sources.forEach { (it as? Map<*, *>)?.let(::one) }
                else one(v)
            }
        }
        return out
    }

    /** R40：记住最近成功导入的远程地址（最多 5 条，仅本机 SharedPreferences，不进备份）。 */
    private const val RECENT_PREFS = "source_import_recent"
    private const val RECENT_KEY = "urls"
    private const val RECENT_MAX = 5

    fun recentImports(ctx: Context): List<String> {
        val raw = ctx.getSharedPreferences(RECENT_PREFS, Context.MODE_PRIVATE).getString(RECENT_KEY, "") ?: ""
        return raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(RECENT_MAX)
    }

    fun rememberImport(ctx: Context, url: String) {
        val u = url.trim()
        if (u.isEmpty()) return
        val next = (listOf(u) + recentImports(ctx)).distinct().take(RECENT_MAX)
        ctx.getSharedPreferences(RECENT_PREFS, Context.MODE_PRIVATE).edit()
            .putString(RECENT_KEY, next.joinToString("\n")).apply()
    }

    private fun Map<*, *>.toStrMap(): Map<String, Any?> =
        entries.associate { (k, v) -> k.toString() to v }
}
