package com.dsh.comic

import android.content.Context
import com.dsh.comic.source.HttpFetcher
import com.dsh.comic.source.RepoClient

/**
 * 源订阅的**启动时静默检查**。
 *
 * 背景：订阅了仓库之后，想知道有没有新版本，得手动进「在线漫画 → ⋮ → 检查更新」；
 * 用户根本不会天天去点。这里在启动时**只拉 meta**（几 KB）比对版本号，不拉全量、
 * 不自动应用（改别人的源规则属于"改变行为"的事，必须用户自己确认）——
 * 语义是**自动发现、手动确认**。
 *
 * 三件刻意的约束：
 * 1. **一天最多一次**（[Prefs.repoCheckAt]），别每次冷启动都去骚扰订阅的仓库；
 * 2. **失败静默**：某个仓库连不上不能让整个检查崩掉，也不弹错误（网络抖动是常态）；
 * 3. **发现更新才提示**，且提示是"去哪儿手动更新"，不是替用户更新。
 */
object SourceRepoCheck {

    /** 两次检查之间的最小间隔（24 小时）。 */
    const val MIN_INTERVAL_MS = 24L * 60 * 60 * 1000

    /** 单个订阅的版本比对结果（纯逻辑，可单测）。 */
    data class Verdict(val repo: String, val local: Long, val remote: Long, val auto: Boolean) {
        /** 远端版本更高才算"有更新"。远端为 0（解析不到版本）时不算。 */
        val hasUpdate: Boolean get() = remote >= 1 && remote > local
    }

    /**
     * 该不该现在跑一次（纯逻辑）。
     *
     * @param subs 当前订阅表（空则没必要跑）
     * @param lastCheckAt 上次检查时间戳
     */
    fun shouldRun(subs: Map<String, Long>, lastCheckAt: Long, now: Long, force: Boolean = false): Boolean {
        if (subs.isEmpty()) return false
        if (force) return true
        if (lastCheckAt <= 0) return true
        // R31：时钟回拨（now 早于上次记录）时差值为负，旧实现会一直返回 false，
        // 直到系统时间追上来为止；视为旧记录失效、允许检查，避免源订阅更新检查被长期卡死。
        if (now < lastCheckAt) return true
        return now - lastCheckAt >= MIN_INTERVAL_MS
    }

    /** 一批比对结果里"有更新"的那几个。 */
    fun pending(verdicts: List<Verdict>): List<Verdict> = verdicts.filter { it.hasUpdate }

    /**
     * 跑一次检查。**只拉 meta 比版本，不拉全量、不改书源**。
     *
     * @return 有更新的仓库名列表（空 = 没有更新或全部失败）
     */
    suspend fun run(ctx: Context, force: Boolean = false): List<Verdict> {
        val subs = SourceSubs.all(ctx)
        val now = System.currentTimeMillis()
        if (!shouldRun(subs, Prefs.repoCheckAt(ctx), now, force)) return emptyList()

        val client = RepoClient(HttpFetcher(HttpFetcher.defaultClient()))
        val verdicts = ArrayList<Verdict>()
        for ((repo, local) in subs) {
            // 单个失败静默跳过（网络抖动是常态），不让它拖垮整轮
            val meta = runCatching { client.fetchMeta(repo) }.getOrNull() ?: continue
            verdicts.add(Verdict(repo, local, meta.ruleVersion, meta.ruleAuto))
        }
        Prefs.setRepoCheckAt(ctx, now)
        return pending(verdicts)
    }
}
