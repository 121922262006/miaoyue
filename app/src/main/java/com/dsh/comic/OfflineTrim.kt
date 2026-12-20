package com.dsh.comic

import android.content.Context
import android.util.Log

/**
 * 离线缓存上限的自动清理（仅在用户打开开关时生效）。
 *
 * 安全边界（宁可少删，不可错删）：
 * * 开关默认**关**：自动删用户数据必须显式同意；
 * * 只删**最久没打开**的，且最近 [CacheTrim.GRACE_MS]（7 天）内打开过的**一律不动** ——
 * 刚导入的副本也算"新"（没有打开时间就退回导入时间），不会被自己刚下完就删掉；
 * * **私密书的副本一律不删**（[PrivateShelf.trimSafeEntries]，与锁态无关）——
 * 静默删掉用户刻意藏起来的副本，他连"东西少了"都看不见（审计）；
 * * 一次只清到"刚好不超"为止（不做"清空式"清理）；
 * * 失败一律吞掉：这是后台的顺手活儿，不能让清理失败影响下载结果。
 */
object OfflineTrim {

    private const val TAG = "MiaoYue"

    /**
     * @return 释放的字节（= 孤儿副本回收量 + 索引超限清理量）；0 表示没做事
     * （未开启 / 限额不限 / 无可删）
     */
    fun autoTrimIfEnabled(ctx: Context): Long = runCatching {
        if (!Prefs.autoTrimCache(ctx)) return@runCatching 0L
        val limitMb = Prefs.cacheLimitMb(ctx)
        if (limitMb <= 0) return@runCatching 0L
        val limitBytes = limitMb.toLong() * 1024 * 1024

        // ① 被动回收孤儿副本：磁盘上有、索引里没有的东西（中断的导入/下载、旧版本残留）。
        // 这些字节算不进索引上限，原先只能在设置页手动点「清理孤儿副本」，低存储设备上
        // 会一直占空间。这里每次 autoTrim 顺带清一次；两道护栏（下载中跳过、静置 10 分钟）
        // 已在 [ComicCache.orphans] 内。**只删索引外的项**，任何书架条目都不碰。
        val orphanFreed = ComicCache.purgeOrphans(ctx, ComicCache.orphans(ctx))

        // ② 索引条目按上限策略清理（私密书在 [PrivateShelf.trimSafeEntries] 内被排除）。
        val plan = CacheTrim.plan(
            ComicCache.trimItems(ctx, PrivateShelf.trimSafeEntries(ctx)),
            limitBytes,
            System.currentTimeMillis(),
        )
        val indexedFreed = if (plan.nothingToDo) {
            0L
        } else {
            ComicCache.applyTrim(ctx, plan.remove.map { it.key })
        }
        val freed = orphanFreed + indexedFreed
        Log.i(
            TAG,
            "diag autoTrim freed=${freed / 1024}KB orphan=${orphanFreed / 1024}KB " +
                "removed=${plan.remove.size} stillOver=${plan.stillOverBytes / 1024}KB",
        )
        freed
    }.getOrElse {
        runCatching { Log.w(TAG, "autoTrim failed: ${it.javaClass.simpleName}") }
        0L
    }
}
