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
    )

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
                    title = m["title"]?.toString().orEmpty(),
                    page = (m["page"] as? Number)?.toInt() ?: 0,
                    total = (m["total"] as? Number)?.toInt() ?: 0,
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
     *   所以比较的**只有 `at`**，绝不能拿 page 比大小。
     */
    fun merge(local: List<BookProgress>, remotes: List<Snapshot>): MergeResult {
        val byKey = LinkedHashMap<String, BookProgress>()
        var localKept = 0
        var remoteWon = 0
        var remoteOnly = 0

        for (b in local) byKey[b.key] = b

        for (snap in remotes) {
            for (r in snap.books) {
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
                    }
                    else -> localKept++
                }
            }
        }
        return MergeResult(
            books = byKey.values.sortedByDescending { it.at },
            localKept = localKept,
            remoteWon = remoteWon,
            remoteOnly = remoteOnly,
        )
    }
}
