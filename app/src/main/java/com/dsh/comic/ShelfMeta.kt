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
 * 合集要能标在这些书上，就不能挂在缓存条目上；
 * 2. 缓存清理只该动缓存索引，不该顺手把用户的合集分组清掉——两者生命周期不同。
 *
 * 存储：`files/shelf_meta.json`，键是 `Comic.key`。
 *
 * ⚠ **`Comic.key` 并不总是稳定的**（更正）：扫描态是 SAF documentId
 * （`primary:Comics/x.cbz`），而缓存态（`ComicCache.toComic`）是 `<md5>.cbz`。
 * 所以同一本书在"缓存/删副本"前后 key 会变 —— 已有 [mergeKeys] 在两态之间搬运，
 * 调用方在 key 发生切换的路径上（`ComicCache.import` / 删除离线副本）必须调用它。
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
        /** 置顶：任何排序下都排在最前。用户意图，随备份走。 */
        val pinned: Boolean = false,
    ) {
        /**
         * 这条元数据值不值得占一条存储。⚠ 这个判空原来在 [put]/[assign]/[setTags]/
         * [setPrivate] 里各写了一遍 —— 加 [pinned] 字段时必须全部同步，
         * 所以收拢成这一个属性，调用方一律用它（Codec 因容错职责仍自持一份，
         * 两边字段清单要保持一致）。
         */
        val isMeaningful: Boolean
            get() = collection.isNotEmpty() || tags.isNotEmpty() || title.isNotEmpty() ||
                author.isNotEmpty() || privateBook || pinned
    }

    private fun file(ctx: Context) = File(ctx.filesDir, FILE)

    /**
     * 解析结果的内存缓存（按文件绝对路径 → 该文件的 mtime+size 与解析结果）。
     *
     * 原来 [get] 直接走 [all]，而 `all` **每次都要读整个
     * `shelf_meta.json` 并从 JSON 解析一遍**。调用方却是热路径：
     * `LibraryActivity.matches`（书架搜索）每敲一个键就对每本书调一次，
     * 一个 500 本的书架 × 一次 3 字符的输入 = 1500 次「读文件 + 全量解析」，
     * 全部落在主线程 → 搜索框明显卡顿。
     * 缓存用 (mtime, size) 做校验键：任何一次写入都会改文件，于是自动失效，
     * 不必再手动维护失效点（也避免漏掉某个写入口）。
     */
    private var cacheKey: String? = null
    private var cacheValue: Map<String, Meta> = emptyMap()

    /**
     * 上一次做指纹检查的时刻。
     *
     * **指纹检查本身也是成本**，而且被书架放大了。
     * 书架 `onBindViewHolder` 一格就要读三个 store —— 书名（[get] → [all]）、
     * 私密（[isPrivate] → [get] → [all]）、新书角标（[firstSeen]），
     * 再加上 `ShelfGhosts.contains` —— 合计**每格 9~12 次 `stat`**
     * （每次 `exists` + `lastModified` + `length`），全落在主线程上；
     * 滚动时每帧 1~3 格。
     *
     * 所以 [all] / [firstSeen] 多了一个 `revalidate` 参数：**默认 true = 老行为**
     * （每次调用都 stat，外部改动立刻可见）；书架 bind 路径显式传 `false`，
     * 在 [STAT_TTL_MS] 窗口内直接吃缓存。见 [STAT_TTL_MS] 的说明。
     */
    @Volatile
    private var checkedAt = 0L

    /**
     * 缓存对应的是**哪个文件**。
     *
     * 节流窗口必须连路径一起判：`ShelfMeta` 是 `object`，缓存是**进程级静态字段**。
     * 只看 `checkedAt` 的话，换了 `filesDir`（设备保护存储 / 单测的沙箱目录）之后
     * 仍会在窗口内命中**上一个目录**的快照 —— 单测里表现为用例互相串味，
     * 真机上如果哪天用了 `createDeviceProtectedStorageContext` 就是读到别人的书架。
     */
    private var cachePath: String? = null

    /**
     * 指纹检查的节流窗口（毫秒）。400ms ≈ 24 帧：滚动期间基本等于"不检查"。
     *
     * 只在调用方**显式传 `revalidate = false`** 时生效（目前只有书架 bind）。
     * 为什么可以省：本进程内的所有写入（[put] / [save] / [noteFirstSeen] /
     * `ShelfGhosts.save`）都是**写完直接更新缓存**的（它们本来就必须这样，
     * 因为 `AtomicWrite` 是 delete + rename，同一毫秒内 mtime/size 可能完全不变）。
     * 所以节流影响的只有"**绕过 API 直接改文件**"这一种情况 —— 那种改动晚 400ms
     * 被发现，对界面没有任何可观察后果。
     */
    private const val STAT_TTL_MS = 400L

    /**
     * @param revalidate `true`（默认）= 每次都用 (mtime, size) 校验文件，外部改动立刻可见。
     * `false` = 在 [STAT_TTL_MS] 窗口内直接返回缓存 —— **只给 UI 的热路径用**
     * （书架 bind），而且仍然会判"缓存是不是这个文件的"。
     */
    @Synchronized
    fun all(ctx: Context, revalidate: Boolean = true): Map<String, Meta> {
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
        val text = runCatching { f.readText() }.getOrNull() ?: return cacheValue
        val parsed = ShelfMetaCodec.decode(text)
        cacheKey = stamp
        cachePath = f.absolutePath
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
        cachePath = f.absolutePath
    }

    fun get(ctx: Context, key: String, revalidate: Boolean = true): Meta =
        all(ctx, revalidate)[key] ?: Meta()
    /** 直接写入一本书的附加信息（刮削改显示标题/标签时用） */
    @Synchronized
    fun put(ctx: Context, key: String, meta: Meta) {
        if (key.isEmpty()) return
        val map = LinkedHashMap(all(ctx))
        if (!meta.isMeaningful) map.remove(key)
        else map[key] = meta
        save(ctx, map)
    }

    /**
     * 把一本书的标签/合集从 [from] 键搬到 [to] 键（两键合并，[from] 之后被删掉）。
     *
     * **书的 key 会在"扫描态"和"缓存态"之间变**（见文件头注释）。
     * 不搬的话，「打标签 → 缓存/删副本」之后这些信息就"消失"了（书还在，分组没了）。
     * 合并规则见 [ShelfMetaMerge]（纯逻辑，已单测）。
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
            if (!next.isMeaningful) map.remove(k) else map[k] = next
        }
        save(ctx, map)
    }

    @Synchronized
    fun setTags(ctx: Context, key: String, tags: List<String>) {
        val map = LinkedHashMap(all(ctx))
        val old = map[key] ?: Meta()
        val next = old.copy(tags = tags.map { it.trim() }.filter { it.isNotEmpty() }.distinct())
        if (!next.isMeaningful) map.remove(key) else map[key] = next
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
            if (!next.isMeaningful) {
                map.remove(key)
            } else {
                map[key] = next
            }
        }
        save(ctx, map)
    }

    fun privateKeys(ctx: Context): Set<String> =
        all(ctx).filterValues { it.privateBook }.keys

    fun isPrivate(ctx: Context, key: String, revalidate: Boolean = true): Boolean =
        get(ctx, key, revalidate).privateBook

    /** 现有合集名（去重 + 自然序）。有书派生 ∪ 手动声明的空合集。 */
    fun collections(ctx: Context): List<String> =
        (all(ctx).values.map { it.collection }.filter { it.isNotEmpty() } + declaredCollections(ctx))
            .distinct()
            .sortedWith { a, b -> NaturalOrder.compare(a, b) }

    /** 合集里的书（`Comic.key` 集合）。 */
    fun keysIn(ctx: Context, collection: String): Set<String> =
        all(ctx).filterValues { it.collection == collection }.keys

    /**
     * 合集名前置校验纯函数（对话框提交前调用，不落盘）。
     *
     * @param existing 现有合集名；@param name 用户输入（内部再 trim）；
     * @param self 正在重命名的合集名，新建传 null。
     * @return 错误文案；null = 通过。重命名到自身名视为通过，调用方不动即可。
     */
    internal fun collectionNameError(existing: List<String>, name: String, self: String? = null): String? {
        val n = name.trim()
        if (n.isEmpty()) return "合集名不能为空"
        if (self != null && n == self) return null
        if (existing.any { it.trim() == n }) return "已有同名合集"
        return null
    }

    /**
     * 重命名合集（空/同名直接忽略；目标名已是另一个合集则拒绝合并）。
     * 书上的引用与手动声明层一起改。返回是否实际改名成功。
     */
    @Synchronized
    fun renameCollection(ctx: Context, from: String, to: String): Boolean {
        val name = to.trim()
        if (from.isEmpty() || name.isEmpty() || from == name) return false
        if (collections(ctx).contains(name)) return false
        val map = LinkedHashMap(all(ctx))
        for ((k, m) in map) if (m.collection == from) map[k] = m.copy(collection = name)
        save(ctx, map)
        // 声明层跟着换名：空合集重命名后才不会"改完就消失"
        if (declaredCollections(ctx).contains(from)) {
            undeclareCollection(ctx, from)
            declareCollection(ctx, name)
        }
        return true
    }

    /** 解散合集（书本身不动，只是不再分组）。声明层一并撤掉。 */
    @Synchronized
    fun deleteCollection(ctx: Context, name: String) {
        if (name.isEmpty()) return
        assign(ctx, keysIn(ctx, name), NO_COLLECTION)
        undeclareCollection(ctx, name)
    }

    /** 全库标签（去重 + 自然序），用于搜索提示。 */
    fun tags(ctx: Context): List<String> =
        all(ctx).values.flatMap { it.tags }.distinct().sortedWith { a, b -> NaturalOrder.compare(a, b) }

    // =================：置顶 / 显示名 / 声明式合集 / 首见时间 =================

    /** 置顶/取消置顶（排序时最优先，见 [ShelfSort]）。 */
    @Synchronized
    fun setPinned(ctx: Context, key: String, pinned: Boolean) {
        if (key.isEmpty()) return
        val map = LinkedHashMap(all(ctx))
        val next = (map[key] ?: Meta()).copy(pinned = pinned)
        if (!next.isMeaningful) map.remove(key) else map[key] = next
        save(ctx, map)
    }

    fun isPinned(ctx: Context, key: String): Boolean = get(ctx, key).pinned

    /** 设置显示标题（长按菜单「重命名」用；空串 = 恢复文件名）。 */
    @Synchronized
    fun setTitle(ctx: Context, key: String, title: String) {
        if (key.isEmpty()) return
        val map = LinkedHashMap(all(ctx))
        val next = (map[key] ?: Meta()).copy(title = title.trim())
        if (!next.isMeaningful) map.remove(key) else map[key] = next
        save(ctx, map)
    }

    // ---- 声明式（可为空的）合集：用户手动建，不依赖任何书已归入 ----
    // 存单独文件 shelf_collections.json（JSONArray<string>）：
    // shelf_meta.json 是"书 → 元数据"映射且随备份走，塞一个无主列表进去
    // 会污染备份格式；空合集是设备本地组织工具，单独放最干净。

    private fun collectionsFile(ctx: Context) = File(ctx.filesDir, "shelf_collections.json")

    /** 用户手动声明的合集名（可能一本都没有）。 */
    fun declaredCollections(ctx: Context): List<String> {
        val f = collectionsFile(ctx)
        if (!f.exists()) return emptyList()
        val arr = runCatching {
            com.dsh.comic.source.Json.decode(f.readText()) as? List<*>
        }.getOrNull() ?: return emptyList()
        return arr.mapNotNull { it?.toString()?.trim() }.filter { it.isNotEmpty() }.distinct()
    }

    @Synchronized
    fun declareCollection(ctx: Context, name: String): Boolean {
        val n = name.trim()
        if (n.isEmpty()) return false
        val cur = declaredCollections(ctx).toMutableSet()
        val added = cur.add(n)
        if (!added) return false
        runCatching { AtomicWrite.write(collectionsFile(ctx), org.json.JSONArray(cur).toString()) }
        return true
    }

    @Synchronized
    private fun undeclareCollection(ctx: Context, name: String) {
        val cur = declaredCollections(ctx).toMutableSet()
        if (cur.remove(name)) {
            runCatching { AtomicWrite.write(collectionsFile(ctx), org.json.JSONArray(cur).toString()) }
        }
    }

    // ---- 首见时间（「加入时间」排序的数据源） ----
    // Comic 没有时间戳字段（扫描态拿不到 addedAt），所以第一次在书架上见到
    // 某个 key 时记一笔。设备本地辅助数据（换机后从现在重新起算），不进备份，
    // 也不塞进 shelf_meta.json（否则每本书都得占一条元数据，纯为排序膨胀存储）。

    private fun seenFile(ctx: Context) = File(ctx.filesDir, "shelf_seen.json")

    /**
     * 「首次见到这本书」的时间戳缓存（与 [all] 的缓存同一个套路，但**另一个文件**）。
     *
     * `firstSeen` 原来每次调用都 `readText` + JSON 解析，而它的调用方
     * 是书架 bind 里的 `isNewOf = { c -> ... ShelfMeta.firstSeen(this)[c.key] ... }`。
     * 虽然 `Prefs.lastPage(...) <= 0` 是短路，但**刚导入一整个书库时每一本都是"没读过"**，
     * 于是 500 本书 = 500 次「读文件 + 全量解析」，全在主线程的 onBindViewHolder 里。
     *
     * [all] 早在 就加了缓存，这里漏了 —— 同一个问题漏了第二个文件。
     */
    private var seenCacheKey: String? = null
    private var seenCacheValue: Map<String, Long> = emptyMap()

    /** 同 [checkedAt]：首见时间表也支持 `revalidate = false`（书架 bind 路径用）。 */
    @Volatile
    private var seenCheckedAt = 0L

    /** 同 [cachePath]：节流窗口必须连文件路径一起判，否则换了目录仍会命中旧快照。 */
    private var seenCachePath: String? = null

    @Synchronized
    fun firstSeen(ctx: Context, revalidate: Boolean = true): Map<String, Long> {
        val f = seenFile(ctx)
        val now = System.currentTimeMillis()
        if (!revalidate && seenCacheKey != null && seenCachePath == f.absolutePath &&
            now - seenCheckedAt < STAT_TTL_MS
        ) {
            return seenCacheValue
        }
        seenCheckedAt = now
        if (!f.exists()) {
            seenCacheKey = null; seenCachePath = null; seenCacheValue = emptyMap()
            return emptyMap()
        }
        val stamp = "${f.absolutePath}|${f.lastModified()}|${f.length()}"
        if (stamp == seenCacheKey) return seenCacheValue
        val root = runCatching {
            com.dsh.comic.source.Json.decode(f.readText()) as? Map<*, *>
        }.getOrNull()
        if (root == null) {
            seenCacheKey = stamp; seenCachePath = f.absolutePath
            seenCacheValue = emptyMap(); return emptyMap()
        }
        val out = HashMap<String, Long>()
        for ((k, v) in root) {
            val key = k?.toString() ?: continue
            val ts = (v as? Number)?.toLong() ?: continue
            if (key.isNotEmpty() && ts > 0) out[key] = ts
        }
        seenCacheKey = stamp
        seenCachePath = f.absolutePath
        seenCacheValue = out
        return out
    }

    /** 给首次见到的 key 记时间戳；返回这次新记了几个（0 = 全都见过）。 */
    @Synchronized
    fun noteFirstSeen(ctx: Context, keys: Collection<String>): Int {
        val known = firstSeen(ctx).toMutableMap()
        var added = 0
        val now = System.currentTimeMillis()
        for (k in keys) {
            if (k.isEmpty() || known.containsKey(k)) continue
            known[k] = now
            added++
        }
        if (added > 0) {
            val obj = org.json.JSONObject()
            for ((k, ts) in known) obj.put(k, ts)
            runCatching { AtomicWrite.write(seenFile(ctx), obj.toString()) }
            // 写完同步缓存（AtomicWrite 是 delete+rename，mtime/size 可能不变）
            seenCacheValue = known
            val f = seenFile(ctx)
            seenCacheKey = "${f.absolutePath}|${f.lastModified()}|${f.length()}"
            seenCachePath = f.absolutePath
        }
        return added
    }
}
