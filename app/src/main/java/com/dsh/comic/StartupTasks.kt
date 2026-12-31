package com.dsh.comic

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 启动时那些「不急、但必须做一次」的排期与自查。
 *
 * ## 为什么从 `App.onCreate` 搬出来
 * 这几件事原先直接写在 `onCreate` 里，全是**同步**跑在主线程上的：
 *
 * | 任务 | 主线程上实际做了什么 |
 * |---|---|
 * | 追更重排 | `Follow.list(ctx)` → **读整个 follow.json + 手写 JSON 解析** |
 * | 自动备份重排 | `WorkManager.getInstance` + 写 WorkManager 的 SQLite；首次还要 enqueue |
 * | 离线预增强 | `ComicCache.comics(ctx)` → **列全库 + 每本一次 `exists`**，再**逐本** `enqueueUniqueWork`（每本一次数据库写） |
 * | 在线更新重排 | `OnlineBooks.list(ctx)` → 再读一个 JSON + 解析 |
 *
 * ★ 本地 LLM 预热曾经也在这里（从 `App.onCreate` 搬来， 又整体
 * 撤掉）。撤掉的不是"放在哪儿"，而是**这件事本身**：一次预热要常驻 ~1GB 原生内存
 * （真机 `Native Heap 951 MB`），而按需加载是既有设计 —— `MangaOcr` 每次翻译前
 * 都会 `prepare`。详见 `App.onCreate` 里的注释。
 *
 * 这四件都是**幂等**的（每次启动重做一遍最稳妥，见各自的 KDoc），
 * 但代价随书库规模线性增长：50 本离线副本 = 50 次 stat + 50 次 WorkManager 写，
 * 全压在第一帧之前。用户感受到的就是「库越大，点图标到看见书架越久」。
 *
 * 而它们的**产物全都在后台**（WorkManager 的排期、下一次充电窗口的任务），
 * 首屏一个都用不到 —— 没有任何理由让首屏等它们。
 *
 * ## 为什么延迟而不是立刻扔后台
 * 冷启动那几百毫秒里 CPU/IO 都在抢：dex 校验、类加载、首屏布局、封面解码。
 * 这时候塞一个「列全库」进去，只是把主线程的等待换成后台线程跟首屏抢 IO。
 * 延迟 [DEFAULT_DELAY_MS] 让首屏先落地，代价是「进程启动后 1.2 秒内被杀」时
 * 这一轮排期不做 —— 下次启动会重做（幂等），最坏情况只是晚一轮，
 * 而 WorkManager 的排期本身是持久化的，不会因此丢任务。
 *
 * ## 线程与失败
 * 跑在 [AppScope.io]（`Dispatchers.IO`）。每个任务单独 `runCatching`：
 * 一个失败不能让后面的不跑（比如 `Follow` 的 json 坏了不该连带自动备份也不排）。
 */
object StartupTasks {

    /**
     * 首屏之后再动手。
     *
     * 1.2 秒是个折中：太短等于没让路（冷启动峰值通常 300~800ms），
     * 太长会让「刚装上就锁屏」的场景错过。它不影响正确性，只影响这一轮做不做。
     */
    const val DEFAULT_DELAY_MS = 1_200L

    /** 一件启动任务。[name] 只用于日志定位，不参与逻辑。 */
    data class Job(val name: String, val run: () -> Unit)

    /**
     * R72 / E-02：**启动装配顺序契约**（参考 CMP `PortableAppGraph`）。
     *
     * 冷启动装配分三段，顺序是硬契约：
     * 1. **首帧前（`App.onCreate`）**：只做轻量且必须最早的 —— 暗黑模式 `uiMode`、
     *    `Prefs.warm`（异步解析 SP）、图片调优 `SourceEngine.applyImageTuning`、中断恢复回滚
     *    `Backup.recoverInterruptedRestore`（只读一个小 SP）、崩溃落盘 / Rhino / Mihon / LLM 后端注册；
     *    **禁止**：列全库、逐本 `enqueue`、读整份 JSON 数据文件（旧版就是把这些压在首帧前）。
     * 2. **首帧之后**：延迟 [DEFAULT_DELAY_MS] 再由 [schedule] 跑后台排期。
     * 3. **后台排期顺序**：严格按 [ORDER] 顺序执行（顺序而非并发：都碰 WorkManager 同一份
     *    SQLite，并发只会排队；顺序让日志时间线可读），单个失败不影响后续（[runAll]）。
     *
     * 改 [jobs] 时必须同步改 [ORDER]，[followsContract] 与 `StartupTasksTest` 会拦。
     */
    val ORDER: List<String> = listOf(
        "follow-reschedule",
        "auto-backup-reschedule",
        "offline-enhance-enqueue",
        "translate-night-enqueue",
        "online-update-reschedule",
    )

    /** R72 / E-02：顺序契约自检 —— 任务名序列必须与 [ORDER] 完全一致（缺项 / 多出 / 换序都算违约）。 */
    fun followsContract(jobs: List<Job>): Boolean = jobs.map { it.name } == ORDER

    /**
     * 组装任务清单（顺序即契约，见 [ORDER]）。
     *
     * ★ 注意这里**只组装不执行**：`run` 是 lambda，`Follow.list` / `ComicCache.comics`
     * 都在真正跑的时候才读盘。所以调用 [jobs] 本身是零成本的
     * （这一点有测试守着，否则"搬出主线程"就白搬了）。
     */
    fun jobs(ctx: Context): List<Job> = listOf(
        Job("follow-reschedule") {
            if (Follow.list(ctx).isNotEmpty()) UpdateWorker.reschedule(ctx)
        },
        Job("auto-backup-reschedule") {
            AutoBackupWorker.reschedule(ctx)
        },
        Job("offline-enhance-enqueue") {
            OfflineEnhanceWorker.enqueueForLibrary(ctx)
        },
        // 翻译队列的充电窗口恢复。进程被杀后 start 没有调用点，
        // 这里每次启动幂等重排（KEEP），补上"下次进 App 从断点续"的链路。
        Job("translate-night-enqueue") {
            com.dsh.comic.tasks.TranslateNightWorker.enqueue(ctx)
        },
        Job("online-update-reschedule") {
            if (Prefs.onlineUpdateEnabled(ctx) && OnlineBooks.list(ctx).isNotEmpty()) {
                OnlineUpdateWorker.reschedule(ctx)
            }
        },
    )

    /**
     * 顺序执行，单个失败不影响后续。
     *
     * 为什么**顺序**而不是并发：这四件都在碰 WorkManager 的同一份数据库，
     * 并发只会让 SQLite 排队，不会更快；顺序还能让日志的时间线可读。
     *
     * @return 成功执行的任务数（失败的不计），便于测试与排查
     */
    fun runAll(
        jobs: List<Job>,
        onFailure: (Job, Throwable) -> Unit = { j, t ->
            android.util.Log.w("StartupTasks", "${j.name} 失败：${t.message}", t)
        },
    ): Int {
        var ok = 0
        for (j in jobs) {
            val r = runCatching { j.run() }
            if (r.isSuccess) ok++ else r.exceptionOrNull()?.let { onFailure(j, it) }
        }
        return ok
    }

    /**
     * 生产入口：延迟 [delayMs] 后在后台跑完整清单。
     *
     * @return 协程 [Job]，测试用它 `join` 等结束（生产代码不需要）
     */
    fun schedule(
        ctx: Context,
        scope: CoroutineScope = AppScope.io,
        delayMs: Long = DEFAULT_DELAY_MS,
    ): kotlinx.coroutines.Job = schedule(jobs(ctx), scope, delayMs)

    /** 可注入任务清单的重载（测试用）。 */
    fun schedule(
        jobs: List<Job>,
        scope: CoroutineScope,
        delayMs: Long,
    ): kotlinx.coroutines.Job = scope.launch {
        if (delayMs > 0) delay(delayMs)
        runAll(jobs)
    }
}
