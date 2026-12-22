package com.dsh.comic

import android.app.Activity
import android.app.AlertDialog
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.content.Intent
import android.provider.Settings
import androidx.lifecycle.LifecycleCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 书架「导入」子系统（从 LibraryActivity 拆出）。
 *
 * 拆出来之前 `LibraryActivity` 有 1920 行、7+ 项互不相关的职责，其中**导入**
 * 这块（扫本机 / 扫 SAF 文件夹 / 一键离线缓存订阅正文）
 * 占了 ~330 行，且是全类里**外部调用面最窄、最自洽**的一块：
 * 只被设置页的 4 个按钮调用（`Pages.kt`），不参与书架的渲染与状态机。
 *
 * 与 [ShelfBatch] 同构：**状态与逻辑在这，UI 控件与书架侧能力由 Activity 注入**，
 * 需要回读书架（合并、重新过滤、提示条）的部分走 [Host] 回调，
 * 避免反向依赖整个 Activity。
 *
 * 两条导入路径的差异只有"怎么拿到候选书"，拿到之后的「逐本缓存 + 统计 + 反馈」
 * 完全一致 —— 所以统一收敛到 [importAll]，避免两份几乎相同的循环各自漂移。
 */
class ImportController(
    private val ctx: Activity,
    private val scope: LifecycleCoroutineScope,
    private val host: Host,
) {

    /** 由宿主（LibraryActivity）提供书架侧的刷新能力与提示条 */
    interface Host {
        /** 以最近的扫描结果重建书架（导入完成后要用） */
        fun mergeLibrary()
        fun applyFilter()
        /** 导入后顺带应用一次字号（旧实现如此） */
        fun applySpan()
        fun toastOk(msg: String)
        fun toastErr(msg: String)
        fun warn(msg: String)
        fun info(msg: String)
        /** 当前是否停在「缓存」页（离线缓存完成后要重建该页） */
        fun onCacheTab(): Boolean
        /** 重建「缓存」页 */
        fun rebuildCachePage()
    }

    // ================= 入口：本机扫描 =================

    /**
     * 直接按路径扫常见下载目录与外插 SD 卡，不用让用户去 SAF 里一个个翻。
     *
     * Android 11+ 读这些位置要「所有文件访问」，先按 [ensureAllFilesAccess] 分流。
     */
    fun scanDevice() {
        if (!ensureAllFilesAccess(
                "扫描迅雷下载目录、外插 SD 卡这类位置需要这个权限。\n\n" +
                    "这是本机文件读取权限；喵阅 不会联网，也不会去任何网站抓内容。"
            )
        ) return

        val loader = Feedback.loading(ctx, "正在扫描下载目录和存储卡…")
        scope.launch {
            val found = withContext(Dispatchers.IO) {
                DeviceScanner.scan { msg -> ctx.runOnUiThread { loader.setText(msg) } }
            }
            loader.dismiss()
            if (found.isEmpty()) {
                AlertDialog.Builder(ctx)
                    .setTitle("没找到漫画文件")
                    .setMessage(
                        "扫过这些位置：\n" +
                            DeviceScanner.roots().joinToString("\n") { it.absolutePath } +
                            "\n\n支持 .cbz / .zip / .cbr / .rar / .pdf，或者一个直接装着图片的文件夹。"
                    )
                    .setPositiveButton("知道了", null)
                    .show()
                return@launch
            }
            val known = ComicCache.list(ctx).map { it.originUri }.toSet()
            val todo = found.filter { it.origin !in known }
            if (todo.isEmpty()) {
                host.info("找到 ${found.size} 本，全部已经在书架里了")
                return@launch
            }

            // 原来这里把**所有**结果塞进一个 MultiChoiceItems 对话框。
            // 实测用户库 927 本命中 —— 近千条目的复选框列表既卡死又没法勾选，
            // 而且真正要收的通常只有"还没入库"的那部分。改成：先看汇总 + 按位置挑。
            val groups = todo.groupBy { it.file.parentFile?.name ?: "（根目录）" }
                .toList().sortedByDescending { it.second.size }
            val msg = buildString {
                append("找到 ${found.size} 本，其中 ${todo.size} 本还没在书架里。\n\n")
                append("按位置分布：\n")
                groups.take(8).forEach { (g, v) -> append("  · $g：${v.size} 本\n") }
                if (groups.size > 8) append("  · …另有 ${groups.size - 8} 个位置\n")
                // 单文件导入改成**移动**，文案必须跟着改，
                // 否则用户以为原文件还在，回头发现下载目录空了会以为丢数据。
                val single = todo.count { it.kind != Comic.Kind.FOLDER }
                val dirs = todo.size - single
                append("\n收进书架的方式：\n")
                if (dirs > 0) {
                    append("  · 目录类 $dirs 本：只登记路径，不复制不移动，")
                    append("阅读时直接读原目录（原目录被删/移走会提示失效）\n")
                }
                if (single > 0) {
                    append("  · 单文件 $single 本：移动进应用私有目录，")
                    append("原文件会被删除（不占双份空间）\n")
                }
            }

            fun pickGroup() {
                val names = groups.map { (g, v) -> "$g   （${v.size} 本）" }.toTypedArray()
                AlertDialog.Builder(ctx)
                    .setTitle("选择要收进书架的位置")
                    .setItems(names) { _, i ->
                        val (g, v) = groups[i]
                        if (v.isEmpty()) return@setItems
                        importLocal(v)
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }

            AlertDialog.Builder(ctx)
                .setTitle("找到 ${todo.size} 本未入库")
                .setMessage(msg)
                .setPositiveButton("全部收进") { _, _ -> importLocal(todo) }
                .setNeutralButton("按位置挑") { _, _ -> pickGroup() }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun importLocal(picked: List<DeviceScanner.Found>) {
        importAll(
            picked,
            loadingText = "准备导入 ${picked.size} 本…",
            itemLabel = { it.title },
            importer = { f, msg -> ComicCache.importLocal(ctx, f, msg) },
            // 与旧实现一致：本机路径只报成功数，失败提示也是同一句
            summaryOf = { "已收进书架 ${it.ok} 本${existingDuplicateSuffix(it.duplicates)}" },
            emptyErr = "导入失败，文件可能不可读",
        )
    }

    // ================= 入口：SAF 文件夹 =================

    /** 用户已选好文件夹：扫出里面的漫画，一次性收进书库 */
    fun importFolder(tree: Uri) {
        val loader = Feedback.loading(ctx, "正在扫描文件夹…")
        scope.launch {
            // 扫描、索引读取与重复分类都在 IO：`ComicCache.list` 要解析索引 JSON，
            // 大书架时落在主线程会卡顿；主线程只做弹提示与导入编排。
            val (scanned, classified) = withContext(Dispatchers.IO) {
                val list = runCatching { LibraryScanner.scan(ctx, tree) }.getOrDefault(emptyList())
                val existingIds = ComicCache.list(ctx).map { it.id }.toSet()
                val c = classifyImportCandidates(existingIds, list) { ComicCache.idOf(it) }
                list to c
            }
            if (scanned.isEmpty()) {
                loader.dismiss()
                host.warn("这个文件夹里没找到漫画")
                return@launch
            }
            loader.dismiss()
            // 全重复：已在书架的副本跳过并计数，主线程只弹汇总提示。
            if (classified.fresh.isEmpty()) {
                host.info(importNoNewSummary(scanned.size, classified.duplicates))
                return@launch
            }
            importAll(
                classified.fresh,
                loadingText = "准备导入 ${classified.fresh.size} 本…",
                itemLabel = { it.title },
                importer = { c, _ -> ComicCache.import(ctx, c) },
                duplicates = classified.duplicates,
                // 旧实现有三档措辞：全成功 / 部分失败（带 warn 语气）/ 全失败
                summaryOf = { st ->
                    val dup = existingDuplicateSuffix(st.duplicates)
                    if (st.failed.isEmpty()) "导入完成：${st.ok} 本已收进书架$dup"
                    else "导入 ${st.ok} 本，${st.failed.size} 本失败（文件可能不可读）$dup"
                },
                emptyErr = "导入失败：文件可能已不可读",
            )
        }
    }

    // ================= 入口：一键离线缓存订阅正文 =================

    /** 一键把全部已启用订阅源的文章正文存到本地 */
    fun cacheAllOffline() {
        val srcs = Prefs.enabledSources(ctx)
        if (srcs.isEmpty()) { host.warn("没有启用的订阅源，先去「发现」加几个"); return }
        val loader = Feedback.loading(ctx, "正在离线缓存 ${srcs.size} 个源…")
        scope.launch {
            var items = 0
            var saved = 0
            val failedNames = ArrayList<String>()
            for ((idx, s) in srcs.withIndex()) {
                loader.setText("正在缓存 ${idx + 1}/${srcs.size}：${s.name}")
                val r = withContext(Dispatchers.IO) {
                    runCatching { FeedRepository.load(ctx, s.url, false) }.getOrNull()
                }
                if (r == null) {
                    // 名字为空时退化到源地址；地址也空才记「未命名源」
                    failedNames.add(s.name.ifBlank { s.url.ifBlank { "未命名源" } })
                    continue
                }
                for (it in r.feed.items) {
                    items++
                    // 与旧实现逐字一致：先看正文非空，再看 save 的返回值
                    // （save 返回"是不是新写的"，重跑同一篇不会重复计数）
                    if (it.content.isNotBlank() &&
                        ArticleCache.save(ctx, it.guid, it.content)
                    ) saved++
                }
            }
            loader.dismiss()
            when {
                saved > 0 -> host.toastOk("离线缓存完成：新增 $saved 篇（扫描 $items 篇）")
                failedNames.size == srcs.size -> host.toastErr("全部 ${srcs.size} 个源都抓取失败，检查网络")
                else -> host.info("没有新内容可缓存（扫描 $items 篇）")
            }
            if (failedNames.isNotEmpty() && failedNames.size < srcs.size) {
                host.warn(formatOfflineFailureSummary(failedNames))
            }
            if (host.onCacheTab()) host.rebuildCachePage()
        }
    }

    // ================= 统一的「逐本导入 + 统计 + 反馈」 =================

    /** 一次批量导入的滚动统计（两条路径共用） */
    private class Stats(val total: Int) {
        var ok = 0
        var currentTitle = ""
        var duplicates = 0
        var lastFailure: Throwable? = null
        val failed = ArrayList<ImportFailure>()
    }

    /**
     * 逐本导入 + 进度提示 + 汇总反馈。
     *
     * 两条导入路径（本机 / SAF）的差异只有三处：
     * 1. 怎么拿到候选（调用方已扫好，传 [items]）；
     * 2. 单本怎么导（[importer]）；
     * 3. 反馈措辞（[summaryOf] / [emptyErr]）。
     * 其余（循环、进度文案 `(i/n) msg`、失败清单弹窗、收尾刷新）完全一致，
     * 抽到这里避免两份实现各自漂移 —— 之前「换源」「删副本」就吃过这种亏。
     *
     * [importer] 的第二个参数是 `进度回调`：上层直接把它转给底层。
     * [R] 是单本导入的返回类型（本机/SAF 都是 `Entry?`），
     * 用 [onResult] 把它翻成对 [Stats] 的累加 —— 这样通用层不必知道具体类型。
     */
    private fun <T, R> importAll(
        items: List<T>,
        loadingText: String,
        itemLabel: (T) -> String,
        importer: suspend (T, (String) -> Unit) -> R?,
        onResult: (R?, Stats) -> Unit = { r, st ->
            if (r == null) {
                // ComicCache.import 内部吞掉异常返回 null（如损坏 ZIP 被婉拒），
                // 此时 lastFailure 为空，给一句用户看得懂的原因而不是「请求失败」。
                val reason = importFailureReason(st.lastFailure)
                st.failed.add(ImportFailure(st.currentTitle, reason))
            } else st.ok++
        },
        summaryOf: (Stats) -> String = { "导入完成：${it.ok} 本" },
        emptyErr: String = "导入失败：文件可能不可读",
        duplicates: Int = 0,
    ) {
        if (items.isEmpty()) return
        val loader = Feedback.loading(ctx, loadingText)
        scope.launch {
            val st = Stats(items.size)
            st.duplicates = duplicates
            for ((i, x) in items.withIndex()) {
                st.currentTitle = itemLabel(x)
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        // ★ 必须传对象本身、不能传它的 title/下标 ——
                        // 原来本机那条路的进度回调里写的是 `${i + 1}/${picked.size}`，
                        // 在这里由通用层补给，语义一致。
                        importer(x) { msg -> ctx.runOnUiThread { loader.setText("(${i + 1}/${st.total})  $msg") } }
                    }
                }
                st.lastFailure = result.exceptionOrNull()
                onResult(result.getOrNull(), st)
            }
            loader.dismiss()
            host.mergeLibrary()
            host.applyFilter()
            if (st.ok > 0) {
                // 首次导入成功：把「下一步点哪」并进这条成功提示里。
                // 不另弹一条 —— Feedback 同一时刻只留一条，紧接着弹会把成功反馈覆盖掉；
                // 合并成一条既不打断，也刚好在用户最有疑问的那一刻给出方向。
                val first = !Prefs.firstImportHinted(ctx)
                if (first) Prefs.setFirstImportHinted(ctx, true)
                val hint = if (first) " · 点封面开读，底部「翻页/连续」可切换阅读方式" else ""
                host.toastOk(summaryOf(st) + hint)
            } else host.toastErr(emptyErr)
            if (st.failed.isNotEmpty()) {
                val all = st.failed.toList()
                // 失败清单（v0.13.459）：列表最多先展示 20 条（防弹窗撑爆），
                // 完整清单可「查看全部」，或一键「复制清单」带走排查。
                val builder = AlertDialog.Builder(ctx)
                    .setTitle("这些没导进来（${all.size} 本）")
                    .setMessage(formatImportFailureLines(all))
                    .setPositiveButton("复制清单") { _, _ ->
                        copyImportFailureList(all)
                        host.toastOk("已复制 ${all.size} 本失败清单")
                    }
                    .setNegativeButton("关闭", null)
                if (all.size > IMPORT_FAILURE_SHOW_LIMIT) {
                    builder.setNeutralButton("查看全部") { _, _ ->
                        AlertDialog.Builder(ctx)
                            .setTitle("全部失败文件（${all.size} 本）")
                            .setMessage(formatImportFailureCopy(all))
                            .setPositiveButton("关闭", null)
                            .show()
                    }
                }
                builder.show()
            }
            // 导入后应用一次字号（与旧实现一致：导入路径会顺带刷新排版）
            host.applySpan()
        }
    }

    // ================= 权限分流 =================

    /**
     * Android 11+ 读公共目录要「所有文件访问」。
     * @return true = 已有权限、可以继续；false = 已弹引导（或正要跳设置），调用方应 return
     */
    private fun ensureAllFilesAccess(message: String): Boolean {
        if (Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()) return true
        AlertDialog.Builder(ctx)
            .setTitle("需要「所有文件访问」权限")
            .setMessage(message)
            .setPositiveButton("去授权") { _, _ ->
                runCatching {
                    ctx.startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            Uri.parse("package:${ctx.packageName}")
                        )
                    )
                }.onFailure {
                    runCatching {
                        ctx.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
        return false
    }

    /** 把失败清单（全部条目）写进系统剪贴板；剪贴板异常时静默（不打断收尾流程）。 */
    private fun copyImportFailureList(failures: List<ImportFailure>) {
        runCatching {
            val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
            cm?.setPrimaryClip(
                android.content.ClipData.newPlainText("导入失败清单", formatImportFailureCopy(failures))
            )
        }
    }
}

/** 离线缓存失败名单最多在汇总里列前几个，超出用「等 N 个」省略 */
internal const val OFFLINE_FAILURE_LIST_LIMIT = 5

/** 单个失败源名在汇总里的最长字符数，超出截断加 `…`（避免长 URL 把提示撑长） */
internal const val OFFLINE_FAILURE_NAME_MAX = 24

/**
 * 汇总「离线缓存有哪些源没抓到」的失败名单（纯函数，便于单测）。
 *
 * 同名源先去重；列出前 [OFFLINE_FAILURE_LIST_LIMIT] 个，单个名字过长截到
 * [OFFLINE_FAILURE_NAME_MAX] 字符（超出加 `…`）；总数与省略计数按去重后口径；
 * 空名单返回空串。全失败的主干文案（检查网络）由调用方保留，这里只补名单。
 */
internal fun formatOfflineFailureSummary(failedNames: List<String>): String {
    if (failedNames.isEmpty()) return ""
    val names = failedNames.distinct()
    val shown = names.take(OFFLINE_FAILURE_LIST_LIMIT).joinToString("、") { n ->
        if (n.length > OFFLINE_FAILURE_NAME_MAX) n.take(OFFLINE_FAILURE_NAME_MAX - 1) + "…" else n
    }
    val tail = if (names.size > OFFLINE_FAILURE_LIST_LIMIT) " 等 ${names.size} 个" else ""
    return "有 ${names.size} 个源没抓到：$shown$tail（稍后再试）"
}

/** 导入批次分类结果：[fresh] 待导入的新候选，[duplicates] 已存在书架被跳过的数量。 */
internal data class ImportCandidates<T>(val fresh: List<T>, val duplicates: Int)

/**
 * 按确定性 key 把候选分成「新候选 / 已存在」两组。
 *
 * key 必须与底层去重口径一致（SAF 走 [ComicCache.idOf]，本机走 [ComicCache.remoteId]）；
 * 这里只做 key 确定性命中，不做首图指纹近重复比对（二期）。
 */
internal fun <T> classifyImportCandidates(
    existingKeys: Set<String>,
    candidates: List<T>,
    key: (T) -> String,
): ImportCandidates<T> {
    var dup = 0
    val fresh = ArrayList<T>(candidates.size)
    for (c in candidates) {
        if (key(c) in existingKeys) dup++ else fresh.add(c)
    }
    return ImportCandidates(fresh, dup)
}

/** 「已存在」段后缀：重复数为 0 时不出现，避免给既有文案挂空括号。量词与导入流程一致用「本」。 */
internal fun existingDuplicateSuffix(duplicates: Int): String =
    if (duplicates > 0) "（${duplicates} 本已存在）" else ""

/**
 * 「没有新导入」汇总文案（纯函数）。
 *
 * 全重复时点明「都已存在」；部分重复只报已存在数；没有重复候选时退化为「没有新导入」。
 */
internal fun importNoNewSummary(scanned: Int, duplicates: Int): String =
    when {
        scanned > 0 && scanned == duplicates -> "没有新导入（$scanned 本都已存在）"
        duplicates > 0 -> "没有新导入（$duplicates 本已存在）"
        else -> "没有新导入"
    }

/** 单本导入失败项：书名 + 归一化后的失败原因。 */
internal data class ImportFailure(val title: String, val reason: String)

/**
 * 归一化失败原因（纯函数，便于单测）：异常消息空白/缺失时退回异常类名，再兜底通用文案；
 * 与 [UpdateFailureMessage] 口径一致，避免失败清单里出现空白原因。
 */
internal fun normalizeFailureReason(t: Throwable?): String {
    val msg = t?.message?.trim().orEmpty()
    if (msg.isNotEmpty()) return msg
    val cls = t?.javaClass?.simpleName.orEmpty()
    if (cls.isNotEmpty()) return cls
    return "请求失败"
}

/** 导入失败清单里给用户看的原因：有异常用归一化后的异常原因，否则用「文件不可读或已损坏」（底层吞异常返回 null）。 */
internal fun importFailureReason(t: Throwable?): String =
    t?.let { normalizeFailureReason(it) } ?: "文件不可读或已损坏"

/** 导入失败清单弹窗里最多先列出的条数（超出提示看全部/复制）。 */
internal const val IMPORT_FAILURE_SHOW_LIMIT = 20

/**
 * 导入失败清单的弹窗文案（纯函数，v0.13.459）：每条一行「文件名：原因」；
 * 超过 [limit] 条时截到 limit 并提示还有多少条（完整清单走 [formatImportFailureCopy]）。
 * 空清单返回空串。
 */
internal fun formatImportFailureLines(
    failures: List<ImportFailure>,
    limit: Int = IMPORT_FAILURE_SHOW_LIMIT,
): String {
    if (failures.isEmpty()) return ""
    val safeLimit = limit.coerceAtLeast(1)
    val shown = failures.take(safeLimit).joinToString("\n") { "${it.title}：${it.reason}" }
    val rest = failures.size - safeLimit
    return if (rest > 0) "$shown\n…另有 $rest 本失败，点「复制清单」可复制全部" else shown
}

/** 复制到剪贴板的完整失败清单：每条「文件名：原因」一行，不截断。 */
internal fun formatImportFailureCopy(failures: List<ImportFailure>): String =
    failures.joinToString("\n") { "${it.title}：${it.reason}" }
