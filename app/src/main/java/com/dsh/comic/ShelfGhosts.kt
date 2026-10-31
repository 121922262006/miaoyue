package com.dsh.comic

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * 书架「收藏位」（2026-10-25）：删掉离线副本后，书**仍然留在书架上**。
 *
 * 背景：`mergeLibrary` 的书架 = 扫描到的书 ∪ 有离线副本的书。对"只有离线副本"
 * 的书（在线下载、原目录已移走、分享接收），删缓存 = 两条来源同时消失 = 书从
 * 书架上蒸发 —— 但用户删缓存常常只是想腾空间，书本身要留着当**收藏/追更目标**
 * （进度、合集、置顶都还在，键不变）。
 *
 * 做法：删副本前把 `ComicCache.Entry` 快照进本文件；`mergeLibrary` 对"活内容
 * （扫描/缓存）里都不存在"的收藏位合成一个书架条目（uri 指向已删除的旧缓存
 * 路径 —— **故意保持键连续**，进度/元数据全按旧键存着）。用户随时可以
 * 「缓存到本地」复活（来源 uri 还在就能重新导入）或「从书架移除」彻底清掉。
 *
 * 为什么不塞进 shelf_meta.json / Backup：收藏位持有的是**书的结构数据**（标题/
 * 页数/来源），语义上更像"书的替身"；单独一个文件让"书 → 元数据"的备份格式
 * 保持纯净（Backup 会单独带上收藏位，见 Backup.kt）。
 */
object ShelfGhosts {

    private const val FILE = "shelf_ghosts.json"
    private const val VERSION = 1

    /**
     * 指纹检查的节流窗口（毫秒）。与 `ShelfMeta.STAT_TTL_MS` **保持同一个值** ——
     * 两者被同一条书架 bind 路径连着调用，窗口不一致只会让"谁先过期"变得难以推理。
     */
    private const val STAT_TTL_MS = 400L

    data class Ghost(
        val id: String,        // = 原缓存条目 id（键连续性的锚点）
        val title: String,
        val kind: String,      // ZIP / PDF / FOLDER / RAR
        val pageCount: Int,
        val bytes: Long,
        val addedAt: Long,
        val originUri: String,
    ) {
        /** 幽灵合成的书架条目：uri 指向旧缓存路径（文件已删，仅作键载体）。 */
        fun toComic(ctx: Context): Comic {
            val dir = File(ctx.filesDir, "comics")
            val ext = when (kind) {
                "PDF" -> ".pdf"
                "FOLDER" -> ""
                "RAR" -> ".cbr"
                else -> ".cbz"
            }
            val f = if (kind == "FOLDER") File(dir, id) else File(dir, id + ext)
            val k = runCatching { Comic.Kind.valueOf(kind) }.getOrDefault(Comic.Kind.ZIP)
            return Comic(android.net.Uri.fromFile(f), title, k, pageCount, bytes)
        }

        /** 收藏位能否"缓存到本地"：来源 uri 得是真实可读的文件/文件夹。 */
        val originOpenable: Boolean
            get() = originUri.startsWith("file://") || originUri.startsWith("content://")
    }

    private fun file(ctx: Context) = File(ctx.filesDir, FILE)

    /**
     * 解析结果的内存缓存（文件路径 + mtime + size → 解析结果）。
     *
     * ★ 2026-10-31：`all()` 原来**每次调用都 `readText()` + JSON 解析一遍**，而它的
     *   调用方是书架最热的路径 —— `LibraryActivity` 传给 `LibraryAdapter` 的
     *   `ghostOf = { c -> ShelfGhosts.contains(this, c.key) }`，**每本书 bind 一次
     *   就把整个 ghosts.json 读一遍、解析一遍**，全在 onBindViewHolder 的主线程上。
     *   500 本的书架滚一屏就是几百次文件读。
     *
     *   这和 2026-10-11 修 [ShelfMeta.all] 是**同一个问题**（那边加了缓存，这边漏了）。
     *
     * 缓存键用 (mtime, size)：任何一次写入都会改文件，自动失效，不必手动维护失效点。
     * 但 [save] 用的是 `AtomicWrite`（delete + rename），**同一毫秒内 mtime/size 可能
     * 完全不变** —— 所以 [save] 写完还要手动把缓存指向新内容，否则紧接着的读会拿到旧快照。
     */
    private var cacheKey: String? = null
    private var cacheValue: Map<String, Ghost> = emptyMap()

    /**
     * 同 `ShelfMeta.checkedAt`：指纹检查本身也要 stat 三次，而书架
     * `onBindViewHolder` 每格都会经 [contains] 走到这里。
     * 只有调用方显式传 `revalidate = false`（书架 bind）时才走节流窗口。
     */
    @Volatile
    private var checkedAt = 0L

    /** 同 `ShelfMeta.cachePath`：节流窗口必须连文件路径一起判（缓存是进程级静态字段）。 */
    private var cachePath: String? = null

    @Synchronized
    fun all(ctx: Context, revalidate: Boolean = true): Map<String, Ghost> {
        val f = file(ctx)
        val now = System.currentTimeMillis()
        if (!revalidate && cacheKey != null && cachePath == f.absolutePath &&
            now - checkedAt < STAT_TTL_MS
        ) {
            return cacheValue
        }
        checkedAt = now
        if (!f.exists()) {
            cacheKey = null; cachePath = null; cacheValue = emptyMap()
            return emptyMap()
        }
        val stamp = "${f.absolutePath}|${f.lastModified()}|${f.length()}"
        if (stamp == cacheKey) return cacheValue
        val root = runCatching {
            com.dsh.comic.source.Json.decode(f.readText()) as? Map<*, *>
        }.getOrNull()
        if (root == null) {
            cacheKey = stamp; cachePath = f.absolutePath
            cacheValue = emptyMap(); return emptyMap()
        }
        val g = root["ghosts"] as? Map<*, *>
        if (g == null) {
            cacheKey = stamp; cachePath = f.absolutePath
            cacheValue = emptyMap(); return emptyMap()
        }
        val out = LinkedHashMap<String, Ghost>()
        for ((k, v) in g) {
            val key = k?.toString() ?: continue
            val m = v as? Map<*, *> ?: continue
            val id = m["id"]?.toString() ?: continue
            if (id.isEmpty()) continue
            out[key] = Ghost(
                id = id,
                title = m["title"]?.toString() ?: "",
                kind = m["kind"]?.toString() ?: "ZIP",
                pageCount = (m["pageCount"] as? Number)?.toInt() ?: 0,
                bytes = (m["bytes"] as? Number)?.toLong() ?: 0L,
                addedAt = (m["addedAt"] as? Number)?.toLong() ?: 0L,
                originUri = m["originUri"]?.toString() ?: "",
            )
        }
        cacheKey = stamp
        cachePath = f.absolutePath
        cacheValue = out
        return out
    }

    fun get(ctx: Context, key: String, revalidate: Boolean = true): Ghost? =
        all(ctx, revalidate)[key]

    fun contains(ctx: Context, key: String, revalidate: Boolean = true): Boolean =
        all(ctx, revalidate).containsKey(key)

    /** 删离线副本前调用：把条目快照成收藏位（幂等，保留最早一次的 addedAt）。 */
    @Synchronized
    fun keepFromEntry(ctx: Context, e: ComicCache.Entry) {
        val map = LinkedHashMap(all(ctx))
        // 键 = 书架键（<id><ext>，见 ComicCache.keyOfEntry）—— 键断了进度/元数据就丢
        val old = map[ComicCache.keyOfEntry(e)]
        if (old == null) {
            map[ComicCache.keyOfEntry(e)] = Ghost(
                id = e.id, title = e.title, kind = e.kind, pageCount = e.pageCount,
                bytes = e.bytes, addedAt = e.addedAt, originUri = e.originUri,
            )
        }
        // 已有快照就不覆盖：旧快照记录的是"第一次收藏"时的原貌
        save(ctx, map)
    }

    /** 从书架移除收藏位（用户显式说这本书不要了）。 */
    @Synchronized
    fun remove(ctx: Context, key: String) {
        val map = LinkedHashMap(all(ctx))
        if (map.remove(key) != null) save(ctx, map)
    }

    /**
     * 备份恢复用：按备份里的**原键**写入收藏位（键 = 阅读进度/元数据的锚点，
     * 换键等于丢进度）。活内容里同键的书存在时无需抑制 —— mergeLibrary
     * 会自动让收藏位给真身让位。
     */
    @Synchronized
    fun restore(ctx: Context, ghost: Ghost, key: String) {
        if (key.isEmpty() || ghost.id.isEmpty()) return
        val map = LinkedHashMap(all(ctx))
        map[key] = ghost
        save(ctx, map)
    }

    @Synchronized
    private fun save(ctx: Context, map: Map<String, Ghost>) {
        val ghosts = JSONObject()
        for ((k, g) in map) {
            ghosts.put(
                k,
                JSONObject().apply {
                    put("id", g.id); put("title", g.title); put("kind", g.kind)
                    put("pageCount", g.pageCount); put("bytes", g.bytes)
                    put("addedAt", g.addedAt); put("originUri", g.originUri)
                }
            )
        }
        runCatching {
            AtomicWrite.write(
                file(ctx),
                JSONObject().apply { put("version", VERSION); put("ghosts", ghosts) }.toString()
            )
        }
        // ★ 写完立刻让缓存指向新内容：AtomicWrite 是 delete + rename，同一毫秒内
        //   mtime/size 可能不变，光靠 (mtime,size) 校验会读到旧快照（同 ShelfMeta.save）。
        //   复制一份：调用方传进来的是可变 map，别让缓存和它共享同一个实例。
        cacheValue = java.util.LinkedHashMap(map)
        val f = file(ctx)
        cacheKey = "${f.absolutePath}|${f.lastModified()}|${f.length()}"
        cachePath = f.absolutePath
    }
}
