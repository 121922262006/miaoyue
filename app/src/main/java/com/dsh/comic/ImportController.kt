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
 * 书架「导入」子系统（2026-10-11 从 LibraryActivity 拆出）。
 *
 * 拆出来之前 `LibraryActivity` 有 1920 行、7+ 项互不相关的职责，其中**导入**
 * 这块（扫本机 / 扫 SAF 文件夹 / 从皮皮喵导入 / 一键离线缓存订阅正文）
 * 占了 ~330 行，且是全类里**外部调用面最窄、最自洽**的一块：
 * 只被设置页的 4 个按钮调用（`Pages.kt`），不参与书架的渲染与状态机。
 *
 * 与 [ShelfBatch] 同构：**状态与逻辑在这，UI 控件与书架侧能力由 Activity 注入**，
 * 需要回读书架（合并、重新过滤、提示条）的部分走 [Host] 回调，
 * 避免反向依赖整个 Activity。
 *
 * 三条导入路径的差异只有"怎么拿到候选书"，拿到之后的「逐本缓存 + 统计 + 反馈」
 * 完全一致 —— 所以统一收敛到 [importAll]，避免三份几乎相同的循环各自漂移。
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

            // ★ 2026-11-09：原来这里把**所有**结果塞进一个 MultiChoiceItems 对话框。
            //   实测用户库 927 本命中 —— 近千条目的复选框列表既卡死又没法勾选，
            //   而且真正要收的通常只有"还没入库"的那部分。改成：先看汇总 + 按位置挑。
            val groups = todo.groupBy { it.file.parentFile?.name ?: "（根目录）" }
                .toList().sortedByDescending { it.second.size }
            val msg = buildString {
                append("找到 ${found.size} 本，其中 **${todo.size} 本**还没在书架里。\n\n")
                append("按位置分布：\n")
                groups.take(8).forEach { (g, v) -> append("  · $g：${v.size} 本\n") }
                if (groups.size > 8) append("  · …另有 ${groups.size - 8} 个位置\n")
                // ★ 2026-11-11：单文件导入改成**移动**，文案必须跟着改，
                //   否则用户以为原文件还在，回头发现下载目录空了会以为丢数据。
                val single = todo.count { it.kind != Comic.Kind.FOLDER }
                val dirs = todo.size - single
                append("\n收进书架的方式：\n")
                if (dirs > 0) {
                    append("  · **目录类 $dirs 本**：只登记路径，不复制不移动，")
                    append("阅读时直接读原目录（原目录被删/移走会提示失效）\n")
                }
                if (single > 0) {
                    append("  · **单文件 $single 本**：**移动**进应用私有目录，")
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
            summaryOf = { "已收进书架 ${it.ok} 本" },
            emptyErr = "导入失败，文件可能不可读",
        )
    }

    // ================= 入口：SAF 文件夹 =================

    /** 用户已选好文件夹：扫出里面的漫画，一次性收进书库 */
    fun importFolder(tree: Uri) {
        val loader = Feedback.loading(ctx, "正在扫描文件夹…")
        scope.launch {
            val list = withContext(Dispatchers.IO) {
                runCatching { LibraryScanner.scan(ctx, tree) }.getOrDefault(emptyList())
            }
            if (list.isEmpty()) {
                loader.dismiss()
                host.warn("这个文件夹里没找到漫画")
                return@launch
            }
            loader.dismiss()
            importAll(
                list,
                loadingText = "准备导入 ${list.size} 本…",
                itemLabel = { it.title },
                importer = { c, _ -> ComicCache.import(ctx, c) },
                // 旧实现有三档措辞：全成功 / 部分失败（带 warn 语气）/ 全失败
                summaryOf = { st ->
                    if (st.failed.isEmpty()) "导入完成：${st.ok} 本已收进书架"
                    else "导入 ${st.ok} 本，${st.failed.size} 本失败（文件可能不可读）"
                },
                emptyErr = "导入失败：文件可能已不可读",
            )
        }
    }

    // ================= 入口：皮皮喵 =================

    /**
     * 皮皮喵默认把漫画存在私有目录，其他 App 读不到；
     * 但它「缓存管理 → 迁移数据到外部储存」会把内容搬到公共目录，那就可读了。
     */
    fun importFromPpcat() {
        if (!ensureAllFilesAccess(
                "皮皮喵把漫画搬到了公共目录，但 Android 11 起，\n" +
                    "读取那个目录需要你手动授予「所有文件访问」。\n\n" +
                    "这是本机文件读取权限，用来把漫画收进喵阅；\n" +
                    "喵阅 不会联网、也不会去任何网站抓内容。"
            )
        ) return

        if (!PpcatImporter.available()) {
            AlertDialog.Builder(ctx)
                .setTitle("没找到皮皮喵的缓存目录")
                .setMessage(
                    "喵阅 找的是：\n${PpcatImporter.rootPath()}\n\n" +
                        "请先在皮皮喵里操作一次：\n" +
                        "设置 → 缓存管理 → 打开「外部储存位置」+ 点「迁移数据到外部储存」\n\n" +
                        "搬完之后再回来点这里。"
                )
                .setPositiveButton("知道了", null)
                .show()
            return
        }

        // ★ 2026-11-15【流式】这里只列目录名/书名（一次 readdir/本），
        //   不再把全库每本的每个页文件都 stat 一遍才让用户选。
        val loader = Feedback.loading(ctx, "正在列出皮皮喵缓存目录…")
        scope.launch {
            val summaries = withContext(Dispatchers.IO) { PpcatImporter.summaries() }
            loader.dismiss()
            if (summaries.isEmpty()) {
                AlertDialog.Builder(ctx)
                    .setTitle("目录里还没有可导入的漫画")
                    .setMessage(
                        "找到了目录，但里面还没有章节。\n\n" +
                            "可能迁移还在进行中——皮皮喵搬完一本的时间取决于体积，\n" +
                            "等一会儿再点一次试试。"
                    )
                    .setPositiveButton("知道了", null)
                    .show()
                return@launch
            }
            showPpcatPicker(summaries)
        }
    }

    /**
     * 列出可导入的书，让用户挑。列表基于轻量摘要（没有页数/体积），
     * 真正的章节读取推迟到导入循环里逐本进行。
     */
    private fun showPpcatPicker(summaries: List<PpcatImporter.BookSummary>) {
        val freshCounts = summaries.map { PpcatImporter.newChapterCount(ctx, it) }
        val labels = summaries.mapIndexed { i, s ->
            buildString {
                append(s.title)
                append("   ")
                append("本批 ${s.chapterNames.size} 章")
                if (freshCounts[i] == 0) append("   [本批已导入]")
                else append("   [待导 ${freshCounts[i]} 章]")
            }
        }.toTypedArray()
        // 只按「这一批有没有新章节」勾选，一键补齐所有批次。
        val checked = BooleanArray(summaries.size) { freshCounts[it] > 0 }

        AlertDialog.Builder(ctx)
            .setTitle("从皮皮猫导入（${summaries.size} 本 · 逐本读取导入）")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
            .setPositiveButton("导入") { _, _ ->
                val picked = summaries.filterIndexed { i, _ -> checked[i] }
                if (picked.isEmpty()) {
                    host.info("没有选中任何一本")
                    return@setPositiveButton
                }
                importPpcat(picked)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun importPpcat(picked: List<PpcatImporter.BookSummary>) {
        val clean = Prefs.ppcatClean(ctx)
        // ★ 2026-11-14：清理方式二选一。开了"移入回收区"就只做 rename（瞬间完成），
        //   真正的删除交给用户/系统在文件管理器里一次性做 —— 鸿蒙上逐页删
        //   要过一次容器桥，实测 3 分钟一章，这条路根本走不通。
        val trashMode = clean && Prefs.ppcatTrash(ctx)
        importAll(
            picked,
            loadingText = "准备逐本导入 ${picked.size} 本…",
            itemLabel = { it.title },
            importer = { s, msg ->
                // ★ 2026-11-15【流式】这里才真正读这一本的章节页：读一本 → 立刻导入
                //   → 立刻清理源，然后才轮到下一本。不再先扫完全库再开导。
                msg("正在读取  ${s.title}")
                val b = PpcatImporter.scanBook(s.dir)
                if (b == null) {
                    msg("${s.title}  章节页面还没迁移完，跳过")
                    null
                } else {
                    // 开了「清理源缓存」= 用户同意删源，追加路径直接 rename 零拷贝搬页；
                    // 没开则复制，源必须原样保留，用户要留着回滚。
                    val r = PpcatImporter.import(ctx, b, msg, move = clean)
                    // 搬走的章节源文件已经不在，传 movedChapters 让 cleanSources 跳过。
                    if (r.entry != null && clean) {
                        r.freed = PpcatImporter.cleanSources(
                            ctx, b, msg, r.movedChapters, trash = trashMode,
                        )
                    }
                    r
                }
            },
            // 皮皮喵这条路的反馈更细：区分"已是最新"、累计新增页数、清理源缓存的体积
            onResult = { r, st ->
                when {
                    r == null -> st.failed.add(st.currentTitle)
                    r.entry == null -> st.failed.add(st.currentTitle)
                    r.upToDate -> { st.upToDate++; st.ok++ }
                    else -> { st.ok++; st.addedPages += r.addedPages }
                }
                st.freed += r?.freed ?: 0L
            },
            summaryOf = { st ->
                buildString {
                    append("导入完成：${st.ok} 本")
                    if (st.addedPages > 0) append("，新增 ${st.addedPages} 页")
                    if (st.upToDate > 0) append("，${st.upToDate} 本已是最新")
                    if (st.freed > 0) {
                        // 移入回收区时空间还没释放，文案不能写"释放"，否则用户以为
                        // 磁盘已经空了，实际还占着 —— 得去删 _喵阅已导入 才算数。
                        if (trashMode) {
                            append("，${Pages.fmt(st.freed)} 已移入回收区（删 DownData/_喵阅已导入 才真正释放）")
                        } else {
                            append("，清理源缓存释放 ${Pages.fmt(st.freed)}")
                        }
                    }
                }
            },
            emptyErr = "导入失败，页面可能还没迁移完",
        )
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
            var failed = 0
            for ((idx, s) in srcs.withIndex()) {
                loader.setText("正在缓存 ${idx + 1}/${srcs.size}：${s.name}")
                val r = withContext(Dispatchers.IO) {
                    runCatching { FeedRepository.load(ctx, s.url, false) }.getOrNull()
                }
                if (r == null) { failed++; continue }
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
                failed == srcs.size -> host.toastErr("全部 ${srcs.size} 个源都抓取失败，检查网络")
                else -> host.info("没有新内容可缓存（扫描 $items 篇）")
            }
            if (failed > 0 && failed < srcs.size) host.warn("有 $failed 个源没抓到，稍后再试")
            if (host.onCacheTab()) host.rebuildCachePage()
        }
    }

    // ================= 统一的「逐本导入 + 统计 + 反馈」 =================

    /** 一次批量导入的滚动统计（三条路径共用） */
    private class Stats(val total: Int) {
        var ok = 0
        var upToDate = 0
        var addedPages = 0
        /** 导入过程中顺带清理源缓存释放的字节（皮皮喵路径用） */
        var freed = 0L
        var currentTitle = ""
        val failed = ArrayList<String>()
    }

    /**
     * 逐本导入 + 进度提示 + 汇总反馈。
     *
     * 三条导入路径（本机 / SAF / 皮皮喵）的差异只有三处：
     *   1. 怎么拿到候选（调用方已扫好，传 [items]）；
     *   2. 单本怎么导（[importer]）；
     *   3. 反馈措辞（[summaryOf] / [emptyErr]）。
     * 其余（循环、进度文案 `(i/n) msg`、失败清单弹窗、收尾刷新）完全一致，
     * 抽到这里避免三份实现各自漂移 —— 之前「换源」「删副本」就吃过这种亏。
     *
     * [importer] 的第二个参数是 `进度回调`：上层直接把它转给底层。
     * [R] 是单本导入的返回类型（本机/SAF 是 `Entry?`，皮皮喵是 `Result?`），
     * 用 [onResult] 把它翻成对 [Stats] 的累加 —— 这样通用层不必知道具体类型。
     */
    private fun <T, R> importAll(
        items: List<T>,
        loadingText: String,
        itemLabel: (T) -> String,
        importer: suspend (T, (String) -> Unit) -> R?,
        onResult: (R?, Stats) -> Unit = { r, st ->
            if (r == null) st.failed.add(st.currentTitle) else st.ok++
        },
        summaryOf: (Stats) -> String = { "导入完成：${it.ok} 本" },
        emptyErr: String = "导入失败：文件可能不可读",
    ) {
        if (items.isEmpty()) return
        val loader = Feedback.loading(ctx, loadingText)
        scope.launch {
            val st = Stats(items.size)
            for ((i, x) in items.withIndex()) {
                st.currentTitle = itemLabel(x)
                val r = withContext(Dispatchers.IO) {
                    runCatching {
                        // ★ 必须传对象本身、不能传它的 title/下标 ——
                        //   原来本机那条路的进度回调里写的是 `${i + 1}/${picked.size}`，
                        //   在这里由通用层补给，语义一致。
                        importer(x) { msg -> ctx.runOnUiThread { loader.setText("(${i + 1}/${st.total})  $msg") } }
                    }.getOrNull()
                }
                onResult(r, st)
            }
            loader.dismiss()
            host.mergeLibrary()
            host.applyFilter()
            if (st.ok > 0) host.toastOk(summaryOf(st)) else host.toastErr(emptyErr)
            if (st.failed.isNotEmpty()) {
                AlertDialog.Builder(ctx)
                    .setTitle("这些没导进来")
                    .setMessage(st.failed.take(20).joinToString("\n"))
                    .setPositiveButton("知道了", null)
                    .show()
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
}
