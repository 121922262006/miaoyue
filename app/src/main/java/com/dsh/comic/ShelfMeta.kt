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
 * 存储：`files/shelf_meta.json`，键是 `Comic.key`。
 *
 * ⚠ **`Comic.key` 并不总是稳定的**（2026-10-11 更正）：扫描态是 SAF documentId
 *   （`primary:Comics/x.cbz`），而缓存态（`ComicCache.toComic`）是 `<md5>.cbz`。
 *   所以同一本书在"缓存/删副本"前后 key 会变 —— 已有 [mergeKeys] 在两态之间搬运，
 *   调用方在 key 发生切换的路径上（`ComicCache.import` / 删除离线副本）必须调用它。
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
        /** 私密库标记：书架默认隐藏，需用户设定的 PIN 解锁后才显示。不是文件加密。 */
        val privateBook: Boolean = false,
    )

    private fun file(ctx: Context) = File(ctx.filesDir, FILE)

    /**
     * 解析结果的内存缓存（按文件绝对路径 → 该文件的 mtime+size 与解析结果）。
     *
     * ★ 2026-10-11：原来 [get] 直接走 [all]，而 `all()` **每次都要读整个
     *   `shelf_meta.json` 并从 JSON 解析一遍**。调用方却是热路径：
     *   `LibraryActivity.matches()`（书架搜索）每敲一个键就对每本书调一次，
     *   一个 500 本的书架 × 一次 3 字符的输入 = 1500 次「读文件 + 全量解析」，
     *   全部落在主线程 → 搜索框明显卡顿。
     *   缓存用 (mtime, size) 做校验键：任何一次写入都会改文件，于是自动失效，
     *   不必再手动维护失效点（也避免漏掉某个写入口）。
     */
    private var cacheKey: String? = null
    private var cacheValue: Map<String, Meta> = emptyMap()

    @Synchronized
    fun all(ctx: Context): Map<String, Meta> {
        val f = file(ctx)
        if (!f.exists()) {
            cacheKey = null; cacheValue = emptyMap()
            return emptyMap()
        }
        val stamp = "${f.absolutePath}|${f.lastModified()}|${f.length()}"
        if (stamp == cacheKey) return cacheValue
        val text = runCatching { f.readText() }.getOrNull() ?: return cacheValue
        val parsed = ShelfMetaCodec.decode(text)
        cacheKey = stamp
        cacheValue = parsed
        return parsed
    }

    /** 整体替换元数据（备份恢复用）；编码/原子写与普通 put 共用。 */
    @Synchronized
    fun replaceAll(ctx: Context, map: Map<String, Meta>) {
        save(ctx, map.filterKeys { it.isNotEmpty() })
    }

    @Synchronized
    private fun save(ctx: Context, map: Map<String, Meta>) {
        runCatching { AtomicWrite.write(file(ctx), ShelfMetaCodec.encode(map)) }
        // 写完立刻让缓存指向新内容 —— 否则同一毫秒内的多次读写会读到旧快照
        // （AtomicWrite 是 `delete + rename`，mtime/size 可能不变）。
        cacheValue = map
        val f = file(ctx)
        cacheKey = "${f.absolutePath}|${f.lastModified()}|${f.length()}"
    }

    fun get(ctx: Context, key: String): Meta = all(ctx)[key] ?: Meta()
    /** 直接写入一本书的附加信息（刮削改显示标题/标签时用） */
    @Synchronized
    fun put(ctx: Context, key: String, meta: Meta) {
        if (key.isEmpty()) return
        val map = LinkedHashMap(all(ctx))
        if (meta.collection.isEmpty() && meta.tags.isEmpty() && meta.title.isEmpty() && meta.author.isEmpty() && !meta.privateBook) map.remove(key)
        else map[key] = meta
        save(ctx, map)
    }

    /**
     * 把一本书的标签/合集从 [from] 键搬到 [to] 键（两键合并，[from] 之后被删掉）。
     *
     * ★ 2026-10-11：**书的 key 会在"扫描态"和"缓存态"之间变**（见文件头注释）。
     *   不搬的话，「打标签 → 缓存/删副本」之后这些信息就"消失"了（书还在，分组没了）。
     *   合并规则见 [ShelfMetaMerge]（纯逻辑，已单测）。
     */
    @Synchronized
    fun mergeKeys(ctx: Context, from: String, to: String): Boolean {
        if (from.isEmpty() || to.isEmpty() || from == to) return false
        val map = LinkedHashMap(all(ctx))
        val src = map[from] ?: return false
        val r = ShelfMetaMerge.decide(src, map[to])
        if (!r.changed) return false
        map.remove(from)
        if (r.merged == null) map.remove(to) else map[to] = r.merged
        save(ctx, map)
        return true
    }

    /** 批量归入合集；[collection] 传空串 = 移出合集。 */
    @Synchronized
    fun assign(ctx: Context, keys: Collection<String>, collection: String) {        if (keys.isEmpty()) return
        val map = LinkedHashMap(all(ctx))
        for (k in keys) {
            val old = map[k] ?: Meta()
            val next = old.copy(collection = collection)
            if (next.collection.isEmpty() && next.tags.isEmpty() && next.title.isEmpty() && next.author.isEmpty() && !next.privateBook) map.remove(k) else map[k] = next
        }
        save(ctx, map)
    }

    @Synchronized
    fun setTags(ctx: Context, key: String, tags: List<String>) {
        val map = LinkedHashMap(all(ctx))
        val old = map[key] ?: Meta()
        val next = old.copy(tags = tags.map { it.trim() }.filter { it.isNotEmpty() }.distinct())
        if (next.collection.isEmpty() && next.tags.isEmpty() && next.title.isEmpty() && next.author.isEmpty() && !next.privateBook) map.remove(key) else map[key] = next
        save(ctx, map)
    }

    /** 批量设定/取消私密标记；移除标记后若元数据全空就清条目。 */
    @Synchronized
    fun setPrivate(ctx: Context, keys: Collection<String>, privateBook: Boolean) {
        if (keys.isEmpty()) return
        val map = LinkedHashMap(all(ctx))
        for (key in keys) {
            if (key.isEmpty()) continue
            val old = map[key] ?: Meta()
            val next = old.copy(privateBook = privateBook)
            if (next.collection.isEmpty() && next.tags.isEmpty() && next.title.isEmpty() && next.author.isEmpty() && !next.privateBook) {
                map.remove(key)
            } else {
                map[key] = next
            }
        }
        save(ctx, map)
    }

    fun privateKeys(ctx: Context): Set<String> =
        all(ctx).filterValues { it.privateBook }.keys

    fun isPrivate(ctx: Context, key: String): Boolean = get(ctx, key).privateBook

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
