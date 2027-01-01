package com.dsh.comic

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 跨设备进度同步的**引擎**（P2-⑯）：把 [ProgressSync] 的纯逻辑和 [WebDav] 的网络拼起来。
 *
 * 设计要点（都是为了"多台手机互不打架"）：
 * - **每台设备写自己那一份文件**（`progress-<deviceId>.json`），不共写同一个文件 —— 免掉锁与覆盖冲突；
 * - 读的时候把所有 `progress-*.json` 拉下来**按最后阅读时间合并**；
 * - 同步完把合并结果写回本地，这样"在另一台手机上读过的书"这台也能继续阅读；
 * - **先上传再拉取**：先让自己的最新进度进云端，再合并别人的，避免刚读的进度被远端旧值盖掉。
 *
 * 隐私：地址/账号/密码只存本机 SharedPreferences，直接连用户自己的网盘，**不经过我们的服务器**。
 */
object SyncEngine {

    private const val TAG = "MiaoyueSync"
    private const val PREFIX = "progress-"

    /** 进度总量（条目级页数）落盘前缀：`total_pages_<key>`，与 `last_page_` 同口径；Prefs 进度清理复用本常量 */
    internal const val TOTAL_PREFIX = "total_pages_"

    data class Result(
        val uploaded: Int = 0,
        val downloaded: Int = 0,
        val remoteWon: Int = 0,
        val remoteOnly: Int = 0,
        val localKept: Int = 0,
        /** 因为"时间戳在未来"被忽略的条目（设备时钟错乱） */
        val skippedFuture: Int = 0,
        /** 双方读数不同的明细（给用户看"我的进度怎么变了"） */
        val conflicts: List<ProgressSync.Conflict> = emptyList(),
        /** 远端快照拉取失败（非 200/超时）或 JSON 损坏、未能读取的设备数 */
        val failedRemote: Int = 0,
        /** 非空表示失败原因；成功时为空 */
        val error: String = "",
    ) {
        val ok: Boolean get() = error.isEmpty()

        /** 一句话摘要（设置页"上次同步"与提示条都用它） */
        fun summary(): String = buildString {
            append("上传 ${uploaded} 条 · 读到 ${downloaded} 台设备")
            if (remoteWon + remoteOnly > 0) append(" · 采用远端 ${remoteWon + remoteOnly} 条")
            if (localKept > 0) append(" · 保留本地 $localKept 条")
            if (conflicts.isNotEmpty()) append(" · 冲突 ${conflicts.size} 条")
            if (skippedFuture > 0) append(" · 忽略未来时间戳 $skippedFuture 条")
            if (failedRemote > 0) append(" · ${failedRemote} 台设备快照未读取")
        }

        /**
         * 锁定态专用摘要：**不报条数**。
         *
         * 各项计数都包含私密书的进度条目（同步本来就覆盖全库），
         * 条数本身会泄露"隐藏书有多少本在同步"——而审计要求锁定态不泄露私密书数量。
         * 冲突条数可以报：调用方传入的 [conflicts] 已按可见性过滤过。
         */
        fun summaryLocked(): String =
            if (conflicts.isEmpty()) "同步完成" else "同步完成 · 冲突 ${conflicts.size} 条"
    }

    private fun cfg(ctx: Context) = WebDav.Config(
        baseUrl = Prefs.syncUrl(ctx),
        user = Prefs.syncUser(ctx),
        pass = Prefs.syncPass(ctx),
        dir = Prefs.syncDir(ctx),
    )

    fun configured(ctx: Context): Boolean =
        Prefs.syncUrl(ctx).isNotBlank() && Prefs.syncUser(ctx).isNotBlank()

    /** 设备标识：首次用到时生成一个 UUID；名字取机型，便于在网盘里分辨哪份是谁的 */
    private fun deviceId(ctx: Context): String {
        var id = Prefs.syncDeviceId(ctx)
        if (id.isEmpty()) {
            id = java.util.UUID.randomUUID().toString().replace("-", "").take(12)
            Prefs.setSyncDeviceId(ctx, id)
        }
        return id
    }

    fun deviceName(): String = Build.MODEL ?: "Android"

    /**
     * 收集本机进度快照。
     *
     * 进度存在 `Prefs` 的两个键里（`last_page_<key>` 与 `opened_at_<key>`），
     * 直接扫 SharedPreferences 拿到全部条目，不依赖书架扫描结果——
     * 这样即使某本书这次没扫描到，它在别的设备上也还能续读。
     *
     * `total` 口径与 `page` 一致，都是**条目级页数**：本地 ZIP/PDF/FOLDER 是整本页数，
     * 在线章缓存是该章页数（不是整本章数）。总量优先取书架索引条目 [ComicCache.Entry.pageCount]，
     * 条目不在缓存里时退回上一次写回本机的 `total_pages_<key>`；仍未知记 0（encode 会省略 0，
     * 合并时也不会拿它盖掉远端有效总量）。
     */
    fun localSnapshot(ctx: Context, titleOf: (String) -> String = { "" }): ProgressSync.Snapshot {
        val sp = ctx.getSharedPreferences("comic_reader", Context.MODE_PRIVATE)
        // 书架条目按进度键索引，用来补每本的总量；索引读失败时退回本地 SP 里的上次写回值。
        val byKey = runCatching {
            ComicCache.list(ctx).associateBy { ComicCache.keyOfEntry(it) }
        }.getOrElse { emptyMap() }
        val books = ArrayList<ProgressSync.BookProgress>()
        for ((k, v) in sp.all) {
            if (!k.startsWith("last_page_")) continue
            val key = k.removePrefix("last_page_")
            val page = (v as? Number)?.toInt() ?: continue
            val at = sp.getLong("opened_at_$key", 0L)
            val total = byKey[key]?.pageCount?.takeIf { it > 0 }
                ?: sp.getInt(TOTAL_PREFIX + key, 0)
            books.add(
                ProgressSync.BookProgress(
                    key = key,
                    title = titleOf(key),
                    page = page,
                    total = total,
                    at = at,
                )
            )
        }
        android.util.Log.i(TAG, "本机进度条目 ${books.size}")
        return ProgressSync.Snapshot(deviceId(ctx), deviceName(), books)
    }

    /** 拉取其它设备快照的统计结果（纯逻辑，便于单测） */
    internal data class FetchOutcome(
        val remotes: List<ProgressSync.Snapshot>,
        val downloaded: Int,
        val failed: Int,
    )

    /**
     * 遍历远端快照名单：逐份拉取 + 解码。
     *
     * 拉取失败（非 200/超时，[fetch] 返回 null）与 JSON 损坏（[ProgressSync.decode] 返回 null）
     * 都计入 [FetchOutcome.failed]，不再静默跳过；单条失败不影响其余快照合并。
     *
     * @param fetch 按文件名取远端快照正文；null 表示该份未读到
     */
    internal suspend fun fetchRemotes(
        names: List<String>,
        myFile: String,
        fetch: suspend (String) -> String?,
    ): FetchOutcome {
        val remotes = ArrayList<ProgressSync.Snapshot>()
        var downloaded = 0
        var failed = 0
        for (n in names) {
            if (!n.startsWith(PREFIX) || !n.endsWith(".json") || n == myFile) continue
            val text = fetch(n)
            if (text == null) {
                failed++
                continue
            }
            val snap = ProgressSync.decode(text)
            if (snap == null) {
                failed++
                continue
            }
            remotes.add(snap)
            downloaded++
        }
        return FetchOutcome(remotes, downloaded, failed)
    }

    /** 完整同步一轮。调用方负责放到 IO 线程（本函数自己也会切）。 */
    suspend fun sync(ctx: Context, titleOf: (String) -> String = { "" }): Result = withContext(Dispatchers.IO) {
        if (!configured(ctx)) return@withContext Result(error = "还没配置 WebDAV")
        // 换设备/恢复备份后，密码密文解不开 —— 直接说清原因，
        // 否则会走到 401，报成"地址/账号/目录不可写"，用户会去乱改地址
        if (Prefs.syncPassUnreadable(ctx)) {
            return@withContext Result(error = "存储里的密码在当前设备解不开（换机或恢复过备份），请在设置里重新填写")
        }
        val cfg = cfg(ctx)
        val me = deviceId(ctx)
        val snap = localSnapshot(ctx, titleOf)

        // 1) 先上传自己的最新进度
        val myFile = "$PREFIX$me.json"
        val upOk = WebDav.put(cfg, myFile, ProgressSync.encode(snap))
        if (!upOk) return@withContext Result(error = "上传失败：检查地址/账号/目录是否可写")

        // 2) 拉取其它设备的快照
        val names = WebDav.list(cfg)
            ?: return@withContext Result(error = "列目录失败：检查地址是否是 WebDAV 根路径")
        val fetched = fetchRemotes(names, myFile) { WebDav.get(cfg, it) }
        val remotes = fetched.remotes

        // 3) 合并 + 写回本地
        val merged = ProgressSync.merge(snap.books, remotes)
        applyLocal(ctx, merged.books)
        Prefs.setSyncLastAt(ctx, System.currentTimeMillis())
        val r = Result(
            uploaded = snap.books.size,
            downloaded = fetched.downloaded,
            failedRemote = fetched.failed,
            remoteWon = merged.remoteWon,
            remoteOnly = merged.remoteOnly,
            localKept = merged.localKept,
            skippedFuture = merged.skippedFuture,
            // 冲突行会显示书名 —— 锁定态下先按可见性过滤，弹窗与摘要就都干净了
            conflicts = PrivateShelf.visibleConflicts(ctx, merged.conflicts),
        )
        // 记住这次同步的样子：设置页要回答"上次同步发生了什么"（锁定态用不报条数的版本）
        Prefs.setSyncLastSummary(ctx, if (PrivateShelfLock.isUnlocked()) r.summary() else r.summaryLocked())
        r
    }

    /**
     * 把合并结果写回本地进度。
     *
     * ⚠ 只在**远端时间更新**时才覆盖（否则会把本机刚读的进度写回去），
     * 并且 `opened_at_` 也要一起写——它是下次合并的比较依据，漏写会导致进度反复横跳。
     *
     * `total` 只在有有效值（>0）时写回；未知（0）保留本机已有总量，不写成 0 覆盖。
     *
     * R107：本地进度较新（或同时间）时不动页码 / 时间戳，但本机该条总量未知（缺失或 0）
     * 而合并结果已从远端补齐有效总量时，只补写 `total_pages_<key>`（补元信息不改进度）。
     */
    fun applyLocal(ctx: Context, books: List<ProgressSync.BookProgress>) {
        val sp = ctx.getSharedPreferences("comic_reader", Context.MODE_PRIVATE)
        val edit = sp.edit()
        var changed = 0
        for (b in books) {
            val curAt = sp.getLong("opened_at_${b.key}", 0L)
            if (b.at > curAt) {
                // 兜底再夹一次：decode/merge 已经清洗过，但写盘前多一道防线几乎零成本，
                // 坏页码（负数）会让书架显示"上次读到 第 -4 页"
                edit.putInt("last_page_${b.key}", b.page.coerceIn(0, ProgressSync.MAX_PAGE))
                edit.putLong("opened_at_${b.key}", b.at)
                if (b.total > 0) {
                    edit.putInt(TOTAL_PREFIX + b.key, b.total.coerceIn(0, ProgressSync.MAX_PAGE))
                }
                changed++
            } else if (b.total > 0 && sp.getInt(TOTAL_PREFIX + b.key, 0) <= 0) {
                // R107：本机只缺总量（localKept 合并已补齐）→ 只补总量，页码 / 时间戳保持本机
                edit.putInt(TOTAL_PREFIX + b.key, b.total.coerceIn(0, ProgressSync.MAX_PAGE))
                changed++
            }
        }
        edit.apply()
        android.util.Log.i(TAG, "合并写回 $changed 条")
    }

    /** 探活（设置页"测试连接"用）：返回一句人类可读的结论 */
    suspend fun test(ctx: Context): String {
        // ctx 是必需的：cfg(ctx) 要从 Prefs 读地址/账号/密码
        if (Prefs.syncUrl(ctx).isBlank()) return "先填 WebDAV 地址"
        return WebDav.test(cfg(ctx))
    }
    /**
     * 进度键 → **用于展示的标题**，给同步冲突明细用。
     *
     * 优先级：刮削到的显示标题（[ShelfMeta]，用户眼里的正式书名）→ 书架上的原始文件名。
     *
     * ⚠ 修：本函数原来**收着 `ctx` 却从不读它**，直接返回文件名末段 ——
     * doc 里写"优先刮削到的显示标题"根本没兑现。后果是同步冲突弹窗里
     * 明明有正式书名却只显示原始文件名（`sr_small_400x600` 这类），
     * 用户根本认不出是哪本书。
     *
     * 同时 `Pages.runSync` 里把这段逻辑**又内联写了一遍**（同一个东西写两处，
     * 正是第三轮 #1/#7 的 bug 模式）—— 现在两处都收敛到本函数。
     */
    fun titleResolver(ctx: Context): (String) -> String = { key ->
        // ShelfMeta 的键就是完整的 Comic.key，能直接命中（进度键与 Comic.key 同口径）
        val scraped = runCatching { ShelfMeta.get(ctx, key).title }.getOrNull().orEmpty()
        scraped.ifEmpty { ProgressSync.fallbackTitle(key) }
    }
}
