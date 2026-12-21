package com.dsh.comic

import android.content.Context
import com.dsh.comic.source.Json
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 「已入库的在线书」登记册（自动登记，不需要用户手动追更）。
 *
 * 与 [Follow] 的区别：
 * - [Follow] 是用户**主动**点「追更」的名单，管的是"我关心的书"；
 * - 这里记的是用户**已经动手抓过章节**的书 —— 他显然在意这本书，于是自动替他盯着新章。
 * 不需要额外操作，下载过一次就在册了。
 *
 * 两个名单**共用同一套检查/通知机制**（[UpdateWorker]），但各有各的开关与间隔：
 * 在线书的更新检查可以比追更更省（默认 24h），也可以整体关掉。
 *
 * 存储沿用「JSON + [AtomicWrite] + 对象级锁」的惯例。
 */
object OnlineBooks {

    private const val FILE = "online_books.json"
    private const val VERSION = 1

    data class Item(
        /** sourceId|bookUrl —— 一本书在登记册里的唯一键 */
        val key: String,
        val sourceId: String,
        val bookUrl: String,
        val title: String,
        val coverUrl: String = "",
        /** 上次见到的章节总数；-1 = 还没检查过（只记基线，不报"更新了全部章"） */
        val lastCount: Int = -1,
        /** 用户在本地已经抓了多少章（纯展示用，随抓章更新） */
        val cachedCount: Int = 0,
        val lastCheckAt: Long = 0L,
        val lastNewAt: Long = 0L,
        /** 累计发现过多少新章 */
        val totalNew: Int = 0,
        /**
         * 每次"发现新章"的时间点（最多 [UpdatePredictor.MAX_LOG] 个）。
         * 智能调度据此学出这本书的更新节奏，没到预测时间就不白跑源站。
         */
        val updateLog: List<Long> = emptyList(),
    ) {
        /** 比上次多出几章（0 = 没有新章；未检查过返回 0）。 */
        fun freshCount(newCount: Int): Int =
            if (lastCount >= 0 && newCount > lastCount) newCount - lastCount else 0

        companion object {
            fun keyOf(sourceId: String, bookUrl: String) = "$sourceId|$bookUrl"
        }
    }

    /** 单轮最多检查多少部（与 [FollowPlan] 一致的理由：WorkManager 单 worker 上限 10 分钟）。 */
    const val MAX_PER_RUN = 25

    private fun file(ctx: Context) = File(ctx.filesDir, FILE)

    @Synchronized
    fun list(ctx: Context): List<Item> {
        val f = file(ctx)
        if (!f.exists()) return emptyList()
        val text = runCatching { f.readText() }.getOrNull() ?: return emptyList()
        return parseList(text)
    }

    /**
     * 解析在线书名单 JSON 纯函数：根对象 `items` 数组逐条归一；坏 JSON / 缺段 / 非对象条目返空。
     * 与落盘路径解耦，便于 JVM 单测容错分支。
     */
    internal fun parseList(json: String): List<Item> {
        val root = runCatching { Json.decode(json) as? Map<*, *> }.getOrNull() ?: return emptyList()
        val arr = root["items"] as? List<*> ?: return emptyList()
        return arr.mapNotNull { (it as? Map<*, *>)?.let(::parseItem) }
    }

    /**
     * 归一单条名单记录；sid/url 缺失或为空返 null（跳过）。数值字段类型错配时兜底默认值
     * （`lastCount=-1`，其余时间/计数为 0），与原 `list` 口径逐字符一致。
     */
    internal fun parseItem(m: Map<*, *>): Item? {
        val sid = m["sourceId"]?.toString() ?: return null
        val url = m["bookUrl"]?.toString() ?: return null
        if (sid.isEmpty() || url.isEmpty()) return null
        return Item(
            key = m["key"]?.toString() ?: Item.keyOf(sid, url),
            sourceId = sid,
            bookUrl = url,
            title = m["title"]?.toString() ?: "",
            coverUrl = m["coverUrl"]?.toString() ?: "",
            lastCount = (m["lastCount"] as? Number)?.toInt() ?: -1,
            cachedCount = (m["cachedCount"] as? Number)?.toInt() ?: 0,
            lastCheckAt = (m["lastCheckAt"] as? Number)?.toLong() ?: 0L,
            lastNewAt = (m["lastNewAt"] as? Number)?.toLong() ?: 0L,
            totalNew = (m["totalNew"] as? Number)?.toInt() ?: 0,
            updateLog = (m["updateLog"] as? List<*>)
                ?.mapNotNull { (it as? Number)?.toLong() }?.sorted() ?: emptyList(),
        )
    }

    @Synchronized
    private fun save(ctx: Context, items: List<Item>) {
        val arr = JSONArray()
        for (i in items) {
            arr.put(
                JSONObject().apply {
                    put("key", i.key); put("sourceId", i.sourceId); put("bookUrl", i.bookUrl)
                    put("title", i.title); put("coverUrl", i.coverUrl)
                    put("lastCount", i.lastCount); put("cachedCount", i.cachedCount)
                    put("lastCheckAt", i.lastCheckAt); put("lastNewAt", i.lastNewAt)
                    put("totalNew", i.totalNew)
                    // 更新日志：JSONArray，空时不写，兼容旧文件读取
                    if (i.updateLog.isNotEmpty()) {
                        put("updateLog", JSONArray().also { a -> i.updateLog.forEach { a.put(it) } })
                    }
                }
            )
        }
        runCatching {
            AtomicWrite.write(
                file(ctx),
                JSONObject().apply { put("version", VERSION); put("items", arr) }.toString()
            )
        }
    }

    /** 合并标题/封面字段：新值为空白（含纯空格）时沿用旧值，避免一次空响应把旧标题清空。纯函数，便于单测。 */
    internal fun mergeField(old: String, new: String): String = new.ifBlank { old }

    @Synchronized
    fun isRegistered(ctx: Context, sourceId: String, bookUrl: String): Boolean =
        list(ctx).any { it.key == Item.keyOf(sourceId, bookUrl) }

    /**
     * 自动登记一本书（幂等）。已有记录只**补齐**缺失的标题/封面（纯空白也算缺失，保留旧值），
     * 并把 cachedCount 抬到不低于现值，绝不覆盖 lastCount（那是基线，丢了就会误报"更新了 N 章"）。
     *
     * @param chapterCount 当前这本书的章节总数；首次登记时作为基线。
     */
    @Synchronized
    fun register(
        ctx: Context,
        sourceId: String,
        bookUrl: String,
        title: String,
        coverUrl: String,
        chapterCount: Int,
        cachedCount: Int = 0,
    ) {
        if (sourceId.isEmpty() || bookUrl.isEmpty()) return
        val key = Item.keyOf(sourceId, bookUrl)
        val cur = list(ctx)
        val old = cur.firstOrNull { it.key == key }
        val merged = if (old == null) {
            Item(
                key = key, sourceId = sourceId, bookUrl = bookUrl, title = title, coverUrl = coverUrl,
                lastCount = chapterCount, cachedCount = cachedCount,
                lastCheckAt = System.currentTimeMillis(),
            )
        } else {
            old.copy(
                title = mergeField(old.title, title),
                coverUrl = mergeField(old.coverUrl, coverUrl),
                cachedCount = maxOf(old.cachedCount, cachedCount),
            )
        }
        save(ctx, cur.filterNot { it.key == key } + merged)
    }

    /** 抓完一章后更新本地已缓存的章节数（只抬不降，避免并发抓章时互相覆盖）。 */
    @Synchronized
    fun setCachedCount(ctx: Context, sourceId: String, bookUrl: String, count: Int) {
        val key = Item.keyOf(sourceId, bookUrl)
        save(
            ctx,
            list(ctx).map { if (it.key == key) it.copy(cachedCount = maxOf(it.cachedCount, count)) else it }
        )
    }

    @Synchronized
    fun remove(ctx: Context, sourceId: String, bookUrl: String) {
        val key = Item.keyOf(sourceId, bookUrl)
        save(ctx, list(ctx).filterNot { it.key == key })
    }

    @Synchronized
    fun clear(ctx: Context) = save(ctx, emptyList())

    /** 检查完一本后回写结果。 */
    @Synchronized
    fun update(ctx: Context, key: String, count: Int, newCount: Int) {
        val now = System.currentTimeMillis()
        save(
            ctx,
            list(ctx).map {
                if (it.key != key) it
                else it.copy(
                    lastCount = count,
                    lastCheckAt = now,
                    lastNewAt = if (newCount > 0) now else it.lastNewAt,
                    totalNew = it.totalNew + newCount,
                    // 只有"真的发现新章"才进更新日志——这是学习节奏的样本
                    updateLog = if (newCount > 0) UpdatePredictor.append(it.updateLog, now) else it.updateLog,
                )
            }
        )
    }

    // ================= 选择（纯逻辑，可单测） =================

    /**
     * 一轮检查要跑哪些书：距上次检查不足 [minIntervalMs] 的跳过，
     * 其余按「最久没检查」优先，最多 [maxPerRun] 本。
     * 与 [FollowPlan] 同一套思路（防单轮超时 + 防饿死）。
     */
    fun select(
        items: List<Item>,
        now: Long,
        minIntervalMs: Long = 0L,
        maxPerRun: Int = MAX_PER_RUN,
    ): List<Item> {
        if (maxPerRun <= 0) return emptyList()
        return items
            .filter { minIntervalMs <= 0 || now - it.lastCheckAt >= minIntervalMs }
            .sortedBy { it.lastCheckAt }
            .take(maxPerRun)
    }

    /**
     * 智能调度版：在 [select] 的地板之上，再用 [UpdatePredictor] 的书本节奏筛一遍 ——
     * 没到"预测下次更新时间"的书这轮不发请求。
     *
     * 只有"省请求"一个方向的收紧：地板（minIntervalMs）与兜底（30 天）都在
     * [UpdatePredictor.shouldCheck] 里保留。名单全没到期时返回空，worker 直接收工。
     *
     * @param minIntervalMs 用户设置的检查间隔，作为两次检查之间的下限
     */
    fun selectSmart(
        items: List<Item>,
        now: Long,
        minIntervalMs: Long,
        maxPerRun: Int = MAX_PER_RUN,
    ): List<Item> {
        if (maxPerRun <= 0) return emptyList()
        return items
            .filter { UpdatePredictor.shouldCheck(now, it.lastCheckAt, it.updateLog, minIntervalMs) }
            .sortedBy { it.lastCheckAt }
            .take(maxPerRun)
    }
}
