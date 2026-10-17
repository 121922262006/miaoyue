package com.dsh.comic

import android.content.Context
import android.util.Log

/**
 * 离线缓存上限的自动清理（仅在用户打开开关时生效）。
 *
 * 安全边界（宁可少删，不可错删）：
 * * 开关默认**关**：自动删用户数据必须显式同意；
 * * 只删**最久没打开**的，且最近 [CacheTrim.GRACE_MS]（7 天）内打开过的**一律不动** ——
 *   刚导入的副本也算"新"（没有打开时间就退回导入时间），不会被自己刚下完就删掉；
 * * **私密书的副本一律不删**（[PrivateShelf.trimSafeEntries]，与锁态无关）——
 *   静默删掉用户刻意藏起来的副本，他连"东西少了"都看不见（2026-10-17 审计残留①）；
 * * 一次只清到"刚好不超"为止（不做"清空式"清理）；
 * * 失败一律吞掉：这是后台的顺手活儿，不能让清理失败影响下载结果。
 */
object OfflineTrim {

    private const val TAG = "MiaoYue"

    /**
     * @return 释放的字节；0 表示没做事（未开启 / 未超限 / 无可删）
     */
    fun autoTrimIfEnabled(ctx: Context): Long = runCatching {
        if (!Prefs.autoTrimCache(ctx)) return@runCatching 0L
        val limitMb = Prefs.cacheLimitMb(ctx)
        if (limitMb <= 0) return@runCatching 0L
        val limitBytes = limitMb.toLong() * 1024 * 1024
        val plan = CacheTrim.plan(
            ComicCache.trimItems(ctx, PrivateShelf.trimSafeEntries(ctx)),
            limitBytes,
            System.currentTimeMillis(),
        )
        if (plan.nothingToDo) return@runCatching 0L
        val freed = ComicCache.applyTrim(ctx, plan.remove.map { it.key })
        Log.i(TAG, "diag autoTrim freed=${freed / 1024}KB removed=${plan.remove.size} stillOver=${plan.stillOverBytes / 1024}KB")
        freed
    }.getOrElse {
        runCatching { Log.w(TAG, "autoTrim failed: ${it.javaClass.simpleName}") }
        0L
    }
}
