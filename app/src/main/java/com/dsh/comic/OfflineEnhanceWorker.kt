package com.dsh.comic

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf

/**
 * C1「整本离线预增强」执行体（2026-10-17）。
 *
 * ## 做什么
 * 把一本书里**阅读时会被超分**的页，提前算好并落盘（见 [OfflineEnhance] / [OfflineEnhanceStore]）。
 * 之后阅读直接读高清版：省掉实时算力（电/热/掉帧），低端机也能稳定看到增强效果。
 *
 * ## 为什么用 WorkManager + **充电约束**
 * - WorkManager：系统在合适窗口批量执行、Doze 下有窗口、杀进程不丢排期（同 [AutoBackupWorker]）。
 * - 约束只加**充电**：这活是纯本地计算，**不联网**，加 Wi-Fi 是无谓门槛
 *   （09 文档写"充电 + Wi-Fi"是把联网预处理也算进去的口径）。
 * - 每轮**限量** [MAX_PAGES_PER_RUN] 页：避免一次把手机烤热；没做完就 [Result.retry]，
 *   下一个充电窗口接着来（已落盘的页会跳过，天然可续）。
 *
 * ## 与实时阅读的关系
 * 阅读路径**只读不写**（[PageLoader] / `PageAdapter` 发现已落盘就用它）。所以这个任务
 * 失败/被取消**绝不影响阅读**，最多是没有离线收益。
 */
class OfflineEnhanceWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        if (!Prefs.offlineEnhanceOn(ctx)) return Result.success()
        val key = inputData.getString(KEY_COMIC) ?: return Result.success()
        val level = Prefs.superResLevel(ctx)
        if (level == SuperRes.LEVEL_OFF) return Result.success()

        val comic = ComicCache.comics(ctx).firstOrNull { it.key == key } ?: return Result.success()
        // 后端在这里定一次：**落盘与阅读端读取必须用同一个 id**，
        // 否则会出现"任务明明跑了、阅读时却读不到"（写进了 A 目录、读的是 B 目录）。
        val backend = EnhanceBackends.current(ctx)
        val backendId = backend.id

        return runCatching {
            ComicSession.open(ctx, comic).use { s ->
                val dm = ctx.resources.displayMetrics
                val viewW = dm.widthPixels
                val viewH = dm.heightPixels
                val fitWidth = Prefs.fitMode(ctx) == ZoomImageView.FitMode.FIT_WIDTH.ordinal
                val gpuMin = Prefs.gpuMinGain(ctx)
                val cap = SuperResRenderer.maxPixels()
                val loader = PageLoader(
                    s, viewW, viewH,
                    Prefs.resolutionScale(ctx), Prefs.cropBorders(ctx),
                    lowRam = UiKit.isLowRam(ctx),
                )
                android.util.Log.i("OfflineEnhance", "start key=$key level=$level backend=$backendId 页数=${s.pageCount}")
                var done = 0
                var saved = 0
                // 时间预算：见 RUN_BUDGET_MS 的注释（WorkManager 10 分钟硬超时）
                val deadline = System.currentTimeMillis() + RUN_BUDGET_MS
                for (i in 0 until s.pageCount) {
                    if (isStopped) return Result.retry()      // 被打断：下次接着来
                    if (done >= MAX_PAGES_PER_RUN) return Result.retry()
                    if (System.currentTimeMillis() >= deadline) {
                        android.util.Log.i("OfflineEnhance", "本轮到时间预算，交回下一轮（已处理 $done 页）")
                        return Result.retry()
                    }
                    if (OfflineEnhanceStore.has(ctx, key, level, i, backendId)) { done++; continue }
                    // 读尺寸可能抛（坏页/截断的压缩包）——不能让它把整本任务打成 retry 循环
                    val size = runCatching { s.pageSize(i) }.getOrNull() ?: continue
                    // 判据挂在**后端**上：上色后端不看显示倍率（它与页面大小无关），
                    // 沿用倍率判据会让离线预增强等于没跑。见 EnhanceBackend.shouldStore。
                    if (!backend.shouldStore(
                            size.width, size.height, viewW, viewH, fitWidth, level, gpuMin, cap
                        )
                    ) continue
                    val bmp = runCatching { loader.get(i) }.getOrNull() ?: continue
                    val gain = OfflineEnhance.estimateGain(size.width, size.height, viewW, viewH, fitWidth)
                    val r = runCatching {
                        backend.enhance(
                            ctx, bmp,
                            // bookKey 给上色后端做跨页色彩一致性（同一角色全书同色）
                            EnhanceRequest(level, gain, cap, visible = null, bookKey = key)
                        )
                    }.getOrNull() ?: continue
                    // 只有"真的做了增强"才落盘：原样返回的存下来等于把没增强的图当增强版
                    if (r.bitmap !== bmp && r.appliedLevel != SuperRes.LEVEL_OFF) {
                        if (OfflineEnhanceStore.save(ctx, key, level, i, r.bitmap, backendId)) {
                            done++
                            saved++
                            setProgress(
                                workDataOf(KEY_DONE to i + 1, KEY_TOTAL to s.pageCount, KEY_SAVED to saved)
                            )
                        }
                    }
                }
                loader.evictAll()
                android.util.Log.i("OfflineEnhance", "done key=$key 本轮落盘 $saved 页")
                Result.success()
            }
        }.getOrElse {
            android.util.Log.w("OfflineEnhance", "失败，稍后重试: ${it.message}")
            Result.retry()
        }
    }

    companion object {
        private const val KEY_COMIC = "comic"
        private const val KEY_DONE = "done"
        private const val KEY_TOTAL = "total"
        private const val KEY_SAVED = "saved"

        /**
         * 单轮最多处理多少页（含跳过）；超过就交回给下一个充电窗口。
         *
         * ★ 这个上限**只管"页数"，管不住"时间"** —— 而 WorkManager 对单个 Worker
         *   有 10 分钟硬超时（超时直接取消协程，不会走到下面的 `Result.retry()`）。
         *   上色后端 4~5 s/页，120 页就是 9~10 分钟，**正好压在线上**；
         *   低端机 8 s/页时必然超时被掐。所以另有 [RUN_BUDGET_MS] 兜住时间，
         *   到点主动交回，让 WorkManager 正常排下一轮，而不是被它强行终止。
         */
        const val MAX_PAGES_PER_RUN = 120

        /**
         * 单轮时间预算：留 2 分钟余量给 WorkManager 的 10 分钟硬超时。
         *
         * 为什么不能只靠 `isStopped`：协程被取消时 `isStopped` 可能来不及被读到
         * （单页推理 4~5 s 内不检查），取消就直接抛 CancellationException，
         * 这一轮已算的页不会落盘、也不会主动重排。主动交回才是可控的。
         */
        private const val RUN_BUDGET_MS = 8L * 60 * 1000

        /** 唯一工作名前缀：一本一个，互不顶替。 */
        private fun workName(comicKey: String) = "offline_enhance:${OfflineEnhance.dirName(comicKey)}"

        /** 所有本任务请求共享的 tag，用于"一键取消全部"。 */
        const val TAG = "offline_enhance"

        /**
         * 为某一本排一次（KEEP：已在排队就不重复排）。
         * 调用方先判 [Prefs.offlineEnhanceOn]。
         */
        fun enqueueFor(ctx: Context, comicKey: String) {
            val req = OneTimeWorkRequestBuilder<OfflineEnhanceWorker>()
                .setInputData(workDataOf(KEY_COMIC to comicKey))
                .setConstraints(
                    Constraints.Builder()
                        .setRequiresCharging(true)
                        .build()
                )
                .addTag(TAG)
                .build()
            runCatching {
                WorkManager.getInstance(ctx)
                    .enqueueUniqueWork(workName(comicKey), ExistingWorkPolicy.KEEP, req)
            }.onFailure {
                android.util.Log.w("OfflineEnhance", "排期失败 $comicKey: ${it.message}")
            }.onSuccess {
                android.util.Log.i("OfflineEnhance", "已排期 $comicKey")
            }
        }

        /** 为书库里**所有**离线副本排一次（开关打开时用）。 */
        fun enqueueForLibrary(ctx: Context) {
            if (!Prefs.offlineEnhanceOn(ctx)) return
            val comics = runCatching { ComicCache.comics(ctx) }.getOrElse {
                android.util.Log.w("OfflineEnhance", "enqueue: 列书失败 ${it.message}")
                return
            }
            android.util.Log.i("OfflineEnhance", "enqueue ${comics.size} 本")
            comics.forEach { enqueueFor(ctx, it.key) }
        }

        /** 取消某本（换档位/清缓存时用）。 */
        fun cancelFor(ctx: Context, comicKey: String) {
            runCatching { WorkManager.getInstance(ctx).cancelUniqueWork(workName(comicKey)) }
        }

        /** 取消全部（关开关时用）。 */
        fun cancelAll(ctx: Context) {
            runCatching { WorkManager.getInstance(ctx).cancelAllWorkByTag(TAG) }
        }

        /** 是否已有排期在跑/排队（设置页副标题用）。 */
        fun isEnqueued(ctx: Context, comicKey: String): Boolean = runCatching {
            WorkManager.getInstance(ctx)
                .getWorkInfosForUniqueWork(workName(comicKey)).get()
                .any { !it.state.isFinished }
        }.getOrDefault(false)
    }
}
