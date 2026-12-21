package com.dsh.comic

/**
 * 智能更新调度。
 *
 * 现状：在线书更新检查是"死间隔"——每 N 小时把名单里的书挨个请求一遍。
 * 但漫画的更新节奏其实很固定（日更书一天一章、周更书七天一章），死间隔要么
 * 太密（源站被白请求、按 IP 限速的站有封禁风险），要么太疏（等一天才知道更新）。
 *
 * 做法：记下每本书**每次"发现新章"的时间点**（[OnlineBooks.Item.updateLog]），
 * 取相邻间隔的中位数作为"这本书大概多久更一次"，于是"下次该看的时间 = 上次更新时间 + 中位数"。
 * 只有过了预测时间才去请求源站；没有历史（新书）或节奏乱到没法预测的，退回旧规则（总检查）。
 *
 * 两个兜底（防"预测把人坑了"）：
 * - [MIN_INTERVAL_MS]：中位数再小也不能小于 12 小时——有些源一次放好几章，
 * 相邻时间戳会挨得很近，按原始值算会退化成"每小时都查"；
 * - [MAX_INTERVAL_MS]：无论如何最长 30 天至少查一次。书突然改变更新节奏、
 * 预测停在半年后时，不能真的半年不看（[shouldCheck] 的 overdue 分支）。
 *
 * 纯函数，无 Context，可直接单测。
 */
object UpdatePredictor {

    /** 每本书最多保留多少个更新时间点（只用来算节奏，不必留全史）。 */
    const val MAX_LOG = 10

    /** 预测间隔的下限：12 小时（防"一次放多章"把节奏算成分钟级）。 */
    const val MIN_INTERVAL_MS = 12L * 60 * 60 * 1000

    /** 预测间隔的上限：30 天。 */
    const val MAX_INTERVAL_MS = 30L * 24 * 60 * 60 * 1000

    /** 记一次"发现新章"。自动排序（防并发回写乱序）并只留最近 [MAX_LOG] 个。 */
    fun append(log: List<Long>, at: Long): List<Long> =
        (log + at).sorted().takeLast(MAX_LOG)

    /**
     * 这本书的更新间隔中位数（毫秒）；数据不足（<2 个时间点）或全是零间隔时返回 null。
     * 中位数而不是平均：源站偶尔的批量补章/一次放两章不会把节奏带偏。
     */
    fun medianInterval(log: List<Long>): Long? {
        if (log.size < 2) return null
        val diffs = log.sorted().zipWithNext { a, b -> b - a }.filter { it > 0 }
        if (diffs.isEmpty()) return null
        val sorted = diffs.sorted()
        val mid = sorted.size / 2
        val median =
            if (sorted.size % 2 == 1) sorted[mid]
            else (sorted[mid - 1] + sorted[mid]) / 2
        return median.coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)
    }

    /** 预测的下次更新时间 = 最近一次发现新章 + 节奏中位数；没有足够数据返回 null。 */
    fun nextExpected(log: List<Long>): Long? {
        val last = log.maxOrNull() ?: return null
        val interval = medianInterval(log) ?: return null
        return last + interval
    }

    /**
     * 这一轮该不该请求源站。
     *
     * @param minIntervalMs 用户设置的检查间隔：无论预测多近，两次检查之间至少隔这么久
     * （这是"地板"，不是"节奏"——节奏由历史决定）。
     */
    fun shouldCheck(now: Long, lastCheckAt: Long, log: List<Long>, minIntervalMs: Long): Boolean {
        if (lastCheckAt <= 0) return true                 // 从没查过：必查（记基线）
        if (now - lastCheckAt < minIntervalMs) return false // 刚查过：地板
        val next = nextExpected(log) ?: return true        // 没历史：退回"到点就查"
        if (now >= next) return true                       // 预测到点了
        return now - lastCheckAt >= MAX_INTERVAL_MS        // 兜底：再久也不超过 30 天
    }

    /**
     * 设置页展示用的自然语言预测；没有足够数据返回 null（那一行什么都不加）。
     * 例：「约 30 分钟后」「约 5 小时后」「约 3 天后」「预计已有新章」。
     */
    fun label(log: List<Long>, now: Long): String? {
        val next = nextExpected(log) ?: return null
        if (next <= now) return "预计已有新章"
        val diff = next - now
        val hours = (diff + 3_599_999) / 3_600_000
        return when {
            diff < 3_600_000 -> "约 ${(diff + 59_999) / 60_000} 分钟后"
            hours < 48 -> "约 $hours 小时后"
            else -> "约 ${(hours + 23) / 24} 天后"
        }
    }
}
