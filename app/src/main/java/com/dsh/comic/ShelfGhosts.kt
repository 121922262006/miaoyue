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

    fun all(ctx: Context): Map<String, Ghost> {
        val f = file(ctx)
        if (!f.exists()) return emptyMap()
        val root = runCatching {
            com.dsh.comic.source.Json.decode(f.readText()) as? Map<*, *>
        }.getOrNull() ?: return emptyMap()
        val g = root["ghosts"] as? Map<*, *> ?: return emptyMap()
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
        return out
    }

    fun get(ctx: Context, key: String): Ghost? = all(ctx)[key]

    fun contains(ctx: Context, key: String): Boolean = all(ctx).containsKey(key)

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
    }
}
