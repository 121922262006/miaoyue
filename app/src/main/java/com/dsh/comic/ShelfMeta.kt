package com.dsh.comic

import android.content.Context
import com.dsh.comic.source.Json
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 书架每本书的「归属信息」：合集 + 标签。
 *
 * 为什么单独存一个文件（而不是塞进 `comics/index.json`）：
 * 1. 书架上的书来自**扫描**（SAF 目录），很多书根本没有离线副本、不在缓存索引里；
 *    合集要能标在这些书上，就不能挂在缓存条目上；
 * 2. 缓存清理只该动缓存索引，不该顺手把用户的合集分组清掉——两者生命周期不同。
 *
 * 存储：`files/shelf_meta.json`，键是 `Comic.key`（documentId，稳定）。
 */
object ShelfMeta {

    private const val FILE = "shelf_meta.json"

    const val NO_COLLECTION = ""

    /**
     * 一本书的附加信息。
     *
     * [title] 是**显示标题**（刮削来的正式中文名）：本地文件名往往又长又乱，
     * 但不该为了好看去改用户的文件，所以只在这里存一个"显示用"的覆盖值。
     */
    data class Meta(
        val collection: String = NO_COLLECTION,
        val tags: List<String> = emptyList(),
        val title: String = "",
        /** 刮削来的作者：只扫描未入库的书没有 ComicInfo 可写，作者只能存这儿 */
        val author: String = "",
    )

    private fun file(ctx: Context) = File(ctx.filesDir, FILE)

    @Synchronized
    fun all(ctx: Context): Map<String, Meta> {
        val f = file(ctx)
        if (!f.exists()) return emptyMap()
        val text = runCatching { f.readText() }.getOrNull() ?: return emptyMap()
        return ShelfMetaCodec.decode(text)
    }

    @Synchronized
    private fun save(ctx: Context, map: Map<String, Meta>) {
        runCatching { AtomicWrite.write(file(ctx), ShelfMetaCodec.encode(map)) }
    }

    fun get(ctx: Context, key: String): Meta = all(ctx)[key] ?: Meta()
    /** 直接写入一本书的附加信息（刮削改显示标题/标签时用） */
    @Synchronized
    fun put(ctx: Context, key: String, meta: Meta) {
        if (key.isEmpty()) return
        val map = LinkedHashMap(all(ctx))
        if (meta.collection.isEmpty() && meta.tags.isEmpty() && meta.title.isEmpty() && meta.author.isEmpty()) map.remove(key)
        else map[key] = meta
        save(ctx, map)
    }

    /** 批量归入合集；[collection] 传空串 = 移出合集。 */
    @Synchronized
    fun assign(ctx: Context, keys: Collection<String>, collection: String) {
        if (keys.isEmpty()) return
        val map = LinkedHashMap(all(ctx))
        for (k in keys) {
            val old = map[k] ?: Meta()
            val next = old.copy(collection = collection)
            if (next.collection.isEmpty() && next.tags.isEmpty()) map.remove(k) else map[k] = next
        }
        save(ctx, map)
    }

    @Synchronized
    fun setTags(ctx: Context, key: String, tags: List<String>) {
        val map = LinkedHashMap(all(ctx))
        val old = map[key] ?: Meta()
        val next = old.copy(tags = tags.map { it.trim() }.filter { it.isNotEmpty() }.distinct())
        if (next.collection.isEmpty() && next.tags.isEmpty()) map.remove(key) else map[key] = next
        save(ctx, map)
    }

    /** 现有合集名（去重 + 自然序）。 */
    fun collections(ctx: Context): List<String> =
        all(ctx).values.map { it.collection }.filter { it.isNotEmpty() }.distinct()
            .sortedWith { a, b -> NaturalOrder.compare(a, b) }

    /** 合集里的书（`Comic.key` 集合）。 */
    fun keysIn(ctx: Context, collection: String): Set<String> =
        all(ctx).filterValues { it.collection == collection }.keys

    /** 重命名合集（空/同名直接忽略）。 */
    @Synchronized
    fun renameCollection(ctx: Context, from: String, to: String) {
        val name = to.trim()
        if (from.isEmpty() || name.isEmpty() || from == name) return
        val map = LinkedHashMap(all(ctx))
        for ((k, m) in map) if (m.collection == from) map[k] = m.copy(collection = name)
        save(ctx, map)
    }

    /** 解散合集（书本身不动，只是不再分组）。 */
    @Synchronized
    fun deleteCollection(ctx: Context, name: String) {
        if (name.isEmpty()) return
        assign(ctx, keysIn(ctx, name), NO_COLLECTION)
    }

    /** 全库标签（去重 + 自然序），用于搜索提示。 */
    fun tags(ctx: Context): List<String> =
        all(ctx).values.flatMap { it.tags }.distinct().sortedWith { a, b -> NaturalOrder.compare(a, b) }
}
