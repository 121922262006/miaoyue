package com.dsh.comic

import android.content.Context

/**
 * R67：常用书源统计（本地持久化，不上报）。
 *
 * - 打开书源插件内页 +1；从发现搜索/插件打开详情 +2；下载加入队列 +1；
 * - 置顶 / 隐藏由用户长按卡片或「管理」手动设置；
 * - 统计计数与置顶/隐藏分键存储，清空统计不会丢掉用户手动置顶/隐藏。
 */
object CommonSourceStore {
    private const val PREFS = "common_source_stats"
    private const val K_PINNED = "pinned"
    private const val K_HIDDEN = "hidden"
    private const val U_PREFIX = "u_"
    private const val T_PREFIX = "t_"

    private fun sp(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun usage(c: Context, sourceId: String): Int =
        if (sourceId.isBlank()) 0 else sp(c).getInt(U_PREFIX + sourceId, 0)

    @Synchronized
    fun usageMap(c: Context): Map<String, Int> {
        val out = HashMap<String, Int>()
        for ((k, v) in sp(c).all) {
            if (k.startsWith(U_PREFIX) && v is Int && v > 0) out[k.removePrefix(U_PREFIX)] = v
        }
        return out
    }

    @Synchronized
    fun hit(c: Context, sourceId: String, weight: Int = 1) {
        if (sourceId.isBlank() || weight <= 0) return
        val p = sp(c)
        val old = p.getInt(U_PREFIX + sourceId, 0)
        p.edit()
            .putInt(U_PREFIX + sourceId, old + weight)
            .putLong(T_PREFIX + sourceId, System.currentTimeMillis())
            .apply()
    }

    @Synchronized
    fun pinned(c: Context): Set<String> = sp(c).getStringSet(K_PINNED, emptySet())?.toSet() ?: emptySet()

    @Synchronized
    fun hidden(c: Context): Set<String> = sp(c).getStringSet(K_HIDDEN, emptySet())?.toSet() ?: emptySet()

    @Synchronized
    fun setPinned(c: Context, sourceId: String, on: Boolean) {
        if (sourceId.isBlank()) return
        val cur = pinned(c).toMutableSet()
        if (on) cur.add(sourceId) else cur.remove(sourceId)
        sp(c).edit().putStringSet(K_PINNED, cur).apply()
    }

    @Synchronized
    fun setHidden(c: Context, sourceId: String, on: Boolean) {
        if (sourceId.isBlank()) return
        val cur = hidden(c).toMutableSet()
        if (on) cur.add(sourceId) else cur.remove(sourceId)
        sp(c).edit().putStringSet(K_HIDDEN, cur).apply()
    }

    /** 清空全部使用次数与最近使用时间；保留置顶 / 隐藏设置。 */
    @Synchronized
    fun clearUsage(c: Context) {
        val e = sp(c).edit()
        for (k in sp(c).all.keys) {
            if (k.startsWith(U_PREFIX) || k.startsWith(T_PREFIX)) e.remove(k)
        }
        e.apply()
    }

    @Synchronized
    fun resetAll(c: Context) {
        sp(c).edit().clear().apply()
    }
}
