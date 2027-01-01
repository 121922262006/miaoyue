package com.dsh.comic

import com.dsh.comic.source.Json
import org.json.JSONArray
import org.json.JSONObject

/**
 * 跨设备进度同步的**纯逻辑**（P2-⑯）：快照编解码 + 合并策略。
 *
 * 为什么自己定协议而不是抄 koreader-sync：那个协议是为 KOReader 的阅读器状态设计的，
 * 我们需要的只是「哪本书、读到第几页、什么时候读的」，一条 JSON 足够；
 * 而且它要求目标端实现它那套 document hash + 账号体系，对"用你自己的 WebDAV"没有好处。
 *
 * ⚠ 合并策略是这里最容易出错的地方，所以全部抽成纯函数 + 单测：
 * **每本书按「最后阅读时间」取新**（latest-wins），而不是按设备优先级或按页数大小。
 */
object ProgressSync {

    const val VERSION = 1

    /**
     * 进度键 → 人类可读的**兜底标题**（从文件名末段截出来）。
     *
     * 纯函数，独立出来是因为它有**两个调用点**（[SyncEngine.titleResolver] 的兜底、
     * [Conflict.describe] 的兜底），重复写两遍就是"改一处漏一处"的温床
     * —— 第三轮 #1（两条扫描路径判定不一致）/#7（一条写路径原子一条不原子）
     * 都是这个模式。
     *
     * 例：`primary%3AComics%2F浪客剑心.cbz` → `浪客剑心`
     */
    fun fallbackTitle(key: String): String =
        key.substringAfterLast('/').substringBeforeLast('.')

    /** 页码上限：挡住坏数据撑爆显示（正常漫画不会有 100 万页） */
    const val MAX_PAGE = 1_000_000

    /** 容忍的未来时间偏差（设备间时钟不会差太多；超过就认为是错的） */
    const val FUTURE_TOLERANCE_MS = 15 * 60 * 1000L

    data class BookProgress(
        /** 与本地 `Prefs.lastPage` 用同一个键（Comic.key） */
        val key: String,
        val title: String = "",
        val page: Int = 0,
        val total: Int = 0,
        /** 这本书最后一次被阅读的时间戳（毫秒）；合并时比这个 */
        val at: Long = 0L,
    )

    data class Snapshot(
        val deviceId: String,
        val deviceName: String = "",
        val books: List<BookProgress> = emptyList(),
    )

    /** 合并结果：最终该写入本地的进度 + 统计（给 UI 报"合了多少条"） */
    data class MergeResult(
        val books: List<BookProgress>,
        /** 本地更新、远端更旧 → 保留本地 */
        val localKept: Int = 0,
        /** 远端更新 → 采用远端 */
        val remoteWon: Int = 0,
        /** 只有远端有（本机没读过）→ 新增 */
        val remoteOnly: Int = 0,
        /** 因为"时间戳在未来"被忽略的条目数（设备时钟错乱时会 >0） */
        val skippedFuture: Int = 0,
        /**
         * 双方都有、且**读数不一样**的条目（真正意义上的"冲突"）。
         *
         * 以前合并是**完全静默**的 —— 用户在两台设备上读到不同位置，
         * 同步完只会看到"采用远端 3 条"，却不知道**具体是哪几本、被改成了多少页**。
         * 把明细带出来，UI 才能回答"我的进度怎么变了"。
         */
        val conflicts: List<Conflict> = emptyList(),
    )

    /** 一次"同一本书两边读数不同"的冲突记录 */
    data class Conflict(
        val key: String,
        val title: String,
        val localPage: Int,
        val localAt: Long,
        val remotePage: Int,
        val remoteAt: Long,
        /** true = 采用远端，false = 保留本地 */
        val remoteWon: Boolean,
    ) {
        fun describe(): String {
            val t = title.ifEmpty { fallbackTitle(key) }
            return "《$t》本地 $localPage 页 / 远端 $remotePage 页 → ${if (remoteWon) "采用远端" else "保留本地"}"
        }
    }

    fun encode(s: Snapshot): String {
        val arr = JSONArray()
        for (b in s.books) {
            arr.put(
                JSONObject().apply {
                    put("key", b.key)
                    if (b.title.isNotEmpty()) put("title", b.title)
                    put("page", b.page)
                    if (b.total > 0) put("total", b.total)
                    put("at", b.at)
                }
            )
        }
        return JSONObject().apply {
            put("version", VERSION)
            put("deviceId", s.deviceId)
            if (s.deviceName.isNotEmpty()) put("deviceName", s.deviceName)
            put("books", arr)
        }.toString()
    }

    /** 解析；不是我们的快照（缺 version/deviceId 或 JSON 坏了）返回 null。 */
    fun decode(text: String?): Snapshot? {
        if (text.isNullOrBlank()) return null
        val root = runCatching { Json.decode(text) as? Map<*, *> }.getOrNull() ?: return null
        val version = (root["version"] as? Number)?.toInt() ?: return null
        if (version <= 0 || version > VERSION) return null
        val deviceId = root["deviceId"]?.toString()?.takeIf { it.isNotEmpty() } ?: return null
        val books = ArrayList<BookProgress>()
        for (v in (root["books"] as? List<*>) ?: emptyList<Any>()) {
            val m = v as? Map<*, *> ?: continue
            val key = m["key"]?.toString()?.takeIf { it.isNotEmpty() } ?: continue
            books.add(
                BookProgress(
                    key = key,
                    // 远端是**外部数据**：负数会让书架显示"上次读到 第 -4 页"，
                    // 超大值会撑爆显示。在这里就夹住，别让它流进本地存储。
                    title = (m["title"]?.toString().orEmpty()).take(200),
                    page = ((m["page"] as? Number)?.toInt() ?: 0).coerceIn(0, MAX_PAGE),
                    total = ((m["total"] as? Number)?.toInt() ?: 0).coerceIn(0, MAX_PAGE),
                    at = (m["at"] as? Number)?.toLong() ?: 0L,
                )
            )
        }
        return Snapshot(deviceId, root["deviceName"]?.toString().orEmpty(), books)
    }

    /**
     * 合并：本地一份 + 若干远端快照 → 最终结果。
     *
     * 规则（逐条都有单测）：
     * - 同一个 key：`at` 大的赢；时间戳相同保留本地（避免无谓抖动）；
     * - 只在远端有：直接采纳（这样在另一台手机上读的书，这台也能"继续阅读"）；
     * - 只在本地有：保留；
     * - 页数为 0（读过但翻回第 1 页）也算有效状态，不能被"更旧的较大页码"覆盖——
     * 所以比较的**只有 `at`**，绝不能拿 page 比大小。
     */
    fun merge(
        local: List<BookProgress>,
        remotes: List<Snapshot>,
        /** 当前时间：用于挡掉"未来时间戳"。参数化是为了能单测。 */
        now: Long = System.currentTimeMillis(),
    ): MergeResult {
        // 设备时钟错乱（或有人手改时间）会让某条进度带着**未来时间戳**，
        // 于是它永远赢下每一次合并 —— 其它设备的真实阅读位置再也合不进来。
        // 这里直接忽略这种条目（只影响"未来"那些，正常时钟完全不受影响）。
        val maxAllowedAt = now + FUTURE_TOLERANCE_MS
        val byKey = LinkedHashMap<String, BookProgress>()
        var localKept = 0
        var remoteWon = 0
        var remoteOnly = 0
        var skippedFuture = 0
        // 双方都有、且读数不一样的条目（真正意义上的"冲突"）：带出去给 UI 展示
        val conflicts = ArrayList<Conflict>()

        for (b in local) byKey[b.key] = b

        for (snap in remotes) {
            for (r0 in snap.books) {
                if (r0.at > maxAllowedAt) {
                    skippedFuture++
                    continue
                }
                val r = r0
                val cur = byKey[r.key]
                when {
                    cur == null -> {
                        byKey[r.key] = r
                        remoteOnly++
                    }
                    r.at > cur.at -> {
                        // 标题取信息更全的那个，页数取远端的（它是较新的阅读位置）
                        byKey[r.key] = r.copy(title = r.title.ifEmpty { cur.title }, total = if (r.total > 0) r.total else cur.total)
                        remoteWon++
                        if (r.page != cur.page) conflicts.add(
                            Conflict(r.key, r.title.ifEmpty { cur.title }, cur.page, cur.at, r.page, r.at, true)
                        )
                    }
                    else -> {
                        localKept++
                        // R107：本地较新时页码/时间以本地为准，但本机缺失的元信息（标题 / 总页数）
                        // 仍从远端补齐 —— 否则「一边有总量、一边只读过」合并后总量永远回不来
                        val merged = cur.copy(
                            title = cur.title.ifEmpty { r.title },
                            total = if (cur.total > 0) cur.total else r.total,
                        )
                        if (merged != cur) byKey[r.key] = merged
                        if (r.page != cur.page) conflicts.add(
                            Conflict(r.key, cur.title.ifEmpty { r.title }, cur.page, cur.at, r.page, r.at, false)
                        )
                    }
                }
            }
        }
        return MergeResult(
            books = byKey.values.sortedByDescending { it.at },
            localKept = localKept,
            remoteWon = remoteWon,
            remoteOnly = remoteOnly,
            skippedFuture = skippedFuture,
            conflicts = conflicts,
        )
    }
}
