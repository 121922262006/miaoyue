package com.dsh.comic.tasks

import android.content.Context
import com.dsh.comic.Prefs
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters

/**
 * 批量翻译队列的**充电时调度器**（P2-8，2026-11-17）。
 *
 * ## 这个 Worker 只做"什么时候开始"，不做"怎么跑完"
 *
 * 路线图写"接 WorkManager + 充电条件"，但翻译队列的执行体 [TranslateQueueRunner] 已经
 * 是完整的进程级实现：串行多本、小本优先、云端 OCR 探活、前台 Service 保活、
 * 每本 `task.json` 断点续跑。**执行的正确性全在那儿，不该为了 WorkManager 重写一遍。**
 *
 * 为什么不把执行搬进 Worker：
 * - WorkManager 对单个 Worker 有 **10 分钟硬超时**，而一本 200 页按真机 20 s/页要 67 分钟。
 *   搬进来就得按页分片 + `Result.retry()` 拼接，每轮重新 open session、重新探活 OCR，
 *   还要处理"跑到一半被取消时本本状态怎么标"——现在 `task.json` 已经把这件事做完了；
 * - Runner 跑在 `AppScope.io` + 前台 Service，**不受那 10 分钟限制**；
 * - Worker 里没有 Activity，Runner 的通知/进度全走 `TranslateKeepAliveService`，
 *   本来就不依赖 UI。
 *
 * 所以这里的职责是：**在充电窗口确认条件 → 触发 Runner → 立即 success**。
 * 中途拔电不会打断已经启动的翻译（前台 Service 继续），这是对的：翻到一半停下来更糟。
 *
 * ## 进程被杀后的恢复
 *
 * 原实现有个缺口：`TranslateQueueRunner.start()` 只在用户手动点击时调用，注释里说的
 * "下次进 App 重新 start 会从断点续"**没有任何调用点**。现在 `StartupTasks` 每次启动
 * 都会 [enqueue]（幂等 KEEP），充电窗口一到就触发 Runner 从断点续。
 *
 * ## 一次窗口里没跑完怎么办
 *
 * Runner 提前收工（断网、云端 OCR 连不上、用户点停止）时，本次 Work **已经 success**，
 * 不会在同一充电窗口里重排。这是刻意的，不是漏了：约束是"正在充电"，而条件当下就满足，
 * 自动重排会立刻再触发一次，变成「中止 → 重排 → 中止」的自旋。
 * 恢复路径是确定的：下次进 App（`StartupTasks`）或下次往队列里加书（`Pages`）时
 * [enqueue] 一次，下一个充电窗口接着从断点跑。
 *
 * ## 触发条件（[shouldStart] 纯函数，单测直接钉）
 *
 * 1. 用户在设置页开了"夜间自动翻译"（默认关：翻译会走云端 OCR/LLM，不能默认打开）；
 * 2. 队列里还有未完成条目；
 * 3. 队列没有正在跑 —— 已在跑时重复 start 虽然幂等，但会重置 `stopRequested`，
 *    把用户刚点的"停止"撤销掉。
 */
class TranslateNightWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext
        val pending = runCatching { TranslateQueue.pending(app) }.getOrDefault(0)
        val running = TranslateQueueRunner.isRunning
        if (!shouldStart(Prefs.translateNightOn(app), pending, running)) {
            android.util.Log.i(LOG_TAG, "跳过触发：开关/队列/运行状态不满足（pending=$pending running=$running）")
            return Result.success()
        }
        android.util.Log.i(LOG_TAG, "充电窗口触发：待翻 $pending 本")
        // 只触发、不 await —— 见类注释。start() 内部会重排前台 Service。
        runCatching { TranslateQueueRunner.start(app) }
            .onFailure { android.util.Log.w(LOG_TAG, "触发队列失败：${it.message}", it) }
        return Result.success()
    }

    companion object {
        private const val CHAIN = "translate:night"
        const val TAG = "translate_night"
        private const val LOG_TAG = "TranslateNight"

        /** 是否该在本次充电窗口启动队列。纯逻辑，便于单测。 */
        internal fun shouldStart(enabled: Boolean, pending: Int, alreadyRunning: Boolean): Boolean =
            enabled && pending > 0 && !alreadyRunning

        /**
         * 排一次（或续一次）。
         *
         * 用 `enqueueUniqueWork` + KEEP：已有排期就不顶掉（它还在等充电，重排没有收益）；
         * 任务 success 之后 KEEP 才允许排新的——那时正是新书入队的时机。
         *
         * 约束只有**充电**：翻译的 OCR/LLM 可以走网络，但 P2-8 的语义是"插电后夜里跑"，
         * 加 Wi-Fi 约束会把"插着电但没连 Wi-Fi"的常见场景挡掉（用户会用流量，这是他的选择）。
         */
        fun enqueue(ctx: Context) {
            if (!Prefs.translateNightOn(ctx)) return
            val req = OneTimeWorkRequestBuilder<TranslateNightWorker>()
                .setConstraints(Constraints.Builder().setRequiresCharging(true).build())
                .addTag(TAG)
                .build()
            runCatching {
                WorkManager.getInstance(ctx.applicationContext)
                    .enqueueUniqueWork(CHAIN, ExistingWorkPolicy.KEEP, req)
            }.onFailure { android.util.Log.w(LOG_TAG, "排期失败：${it.message}", it) }
        }

        /** 关开关时取消：不留一个会在下次充电时 unexpectedly 启动翻译的任务。 */
        fun cancel(ctx: Context) {
            runCatching {
                WorkManager.getInstance(ctx.applicationContext).cancelAllWorkByTag(TAG)
            }.onFailure { android.util.Log.w(LOG_TAG, "取消失败：${it.message}", it) }
        }

        /** 设置页副标题。纯字符串逻辑，读一次 SP + 一次队列长度。 */
        fun statusText(ctx: Context): String {
            if (!Prefs.translateNightOn(ctx)) return "关闭 · 只在你点开始时跑"
            val pending = runCatching { TranslateQueue.pending(ctx) }.getOrDefault(0)
            return if (pending == 0) "已开启 · 队列空" else "已开启 · 充电后自动跑 $pending 本"
        }
    }
}
