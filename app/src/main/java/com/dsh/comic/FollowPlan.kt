package com.dsh.comic

/**
 * 一次追更检查要跑哪些条目（纯逻辑）。
 *
 * `UpdateWorker` 原来把**全部**追更条目挨个请求一遍。
 * 每条一次网络请求、串行执行，而 WorkManager 给一个 worker 的时间上限是 **10 分钟** ——
 * 追更名单一大（几十上百部），后面的条目**永远排不到**，而且没有任何提示：
 * 用户只会发现"我关注的书有的会提醒、有的一直不提醒"。
 *
 * 这里改成"每轮只跑一批"：
 * 1. **最久没检查的优先**（按 lastCheckAt 升序）→ 每部书都会被轮到，不会饿死；
 * 2. 单轮条数上限；
 * 3. 顺带跳过"刚检查过"的（间隔内不重复打源站）。
 */
object FollowPlan {

    /** 单轮最多检查多少部（经验值：每部一次请求，几秒内完成，远低于 10 分钟上限） */
    const val MAX_PER_RUN = 25

    /**
     * @param items 全部追更条目
     * @param now 当前时间
     * @param minIntervalMs 距上次检查不足这个间隔的跳过（默认 0 = 不跳过）
     * @param maxPerRun 单轮上限
     */
    fun select(
        items: List<Follow.Item>,
        now: Long,
        minIntervalMs: Long = 0L,
        maxPerRun: Int = MAX_PER_RUN,
    ): List<Follow.Item> {
        if (maxPerRun <= 0) return emptyList()
        return items
            .filter {
                // R34：与 SourceRepoCheck 同口径——lastCheckAt 在未来（时钟回拨/导入脏数据）时
                // now - lastCheckAt 为负，旧实现会一直跳过该条，追更被静默饿死；视为已过间隔。
                minIntervalMs <= 0 || it.lastCheckAt <= 0L || it.lastCheckAt > now ||
                    now - it.lastCheckAt >= minIntervalMs
            }
            .sortedBy { it.lastCheckAt }
            .take(maxPerRun)
    }
}
