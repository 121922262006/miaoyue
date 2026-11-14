package com.dsh.comic

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 存储账的**后台对账调度器**（2026-10-30，A4）。
 *
 * 背景：[ComicCache.Entry.bytes] 是「写入那一刻的快照」，不是实时值。
 * 压缩（[ComicCompress]）、离线预增强（[OfflineEnhanceStore]）之后都要靠
 * `updateBytes` 回写；只要有一条路径漏了回写，缓存页总数 / 缓存上限 / LRU 清理
 * 就全都跟着错 —— 而用户看到的是「明明占着 155 MB、界面写 0 B」这种没法解释的账。
 *
 * 为什么不直接在 [Pages.buildCache] 里同步算：
 * 51 个目录 `walkTopDown` 在主线程会明显卡顿（这条是 A4 里明确否掉的方案）。
 *
 * 所以策略是「**后台 + 节流 + 大库跳过 + 有变化才通知**」：
 * 1. 只在进缓存页时触发；
 * 2. 同一进程内最多每 [THROTTLE_MS] 跑一次（对账结果是幂等的，跑太勤没意义）；
 * 3. 书架条目超过 [MAX_AUDIT_ENTRIES] 时**整轮跳过**：见 [shouldAudit]；
 * 4. 真正回写了才回调 —— 绝大多数情况账是准的，那就什么都不该发生。
 *
 * ★ 2026-11-15【崩溃修复】：[ComicCache.verifyBytes] 是 `@Synchronized`，每本都要
 *   `walkTopDown` 逐页 stat。486 本 / 60 G 的库在鸿蒙 ANCO 容器 + bindfs 桥上
 *   （皮皮喵同时在迁移 225 G）会把对象锁占住几分钟：主线程任何 `ComicCache`
 *   同步方法全部排队 → ANR → 进程被系统杀掉，表现为「一点缓存/设置就崩」。
 *   重装后进程重启、节流归零，首次进页必触发，所以是必现的。
 *   对账只是「让数字更准」的锦上添花，绝不能拿整个 App 的响应性去换。
 */
object StorageAudit {

    /** 两次对账的最小间隔。10 分钟：够覆盖"压缩完马上进缓存页"这个真实场景。 */
    const val THROTTLE_MS = 10L * 60 * 1000

    /**
     * 允许做全量对账的最大书架条目数。
     * 小库（≤80 本）逐目录 walkTopDown 才几十次 stat，收益 > 代价；
     * 大库一律跳过，缓存页直接用索引里的快照数字。
     */
    const val MAX_AUDIT_ENTRIES = 80

    /** 纯逻辑：这个规模的库要不要对账（便于单测，不碰磁盘）。 */
    fun shouldAudit(entryCount: Int): Boolean = entryCount in 1..MAX_AUDIT_ENTRIES

    @Volatile
    private var lastRunAt = 0L

    @Volatile
    private var running = false

    /** 现在该不该跑（纯函数，便于单测） */
    fun due(now: Long): Boolean = !running && (now - lastRunAt) >= THROTTLE_MS

    /** 测试用：清空节流状态 */
    fun resetForTest() {
        lastRunAt = 0L
        running = false
    }

    /** 测试用：假装"刚跑过一次"，不碰磁盘 */
    fun maybeRunNowForTest(now: Long) {
        lastRunAt = now
        running = false
    }

    /**
     * 后台对账一次。
     *
     * @param onFixed 只有**真的改写了索引**才回调，参数是改写的条数；在**主线程**调用。
     *   调用方必须自己检查 Activity 是否还活着 —— 这个回调可能落在切页之后。
     */
    fun maybeRun(ctx: Context, onFixed: (Int) -> Unit) {
        val now = System.currentTimeMillis()
        if (!due(now)) return
        running = true
        lastRunAt = now
        val app = ctx.applicationContext
        AppScope.io.launch {
            // 先算（异常吞掉：对账失败不该影响任何功能），**再**复位闸门，最后才回调 UI。
            // 顺序有讲究：如果先 `withContext(Main)` 再复位，那一跳一旦被取消
            // （协程取消 / 主线程退出），`running` 会永久停在 true，这一轮之后再也不会对账。
            // try/finally 再兜一层：协程被取消 / 抛异常时也保证闸门复位。
            var fixed = 0
            try {
                // ★ 读索引是轻量 IO（一个 JSON）；但 `verifyBytes` 内部对每本做
                //   walkTopDown，必须先按规模拦下来，大库绝不进去。
                val n = runCatching { ComicCache.list(app).size }.getOrDefault(0)
                if (shouldAudit(n)) {
                    fixed = runCatching { ComicCache.verifyBytes(app) }.getOrDefault(0)
                }
            } finally {
                running = false
            }
            if (fixed > 0) {
                runCatching { withContext(Dispatchers.Main) { onFixed(fixed) } }
            }
        }
    }
}
