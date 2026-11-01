package com.dsh.comic

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkInfo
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

        // ★ 打不开这本书 = **永久失败**，不能 retry。
        //   原来所有异常都走 `Result.retry()` —— 文件被删/损坏/外置存储没挂上时，
        //   WorkManager 会按指数退避反复重试（几小时内几十次），每次都重新 open、重新失败，
        //   白耗电，还挤占了真正能跑的书的调度窗口。
        //   「打不开」是这本书自己的问题，重试一万次也不会变好 —— 直接 failure 收工。
        //   下次 App 启动的 `enqueueForLibrary` 仍会重新排一次（届时文件可能已经修好）。
        val session = runCatching { ComicSession.open(ctx, comic) }.getOrElse {
            android.util.Log.w("OfflineEnhance", "打不开这本书，放弃（不再重试）: ${it.message}")
            return Result.failure()
        }
        return runCatching {
            session.use { s ->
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
                            EnhanceRequest(
                                level, gain, cap, visible = null, bookKey = key,
                                // 彩页基准色：封面（第 0 页）通常就是彩页，但有的本子
                                // 封面后才是 —— 所以和预览路径一样看前 REF_PAGES 页。
                                // ★ 用 preview()：低清抽样（取原图真实像素，不折半混合），
                                //   一页只占 1/16 内存，不会和正在增强的那页叠成内存尖峰；
                                //   且返回的位图归 previewCache 所有，**不能回收**。
                                refProvider = {
                                    com.dsh.comic.color.PaletteStore.refColorFromPages(
                                        com.dsh.comic.color.PaletteStore.REF_PAGES
                                    ) { p -> loader.preview(p) }
                                },
                            )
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
         *   ★ 2026-11-01 更正：这里原来写「上色后端 4~5 s/页，120 页就是 9~10 分钟，
         *   正好压在线上」—— 那个 4~5 s 是**桌面 CPU** 的数字。真机（Kirin 960）
         *   实测 **20~30 s/页**，120 页要 40~60 分钟，早就远超硬超时了。
         *   也就是说真正起作用的是下面那个 [RUN_BUDGET_MS]（8 分钟），
         *   这个 120 的页数上限在慢机上**根本轮不到**（8 分钟只能跑 ~19 页）。
         */
        const val MAX_PAGES_PER_RUN = 120

        /**
         * 单轮时间预算：留 2 分钟余量给 WorkManager 的 10 分钟硬超时。
         *
         * 为什么不能只靠 `isStopped`：协程被取消时 `isStopped` 可能来不及被读到
         * （预算检查只在**页与页之间**做，单页 20~30 s 内不检查），取消就直接抛
         * CancellationException，这一轮已算的页不会落盘、也不会主动重排。
         * 主动交回才是可控的。
         *
         * ⚠ 余量的算法：最坏情况是「检查时还没到 8 分钟 → 又开始一页」，
         *   所以实际耗时上限 = 8 min + 一页。慢机上单页 30 s 时是 8.5 min，
         *   离 10 min 还有 1.5 min 余量；但如果哪台机器单页超过 2 分钟，
         *   就会撞上硬超时 —— 那时该调这个预算，不是调页数。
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

        /**
         * 进度文案（**纯逻辑**，可 JVM 单测）。
         *
         * 抽出来的原因：真实现要问 WorkManager 拿 `ListenableFuture`（阻塞 + 需要初始化），
         * 在单测里既慢又脆。文案本身是"几本在跑 / 几本排队 / 第几页"的纯字符串逻辑，
         * 值得单独钉住 —— 用户看到的就是这几行字。
         *
         * @param running 正在跑的任务数
         * @param queued 排队中的任务数
         * @param done/total/saved 第一本在跑任务的进度（`running <= 0` 时忽略）
         */
        fun progressText(running: Int, queued: Int, done: Int, total: Int, saved: Int): String {
            if (running <= 0 && queued <= 0) return "空闲（插电后自动开始）"
            if (running <= 0) return "排队中 $queued 本（插电后开始）"
            return buildString {
                append(if (total > 0) "正在处理 $done/$total 页" else "正在处理…")
                if (saved > 0) append("，已存 $saved 页")
                if (queued > 0) append("（还有 $queued 本排队）")
            }
        }

        /**
         * 离线预增强的进度摘要（设置页副标题用）。
         *
         * ## 为什么要它
         * Worker 里 `setProgress(KEY_DONE/KEY_TOTAL/KEY_SAVED)` 一直在写，
         * 但**没有任何地方读** —— 用户完全不知道"在跑"还是"没跑"。
         * AI 上色真机 20~30 秒/页（原来这里写的 4~5 秒是桌面 CPU 的数字）、
         * 一本 200 页要一个多小时，这段时间一点反馈都没有，
         * 很容易被当成"功能坏了"（上一轮加「AI 上色预览」解决"看不到效果"，
         * 这一条解决"看不到进度"，是两件事）。
         *
         * ## ⚠ 必须在后台线程调用
         * `getWorkInfosByTag(...).get()` 是阻塞的 `ListenableFuture`，放主线程就是 ANR。
         *
         * ## 为什么只报"第一本在跑的"
         * 多本并行时各自的 `total` 不同，加在一起（done/total）没有意义。
         * 排队数单独报，用户能知道还有多少在等。
         */
        fun progressSummary(ctx: Context): String = runCatching {
            val infos = WorkManager.getInstance(ctx)
                .getWorkInfosByTag(TAG).get()
                .filter { !it.state.isFinished }
            if (infos.isEmpty()) return@runCatching progressText(0, 0, 0, 0, 0)
            val running = infos.filter { it.state == WorkInfo.State.RUNNING }
            val queued = infos.size - running.size
            if (running.isEmpty()) {
                return@runCatching progressText(0, queued, 0, 0, 0)
            }
            val p = running.first().progress
            progressText(
                running = 1,
                queued = queued,
                done = p.getInt(KEY_DONE, 0),
                total = p.getInt(KEY_TOTAL, 0),
                saved = p.getInt(KEY_SAVED, 0),
            )
        }.getOrDefault("状态未知")
    }
}
