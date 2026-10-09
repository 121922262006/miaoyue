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
        }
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
     */
    fun localSnapshot(ctx: Context, titleOf: (String) -> String = { "" }): ProgressSync.Snapshot {
        val sp = ctx.getSharedPreferences("comic_reader", Context.MODE_PRIVATE)
        val books = ArrayList<ProgressSync.BookProgress>()
        for ((k, v) in sp.all) {
            if (!k.startsWith("last_page_")) continue
            val key = k.removePrefix("last_page_")
            val page = (v as? Number)?.toInt() ?: continue
            val at = sp.getLong("opened_at_$key", 0L)
            books.add(
                ProgressSync.BookProgress(
                    key = key,
                    title = titleOf(key),
                    page = page,
                    total = 0,
                    at = at,
                )
            )
        }
        android.util.Log.i(TAG, "本机进度条目 ${books.size}")
        return ProgressSync.Snapshot(deviceId(ctx), deviceName(), books)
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
        val remotes = ArrayList<ProgressSync.Snapshot>()
        var downloaded = 0
        for (n in names) {
            if (!n.startsWith(PREFIX) || !n.endsWith(".json") || n == myFile) continue
            val text = WebDav.get(cfg, n) ?: continue
            ProgressSync.decode(text)?.let {
                remotes.add(it)
                downloaded++
            }
        }

        // 3) 合并 + 写回本地
        val merged = ProgressSync.merge(snap.books, remotes)
        applyLocal(ctx, merged.books)
        Prefs.setSyncLastAt(ctx, System.currentTimeMillis())
        val r = Result(
            uploaded = snap.books.size,
            downloaded = downloaded,
            remoteWon = merged.remoteWon,
            remoteOnly = merged.remoteOnly,
            localKept = merged.localKept,
            skippedFuture = merged.skippedFuture,
            conflicts = merged.conflicts,
        )
        // 记住这次同步的样子：设置页要回答"上次同步发生了什么"
        Prefs.setSyncLastSummary(ctx, r.summary())
        r
    }

    /**
     * 把合并结果写回本地进度。
     *
     * ⚠ 只在**远端时间更新**时才覆盖（否则会把本机刚读的进度写回去），
     * 并且 `opened_at_` 也要一起写——它是下次合并的比较依据，漏写会导致进度反复横跳。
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
                changed++
            }
        }
        edit.apply()
        android.util.Log.i(TAG, "合并写回 $changed 条")
    }

    /** 探活（设置页"测试连接"用）：返回一句人类可读的结论 */
    suspend fun test(ctx: Context): String {
        if (Prefs.syncUrl(ctx).isBlank()) return "先填 WebDAV 地址"
        return WebDav.test(cfg(ctx))
    }
    /** 书架卡片用的标题查询：优先刮削到的显示标题 */
    fun titleResolver(ctx: Context): (String) -> String = { key ->
        // 进度键与 Comic.key 一致，但 ShelfMeta 的键是完整的 Comic.key；
        // 这里直接反查不到 Comic，就退回 key 的末段（够用来在网盘里辨认）
        key.substringAfterLast('/').substringBeforeLast('.')
    }
}
