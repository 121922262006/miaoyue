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
        // ★ 2026-11-01：入参从「一本书」改成「一串书」，由**一个** Worker 串行跑完。
        //   见 [enqueueForLibrary] 的注释：原来一本一个 Worker，WorkManager 的默认
        //   线程池把它们全放进来了（真机实测最大并发 **11 本**），11 份推理抢同一颗
        //   CPU，单页从 **12 s 变成 85 s**（7 倍），8 分钟预算连一本都跑不完。
        //   兼容旧排期：老版本排进去的请求只带 KEY_COMIC 一个 key。
        val keys = inputData.getStringArray(KEY_COMICS)
            ?: listOfNotNull(inputData.getString(KEY_COMIC)).toTypedArray()
        if (keys.isEmpty()) return Result.success()
        val level = Prefs.superResLevel(ctx)
        if (level == SuperRes.LEVEL_OFF) return Result.success()

        // 后端在这里定一次：**落盘与阅读端读取必须用同一个 id**，
        // 否则会出现"任务明明跑了、阅读时却读不到"（写进了 A 目录、读的是 B 目录）。
        val backend = EnhanceBackends.current(ctx)
        val backendId = backend.id
        val byKey = runCatching { ComicCache.comics(ctx).associateBy { it.key } }
            .getOrDefault(emptyMap())

        // 时间预算见 RUN_BUDGET_MS 的注释（WorkManager 10 分钟硬超时）。
        // ★ 预算现在是**整轮共享**的（不再每本一份）：原来每本 8 分钟，24 本加起来
        //   能跑 3 小时，而 WorkManager 对单个 Worker 只有 10 分钟 —— 那套预算
        //   在并行时根本轮不到生效，串行后才有意义。
        val deadline = System.currentTimeMillis() + RUN_BUDGET_MS
        var savedTotal = 0
        var booksTouched = 0

        for (key in keys) {
            if (isStopped) return Result.retry()      // 被打断：下次接着来
            if (System.currentTimeMillis() >= deadline) {
                android.util.Log.i(
                    "OfflineEnhance",
                    "本轮到时间预算，交回下一轮（已处理 $booksTouched 本 / 共 ${keys.size} 本，落盘 $savedTotal 页）"
                )
                return Result.retry()
            }
            val comic = byKey[key] ?: continue
            booksTouched++
            savedTotal += runBook(
                ctx, comic, key, level, backend, backendId, deadline,
                bookIdx = booksTouched, bookCount = keys.size,
            )
        }
        android.util.Log.i("OfflineEnhance", "整库跑完：$booksTouched 本，本轮落盘 $savedTotal 页")
        return Result.success()
    }

    /**
     * 跑一本书，返回本轮落盘的页数。
     *
     * 内部**不再返回 [Result]**：一本书打不开或中途出错，只跳过这一本，
     * 不能把整批打成 failure/retry —— 串行之后一本书出错会连累后面所有书。
     */
    private suspend fun runBook(
        ctx: android.content.Context,
        comic: Comic,
        key: String,
        level: Int,
        backend: EnhanceBackend,
        backendId: String,
        deadline: Long,
        bookIdx: Int,
        bookCount: Int,
    ): Int {
        // ★ 打不开这本书 = **永久失败**，不能 retry。
        //   原来所有异常都走 `Result.retry()` —— 文件被删/损坏/外置存储没挂上时，
        //   WorkManager 会按指数退避反复重试（几小时内几十次），每次都重新 open、重新失败，
        //   白耗电，还挤占了真正能跑的书的调度窗口。
        //   「打不开」是这本书自己的问题，重试一万次也不会变好 —— 跳过它。
        //   下次 App 启动的 `enqueueForLibrary` 仍会重新排一次（届时文件可能已经修好）。
        val session = runCatching { ComicSession.open(ctx, comic) }.getOrElse {
            android.util.Log.w("OfflineEnhance", "打不开这本书，跳过: ${it.message}")
            return 0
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
                // 出书自检（B5，BookQc）：逐页量纸白/暗部/页边三项，只打日志不拦截。
                var qcTotal = 0
                var qcFlagged = 0
                // ★ 预算由**整轮**统一给（[doWork] 里的 deadline），这里只读不再新起一份：
                //   每本各给 8 分钟的话，串行 24 本就是 3 小时，而 Worker 只有 10 分钟。
                for (i in 0 until s.pageCount) {
                    // 被打断 / 到点：直接跳出这一本，交回 [doWork] 决定整体 retry。
                    if (isStopped) return saved
                    if (done >= MAX_PAGES_PER_RUN) break
                    if (System.currentTimeMillis() >= deadline) break
                    // 已落盘 / 已被门禁判过「不落盘」都算处理完：后者若不复用标记，
                    // 下一轮会重新增强再拦一次，白烧算力且永远跑不完（见 OfflineEnhanceStore.isRejected）。
                    if (OfflineEnhanceStore.has(ctx, key, level, i, backendId) ||
                        OfflineEnhanceStore.isRejected(ctx, key, level, i, backendId)
                    ) { done++; continue }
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
                                // ★ skip = 重试窗口递进（0 → 8 → 16…），与预览路径同口径。
                                refProvider = { skip ->
                                    com.dsh.comic.color.PaletteStore.refStatsFromPages(
                                        com.dsh.comic.color.PaletteStore.REF_PAGES,
                                        skip,
                                    ) { p -> loader.preview(p) }
                                },
                                // 服务端上色要参考页**原图**（PC 侧 precompute_context 编码进
                                // 扩散条件，准则一）。判据与上面同一个 refStatsFrom，不会错位。
                                // 返回的位图归 previewCache 所有，后端只读不回收。
                                refPageProvider = { skip ->
                                    com.dsh.comic.color.PaletteStore.refPageFromPages(
                                        com.dsh.comic.color.PaletteStore.REF_PAGES,
                                        skip,
                                    ) { p -> loader.preview(p) }
                                },
                            )
                        )
                    }.getOrNull() ?: continue
                    // 只有"真的做了增强"才落盘：原样返回的存下来等于把没增强的图当增强版
                    if (r.bitmap !== bmp && r.appliedLevel != SuperRes.LEVEL_OFF) {
                        // ★ 自检在 save 之前量：此时原页 bmp 与成图 r.bitmap 都在内存里，
                        //   顺手量一份几乎零成本（<50ms，对比 12s/页的增强）。
                        //   只打日志不拦截 —— 自检是体检报告，不是质检门禁（见 BookQc 注释）。
                        // ★ 2026-11-16：从「体检报告」升级成「门禁」——超标即不落盘，阅读端退回原图。
                        //   这是"上色不影响阅读"唯一的硬保证。
                        //   两个边界条件：
                        //   ① 只对**改色**后端生效（backend.changesColor）：超分/锐化不改色，
                        //      量出来的偏色是原扫描件本来就有的，拦它等于白丢合格结果；
                        //   ② 拦下的页写 .rejected 标记：否则下一轮会重新增强再拦一次，
                        //      一本 200 页里 90 页被挡 = 每轮白烧约 18 分钟算力。
                        if (com.dsh.comic.color.BookQc.ENABLED && backend.changesColor) {
                            val qc = runCatching {
                                com.dsh.comic.color.BookQc.measure(r.bitmap, bmp)
                            }.getOrNull()
                            if (qc != null) {
                                qcTotal++
                                val v = qc.violations()
                                val rejected = v.isNotEmpty()
                                // ★ P2-7：门禁的决定要留证据，不能只活在一次 logcat 里。
                                //   被拦的页尤其要记——它不产出 jpg，设置页的"已落盘 N 页"里
                                //   看不到它，不写这里就彻底消失。写失败不影响主流程。
                                com.dsh.comic.color.BookQcReport.append(
                                    ctx, key, level, backendId,
                                    com.dsh.comic.color.BookQcReport.entryOf(i, qc, rejected),
                                )
                                if (rejected) {
                                    qcFlagged++
                                    android.util.Log.i(
                                        "BookQc",
                                        "$key p$i ${qc.describe()} ⚠ ${v.joinToString("；")} → 不落盘"
                                    )
                                    OfflineEnhanceStore.markRejected(ctx, key, level, i, backendId)
                                    // 算力已经花掉了，计入本轮预算，否则 MAX_PAGES_PER_RUN 会失效
                                    done++
                                    continue
                                }
                                android.util.Log.i("BookQc", "$key p$i ${qc.describe()}")
                            }
                        }
                        if (OfflineEnhanceStore.save(ctx, key, level, i, r.bitmap, backendId)) {
                            done++
                            saved++
                            setProgress(
                                workDataOf(
                                    KEY_DONE to i + 1, KEY_TOTAL to s.pageCount, KEY_SAVED to saved,
                                    KEY_BOOK to bookIdx, KEY_BOOKS to bookCount,
                                )
                            )
                        }
                    }
                }
                loader.evictAll()
                android.util.Log.i("OfflineEnhance", "done key=$key 本轮落盘 $saved 页")
                if (com.dsh.comic.color.BookQc.ENABLED && qcTotal > 0) {
                    android.util.Log.i(
                        "BookQc",
                        "本书自检：$qcFlagged/$qcTotal 页点名" +
                            if (qcFlagged == 0) "（三项全过）"
                            else "（阈值：纸白≤10 暗部≤14 暖偏≤6 页边≤10；已拦下不落盘，阅读时退回原图）"
                    )
                }
                saved
            }
        }.getOrElse {
            android.util.Log.w("OfflineEnhance", "这本书失败，跳过: ${it.message}")
            0
        }
    }

    companion object {
        private const val KEY_COMIC = "comic"
        private const val KEY_COMICS = "comics"
        private const val KEY_DONE = "done"
        private const val KEY_TOTAL = "total"
        private const val KEY_SAVED = "saved"

        /** 整库串行后的"第几本"：`第 3/24 本`。见 [CHAIN]。 */
        private const val KEY_BOOK = "book"
        private const val KEY_BOOKS = "books"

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

        /**
         * 整库串行的**唯一**工作名。
         *
         * ★ 2026-11-01：原来是「一本一个唯一工作名」，24 本 = 24 个互不相干的请求，
         *   WorkManager 把它们**全放进默认线程池**同时跑 —— 真机实测最大并发 **11 本**，
         *   11 份 ONNX 推理抢一颗 CPU，单页从 **12 s 变成 85 s**（7 倍）。
         *   8 分钟预算下每本只够 5~6 页，整库等于没跑。
         *
         *   现在整库是**一个**请求、Worker 内部按顺序跑，WorkManager 天然只有一个实例，
         *   不需要信号量也不需要改 WorkManager 配置。
         */
        private const val CHAIN = "offline_enhance:library"

        /** 所有本任务请求共享的 tag，用于"一键取消全部"。 */
        const val TAG = "offline_enhance"

        private fun request(keys: Array<String>) =
            OneTimeWorkRequestBuilder<OfflineEnhanceWorker>()
                .setInputData(workDataOf(KEY_COMICS to keys))
                .setConstraints(
                    Constraints.Builder()
                        .setRequiresCharging(true)
                        .build()
                )
                .addTag(TAG)
                .build()

        /**
         * 为某一本排一次（KEEP：已有整库任务在跑就不顶掉它）。
         *
         * 调用方先判 [Prefs.offlineEnhanceOn]。单本排期现在也是走同一个唯一工作名 ——
         * 并发就是上面那个 bug 的来源，不给它留后门。
         */
        fun enqueueFor(ctx: Context, comicKey: String) {
            runCatching {
                WorkManager.getInstance(ctx)
                    .enqueueUniqueWork(CHAIN, ExistingWorkPolicy.KEEP, request(arrayOf(comicKey)))
            }.onFailure {
                android.util.Log.w("OfflineEnhance", "排期失败 $comicKey: ${it.message}")
            }.onSuccess {
                android.util.Log.i("OfflineEnhance", "已排期 $comicKey")
            }
        }

        /**
         * 为书库里**所有**离线副本排一次（开关打开时、以及每次 App 启动时用）。
         *
         * ## 为什么用 KEEP 而不是 REPLACE
         * 任务没跑完时会一直 `Result.retry()` 挂着，KEEP 让它保持不动（已落盘的页
         * 下一轮会跳过，重启没有收益）；等它真的跑完（`Result.success()`）之后
         * KEEP 才会排新的 —— 那时正是"想看看有没有新书"的时机。
         */
        fun enqueueForLibrary(ctx: Context) {
            if (!Prefs.offlineEnhanceOn(ctx)) return
            val comics = runCatching { ComicCache.comics(ctx) }.getOrElse {
                android.util.Log.w("OfflineEnhance", "enqueue: 列书失败 ${it.message}")
                return
            }
            if (comics.isEmpty()) return
            // ★ 排队顺序 = **最近打开的书优先**。
            //   单轮预算只有 8 分钟（慢机 ~20 s/页 → 24 页），队列长度远超一轮能跑的量，
            //   所以"先跑哪本"直接决定用户第一眼看到什么。按 `ComicCache` 的原始顺序
            //   （基本是扫描顺序）排的话，正在追的那本可能排在 24 本的最后 ——
            //   要等好几个充电窗口才轮到，用户会认为"整本上色没生效"。
            val keys = comics
                .sortedByDescending { Prefs.openedAt(ctx, it.key) }
                .map { it.key }.toTypedArray()
            android.util.Log.i("OfflineEnhance", "enqueue ${keys.size} 本（串行）")
            runCatching {
                WorkManager.getInstance(ctx)
                    .enqueueUniqueWork(CHAIN, ExistingWorkPolicy.KEEP, request(keys))
            }.onFailure {
                android.util.Log.w("OfflineEnhance", "排期失败: ${it.message}")
            }
        }

        /** 取消某本：整库是串行的，取消一本只能取消整条队列。 */
        fun cancelFor(ctx: Context, comicKey: String) = cancelAll(ctx)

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
         * @param done/total/saved 当前这本书的进度（`running <= 0` 时忽略）
         * @param book/books 整库串行后的位置（`第 3/24 本`）；未知时传 0 就不显示。
         *   ★ 整库串行之后「排队中 N 本」这个说法没意义了 —— 队列里只有 **1** 个任务，
         *   而它内部要跑 24 本。不显示 `第几本` 的话，用户看到的是
         *   「正在处理 12/69 页」一直停在那儿，不知道前面还有多少。
         */
        fun progressText(
            running: Int,
            queued: Int,
            done: Int,
            total: Int,
            saved: Int,
            book: Int = 0,
            books: Int = 0,
        ): String {
            if (running <= 0 && queued <= 0) return "空闲（插电后自动开始）"
            if (running <= 0) return "排队中 $queued 本（插电后开始）"
            return buildString {
                val hasBook = book > 0 && books > 0
                if (total > 0) {
                    append(if (hasBook) "正在处理 第 $book/$books 本 · $done/$total 页"
                    else "正在处理 $done/$total 页")
                } else {
                    append(if (hasBook) "正在处理 第 $book/$books 本" else "正在处理…")
                }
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
         * ## 为什么只报"正在跑的那一个"
         * 整库串行之后队列里只有一个任务（见 [CHAIN]），多任务只可能是旧版本排下的，
         * 加在一起（done/total）没有意义。排队数单独报，用户能知道还有多少在等。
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
                book = p.getInt(KEY_BOOK, 0),
                books = p.getInt(KEY_BOOKS, 0),
            )
        }.getOrDefault("状态未知")
    }
}
